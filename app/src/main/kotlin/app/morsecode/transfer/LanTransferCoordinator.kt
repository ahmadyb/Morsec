package app.morsecode.transfer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.os.SystemClock
import app.morsecode.core.data.settings.SettingsRepository
import app.morsecode.core.model.FeatureArea
import app.morsecode.core.model.FeatureReadiness
import app.morsecode.core.model.TransferState
import app.morsecode.core.model.TransportKind
import app.morsecode.core.storage.permissions.PermissionMatrix
import app.morsecode.core.storage.transfer.AppPrivatePartialStore
import app.morsecode.core.storage.transfer.FileBackedTransferSources
import app.morsecode.core.storage.transfer.SourceFingerprintResult
import app.morsecode.core.storage.transfer.TransferSource
import app.morsecode.core.transfer.identity.BatchId
import app.morsecode.core.transfer.identity.FileId
import app.morsecode.core.transfer.identity.RecipientId
import app.morsecode.core.transfer.identity.RelativeTransferPath
import app.morsecode.core.transfer.identity.TransferId
import app.morsecode.core.transfer.integrity.Sha256Digest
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
import app.morsecode.core.transfer.session.SessionCapabilities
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
import app.morsecode.transport.lan.di.LanDiscoveryProvider
import app.morsecode.transport.lan.di.NearbyDiscoveryProvider
import app.morsecode.transport.lan.payload.openLanTransferSession
import app.morsecode.transport.lan.payload.openPipeTransferSession
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Owns the live session lifecycle for the app: discovery, connection, pairing and the
 * transfer engines over the paired sessions.
 *
 * Discovery runs over both peer transports at once (LAN and Nearby Connections): each holds
 * its own lease, its own peer snapshot and its own control sessions, and the coordinator
 * merges the snapshots for the UI, routes each outgoing connection to the lease that found
 * the peer, and surrenders each paired session to the engine built for its transport. The
 * two transports never share a lease, a session, an authority or a recipient entry: a peer
 * found on one transport is engaged only through that transport.
 *
 * One coordinator per process. It is the only component that may turn a control session into a
 * transfer session, and it does so exactly once per pairing: when the entered-code pairing
 * reports Authenticated, [openLanTransferSession] surrenders that recipient's wire to its own
 * engine. Before that moment no payload byte can move for that recipient; after it the control
 * session's own API is dead and every transfer command for that recipient funnels through its
 * engine session.
 *
 * Milestone 9 holds several recipients at once, each keyed by [RecipientId] derived from the
 * remote peer instance id in its negotiated session. Nothing is shared between recipients: no
 * session, operation, engine, authority, key or socket. The map is capped at
 * [MAX_RECIPIENT_SESSIONS] -- the transport's own control-session permit bound -- and excess
 * pairing attempts are refused rather than queued into silence. A recipient that fails or
 * disconnects is marked and closed on its own; the others keep running.
 *
 * Threading: provider callbacks arrive on transport threads and engine snapshots on engine
 * workers. Everything crossing between them is a [StateFlow], so no callback ever blocks on the
 * UI, and the suspend commands are safe to call from a view-model scope.
 */
