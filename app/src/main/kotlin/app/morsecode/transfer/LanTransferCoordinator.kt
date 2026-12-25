package app.morsecode.transfer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.os.SystemClock
import app.morsecode.core.data.settings.SettingsRepository
import app.morsecode.core.model.TransferState
import app.morsecode.core.storage.transfer.AppPrivatePartialStore
import app.morsecode.core.storage.transfer.FileBackedTransferSources
import app.morsecode.core.storage.transfer.SourceFingerprintResult
import app.morsecode.core.storage.transfer.TransferSource
import app.morsecode.core.transfer.identity.BatchId
import app.morsecode.core.transfer.identity.FileId
import app.morsecode.core.transfer.identity.RelativeTransferPath
import app.morsecode.core.transfer.identity.TransferId
import app.morsecode.core.transfer.model.TransferSnapshot
import app.morsecode.core.transfer.persistence.TransferSnapshotStore
import app.morsecode.core.transfer.session.ControlConnectionListener
import app.morsecode.core.transfer.session.ControlConnectionResult
import app.morsecode.core.transfer.session.ControlSession
import app.morsecode.core.transfer.session.DiscoveredPeer
import app.morsecode.core.transfer.session.DiscoveryLease
import app.morsecode.core.transfer.session.DiscoveryListener
import app.morsecode.core.transfer.session.DiscoveryPhase
import app.morsecode.core.transfer.session.DiscoveryRequest
import app.morsecode.core.transfer.session.DiscoveryStartResult
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.core.transfer.session.PairableControlSession
import app.morsecode.core.transfer.session.PeerDiscoveryProvider
import app.morsecode.core.transfer.session.SecurePairingApprovalRequest
import app.morsecode.core.transfer.session.SecurePairingListener
import app.morsecode.core.transfer.session.SecurePairingResult
import app.morsecode.core.transfer.session.SecureSessionOperation
import app.morsecode.transport.lan.payload.LanOutboundSpec
import app.morsecode.transport.lan.payload.LanTransferCommandResult
import app.morsecode.transport.lan.payload.LanTransferRefusal
import app.morsecode.transport.lan.payload.LanTransferSession
import app.morsecode.transport.lan.payload.LanTransferSessionConfig
import app.morsecode.transport.lan.payload.lanSha256OfSource
import app.morsecode.transport.lan.payload.openLanTransferSession
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns the live LAN session lifecycle for the app: discovery, connection, pairing and the
 * transfer engine over the paired session.
 *
 * One coordinator per process. It is the only component that may turn a control session into a
 * transfer session, and it does so exactly once per pairing: when the entered-code pairing
 * reports Authenticated, [openLanTransferSession] surrenders the wire to the engine. Before
 * that moment no payload byte can move; after it the control session's own API is dead and
 * every transfer command funnels through the engine session held here.
 *
 * Threading: provider callbacks arrive on transport threads and engine snapshots on the engine
 * worker. Everything crossing between them is a [StateFlow], so no callback ever blocks on the
 * UI, and the suspend commands are safe to call from a view-model scope.
 */
