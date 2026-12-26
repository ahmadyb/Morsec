package app.morsecode.ui.broadcast

import app.morsecode.core.model.DeviceKind
import app.morsecode.core.model.MediaKind
import app.morsecode.core.model.Peer
import app.morsecode.core.model.TransportKind
import app.morsecode.core.model.TransferState as CoreTransferState
import app.morsecode.core.transfer.identity.TransferId
import app.morsecode.core.transfer.model.TransferSnapshot
import app.morsecode.core.transfer.session.DiscoveredPeer
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.core.transfer.session.SessionDirection
import app.morsecode.transfer.RecipientInfo
import app.morsecode.transfer.RecipientSessionState
import app.morsecode.ui.transfer.TransferDirection
import app.morsecode.ui.transfer.TransferState
import app.morsecode.ui.transfer.VerificationOutcome

/**
 * The live broadcast session, projected from the coordinator's snapshots.
 *
 * Everything a broadcast screen draws is derived here from engine truth: one [BroadcastDelivery]
 * per (recipient, file) leg, carrying that leg's own confirmed bytes, state and retry
 * eligibility. Nothing is averaged across recipients and nothing is invented for a pair the
 * engine has not queued — [BroadcastSession] itself synthesises the queued reading for an
 * expected pair with no leg yet, which is exactly the "paired, not yet offered" moment.
 *
 * The current batch is the batch of the most recently queued leg: a broadcast session is one
 * fan-out, and legs of an older fan-out still belong to the duplex Transfer screen, which shows
 * every delivery this process holds.
 */
internal fun liveBroadcastSession(
    snapshots: Map<TransferId, TransferSnapshot>,
    peers: List<DiscoveredPeer>,
    recipients: List<RecipientInfo>,
    speedOf: (TransferSnapshot) -> Long,
    hiddenCompleted: Set<DeliveryKey> = emptySet(),
): BroadcastSession {
    val legs = snapshots.values.filter {
        it.direction == SessionDirection.OUTBOUND && it.recipientId != null
    }
    if (legs.isEmpty()) {
        return BroadcastSession(id = "", sender = localSenderPeer(), files = emptyList(), recipients = emptyList())
    }
    val batchId = legs.maxOf { it.queueOrder }.let { order ->
        legs.first { it.queueOrder == order }.batchId
    }
    val batchLegs = legs.filter { it.batchId == batchId }

    val files = batchLegs
        .distinctBy { it.descriptor.fileId.value }
        .map { snapshot ->
            BroadcastFile(
                id = snapshot.descriptor.fileId.value,
                fileName = snapshot.descriptor.displayName,
                kind = broadcastMediaKindOf(snapshot.descriptor.mimeType),
                totalBytes = snapshot.descriptor.totalBytes,
            )
        }

    val peerById = peers.associateBy { it.peerInstanceId.value }
    val recipientById = recipients.associateBy { it.recipientId.value }
    val recipientIds = (batchLegs.mapNotNull { it.recipientId?.value } +
        recipients.filter { it.state == RecipientSessionState.CONNECTED }.map { it.recipientId.value })
        .distinct()
    val recipientPeers = recipientIds.mapNotNull { recipientId ->
        val discovered = peerById[recipientId]
        when {
            discovered != null -> discovered.asBroadcastPeer()
            else -> recipientById[recipientId]?.let { info ->
                Peer(
                    peerId = recipientId,
                    displayName = info.peerName,
                    endpointId = "",
                    transport = TransportKind.LAN,
                    deviceKind = DeviceKind.PHONE,
                    colorSeed = recipientId,
                )
            }
        }
    }

    val deliveries = linkedMapOf<DeliveryKey, BroadcastDelivery>()
    for (snapshot in batchLegs.sortedBy { it.snapshotVersion }) {
        val recipientId = snapshot.recipientId?.value ?: continue
        val key = DeliveryKey(recipientId, snapshot.descriptor.fileId.value)
        if (key in hiddenCompleted &&
            snapshot.state == CoreTransferState.COMPLETED
        ) {
            continue
        }
        // Later versions overwrite earlier ones: one pair, one leg, its newest truth.
        deliveries[key] = BroadcastDelivery(
            recipientId = recipientId,
            fileId = snapshot.descriptor.fileId.value,
            totalBytes = snapshot.descriptor.totalBytes,
            transferredBytes = snapshot.confirmedBytes,
            speedBytesPerSecond = speedOf(snapshot),
            state = snapshot.state.toBroadcastUiState(),
            verification = snapshot.broadcastVerificationOutcome(),
            direction = TransferDirection.OUTGOING,
            retryEligible = snapshot.state == CoreTransferState.FAILED_RETRYABLE,
        )
    }

    return BroadcastSession(
        id = batchId.value,
        sender = localSenderPeer(),
        files = files,
        recipients = recipientPeers,
        deliveries = deliveries,
    )
}

/**
 * Which engine transfer each (recipient, file) pair belongs to, for the current batch.
 *
 * A view model routes a row's pause/resume/cancel/retry through this map and nowhere else: a
 * delivery the engine has not queued has no transfer id and therefore no control, which is the
 * honest answer rather than a fabricated one.
 */