@Singleton
public class LanTransferCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    // Injected behind Provider so obtaining the coordinator constructs neither transport:
    // each provider (and, for Nearby, the GMS client inside it) is built only when its
    // discovery actually starts.
    @LanDiscoveryProvider private val lanProvider: Provider<PeerDiscoveryProvider>,
    @NearbyDiscoveryProvider private val nearbyProvider: Provider<PeerDiscoveryProvider>,
    public val promptState: PairingPromptState,
    private val settings: SettingsRepository,
    override val store: TransferSnapshotStore,
) : LanTransferGateway {

    /** Where this coordinator's session lifecycle currently stands, across all recipients. */
    public sealed interface ConnectionState {
        /** No discovery running and no recipient engaged. */
        public data object Idle : ConnectionState

        /** Discovery lease held; peers are arriving. */
        public data object Discovering : ConnectionState

        /** A control connection to [peerName] is being established. */
        public data class Connecting(public val peerName: String) : ConnectionState

        /** Entered-code pairing with [peerName] is waiting on the human. */
        public data class Pairing(public val peerName: String) : ConnectionState

        /** At least one recipient is paired and surrendered: its engine owns the wire. */
        public data class Connected(public val peerName: String) : ConnectionState

        /** The last step failed; [reason] is a stable machine-readable code. */
        public data class Failed(public val reason: String) : ConnectionState
    }

    /** One recipient's live engagement. Every field is that recipient's alone. */
    private class LiveSession(
        val recipientId: RecipientId,
        var peerName: String,
        var state: RecipientSessionState,
        var pairable: PairableControlSession? = null,
        var operation: SecureSessionOperation? = null,
        var engine: LanTransferSession? = null,
        var activationLatch: CompletableDeferred<Boolean>? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clock = MonotonicClock { SystemClock.elapsedRealtime() }
    private val receivedDir: File = File(context.getExternalFilesDir(null) ?: context.filesDir, RECEIVED_DIR)
    private val partialStore = AppPrivatePartialStore(File(context.filesDir, PARTIALS_DIR))

    private val mutablePeers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    /** Peers seen by the running discovery leases, merged across transports and name-sorted. */
    override val peers: StateFlow<List<DiscoveredPeer>> = mutablePeers.asStateFlow()

    /** The outstanding pairing prompt, if a human question is waiting. */
    override val prompts: StateFlow<PairingPromptState.Prompt?> = promptState.prompts

    private val mutableSnapshots = MutableStateFlow<Map<TransferId, TransferSnapshot>>(emptyMap())
    /** Latest engine snapshot per transfer, every recipient's merged together. */
    override val snapshots: StateFlow<Map<TransferId, TransferSnapshot>> = mutableSnapshots.asStateFlow()

    private val mutableConnection = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    /** The headline lifecycle state (derived from the recipients), for screens to render honestly. */
    override val connection: StateFlow<ConnectionState> = mutableConnection.asStateFlow()

    private val mutableRecipients = MutableStateFlow<List<RecipientInfo>>(emptyList())
    /** Every engaged recipient in its own independent state; see [RecipientInfo]. */
    override val recipients: StateFlow<List<RecipientInfo>> = mutableRecipients.asStateFlow()

    private val lifecycleLock = Any()

    /** One live discovery lease per running transport, keyed by that transport. Guarded by [lifecycleLock]. */
    private val leases = mutableMapOf<TransportKind, DiscoveryLease>()

    /** Transports whose start is in flight on [scope]; stops a second start racing the first. Guarded by [lifecycleLock]. */
    private val startingTransports = mutableSetOf<TransportKind>()

    /** The latest peer snapshot per transport; [peers] publishes their merge. Guarded by [lifecycleLock]. */
    private val peersByTransport = mutableMapOf<TransportKind, List<DiscoveredPeer>>()

    private val sessions = LinkedHashMap<RecipientId, LiveSession>()
    private val transferOwners = mutableMapOf<TransferId, RecipientId>()
    private var primaryRecipientId: RecipientId? = null
    private var lastFailureCode: String? = null

    /**
     * The discovery listener for one transport. Peer snapshots stay per-transport and are
     * merged for the UI; an incoming control session is paired exactly as before, because the
     * session itself carries its negotiated identity and its own surrender path.
     */
    private fun discoveryListenerFor(transport: TransportKind): DiscoveryListener =
        object : DiscoveryListener {
            override fun onDiscoveryChanged(
                phase: DiscoveryPhase,
                peers: List<DiscoveredPeer>,
                diagnostics: app.morsecode.core.transfer.session.DiscoveryDiagnostics,
            ) {
                synchronized(lifecycleLock) {
                    peersByTransport[transport] = peers
                    mutablePeers.value = peersByTransport.values.flatten()
                        .distinctBy { it.peerInstanceId.value }
                        .sortedWith(
                            compareBy<DiscoveredPeer> { it.advertisement.displayName.lowercase() }
                                .thenBy { it.peerInstanceId.value },
                        )
                }
            }

            override fun onIncomingControlSession(result: ControlConnectionResult.Connected) {
                beginPairing(result.session, peerNameHint = null)
            }
        }

    private fun providerFor(transport: TransportKind): PeerDiscoveryProvider = when (transport) {
        TransportKind.LAN -> lanProvider.get()
        TransportKind.NEARBY -> nearbyProvider.get()
        // WEB is not a discovery transport a provider can start; DiscoveryRequest refuses it
        // before a provider is ever asked, and this coordinator only starts LAN and NEARBY.
        TransportKind.WEB -> throw IllegalArgumentException("web is not a peer discovery transport")
    }

    /**
     * Starts discovery under the user's configured device name on every transport that may
     * run now: LAN always, Nearby only once its feature is delivered and its runtime
     * permissions are granted. Already-running transports are left alone, so a second call
     * after the user grants the Nearby permissions starts exactly the missing transport.
     */
    override fun startDiscovery() {
        scope.launch {
            val configured = settings.settings.first().deviceName?.takeIf { it.isNotBlank() }
            val displayName = configured ?: DEFAULT_DEVICE_NAME
            startTransport(TransportKind.LAN, displayName)
            if (FeatureReadiness.isAvailable(FeatureArea.NEARBY_TRANSPORT) &&
                PermissionMatrix.granted(context, PermissionMatrix.nearby())
            ) {
                startTransport(TransportKind.NEARBY, displayName)
            }
            synchronized(lifecycleLock) { refreshConnectionLocked() }
        }
    }

    private fun startTransport(transport: TransportKind, displayName: String) {
        val shouldStart = synchronized(lifecycleLock) {
            if (leases.containsKey(transport) || !startingTransports.add(transport)) {
                false
            } else {
                true
            }
        }
        if (!shouldStart) return
        try {
            val request = DiscoveryRequest(
                displayName = displayName,
                appVersion = appVersion(),
                capabilities = SessionCapabilities.controlOnly(transport),
                transport = transport,
            )
            // Construction is inside the same guard as the start: a provider whose
            // construction throws (for example a GMS client built on a device without Play
            // services) is reported as a discovery that could not start, never as a crash.
            val started = runCatching {
                providerFor(transport).start(request, discoveryListenerFor(transport))
            }.getOrNull()
            when (started) {
                is DiscoveryStartResult.Started -> {
                    synchronized(lifecycleLock) {
                        leases[transport] = started.lease
                        lastFailureCode = null
                        refreshConnectionLocked()
                    }
                }

                else -> {
                    synchronized(lifecycleLock) {
                        // A transport that cannot start only repaints the headline state when
                        // nothing is discovering: with LAN live, a missing Play services must
                        // not look like every discovery just failed.
                        if (leases.isEmpty()) {
                            lastFailureCode = (started as? DiscoveryStartResult.Failed)
                                ?.failure?.code?.id ?: FAILURE_DISCOVERY_UNAVAILABLE
                        }
                        refreshConnectionLocked()
                    }
                }
            }
        } finally {
            synchronized(lifecycleLock) { startingTransports.remove(transport) }
        }
    }

    /** Stops discovery and releases its leases. Live recipient sessions are not affected. */
    override fun stopDiscovery() {
        val held = synchronized(lifecycleLock) {
            if (sessions.isNotEmpty()) return
            val current = leases.values.toList()
            leases.clear()
            peersByTransport.clear()
            mutablePeers.value = emptyList()
            current
        }
        held.forEach { lease -> runCatching { lease.close() } }
        synchronized(lifecycleLock) { refreshConnectionLocked() }
    }

    /** Connects to a discovered peer and begins entered-code pairing once connected. */
    override fun connectSelected(peer: DiscoveredPeer) {
        val recipientId = RecipientId(peer.peerInstanceId.value)
        val held = synchronized(lifecycleLock) {
            val existing = sessions[recipientId]
            if (existing != null && existing.state != RecipientSessionState.FAILED) {
                // Already engaged with this recipient: a second tap changes nothing.
                return
            }
            if (sessions.size >= MAX_RECIPIENT_SESSIONS && existing == null) {
                lastFailureCode = FAILURE_RECIPIENT_LIMIT
                refreshConnectionLocked()
                return
            }
            existing?.activationLatch?.complete(false)
            val fresh = LiveSession(
                recipientId = recipientId,
                peerName = peer.advertisement.displayName,
                state = RecipientSessionState.CONNECTING,
                activationLatch = CompletableDeferred(),
            )
            sessions[recipientId] = fresh
            lastFailureCode = null
            publishRecipientsLocked()
            refreshConnectionLocked()
            // The connection goes out over the transport that found this peer: each lease
            // speaks only for its own transport's endpoints.
            leases[peer.advertisement.transport]
        } ?: run {
            failRecipient(recipientId, FAILURE_DISCOVERY_UNAVAILABLE)
            return
        }
        held.connectSelected(
            peer.peerInstanceId,
            ControlConnectionListener { result ->
                when (result) {
                    is ControlConnectionResult.Connected -> beginPairing(result.session, peer.advertisement.displayName)
                    is ControlConnectionResult.Failed -> {
                        failRecipient(recipientId, result.failure.code.id)
                    }
                }
            },
        )
    }

    /** The display name for a peer instance id from discovery or from a live recipient session. */
    override fun peerNameFor(peerInstanceId: String): String? {
        synchronized(lifecycleLock) { sessions[RecipientId(peerInstanceId)] }?.let { return it.peerName }
        return mutablePeers.value.firstOrNull { it.peerInstanceId.value == peerInstanceId }
            ?.advertisement?.displayName
    }

    /**
     * Begins entered-code pairing for one freshly connected control session.
     *
     * The recipient is whoever the negotiated session names as remote: identity comes from the
     * negotiation itself, never from which callback happened to deliver the session. Pairing
     * one recipient never disturbs another; re-pairing the same recipient replaces only that
     * recipient's previous attempt.
     */
    private fun beginPairing(connected: ControlSession, peerNameHint: String?) {
        val pairable = connected as? PairableControlSession
        if (pairable == null) {
            connected.close()
            synchronized(lifecycleLock) {
                lastFailureCode = FAILURE_UNSUPPORTED_SESSION
                refreshConnectionLocked()
            }
            return
        }
        val recipientId = RecipientId(connected.negotiated.remoteProfile.peerInstanceId.value)
        val peerName = peerNameHint
            ?: connected.negotiated.remoteProfile.displayName.takeIf { it.isNotBlank() }
            ?: "Peer"
        synchronized(lifecycleLock) {
            val existing = sessions[recipientId]
            if (existing == null && sessions.size >= MAX_RECIPIENT_SESSIONS) {
                // At the transport's permit bound: refuse this pairing rather than evicting a
                // live recipient or silently queuing it.
                runCatching { pairable.close() }
                lastFailureCode = FAILURE_RECIPIENT_LIMIT
                refreshConnectionLocked()
                return
            }
            // Same-recipient replacement: close only this recipient's previous attempt, but
            // keep its activation latch -- a broadcast enqueue may already be awaiting it.
            closeSessionLocked(existing, completeLatch = false)
            if (existing != null) {
                existing.peerName = peerName
                existing.state = RecipientSessionState.PAIRING
                existing.pairable = pairable
                if (existing.activationLatch == null) {
                    existing.activationLatch = CompletableDeferred()
                }
            } else {
                sessions[recipientId] = LiveSession(
                    recipientId = recipientId,
                    peerName = peerName,
                    state = RecipientSessionState.PAIRING,
                    pairable = pairable,
                    activationLatch = CompletableDeferred(),
                )
            }
            lastFailureCode = null
            publishRecipientsLocked()
            refreshConnectionLocked()
        }
        val started = pairable.beginSecurePairing(
            object : SecurePairingListener {
                // The legacy SAS approval callback: the entered-code path never fires it, and
                // answering it here would be answering a question nobody asked.
                override fun onApprovalRequired(request: SecurePairingApprovalRequest) = Unit

                override fun onCompleted(result: SecurePairingResult) {
                    when (result) {
                        is SecurePairingResult.Authenticated -> activateEngine(recipientId, pairable)
                        is SecurePairingResult.Failed -> {
                            failRecipient(recipientId, result.failure.code.id)
                        }
                    }
                }
            },
        )
        synchronized(lifecycleLock) {
            val live = sessions[recipientId]
            if (live != null && live.pairable === pairable) {
                live.operation = started
            } else {
                runCatching { started.cancel() }
            }
        }
    }

    private fun activateEngine(recipientId: RecipientId, pairable: PairableControlSession) {
        val config = LanTransferSessionConfig(
            store = store,
            partialStore = partialStore,
            receivedDir = receivedDir,
            clock = clock,
            onControl = {},
            listener = { snapshot -> onEngineSnapshot(recipientId, snapshot) },
        )
        // Each opener fails closed on the other transport's session type (a type check with
        // no side effects), so trying the pipe opener first and then the LAN opener surrenders
        // the session to exactly the engine built for the wire it arrived on.
        val opened = openPipeTransferSession(pairable, config)
            ?: openLanTransferSession(pairable, config)
        if (opened == null) {
            failRecipient(recipientId, FAILURE_TRANSFER_UNAVAILABLE)
            return
        }
        synchronized(lifecycleLock) {
            val live = sessions[recipientId]
            if (live == null || live.pairable !== pairable) {
                runCatching { opened.close() }
                return
            }
            live.engine = opened
            live.state = RecipientSessionState.CONNECTED
            if (primaryRecipientId == null) primaryRecipientId = recipientId
            live.activationLatch?.complete(true)
            publishRecipientsLocked()
            refreshConnectionLocked()
        }
        // Fold in whatever the engine already knows (adopted deliveries report on creation).
        for (snapshot in opened.snapshots()) {
            onEngineSnapshot(recipientId, snapshot)
        }
        // The paired sessions now count on the foreground service to outlive the screen: this
        // is the point transfers become background work, not UI work.
        ensureServiceRunning()
    }

    private fun onEngineSnapshot(recipientId: RecipientId, snapshot: TransferSnapshot) {
        synchronized(lifecycleLock) {
            transferOwners[snapshot.transferId] = recipientId
        }
        mutableSnapshots.update { it + (snapshot.transferId to snapshot) }
    }

    /**
     * Offers one file to the primary paired peer.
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
        val target = synchronized(lifecycleLock) { primaryConnectedLocked() }
            ?: return LanTransferCommandResult.Refused(LanTransferRefusal.SESSION_CLOSED)
        val leg = fingerprintLeg(source, displayName, relativePath, mimeType) ?: return refusedSourceChanged()
        return enqueueLeg(
            session = target,
            source = source,
            leg = leg,
            transferId = TransferId(UUID.randomUUID().toString()),
            batchId = BatchId(UUID.randomUUID().toString()),
            fileId = FileId(UUID.randomUUID().toString()),
            recipientStamp = null,
        )
    }

    /** Pauses one delivery on its own recipient's engine. */
    override suspend fun pause(transferId: TransferId): LanTransferCommandResult =
        engineFor(transferId)?.pause(transferId)
            ?: LanTransferCommandResult.Refused(LanTransferRefusal.SESSION_CLOSED)

    /** Resumes one paused delivery through re-negotiation at its confirmed offset. */
    override suspend fun resume(transferId: TransferId): LanTransferCommandResult =
        engineFor(transferId)?.resume(transferId)
            ?: LanTransferCommandResult.Refused(LanTransferRefusal.SESSION_CLOSED)

    /** Cancels one delivery; an inbound partial is deleted, never published. */
    override suspend fun cancel(transferId: TransferId, reason: String): LanTransferCommandResult =
        engineFor(transferId)?.cancel(transferId, reason)
            ?: LanTransferCommandResult.Refused(LanTransferRefusal.SESSION_CLOSED)

    /** Re-queues one retryable delivery at its confirmed offset, on its own recipient only. */
    override suspend fun retry(transferId: TransferId): LanTransferCommandResult =
        engineFor(transferId)?.retry(transferId)
            ?: LanTransferCommandResult.Refused(LanTransferRefusal.SESSION_CLOSED)

    /** Withdraws the visible pairing prompt without answering it; the exchange sees expiry. */
    override fun dismissPrompt() {
        promptState.dismiss()
    }

    /**
     * Stages picked documents app-privately and offers each to every connected recipient.
     *
     * A picked document arrives with a temporary grant, not a durable one, so the bytes are
     * copied into app-private storage first and engines read from the copy: a grant the system
     * revokes at screen-off must never be able to fail a transfer that is already running.
     * Returns how many deliveries were enqueued (files x connected recipients); with no paired
     * recipient it is zero and screens say so rather than pretending a file was sent.
     */
    override suspend fun enqueuePickedUris(uris: List<Uri>): Int {
        val targets = synchronized(lifecycleLock) { connectedSessionsLocked() }
        if (targets.isEmpty()) return 0
        var enqueued = 0
        for (uri in uris) {
            val staged = withContext(Dispatchers.IO) { stagePicked(uri) } ?: continue
            val leg = fingerprintLeg(staged.source, staged.displayName, staged.relativePath, staged.mimeType)
                ?: continue
            val batchId = BatchId(UUID.randomUUID().toString())
            val fileId = FileId(UUID.randomUUID().toString())
            for (target in targets) {
                val handle = freshHandleFor(staged, first = enqueued == 0 && target === targets.first()) ?: continue
                val result = enqueueLeg(
                    session = target,
                    source = handle,
                    leg = leg,
                    transferId = TransferId(UUID.randomUUID().toString()),
                    batchId = batchId,
                    fileId = fileId,
                    recipientStamp = target.recipientId,
                )
                if (result == LanTransferCommandResult.Done) enqueued++
            }
        }
        return enqueued
    }

    /**
     * Broadcasts picked documents to the named recipients, pairing any that are not paired yet.
     *
     * Pairing is sequential and human: each recipient's entered-code exchange completes (or
     * fails) before the next begins, and a failure skips only that recipient. Legs then go to
     * every activated recipient with deterministic ids derived from [batchId], so a later
     * re-send of the same batch after process death adopts each leg's persisted row.
     */
    override suspend fun enqueueBroadcast(
        uris: List<Uri>,
        peerInstanceIds: List<String>,
        batchId: String,
    ): BroadcastEnqueueReport {
        val requested = peerInstanceIds.distinct()
        val activated = mutableListOf<LiveSession>()
        for (peerInstanceId in requested) {
            val session = ensureRecipientConnected(peerInstanceId) ?: continue
            activated += session
        }
        if (activated.isEmpty()) {
            return BroadcastEnqueueReport(deliveriesEnqueued = 0, recipientsReached = 0, recipientsRequested = requested.size)
        }
        var deliveries = 0
        for (uri in uris) {
            val staged = withContext(Dispatchers.IO) { stagePicked(uri) } ?: continue
            val leg = fingerprintLeg(staged.source, staged.displayName, staged.relativePath, staged.mimeType)
                ?: continue
            val fileId = FileId(
                UUID.nameUUIDFromBytes("morse:m9file:$batchId:${staged.relativePath.value}".toByteArray())
                    .toString(),
            )
            var firstHandle = true
            for (target in activated) {
                val handle = freshHandleFor(staged, first = firstHandle) ?: continue
                firstHandle = false
                val transferId = TransferId(
                    UUID.nameUUIDFromBytes(
                        "morse:m9leg:$batchId:${fileId.value}:${target.recipientId.value}".toByteArray(),
                    ).toString(),
                )
                val result = enqueueLeg(
                    session = target,
                    source = handle,
                    leg = leg,
                    transferId = transferId,
                    batchId = BatchId(batchId),
                    fileId = fileId,
                    recipientStamp = target.recipientId,
                )
                if (result == LanTransferCommandResult.Done) deliveries++
            }
        }
        return BroadcastEnqueueReport(
            deliveriesEnqueued = deliveries,
            recipientsReached = activated.size,
            recipientsRequested = requested.size,
        )
    }

    /**
     * Makes sure one recipient ends connected, pairing it if needed.
     *
     * Returns the live session, or null when the peer has vanished from discovery, the pairing
     * failed or timed out, or the recipient cap refused it. Pairing waits are bounded so a
     * broadcast action cannot hang forever on an unanswered prompt: the exchange itself also
     * expires its prompts.
     */
    private suspend fun ensureRecipientConnected(peerInstanceId: String): LiveSession? {
        val recipientId = RecipientId(peerInstanceId)
        val peer = mutablePeers.value.firstOrNull { it.peerInstanceId.value == peerInstanceId } ?: return null
        val latch = synchronized(lifecycleLock) {
            val current = sessions[recipientId]
            if (current != null && current.state == RecipientSessionState.CONNECTED && current.engine?.isOpen() == true) {
                return current
            }
            if (current == null || current.state == RecipientSessionState.FAILED) {
                // No usable attempt in flight: start one, then await the latch it registers.
                // (connectSelected runs outside the lock below; the latch is read back after.)
                null
            } else {
                current.activationLatch ?: CompletableDeferred<Boolean>().also { current.activationLatch = it }
            }
        } ?: run {
            connectSelected(peer)
            synchronized(lifecycleLock) { sessions[recipientId]?.activationLatch }
                ?: return null
        }
        val activated = withTimeoutOrNull(PAIRING_AWAIT_MILLIS) { latch.await() } ?: false
        if (!activated) return null
        val live = synchronized(lifecycleLock) { sessions[recipientId] } ?: return null
        return live.takeIf { it.state == RecipientSessionState.CONNECTED && it.engine?.isOpen() == true }
    }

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

    /** True while any recipient's engine session is attached and its worker is alive. */
    override fun engineOpen(): Boolean =
        synchronized(lifecycleLock) { sessions.values.any { it.engine?.isOpen() == true } }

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

    /** Ends one recipient's session only; every other recipient keeps running untouched. */
    override fun disconnectRecipient(recipientId: RecipientId) {
        val (engineToClose, operationToCancel, sessionToClose, latch) = synchronized(lifecycleLock) {
            val removed = sessions.remove(recipientId)
            if (removed != null) {
                transferOwners.entries.removeAll { it.value == recipientId }
                if (primaryRecipientId == recipientId) {
                    primaryRecipientId = sessions.keys.firstOrNull()
                }
            }
            latchOf(removed)
        }
        closeResources(engineToClose, operationToCancel, sessionToClose)
        latch?.complete(false)
        synchronized(lifecycleLock) {
            publishRecipientsLocked()
            refreshConnectionLocked()
            if (sessions.isEmpty()) {
                promptState.dismiss()
            }
        }
        if (synchronized(lifecycleLock) { sessions.isEmpty() }) {
            stopService()
        }
    }

    /** Ends every paired session: engines first, then pairing operations and control sessions. */
    override fun disconnect() {
        val removed = synchronized(lifecycleLock) {
            val all = sessions.values.toList()
            sessions.clear()
            transferOwners.clear()
            primaryRecipientId = null
            all
        }
        for (live in removed) {
            closeResources(live.engine, live.operation, live.pairable)
            live.activationLatch?.complete(false)
        }
        stopService()
        promptState.dismiss()
        synchronized(lifecycleLock) {
            lastFailureCode = null
            publishRecipientsLocked()
            refreshConnectionLocked()
        }
    }

    // --- per-recipient plumbing -----------------------------------------------------------

    private data class FingerprintLeg(
        val displayName: String,
        val relativePath: RelativeTransferPath,
        val mimeType: String,
        val totalBytes: Long,
        val lastModifiedEpochMillis: Long?,
        val expectedSha256: Sha256Digest,
        val fingerprint: app.morsecode.core.storage.transfer.SourceFingerprint,
    )

    /**
     * Fingerprints and hashes one staged source once. The results are facts about the staged
     * file's content, so every recipient leg reuses them; each leg's engine still revalidates
     * the fingerprint against its own freshly opened handle on every open and resume seek.
     */
    private suspend fun fingerprintLeg(
        source: TransferSource,
        displayName: String,
        relativePath: RelativeTransferPath,
        mimeType: String,
    ): FingerprintLeg? {
        val fingerprint = withContext(Dispatchers.IO) { source.fingerprint() }
        val captured = (fingerprint as? SourceFingerprintResult.Available)?.fingerprint ?: return null
        val totalBytes = captured.sizeBytes ?: return null
        val digest = withContext(Dispatchers.IO) { lanSha256OfSource(source) } ?: return null
        return FingerprintLeg(
            displayName = displayName,
            relativePath = relativePath,
            mimeType = mimeType,
            totalBytes = totalBytes,
            lastModifiedEpochMillis = captured.lastModifiedEpochMillis,
            expectedSha256 = digest,
            fingerprint = captured,
        )
    }

    private fun refusedSourceChanged(): LanTransferCommandResult =
        LanTransferCommandResult.Refused(LanTransferRefusal.SOURCE_CHANGED)

    private suspend fun enqueueLeg(
        session: LiveSession,
        source: TransferSource,
        leg: FingerprintLeg,
        transferId: TransferId,
        batchId: BatchId,
        fileId: FileId,
        recipientStamp: RecipientId?,
    ): LanTransferCommandResult {
        val engine = synchronized(lifecycleLock) { session.engine }
            ?: return LanTransferCommandResult.Refused(LanTransferRefusal.SESSION_CLOSED)
        val spec = LanOutboundSpec(
            transferId = transferId,
            batchId = batchId,
            fileId = fileId,
            displayName = leg.displayName,
            relativePath = leg.relativePath,
            mimeType = leg.mimeType,
            lastModifiedEpochMillis = leg.lastModifiedEpochMillis,
            totalBytes = leg.totalBytes,
            expectedSha256 = leg.expectedSha256,
            source = source,
            storedFingerprint = leg.fingerprint,
            // Only broadcast legs carry the stamp: it travels on the wire inside frame
            // identity, so a plain one-to-one send keeps the pre-broadcast wire shape
            // (null) and still interoperates with peers that predate fan-out.
            recipientId = recipientStamp,
        )
        val result = engine.enqueueOutbound(spec)
        if (result == LanTransferCommandResult.Done) {
            synchronized(lifecycleLock) { transferOwners[transferId] = session.recipientId }
        }
        return result
    }

    /** The engine session that owns [transferId]: its recipient's, found by ownership or by scan. */
    private fun engineFor(transferId: TransferId): LanTransferSession? {
        synchronized(lifecycleLock) {
            val owner = transferOwners[transferId]
            val engine = owner?.let { sessions[it]?.engine }
            if (engine != null) return engine
        }
        // Adoption or inbound deliveries may not be in the owner map yet: ask each engine
        // whose snapshot it holds. At most four recipients, so the scan is trivially bounded.
        return synchronized(lifecycleLock) { sessions.values.mapNotNull { it.engine } }
            .firstOrNull { it.snapshot(transferId) != null }
    }

    private fun primaryConnectedLocked(): LiveSession? {
        primaryRecipientId?.let { id ->
            sessions[id]?.takeIf { it.state == RecipientSessionState.CONNECTED && it.engine?.isOpen() == true }?.let { return it }
        }
        return sessions.values.firstOrNull {
            it.state == RecipientSessionState.CONNECTED && it.engine?.isOpen() == true
        }
    }

    private fun connectedSessionsLocked(): List<LiveSession> =
        sessions.values.filter { it.state == RecipientSessionState.CONNECTED && it.engine?.isOpen() == true }

    private fun failRecipient(recipientId: RecipientId, code: String) {
        val (engineToClose, operationToCancel, sessionToClose, latch) = synchronized(lifecycleLock) {
            val live = sessions[recipientId]
            val captured = latchOf(live)
            live?.state = RecipientSessionState.FAILED
            live?.engine = null
            live?.operation = null
            lastFailureCode = code
            if (primaryRecipientId == recipientId) primaryRecipientId = null
            publishRecipientsLocked()
            refreshConnectionLocked()
            captured
        }
        // The FAILED entry stays listed so the UI can name the refusing phone; its resources
        // are closed either way, and a fresh attempt replaces the entry.
        closeResources(engineToClose, operationToCancel, sessionToClose)
        latch?.complete(false)
    }

    private fun latchOf(live: LiveSession?): Quad {
        return Quad(live?.engine, live?.operation, live?.pairable, live?.activationLatch)
    }

    private data class Quad(
        val engine: LanTransferSession?,
        val operation: SecureSessionOperation?,
        val pairable: PairableControlSession?,
        val latch: CompletableDeferred<Boolean>?,
    )

    private fun closeResources(
        engine: LanTransferSession?,
        operation: SecureSessionOperation?,
        sessionToClose: PairableControlSession?,
    ) {
        runCatching { engine?.close() }
        runCatching { operation?.cancel() }
        runCatching { sessionToClose?.close() }
    }

    /** Closes a session's resources while the caller holds the lock; used for same-recipient replacement. */
    private fun closeSessionLocked(live: LiveSession?, completeLatch: Boolean = true) {
        if (live == null) return
        val engine = live.engine
        val operation = live.operation
        val pairable = live.pairable
        live.engine = null
        live.operation = null
        live.pairable = null
        if (completeLatch) live.activationLatch?.complete(false)
        runCatching { engine?.close() }
        runCatching { operation?.cancel() }
        runCatching { pairable?.close() }
    }

    private fun publishRecipientsLocked() {
        mutableRecipients.value = sessions.values.map { live ->
            RecipientInfo(
                recipientId = live.recipientId,
                peerName = live.peerName,
                state = live.state,
            )
        }
    }

    /**
     * Derives the headline connection state from the recipients.
     *
     * A live paired recipient wins (Connected, naming the primary); otherwise the most recent
     * pairing/connecting activity; otherwise the last failure; otherwise discovery or idle.
     * One recipient failing never repaints another's live session as failed.
     */
    private fun refreshConnectionLocked() {
        val live = sessions.values
        val primary = primaryConnectedLocked()
        mutableConnection.value = when {
            primary != null -> ConnectionState.Connected(primary.peerName)
            live.any { it.state == RecipientSessionState.PAIRING } ->
                ConnectionState.Pairing(live.last { it.state == RecipientSessionState.PAIRING }.peerName)
            live.any { it.state == RecipientSessionState.CONNECTING } ->
                ConnectionState.Connecting(live.last { it.state == RecipientSessionState.CONNECTING }.peerName)
            lastFailureCode != null -> ConnectionState.Failed(lastFailureCode.orEmpty())
            leases.isNotEmpty() -> ConnectionState.Discovering
            else -> ConnectionState.Idle
        }
    }

    // --- picked-document staging ----------------------------------------------------------

    private data class StagedPick(
        val source: TransferSource,
        val displayName: String,
        val relativePath: RelativeTransferPath,
        val mimeType: String,
        /** Path of the staged file inside the picked-sources root, for fresh per-leg handles. */
        val stagedPath: RelativeTransferPath,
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
        val stagedPath = RelativeTransferPath("${batchDir.name}/$safeName")
        val source = FileBackedTransferSources(File(context.filesDir, PICKED_DIR), PICKED_NAMESPACE)
            .create(stagedPath)
            ?: return null
        return StagedPick(
            source = source,
            displayName = safeName,
            relativePath = relativePath,
            mimeType = resolver.getType(uri).orEmpty(),
            stagedPath = stagedPath,
        )
    }

    /**
     * A fresh source handle for one more leg over the same staged file.
     *
     * Each engine opens its own handle per delivery (independent repeated reads): no handle is
     * ever shared between recipient engines, so a slow recipient's reader can never disturb a
     * fast one's offsets. The first leg reuses the staging handle.
     */
    private fun freshHandleFor(staged: StagedPick, first: Boolean): TransferSource? {
        if (first) return staged.source
        val fresh = FileBackedTransferSources(File(context.filesDir, PICKED_DIR), PICKED_NAMESPACE)
            .create(staged.stagedPath)
            ?: return null
        return fresh
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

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
        const val FAILURE_RECIPIENT_LIMIT: String = "recipient_limit_reached"
        const val FAILURE_DISCOVERY_UNAVAILABLE: String = "discovery_unavailable"

        /**
         * At most this many recipients may be engaged at once: the transport's own
         * control-session permit bound (MAX_CONTROL_SESSIONS in the LAN provider). The
         * coordinator never admits more pairings than the transport can establish.
         */
        const val MAX_RECIPIENT_SESSIONS: Int = 4

        /** Bounded wait for one recipient's pairing during a broadcast enqueue. */
        const val PAIRING_AWAIT_MILLIS: Long = 300_000L
    }
}
