package app.morsecode.transfer

import android.net.Uri
import app.morsecode.core.model.MediaKind
import app.morsecode.core.model.Peer
import app.morsecode.core.model.TransportKind
import app.morsecode.core.model.SessionDirection
import app.morsecode.core.storage.transfer.TransferSource
import app.morsecode.core.transfer.identity.BatchId
import app.morsecode.core.transfer.identity.ChunkSize
import app.morsecode.core.transfer.identity.FileId
import app.morsecode.core.transfer.identity.ProtocolVersion
import app.morsecode.core.transfer.session.PeerInstanceId
import app.morsecode.core.transfer.identity.RecipientId
import app.morsecode.core.transfer.identity.RelativeTransferPath
import app.morsecode.core.transfer.identity.SessionId
import app.morsecode.core.transfer.identity.TransferId
import app.morsecode.core.transfer.integrity.Sha256Digest
import app.morsecode.core.transfer.model.TransferFileDescriptor
import app.morsecode.core.transfer.model.TransferSnapshot
import app.morsecode.core.transfer.model.VerificationInfo
import app.morsecode.core.transfer.persistence.StoreReadResult
import app.morsecode.core.transfer.persistence.StoreResult
import app.morsecode.core.transfer.persistence.TransferSnapshotStore
import app.morsecode.core.transfer.session.DiscoveredPeer
import app.morsecode.core.transfer.session.PeerAdvertisement
import app.morsecode.core.transfer.session.ProtocolRange
import app.morsecode.core.transfer.session.SessionCapabilities
import app.morsecode.core.transfer.session.TransportEndpoint
import app.morsecode.transport.lan.payload.LanTransferCommandResult
import app.morsecode.ui.broadcast.BroadcastDelivery
import app.morsecode.ui.broadcast.BroadcastFile
import app.morsecode.ui.broadcast.BroadcastSession
import app.morsecode.ui.transfer.TransferDirection
import app.morsecode.ui.transfer.TransferItem
import app.morsecode.ui.transfer.TransferSession
import app.morsecode.ui.transfer.TransferState as UiTransferState
import app.morsecode.ui.transfer.VerificationOutcome as UiVerification
import app.morsecode.core.model.TransferState as CoreTransferState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A scripted [LanTransferGateway] for view-model and screen tests.
 *
 * It behaves like the engine's reducer surface the screens were designed against: commands
 * move snapshots exactly the way the real engine folds them (pause holds, resume renegotiates
 * into the active state for the direction, ending cancels what is unfinished), and every call
 * is recorded so a test can assert the screen asked for the right thing. It has no socket and
 * cannot have one: it lives under `src/test` and the production binding is the coordinator.
 */