internal fun broadcastTransferIdIndex(
    snapshots: Map<TransferId, TransferSnapshot>,
): Map<DeliveryKey, TransferId> {
    val legs = snapshots.values.filter {
        it.direction == SessionDirection.OUTBOUND && it.recipientId != null
    }
    if (legs.isEmpty()) return emptyMap()
    val batchId = legs.maxOf { it.queueOrder }.let { order -> legs.first { it.queueOrder == order }.batchId }
    val index = linkedMapOf<DeliveryKey, TransferId>()
    for (snapshot in legs.filter { it.batchId == batchId }.sortedBy { it.snapshotVersion }) {
        val recipientId = snapshot.recipientId?.value ?: continue
        index[DeliveryKey(recipientId, snapshot.descriptor.fileId.value)] = snapshot.transferId
    }
    return index
}

/** The sending phone as its own screens name it: this device, over LAN. */
internal fun localSenderPeer(): Peer = Peer(
    peerId = LOCAL_PEER_ID,
    displayName = LOCAL_PEER_NAME,
    endpointId = "",
    transport = TransportKind.LAN,
    deviceKind = DeviceKind.PHONE,
    colorSeed = LOCAL_PEER_ID,
)

/**
 * A discovered peer as the broadcast picker and session address it.
 *
 * LAN discovery in this app carries no device class (the advertisement has none to give), and
 * the broadcast eligibility rule admits phones and tablets only — so a discovered LAN peer is
 * addressed as a phone. The Connect screen keeps its own honest UNKNOWN reading; this mapping
 * is the broadcast layer's addressability decision, stated here rather than smuggled.
 */
internal fun DiscoveredPeer.asBroadcastPeer(): Peer {
    val name = advertisement.displayName
    return Peer(
        peerId = peerInstanceId.value,
        displayName = name,
        endpointId = advertisement.endpoint.opaqueValue,
        transport = advertisement.transport,
        deviceKind = DeviceKind.PHONE,
        avatarLetter = name.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar(),
        colorSeed = peerInstanceId.value,
        appVersion = advertisement.appVersion.takeIf { it.isNotBlank() },
        supportsResume = advertisement.capabilities.resumeSupported,
    )
}

/**
 * Measures a leg's rate from consecutive confirmed-byte reports, exactly as the duplex view
 * model measures its rows: a sample, not a stored figure, so a held leg reports no speed and
 * a finished leg stops reporting one.
 */
internal class BroadcastSpeedSampler(
    private val clock: MonotonicClock = MonotonicClock { System.nanoTime() / 1_000_000L },
) {
    private val samples = mutableMapOf<TransferId, Pair<Long, Long>>()

    fun speedOf(snapshot: TransferSnapshot): Long {
        val now = clock.nowMillis()
        val bytes = snapshot.confirmedBytes
        val previous = samples[snapshot.transferId]
        if (previous == null) {
            samples[snapshot.transferId] = bytes to now
            return 0L
        }
        val (previousBytes, previousAt) = previous
        val elapsed = now - previousAt
        if (bytes != previousBytes || elapsed >= REFRESH_MILLIS) {
            samples[snapshot.transferId] = bytes to now
        }
        if (elapsed <= 0L || bytes <= previousBytes) return 0L
        return (bytes - previousBytes) * 1_000L / elapsed
    }

    private companion object {
        const val REFRESH_MILLIS: Long = 1_000L
    }
}

private const val LOCAL_PEER_ID: String = "self"
private const val LOCAL_PEER_NAME: String = "This phone"

/** The core transfer vocabulary in the UI's words — the same table the duplex rows use. */
private fun CoreTransferState.toBroadcastUiState(): TransferState = when (this) {
    CoreTransferState.QUEUED, CoreTransferState.NEGOTIATING -> TransferState.QUEUED
    CoreTransferState.SENDING -> TransferState.SENDING
    CoreTransferState.RECEIVING -> TransferState.RECEIVING
    CoreTransferState.PAUSED_LOCAL, CoreTransferState.PAUSED_REMOTE -> TransferState.PAUSED
    CoreTransferState.VERIFYING -> TransferState.VERIFYING
    CoreTransferState.COMPLETED -> TransferState.DONE
    CoreTransferState.FAILED_RETRYABLE, CoreTransferState.FAILED_FINAL -> TransferState.FAILED
    CoreTransferState.CANCELLED -> TransferState.CANCELLED
    CoreTransferState.SKIPPED -> TransferState.SKIPPED
}

private fun TransferSnapshot.broadcastVerificationOutcome(): VerificationOutcome {
    val info = verification ?: return VerificationOutcome.PENDING
    val expected = info.expectedDigest
    val observed = info.observedDigest
    return when {
        expected != null && observed != null -> if (expected == observed) {
            VerificationOutcome.VERIFIED
        } else {
            VerificationOutcome.MISMATCH
        }
        else -> VerificationOutcome.PENDING
    }
}

private fun broadcastMediaKindOf(mimeType: String): MediaKind = when {
    mimeType.startsWith("image/") -> MediaKind.IMAGE
    mimeType.startsWith("video/") -> MediaKind.VIDEO
    mimeType.startsWith("audio/") -> MediaKind.AUDIO
    mimeType == "application/vnd.android.package-archive" -> MediaKind.APK
    mimeType.contains("zip") -> MediaKind.ZIP
    mimeType.startsWith("text/") || mimeType == "application/pdf" || mimeType == "application/json" ->
        MediaKind.DOC
    else -> MediaKind.OTHER
}