@Singleton
public class LanTransferCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val provider: PeerDiscoveryProvider,
    public val promptState: PairingPromptState,
    private val settings: SettingsRepository,
    override val store: TransferSnapshotStore,
) : LanTransferGateway {

    /** Where this coordinator's session lifecycle currently stands. */
    public sealed interface ConnectionState {
        /** No discovery running. */
        public data object Idle : ConnectionState

        /** Discovery lease held; peers are arriving. */
        public data object Discovering : ConnectionState

        /** A control connection to [peerName] is being established. */
        public data class Connecting(public val peerName: String) : ConnectionState

        /** Entered-code pairing with [peerName] is waiting on the human. */
        public data class Pairing(public val peerName: String) : ConnectionState

        /** Paired and surrendered: the transfer engine owns the wire. */
        public data class Connected(public val peerName: String) : ConnectionState

        /** The last step failed; [reason] is a stable machine-readable code. */
        public data class Failed(public val reason: String) : ConnectionState
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clock = MonotonicClock { SystemClock.elapsedRealtime() }
    private val receivedDir: File = File(context.getExternalFilesDir(null) ?: context.filesDir, RECEIVED_DIR)
    private val partialStore = AppPrivatePartialStore(File(context.filesDir, PARTIALS_DIR))

    private val mutablePeers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    /** Peers seen by the current discovery lease, latest first-seen order from the provider. */
    override val peers: StateFlow<List<DiscoveredPeer>> = mutablePeers.asStateFlow()

    /** The outstanding pairing prompt, if a human question is waiting. */
    override val prompts: StateFlow<PairingPromptState.Prompt?> = promptState.prompts

    private val mutableSnapshots = MutableStateFlow<Map<TransferId, TransferSnapshot>>(emptyMap())
    /** Latest engine snapshot per transfer, inbound and outbound together. */
    override val snapshots: StateFlow<Map<TransferId, TransferSnapshot>> = mutableSnapshots.asStateFlow()

    private val mutableConnection = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    /** The session lifecycle state, for screens to render honestly. */
    override val connection: StateFlow<ConnectionState> = mutableConnection.asStateFlow()

    private val lifecycleLock = Any()
    private var lease: DiscoveryLease? = null
    private var session: PairableControlSession? = null
    private var operation: SecureSessionOperation? = null
    private var engine: LanTransferSession? = null
    private var connectedPeerName: String = "Peer"

    private val discoveryListener = object : DiscoveryListener {
        override fun onDiscoveryChanged(
            phase: DiscoveryPhase,
            peers: List<DiscoveredPeer>,
            diagnostics: app.morsecode.core.transfer.session.DiscoveryDiagnostics,
        ) {
            mutablePeers.value = peers
        }

        override fun onIncomingControlSession(result: ControlConnectionResult.Connected) {
            beginPairing(result.session)
        }
    }

    /** Starts discovery under the user's configured device name. No-op when already running. */
    override fun startDiscovery() {
        synchronized(lifecycleLock) {
            if (lease != null || engine != null) return
        }
        scope.launch {
            val configured = settings.settings.first().deviceName?.takeIf { it.isNotBlank() }
            val request = DiscoveryRequest(
                displayName = configured ?: DEFAULT_DEVICE_NAME,
                appVersion = appVersion(),
            )
            when (val started = provider.start(request, discoveryListener)) {
                is DiscoveryStartResult.Started -> {
                    synchronized(lifecycleLock) { lease = started.lease }
                    mutableConnection.value = ConnectionState.Discovering
                }
                is DiscoveryStartResult.Failed -> {
                    mutableConnection.value = ConnectionState.Failed(started.failure.code.id)
                }
            }
        }
    }

    /** Stops discovery and releases its lease. A live paired session is not affected. */
    override fun stopDiscovery() {
        val held = synchronized(lifecycleLock) {
            val current = lease
            lease = null
            current
        }
        held?.close()
        if (engine == null) {
            mutableConnection.value = ConnectionState.Idle
        }
    }

    /** Connects to a discovered peer and begins entered-code pairing once connected. */
    override fun connectSelected(peer: DiscoveredPeer) {
        val held = synchronized(lifecycleLock) { lease } ?: return
        connectedPeerName = peer.advertisement.displayName
        mutableConnection.value = ConnectionState.Connecting(peer.advertisement.displayName)
        held.connectSelected(
            peer.peerInstanceId,
            ControlConnectionListener { result ->
                when (result) {
                    is ControlConnectionResult.Connected -> beginPairing(result.session)
                    is ControlConnectionResult.Failed -> {
                        mutableConnection.value = ConnectionState.Failed(result.failure.code.id)
                    }
                }
            },
        )
    }

    /** The display name for a peer instance id from the latest discovery snapshot, if known. */
    override fun peerNameFor(peerInstanceId: String): String? =
        mutablePeers.value.firstOrNull { it.peerInstanceId.value == peerInstanceId }
            ?.advertisement?.displayName

    private fun beginPairing(connected: ControlSession) {
        val pairable = connected as? PairableControlSession
        if (pairable == null) {
            connected.close()
            mutableConnection.value = ConnectionState.Failed(FAILURE_UNSUPPORTED_SESSION)
            return
        }
        // One live pairing at a time: a fresh connection replaces any previous pairing attempt.
        synchronized(lifecycleLock) {
            operation?.cancel()
            operation = null
            engine?.close()
            engine = null
            session?.close()
            session = pairable
        }
        mutableConnection.value = ConnectionState.Pairing(connectedPeerName)
        val started = pairable.beginSecurePairing(
            object : SecurePairingListener {
                // The legacy SAS approval callback: the entered-code path never fires it, and
                // answering it here would be answering a question nobody asked.
                override fun onApprovalRequired(request: SecurePairingApprovalRequest) = Unit

                override fun onCompleted(result: SecurePairingResult) {
                    when (result) {
                        is SecurePairingResult.Authenticated -> activateEngine(pairable)
                        is SecurePairingResult.Failed -> {
                            mutableConnection.value = ConnectionState.Failed(result.failure.code.id)
                            synchronized(lifecycleLock) {
                                if (session === pairable) session = null
                            }
                            pairable.close()
                        }
                    }
                }
            },
        )
        synchronized(lifecycleLock) { operation = started }
    }

    private fun activateEngine(pairable: PairableControlSession) {
        val opened = openLanTransferSession(
            pairable,
            LanTransferSessionConfig(
                store = store,
                partialStore = partialStore,
                receivedDir = receivedDir,
                clock = clock,
                onControl = {},
                listener = { snapshot ->
                    mutableSnapshots.update { it + (snapshot.transferId to snapshot) }
                },
            ),
        )
        if (opened == null) {
            mutableConnection.value = ConnectionState.Failed(FAILURE_TRANSFER_UNAVAILABLE)
            pairable.close()
            return
        }
        synchronized(lifecycleLock) { engine = opened }
        // Fold in whatever the engine already knows (adopted deliveries report on creation).
        mutableSnapshots.update { current ->
            current + opened.snapshots().associateBy { it.transferId }
        }
        mutableConnection.value = ConnectionState.Connected(connectedPeerName)
        // The paired session now counts on the foreground service to outlive the screen: this
        // is the point the transfer becomes background work, not UI work.
        ensureServiceRunning()
    }

    /**
     * Offers one picked file to the paired peer.
     *
     * The source is fingerprinted and hashed here, off the caller's thread: a source that
     * cannot be read fully, or whose size is unknown, is refused before anything reaches the
     * engine, because a descriptor advertising a digest nobody computed would fail mid-flight.
     */
    override suspend fun enqueue(
        source: TransferSource,
        displayName: String,
        relativePath: RelativeTransferPath,
        mimeType: String,
    ): LanTransferCommandResult {
        val active = synchronized(lifecycleLock) { engine }
            ?: return LanTransferCommandResult.Refused(LanTransferRefusal.SESSION_CLOSED)
        val fingerprint = withContext(Dispatchers.IO) { source.fingerprint() }
        val captured = (fingerprint as? SourceFingerprintResult.Available)?.fingerprint
            ?: return LanTransferCommandResult.Refused(LanTransferRefusal.SOURCE_CHANGED)
        val totalBytes = captured.sizeBytes
            ?: return LanTransferCommandResult.Refused(LanTransferRefusal.SOURCE_CHANGED)
        val digest = withContext(Dispatchers.IO) { lanSha256OfSource(source) }
            ?: return LanTransferCommandResult.Refused(LanTransferRefusal.SOURCE_CHANGED)
        val spec = LanOutboundSpec(
            transferId = TransferId(UUID.randomUUID().toString()),
            batchId = BatchId(UUID.randomUUID().toString()),
            fileId = FileId(UUID.randomUUID().toString()),
            displayName = displayName,
            relativePath = relativePath,
            mimeType = mimeType,
            lastModifiedEpochMillis = captured.lastModifiedEpochMillis,
            totalBytes = totalBytes,
            expectedSha256 = digest,
            source = source,
            storedFingerprint = captured,
        )
        return active.enqueueOutbound(spec)
    }

    /** Pauses one delivery. Refused (SESSION_CLOSED) when no engine session is live. */
    override suspend fun pause(transferId: TransferId): LanTransferCommandResult =
        synchronized(lifecycleLock) { engine }?.pause(transferId)
            ?: LanTransferCommandResult.Refused(LanTransferRefusal.SESSION_CLOSED)

    /** Resumes one paused delivery through re-negotiation at its confirmed offset. */
    override suspend fun resume(transferId: TransferId): LanTransferCommandResult =
        synchronized(lifecycleLock) { engine }?.resume(transferId)
            ?: LanTransferCommandResult.Refused(LanTransferRefusal.SESSION_CLOSED)

    /** Cancels one delivery; an inbound partial is deleted, never published. */
    override suspend fun cancel(transferId: TransferId, reason: String = ""): LanTransferCommandResult =
        synchronized(lifecycleLock) { engine }?.cancel(transferId, reason)
            ?: LanTransferCommandResult.Refused(LanTransferRefusal.SESSION_CLOSED)

    /** Re-queues a retryable delivery at its confirmed offset. */
    override suspend fun retry(transferId: TransferId): LanTransferCommandResult =
        synchronized(lifecycleLock) { engine }?.retry(transferId)
            ?: LanTransferCommandResult.Refused(LanTransferRefusal.SESSION_CLOSED)

    /** Withdraws the visible pairing prompt without answering it; the exchange sees expiry. */
    override fun dismissPrompt() {
        promptState.dismiss()
    }

    /**
     * Stages picked documents app-privately and enqueues each that stages cleanly.
     *
     * A picked document arrives with a temporary grant, not a durable one, so the bytes are
     * copied into app-private storage first and the engine reads from the copy: a grant the
     * system revokes at screen-off must never be able to fail a transfer that is already
     * running. Returns how many files were enqueued.
     */
    override suspend fun enqueuePickedUris(uris: List<Uri>): Int {
        if (synchronized(lifecycleLock) { engine } == null) return 0
        var enqueued = 0
        for (uri in uris) {
            val staged = withContext(Dispatchers.IO) { stagePicked(uri) } ?: continue
            val result = enqueue(
                source = staged.source,
                displayName = staged.displayName,
                relativePath = staged.relativePath,
                mimeType = staged.mimeType,
            )
            if (result == LanTransferCommandResult.Done) enqueued++
        }
        return enqueued
    }

    private data class StagedPick(
        val source: TransferSource,
        val displayName: String,
        val relativePath: RelativeTransferPath,
        val mimeType: String,
    )

    private fun stagePicked(uri: Uri): StagedPick? {
        val resolver = context.contentResolver
        val displayName = queryDisplayName(uri) ?: return null
        val safeName = displayName.substringAfterLast('/').substringAfterLast('\\')
            .takeIf { it.isNotBlank() } ?: return null
        val batchDir = File(File(context.filesDir, PICKED_DIR), UUID.randomUUID().toString())
        if (!batchDir.mkdirs()) return null
        val target = File(batchDir, safeName)
        val copied = runCatching {
            resolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            } ?: return null
        }.isSuccess
        if (!copied) {
            target.delete()
            return null
        }
        val relativePath = runCatching { RelativeTransferPath(safeName) }.getOrNull() ?: return null
        val source = FileBackedTransferSources(File(context.filesDir, PICKED_DIR), PICKED_NAMESPACE)
            .create(RelativeTransferPath("${batchDir.name}/$safeName"))
            ?: return null
        return StagedPick(
            source = source,
            displayName = safeName,
            relativePath = relativePath,
            mimeType = resolver.getType(uri).orEmpty(),
        )
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    /** Pauses every delivery that is not already terminal. Returns how many were addressed. */
    override suspend fun pauseAll(): Int {
        var addressed = 0
        for (snapshot in mutableSnapshots.value.values) {
            if (snapshot.state.isTerminal) continue
            if (pause(snapshot.transferId) == LanTransferCommandResult.Done) addressed++
        }
        return addressed
    }

    /** Resumes every paused delivery (locally or remotely held). Returns how many were addressed. */
    override suspend fun resumeAllPaused(): Int {
        var addressed = 0
        for (snapshot in mutableSnapshots.value.values) {
            if (!snapshot.state.isPaused) continue
            if (resume(snapshot.transferId) == LanTransferCommandResult.Done) addressed++
        }
        return addressed
    }

    /** True while an engine session is attached and its worker is alive. */
    override fun engineOpen(): Boolean =
        synchronized(lifecycleLock) { engine }?.isOpen() ?: false

    /**
     * Starts the foreground transfer service if it is not running.
     *
     * Best-effort by design: on API 31+ a background start can be refused, and transfers must
     * not fail because a notification could not be raised -- they continue in-process and the
     * service takes over the next time the app is in the foreground at activation.
     */
    override fun ensureServiceRunning() {
        runCatching {
            ContextCompat.startForegroundService(context, Intent(context, TransferService::class.java))
        }
    }

    private fun stopService() {
        runCatching { context.stopService(Intent(context, TransferService::class.java)) }
    }

    /** Ends the paired session: engine first, then the pairing operation and control session. */
    override fun disconnect() {
        val (engineToClose, operationToCancel, sessionToClose) = synchronized(lifecycleLock) {
            val triple = Triple(engine, operation, session)
            engine = null
            operation = null
            session = null
            triple
        }
        runCatching { engineToClose?.close() }
        runCatching { operationToCancel?.cancel() }
        runCatching { sessionToClose?.close() }
        stopService()
        promptState.dismiss()
        if (lease == null) {
            mutableConnection.value = ConnectionState.Idle
        } else {
            mutableConnection.value = ConnectionState.Discovering
        }
    }

    private fun appVersion(): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
            ?.takeIf { it.isNotBlank() } ?: UNKNOWN_VERSION
    } catch (_: Exception) {
        UNKNOWN_VERSION
    }

    private companion object {
        const val RECEIVED_DIR: String = "received"
        const val PICKED_DIR: String = "picked-sources"
        const val PICKED_NAMESPACE: String = "picked"
        const val PARTIALS_DIR: String = "partials"
        const val DEFAULT_DEVICE_NAME: String = "Morsecode"
        const val UNKNOWN_VERSION: String = "unknown"
        const val FAILURE_UNSUPPORTED_SESSION: String = "unsupported_session"
        const val FAILURE_TRANSFER_UNAVAILABLE: String = "transfer_unavailable"
    }
}