public class FakeLanTransferGateway(
    initialConnection: LanTransferCoordinator.ConnectionState =
        LanTransferCoordinator.ConnectionState.Discovering,
) : LanTransferGateway {

    private val _peers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    override val peers: StateFlow<List<DiscoveredPeer>> = _peers

    private val _prompts = MutableStateFlow<PairingPromptState.Prompt?>(null)
    override val prompts: StateFlow<PairingPromptState.Prompt?> = _prompts

    private val _snapshots = MutableStateFlow<Map<TransferId, TransferSnapshot>>(emptyMap())
    override val snapshots: StateFlow<Map<TransferId, TransferSnapshot>> = _snapshots

    private val _connection = MutableStateFlow(initialConnection)
    override val connection: StateFlow<LanTransferCoordinator.ConnectionState> = _connection

    private val _recipients = MutableStateFlow<List<RecipientInfo>>(emptyList())
    override val recipients: StateFlow<List<RecipientInfo>> = _recipients

    override val store: TransferSnapshotStore = ThrowingStore

    public val discoveredPeers: MutableList<DiscoveredPeer> = mutableListOf()
    public var discoveryStarts: Int = 0
        private set
    public var discoveryStops: Int = 0
        private set
    public val connectedPeers: MutableList<DiscoveredPeer> = mutableListOf()
    public var dismissedPrompts: Int = 0
        private set
    public val enqueuedSources: MutableList<TransferSource> = mutableListOf()
    public val pickedUriLists: MutableList<List<Uri>> = mutableListOf()
    public val pausedIds: MutableList<TransferId> = mutableListOf()
    public val resumedIds: MutableList<TransferId> = mutableListOf()
    public val cancelledIds: MutableList<TransferId> = mutableListOf()
    public val retriedIds: MutableList<TransferId> = mutableListOf()
    public var pauseAllCalls: Int = 0
        private set
    public var resumeAllCalls: Int = 0
        private set
    public var disconnects: Int = 0
        private set
    /** Broadcast requests replayed by [enqueueBroadcast], in order. */
    public val broadcastRequests: MutableList<Triple<List<Uri>, List<String>, String>> = mutableListOf()
    /** What the next [enqueueBroadcast] reports regardless of the picks. */
    public var broadcastReport: BroadcastEnqueueReport? = null
    /** Recipients ended individually through [disconnectRecipient], in order. */
    public val disconnectedRecipients: MutableList<RecipientId> = mutableListOf()
    public var serviceRequests: Int = 0
        private set

    /** What the next [enqueuePickedUris] reports, regardless of the picks. */
    public var pickedEnqueueResult: Int? = null

    public fun seedPeers(peers: List<DiscoveredPeer>) {
        discoveredPeers.clear()
        discoveredPeers += peers
        _peers.value = peers
    }

    public fun seedPrompt(prompt: PairingPromptState.Prompt?) {
        _prompts.value = prompt
    }

    public fun seedConnection(state: LanTransferCoordinator.ConnectionState) {
        _connection.value = state
    }

    public fun seedSnapshots(snapshots: Map<TransferId, TransferSnapshot>) {
        _snapshots.value = snapshots
    }

    /**
     * Seeds the gateway from a UI-shaped session (the old fixture shape), converting each row
     * to the core snapshot the engine would hold. Tests that were written against the fixture
     * session keep their rows; the view model now reads them through the gateway like
     * production does.
     */
    public fun seedFromUiSession(session: TransferSession) {
        val items = session.outbound + session.inbound
        val snapshots = items.mapIndexed { index, item -> item.toCoreSnapshot(index) }
        seedSnapshots(snapshots.associateBy { it.transferId })
    }

    /**
     * Seeds a whole broadcast fan-out from a UI-shaped [BroadcastSession]: its phones become
     * discovered peers and connected recipients, and every delivery becomes the outbound,
     * recipient-stamped snapshot the engine would hold for that leg. Broadcast view-model and
     * screen tests seed the reference fan-out this way instead of scripting nine snapshots.
     */
    public fun seedBroadcastSession(session: BroadcastSession) {
        seedPeers(session.uniqueRecipients.map { it.toDiscoveredPeerForSeed() })
        seedRecipients(
            session.uniqueRecipients.map { peer ->
                RecipientInfo(RecipientId(peer.peerId), peer.displayName, RecipientSessionState.CONNECTED)
            },
        )
        val files = session.uniqueFiles.associateBy { it.id }
        val snapshots = session.deliveries.values.mapIndexed { index, delivery ->
            delivery.toBroadcastSnapshot(session.id, files.getValue(delivery.fileId), index)
        }
        seedSnapshots(snapshots.associateBy { it.transferId })
    }

    override fun startDiscovery() {
        discoveryStarts += 1
        if (_connection.value is LanTransferCoordinator.ConnectionState.Idle) {
            _connection.value = LanTransferCoordinator.ConnectionState.Discovering
        }
    }

    override fun stopDiscovery() {
        discoveryStops += 1
    }

    override fun connectSelected(peer: DiscoveredPeer) {
        connectedPeers += peer
        _connection.value = LanTransferCoordinator.ConnectionState.Connecting(peer.advertisement.displayName)
    }

    override fun peerNameFor(peerInstanceId: String): String? =
        _peers.value.firstOrNull { it.peerInstanceId.value == peerInstanceId }?.advertisement?.displayName

    override fun dismissPrompt() {
        dismissedPrompts += 1
        _prompts.value = null
    }

    override suspend fun enqueue(
        source: TransferSource,
        displayName: String,
        relativePath: RelativeTransferPath,
        mimeType: String,
    ): LanTransferCommandResult {
        enqueuedSources += source
        return LanTransferCommandResult.Done
    }

    override suspend fun enqueuePickedUris(uris: List<Uri>): Int {
        pickedUriLists += uris
        return pickedEnqueueResult ?: if (engineOpen()) uris.size else 0
    }

    override suspend fun pause(transferId: TransferId): LanTransferCommandResult {
        pausedIds += transferId
        mutate(transferId) { snapshot ->
            if (snapshot.state == CoreTransferState.SENDING ||
                snapshot.state == CoreTransferState.RECEIVING ||
                snapshot.state == CoreTransferState.QUEUED ||
                snapshot.state == CoreTransferState.NEGOTIATING
            ) {
                snapshot.copy(state = CoreTransferState.PAUSED_LOCAL)
            } else {
                snapshot
            }
        }
        return LanTransferCommandResult.Done
    }

    override suspend fun resume(transferId: TransferId): LanTransferCommandResult {
        resumedIds += transferId
        mutate(transferId) { snapshot ->
            if (snapshot.state == CoreTransferState.PAUSED_LOCAL ||
                snapshot.state == CoreTransferState.PAUSED_REMOTE
            ) {
                snapshot.copy(state = activeStateFor(snapshot.direction))
            } else {
                snapshot
            }
        }
        return LanTransferCommandResult.Done
    }

    override suspend fun cancel(transferId: TransferId, reason: String): LanTransferCommandResult {
        cancelledIds += transferId
        mutate(transferId) { snapshot ->
            if (snapshot.state.isTerminal) snapshot else snapshot.copy(state = CoreTransferState.CANCELLED)
        }
        return LanTransferCommandResult.Done
    }

    override suspend fun retry(transferId: TransferId): LanTransferCommandResult {
        retriedIds += transferId
        mutate(transferId) { snapshot ->
            if (snapshot.state == CoreTransferState.FAILED_RETRYABLE) {
                snapshot.copy(state = CoreTransferState.QUEUED)
            } else {
                snapshot
            }
        }
        return LanTransferCommandResult.Done
    }

    override suspend fun pauseAll(): Int {
        pauseAllCalls += 1
        return mutateAll { snapshot ->
            if (snapshot.state == CoreTransferState.SENDING || snapshot.state == CoreTransferState.RECEIVING) {
                snapshot.copy(state = CoreTransferState.PAUSED_LOCAL)
            } else {
                snapshot
            }
        }
    }

    override suspend fun resumeAllPaused(): Int {
        resumeAllCalls += 1
        return mutateAll { snapshot ->
            if (snapshot.state == CoreTransferState.PAUSED_LOCAL) {
                snapshot.copy(state = activeStateFor(snapshot.direction))
            } else {
                snapshot
            }
        }
    }

    override fun engineOpen(): Boolean =
        _connection.value is LanTransferCoordinator.ConnectionState.Connected

    override fun ensureServiceRunning() {
        serviceRequests += 1
    }

    /** Seeds the recipient list a test wants the coordinator to report. */
    public fun seedRecipients(recipients: List<RecipientInfo>) {
        _recipients.value = recipients
    }

    override suspend fun enqueueBroadcast(
        uris: List<Uri>,
        peerInstanceIds: List<String>,
        batchId: String,
    ): BroadcastEnqueueReport {
        broadcastRequests += Triple(uris, peerInstanceIds, batchId)
        broadcastReport?.let { return it }
        pickedUriLists += uris
        val reached = peerInstanceIds.distinct().size
        return BroadcastEnqueueReport(
            deliveriesEnqueued = uris.size * reached.coerceAtLeast(1),
            recipientsReached = reached,
            recipientsRequested = peerInstanceIds.distinct().size,
        )
    }

    override fun disconnectRecipient(recipientId: RecipientId) {
        disconnectedRecipients += recipientId
        _recipients.value = _recipients.value.filterNot { it.recipientId == recipientId }
    }

    override fun disconnect() {
        disconnects += 1
        // Ending the session cancels what was moving, queued, held or verifying; a delivery
        // that already failed retryable stays failed -- it resumes from the store on the
        // next pairing, exactly as the engine leaves it.
        mutateAll { snapshot ->
            if (snapshot.state.isTerminal || snapshot.state == CoreTransferState.FAILED_RETRYABLE) {
                snapshot
            } else {
                snapshot.copy(state = CoreTransferState.CANCELLED)
            }
        }
        _connection.value = LanTransferCoordinator.ConnectionState.Idle
    }

    private fun activeStateFor(direction: SessionDirection): CoreTransferState =
        if (direction == SessionDirection.OUTBOUND) CoreTransferState.SENDING else CoreTransferState.RECEIVING

    private fun mutate(transferId: TransferId, transform: (TransferSnapshot) -> TransferSnapshot) {
        val current = _snapshots.value[transferId] ?: return
        val next = transform(current)
        if (next != current) {
            _snapshots.value = _snapshots.value + (transferId to next.copy(snapshotVersion = next.snapshotVersion + 1))
        }
    }

    private fun mutateAll(transform: (TransferSnapshot) -> TransferSnapshot): Int {
        var changed = 0
        val next = _snapshots.value.mapValues { (_, snapshot) ->
            val transformed = transform(snapshot)
            if (transformed != snapshot) {
                changed += 1
                transformed.copy(snapshotVersion = transformed.snapshotVersion + 1)
            } else {
                transformed
            }
        }
        _snapshots.value = next
        return changed
    }

    /**
     * Fixture peer ids are short UI labels ("r", "p", ...), but a wire
     * [PeerInstanceId] is a 32-char hex discovery value. Derive a stable valid
     * one from the label so seeded discovery can carry the fixture without
     * inventing validation exceptions the production path never throws.
     */
    private fun fixturePeerInstanceId(peerId: String): PeerInstanceId {
        PeerInstanceId.orNull(peerId)?.let { return it }
        val hex = peerId.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return PeerInstanceId(hex.padStart(32, '0').takeLast(32))
    }

    private fun Peer.toDiscoveredPeerForSeed(): DiscoveredPeer {
        val wireTransport = if (transport == TransportKind.WEB) TransportKind.LAN else transport
        return DiscoveredPeer(
            advertisement = PeerAdvertisement(
                peerInstanceId = fixturePeerInstanceId(peerId),
                displayName = displayName,
                appVersion = "1.0",
                transport = wireTransport,
                endpoint = TransportEndpoint(
                    wireTransport.id,
                    endpointId.ifBlank { "seed-$peerId" },
                ),
                protocolRange = ProtocolRange.CURRENT,
                capabilities = SessionCapabilities.controlOnly(wireTransport),
            ),
            firstSeenElapsedMillis = 0L,
            lastSeenElapsedMillis = 0L,
        )
    }

    private fun BroadcastDelivery.toBroadcastSnapshot(
        batchId: String,
        file: BroadcastFile,
        queueOrder: Int,
    ): TransferSnapshot {
        val digest = Sha256Digest(ByteArray(32) { it.toByte() })
        val otherDigest = Sha256Digest(ByteArray(32) { (it + 1).toByte() })
        val verification = when (verification) {
            UiVerification.VERIFIED -> VerificationInfo(digest, digest, 0L)
            UiVerification.MISMATCH -> VerificationInfo(digest, otherDigest, 0L)
            UiVerification.PENDING -> null
        }
        val coreState = when (state) {
            UiTransferState.QUEUED -> CoreTransferState.QUEUED
            UiTransferState.SENDING -> CoreTransferState.SENDING
            UiTransferState.RECEIVING -> CoreTransferState.RECEIVING
            UiTransferState.PAUSED -> CoreTransferState.PAUSED_LOCAL
            UiTransferState.VERIFYING -> CoreTransferState.VERIFYING
            UiTransferState.DONE -> CoreTransferState.COMPLETED
            UiTransferState.FAILED -> CoreTransferState.FAILED_RETRYABLE
            UiTransferState.CANCELLED -> CoreTransferState.CANCELLED
            UiTransferState.SKIPPED -> CoreTransferState.SKIPPED
        }
        val confirmed = transferredBytes.coerceIn(0L, totalBytes)
        return TransferSnapshot(
            transferId = TransferId("t-$recipientId-$fileId"),
            sessionId = SessionId("session-$recipientId"),
            batchId = BatchId(batchId),
            recipientId = RecipientId(recipientId),
            direction = SessionDirection.OUTBOUND,
            descriptor = TransferFileDescriptor(
                fileId = FileId(file.id),
                displayName = file.fileName,
                relativePath = RelativeTransferPath(file.fileName),
                mimeType = mimeTypeOf(file.kind),
                totalBytes = file.sizeBytes,
                lastModifiedEpochMillis = null,
                isFolderArchive = false,
                expectedSha256 = digest,
                chunkSize = ChunkSize.DEFAULT,
                protocolVersion = ProtocolVersion.CURRENT,
            ),
            state = coreState,
            confirmedBytes = confirmed,
            optimisticBytes = confirmed,
            lastAcknowledgedSequence = null,
            retryCount = 0,
            failure = null,
            verification = verification,
            remotePaused = false,
            snapshotVersion = 1L,
            queueOrder = queueOrder.toLong(),
        )
    }

    private fun TransferItem.toCoreSnapshot(queueOrder: Int): TransferSnapshot {
        val outbound = direction == TransferDirection.OUTGOING
        val digest = Sha256Digest(ByteArray(32) { it.toByte() })
        val otherDigest = Sha256Digest(ByteArray(32) { (it + 1).toByte() })
        val verification = when (verification) {
            UiVerification.VERIFIED -> VerificationInfo(digest, digest, 0L)
            UiVerification.MISMATCH -> VerificationInfo(digest, otherDigest, 0L)
            UiVerification.PENDING -> null
        }
        val coreState = when (state) {
            UiTransferState.QUEUED -> CoreTransferState.QUEUED
            UiTransferState.SENDING -> CoreTransferState.SENDING
            UiTransferState.RECEIVING -> CoreTransferState.RECEIVING
            UiTransferState.PAUSED -> CoreTransferState.PAUSED_LOCAL
            UiTransferState.VERIFYING -> CoreTransferState.VERIFYING
            UiTransferState.DONE -> CoreTransferState.COMPLETED
            UiTransferState.FAILED -> CoreTransferState.FAILED_RETRYABLE
            UiTransferState.CANCELLED -> CoreTransferState.CANCELLED
            UiTransferState.SKIPPED -> CoreTransferState.SKIPPED
        }
        return TransferSnapshot(
            transferId = TransferId(id),
            sessionId = SessionId(sessionId),
            batchId = BatchId("batch-$sessionId"),
            recipientId = null,
            direction = if (outbound) SessionDirection.OUTBOUND else SessionDirection.INBOUND,
            descriptor = TransferFileDescriptor(
                fileId = FileId(id),
                displayName = fileName,
                relativePath = RelativeTransferPath(fileName),
                mimeType = mimeTypeOf(kind),
                totalBytes = totalBytes,
                lastModifiedEpochMillis = null,
                isFolderArchive = kind == MediaKind.FOLDER,
                expectedSha256 = digest,
                chunkSize = ChunkSize.DEFAULT,
                protocolVersion = ProtocolVersion.CURRENT,
            ),
            state = coreState,
            confirmedBytes = transferredBytes.coerceIn(0L, totalBytes),
            optimisticBytes = transferredBytes.coerceIn(0L, totalBytes),
            lastAcknowledgedSequence = null,
            retryCount = 0,
            failure = null,
            verification = verification,
            remotePaused = false,
            snapshotVersion = 1L,
            queueOrder = queueOrder.toLong(),
        )
    }

    private fun mimeTypeOf(kind: MediaKind): String = when (kind) {
        MediaKind.IMAGE -> "image/png"
        MediaKind.VIDEO -> "video/mp4"
        MediaKind.AUDIO -> "audio/mpeg"
        MediaKind.DOC -> "application/pdf"
        MediaKind.ZIP -> "application/zip"
        MediaKind.APK -> "application/vnd.android.package-archive"
        MediaKind.FOLDER -> "application/x-directory"
        MediaKind.OTHER -> "application/octet-stream"
    }

    /** The view models never read the store through the gateway in tests; fail loudly if one tries. */
    private object ThrowingStore : TransferSnapshotStore {
        override fun loadSession(sessionId: SessionId): StoreReadResult<app.morsecode.core.transfer.persistence.SessionSnapshot> =
            throw UnsupportedOperationException("fake gateway store")

        override fun loadTransfer(transferId: TransferId): StoreReadResult<TransferSnapshot> =
            throw UnsupportedOperationException("fake gateway store")

        override fun saveTransition(
            previous: TransferSnapshot?,
            current: TransferSnapshot,
            effects: List<app.morsecode.core.transfer.effect.TransferEffect>,
        ): StoreResult = throw UnsupportedOperationException("fake gateway store")

        override fun saveCheckpoint(
            transferId: TransferId,
            confirmedOffset: app.morsecode.core.transfer.identity.ConfirmedOffset,
        ): StoreResult = throw UnsupportedOperationException("fake gateway store")

        override fun saveVerificationResult(
            transferId: TransferId,
            result: VerificationInfo,
        ): StoreResult = throw UnsupportedOperationException("fake gateway store")

        override fun listResumable(sessionId: SessionId): StoreReadResult<List<TransferSnapshot>> =
            throw UnsupportedOperationException("fake gateway store")

        override fun removeTerminal(
            transferId: TransferId,
            policy: app.morsecode.core.transfer.persistence.RetentionPolicy,
        ): StoreResult = throw UnsupportedOperationException("fake gateway store")
    }
}
