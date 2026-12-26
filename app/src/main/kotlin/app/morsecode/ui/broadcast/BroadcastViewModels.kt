package app.morsecode.ui.broadcast

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.morsecode.core.model.FeatureArea
import app.morsecode.core.model.FeatureReadiness
import app.morsecode.core.model.MediaKind
import app.morsecode.core.model.MorseFormatters
import app.morsecode.core.model.Peer
import app.morsecode.core.transfer.identity.RecipientId
import app.morsecode.core.transfer.identity.TransferId
import app.morsecode.navigation.Routes
import app.morsecode.transfer.LanTransferGateway
import app.morsecode.transport.lan.payload.LanTransferCommandResult
import app.morsecode.ui.transfer.TransferActions
import app.morsecode.ui.transfer.TransferAllLabel
import app.morsecode.ui.transfer.TransferDirection
import app.morsecode.ui.transfer.TransferPeer
import app.morsecode.ui.transfer.TransferRow
import app.morsecode.ui.transfer.TransferState
import app.morsecode.ui.transfer.rowTo
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

/**
 * The broadcast flow's view models: one per screen, each an explicit controller over an
 * immutable session.
 *
 * Milestone 9 made the sessions live. Each view model projects the coordinator's engine
 * snapshots into a [BroadcastSession] (see [liveBroadcastSession]) and publishes the same
 * states the fixture era published — the builders below and every screen are unchanged in
 * shape. Row controls leave the view model for the gateway, routed by the transfer id the
 * projection recorded for that (recipient, file) pair: a pause on one phone's leg is a command
 * to that phone's own engine session and cannot reach another phone's.
 */

// ---------------------------------------------------------------- the picker

/**
 * What the picker draws.
 *
 * The numbers and the byte total are formatted here, as everywhere else in this app; the words
 * around them belong to resources, so the screen decides that a count of two reads "2 phones"
 * and this decides that 212 100 000 bytes read "212 MB".
 */
public data class BroadcastPickUiState(
    public val selection: BroadcastSelection,
    public val batchFileCount: Int,
    public val batchBytes: String,
    /** False while discovery is gated, which is when the list is the reference's sample. */
    public val discoveryLive: Boolean,
    /** True once at least one file has been picked for the batch; a broadcast needs files too. */
    public val hasBatch: Boolean = true,
) {
    /** The devices the screen may offer: phones and tablets, once each. */
    public val peers: List<Peer> get() = selection.selectable

    public val selectedCount: Int get() = selection.selectedCount
    public val canStart: Boolean get() = selection.canStart
    public val shortfall: Int get() = selection.shortfall
    public val hasDevices: Boolean get() = peers.isNotEmpty()
}

/**
 * The phone picker (master prompt §5 "Connect": multi-device selection for broadcast).
 *
 * The selection is saved as a token, so a recreated screen comes back with the same phones
 * ticked rather than resetting under the user's hand — and the token only ever names devices
 * this screen could have offered.
 */
/** One picked file, as the picker's queue row counts it: name and size read off the document. */
public data class PickedBroadcastFile(
    public val uri: Uri,
    public val name: String,
    public val sizeBytes: Long,
)

@HiltViewModel
public class BroadcastPickerViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val formatters: MorseFormatters,
    private val gateway: LanTransferGateway,
) : ViewModel() {

    // The restored token names phones discovery has not re-heard yet; the chosen set is
    // pruned to what discovery currently offers on every publish, so a token naming a phone
    // that never comes back is dropped rather than trusted — the restored state stays a
    // state this screen could have produced.
    private val selection = MutableStateFlow(
        BroadcastSelection(
            peers = gateway.peers.value.map { it.asBroadcastPeer() },
            chosen = savedStateHandle.get<String>(Routes.BROADCAST_CHOSEN_ARG)
                ?.split(",")?.mapNotNull { it.trim().takeIf { id -> id.isNotEmpty() } }?.toSet()
                ?: emptySet(),
        ).prunedToSelectable(),
    )

    private val pickedFiles = MutableStateFlow<List<PickedBroadcastFile>>(emptyList())

    private val _state = MutableStateFlow(
        broadcastPickState(selection.value, emptyList(), formatters).copy(hasBatch = false),
    )

    public val state: StateFlow<BroadcastPickUiState> = _state.asStateFlow()

    init {
        // The picker is where discovery earns its keep: peers appear as the radio hears them,
        // and the ticked phones survive a peer list that refreshes underneath them.
        gateway.startDiscovery()
        viewModelScope.launch {
            gateway.peers.collect { discovered ->
                selection.value = selection.value.copy(
                    peers = discovered.map { it.asBroadcastPeer() },
                ).prunedToSelectable()
                publishCurrent()
            }
        }
        viewModelScope.launch {
            pickedFiles.collect { publishCurrent() }
        }
    }

    /** Tick a phone, or untick it. A device this screen may not address is left alone. */
    public fun toggle(peerId: String) {
        val next = selection.value.toggled(peerId)
        if (next == selection.value) return
        selection.value = next
        savedStateHandle[Routes.BROADCAST_CHOSEN_ARG] = next.chosenToken
        publishCurrent()
    }

    /** Refresh discovery: the button asks the lease to listen again. */
    public fun refresh() {
        gateway.startDiscovery()
    }

    /**
     * Add picked documents to the batch.
     *
     * The screen resolves each document's name and size (that is content-resolver work it
     * already owns); the view model only keeps the batch, de-duplicated by document, so the
     * queue row's count and bytes are arithmetic over what was actually picked.
     */
    public fun addFiles(picked: List<PickedBroadcastFile>) {
        if (picked.isEmpty()) return
        val known = pickedFiles.value.map { it.uri }.toSet()
        pickedFiles.value = pickedFiles.value + picked.filterNot { it.uri in known }
    }

    /**
     * Start the broadcast: pair every ticked phone that is not paired yet (a human question
     * per phone, through the app's prompt host), then offer every picked file to every phone
     * that paired. [onStarted] fires only when at least one delivery was enqueued; a broadcast
     * where every pairing failed stays on this screen and says so.
     */
    public fun startBroadcast(onStarted: () -> Unit, onFailed: () -> Unit) {
        val files = pickedFiles.value
        val recipients = selection.value.selected.map { it.peerId }
        if (files.isEmpty() || recipients.isEmpty()) {
            onFailed()
            return
        }
        viewModelScope.launch {
            val report = gateway.enqueueBroadcast(
                uris = files.map { it.uri },
                peerInstanceIds = recipients,
                batchId = UUID.randomUUID().toString(),
            )
            if (report.deliveriesEnqueued > 0) onStarted() else onFailed()
        }
    }

    /** For the screen's toast: what the user is about to broadcast to. */
    public fun chosenToken(): String = selection.value.chosenToken

    private fun BroadcastSelection.prunedToSelectable(): BroadcastSelection {
        val offered = selectable.map { it.peerId }.toSet()
        return if (chosen.all { it in offered }) this else copy(chosen = chosen.filter { it in offered }.toSet())
    }

    private fun publishCurrent() {
        val batch = pickedFiles.value.map { picked ->
            BroadcastFile(id = picked.uri.toString(), fileName = picked.name, kind = MediaKind.OTHER, totalBytes = picked.sizeBytes)
        }
        _state.value = broadcastPickState(selection.value, batch, formatters)
            .copy(hasBatch = batch.isNotEmpty())
    }

}

// ---------------------------------------------------------------- the sender

/** One phone's row beneath a file: who, how far, and what that delivery may offer. */
public data class BroadcastDeliveryRow(
    public val key: DeliveryKey,
    public val fileName: String,
    public val recipient: Peer,
    public val transferred: String,
    public val total: String,
    /** "33%", or the reference's dash when nothing has moved yet. */
    public val percent: String,
    public val fraction: Float,
    public val state: TransferState,
    public val actions: TransferActions,
)

/** One file of the batch: what it is, how far it has got, and where each phone is with it. */
public data class BroadcastFileRow(
    public val file: BroadcastFile,
    public val size: String,
    public val deliveredPhones: Int,
    public val totalPhones: Int,
    public val state: BroadcastGroupState,
    public val recipients: List<BroadcastDeliveryRow>,
)

/** The three numbers under the sender's summary, as the reference draws them. */
public data class BroadcastTiles(
    public val phones: String,
    public val filesEach: String,
    public val toSend: String,
    public val delivered: String,
)

/**
 * What the sender draws.
 *
 * The counts are handed over as the numbers they are, not as sentences: the screen writes them
 * in the app's own words, which is what lets the same card say "2 sending · 1 paused" while a
 * batch runs and "6 delivered · 1 failed" when it stops.
 */
public data class BroadcastSenderUiState(
    public val sessionId: String,
    public val files: List<BroadcastFileRow>,
    public val result: BroadcastResult,
    public val recipientCount: Int,
    public val combinedThroughput: String,
    public val hasThroughput: Boolean,
    public val tiles: BroadcastTiles,
    public val allAction: BroadcastAllAction,
    public val endConfirmationVisible: Boolean = false,
) {
    /** True when every expected delivery has stopped. Then — and only then — the batch is over. */
    public val complete: Boolean get() = result.complete

    /** Everything unfinished, for the End dialog's wording. */
    public val unfinishedCount: Int get() = result.pending
}

/**
 * The broadcast sender: one batch, and one independent delivery per phone.
 *
 * The view model holds the session and nothing else; every row, count and total is derived
 * when the state is published, so the screen cannot show a stale percentage beside a fresh
 * chip, and a delivery's trouble cannot be written onto its neighbours' rows — they are
 * different values, and only the one that changed is replaced.
 */
@HiltViewModel
public class BroadcastSenderViewModel @Inject constructor(
    private val formatters: MorseFormatters,
    private val gateway: LanTransferGateway,
) : ViewModel() {

    private val sampler = BroadcastSpeedSampler()

    private val endConfirmation = MutableStateFlow(false)

    private val hiddenCompleted = MutableStateFlow<Set<DeliveryKey>>(emptySet())

    /** The session as last projected; row controls route through its transfer ids. */
    private var session: BroadcastSession = liveBroadcastSession(
        snapshots = gateway.snapshots.value,
        peers = gateway.peers.value,
        recipients = gateway.recipients.value,
        speedOf = sampler::speedOf,
    )

    private var transferIds: Map<DeliveryKey, TransferId> = broadcastTransferIdIndex(gateway.snapshots.value)

    private val _state = MutableStateFlow(publish(session, endConfirmationVisible = false))

    public val state: StateFlow<BroadcastSenderUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                gateway.snapshots, gateway.peers, gateway.recipients, endConfirmation, hiddenCompleted,
            ) { snapshots, peers, recipients, endVisible, hidden ->
                session = liveBroadcastSession(
                    snapshots = snapshots,
                    peers = peers,
                    recipients = recipients,
                    speedOf = sampler::speedOf,
                    hiddenCompleted = hidden,
                )
                transferIds = broadcastTransferIdIndex(snapshots)
                publish(session, endVisible)
            }.collect { published -> _state.value = published }
        }
    }

    /** Pause one phone's delivery of one file. Its neighbours are not addressed at all. */
    public fun pause(recipientId: String, fileId: String) {
        launchFor(recipientId, fileId) { gateway.pause(it) }
    }

    /** Set one held delivery of one phone going again, at its confirmed offset. */
    public fun resume(recipientId: String, fileId: String) {
        launchFor(recipientId, fileId) { gateway.resume(it) }
    }

    /** Stop one delivery the user no longer wants on that phone. */
    public fun cancel(recipientId: String, fileId: String) {
        launchFor(recipientId, fileId) { gateway.cancel(it) }
    }

    /** Send one delivery to one phone again, after a failure the engine reported. */
    public fun retry(recipientId: String, fileId: String) {
        launchFor(recipientId, fileId) { gateway.retry(it) }
    }

    /**
     * The bar's one whole-batch control: pause every leg that can be held, or resume every
     * leg that is held — legs of this broadcast only, each on its own recipient's engine.
     * Completed, failed and cancelled legs are not addressed, so the control cannot resurrect
     * what has finished or disturb what another phone is doing.
     */
    public fun toggleAll() {
        val current = session
        val resume = current.allAction.label == TransferAllLabel.RESUME_ALL
        viewModelScope.launch {
            for (delivery in current.allDeliveries) {
                val transferId = transferIds[delivery.key] ?: continue
                if (resume) {
                    if (delivery.state == TransferState.PAUSED) gateway.resume(transferId)
                } else if (delivery.actions.pause) {
                    gateway.pause(transferId)
                }
            }
        }
    }

    /** Hide this broadcast's delivered legs; everything else stays exactly where it is. */
    public fun clearCompleted() {
        val done = session.deliveries.values
            .filter { it.state == TransferState.DONE }
            .map { it.key }
            .toSet()
        if (done.isNotEmpty()) hiddenCompleted.value = hiddenCompleted.value + done
    }

    /** Ask to end the broadcast. Nothing changes until the question is answered. */
    public fun requestEnd() {
        endConfirmation.value = true
    }

    public fun dismissEnd() {
        endConfirmation.value = false
    }

    /**
     * End it for real: every recipient's own session is closed — its engine, pairing and
     * control — and its unfinished legs fold back to their confirmed frontiers in the store.
     * Receiving is untouched: inbound legs of other sessions are other sessions.
     */
    public fun confirmEnd() {
        endConfirmation.value = false
        for (recipient in session.uniqueRecipients) {
            gateway.disconnectRecipient(RecipientId(recipient.peerId))
        }
    }

    /** Add files to this broadcast: the same fan-out, the same batch, newly offered legs. */
    public fun addFiles(uris: List<Uri>, onResult: (Int) -> Unit) {
        val recipients = session.uniqueRecipients.map { it.peerId }
        val batchId = session.id.ifBlank { UUID.randomUUID().toString() }
        viewModelScope.launch {
            val report = gateway.enqueueBroadcast(uris, recipients, batchId)
            onResult(report.deliveriesEnqueued)
        }
    }

    /** Background this broadcast: the foreground service carries it without a screen. */
    public fun background() {
        gateway.ensureServiceRunning()
    }

    private fun launchFor(
        recipientId: String,
        fileId: String,
        command: suspend (TransferId) -> LanTransferCommandResult,
    ) {
        val transferId = transferIds[DeliveryKey(recipientId, fileId)] ?: return
        viewModelScope.launch { command(transferId) }
    }

    private fun publish(current: BroadcastSession, endConfirmationVisible: Boolean): BroadcastSenderUiState =
        broadcastSenderState(current, formatters, endConfirmationVisible)
}

// ---------------------------------------------------------------- one receiver

/** The peer card's model, from a discovered peer: the same card the duplex views draw. */
internal fun Peer.asTransferPeer(): TransferPeer = TransferPeer(
    id = peerId,
    name = displayName,
    letter = letter.toString(),
    transport = transport.badge,
    address = endpointId,
)

/**
 * What one phone's receiving screen draws.
 *
 * The rows are the duplex views' own row model, built from this phone's deliveries read as
 * incoming: a file arriving here is the same file, with the same bar, the same second line and
 * the same chip vocabulary, which is why the receiver reuses the row rather than drawing a
 * second kind of one.
 */
public data class BroadcastReceiverUiState(
    public val sessionId: String,
    public val recipient: Peer,
    public val sender: Peer,
    /** "212 MB" — the batch this phone is receiving, as the list heading prints it. */
    public val batchBytes: String,
    public val rows: List<TransferRow>,
    public val result: BroadcastResult,
    public val averageSpeed: String,
    public val hasAverageSpeed: Boolean,
    public val allAction: BroadcastAllAction,
    public val endConfirmationVisible: Boolean = false,
) {
    public val complete: Boolean get() = result.complete
    public val unfinishedCount: Int get() = result.pending
}

/**
 * One phone's receiving screen.
 *
 * The same screen draws every phone: the route says which one, and this hands the screen that
 * phone's deliveries alone. One phone's failure, hold or completion changes nothing here about
 * another phone, because another phone's deliveries are not in this state at all.
 */
@HiltViewModel
public class BroadcastReceiverViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val formatters: MorseFormatters,
    private val gateway: LanTransferGateway,
) : ViewModel() {

    private val recipientId: String = savedStateHandle.get<String>(Routes.BROADCAST_RECIPIENT_ARG).orEmpty()

    private val sampler = BroadcastSpeedSampler()

    private val endConfirmation = MutableStateFlow(false)

    private val hiddenCompleted = MutableStateFlow<Set<DeliveryKey>>(emptySet())

    private var session: BroadcastSession = liveBroadcastSession(
        snapshots = gateway.snapshots.value,
        peers = gateway.peers.value,
        recipients = gateway.recipients.value,
        speedOf = sampler::speedOf,
    )

    private var transferIds: Map<DeliveryKey, TransferId> = broadcastTransferIdIndex(gateway.snapshots.value)

    private val _state = MutableStateFlow(publish(session, endConfirmationVisible = false))

    public val state: StateFlow<BroadcastReceiverUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                gateway.snapshots, gateway.peers, gateway.recipients, endConfirmation, hiddenCompleted,
            ) { snapshots, peers, recipients, endVisible, hidden ->
                session = liveBroadcastSession(
                    snapshots = snapshots,
                    peers = peers,
                    recipients = recipients,
                    speedOf = sampler::speedOf,
                    hiddenCompleted = hidden,
                )
                transferIds = broadcastTransferIdIndex(snapshots)
                publish(session, endVisible)
            }.collect { published -> _state.value = published }
        }
    }

    /**
     * Clear what has arrived on this phone.
     *
     * Scoped to this phone, so clearing what landed here cannot reach another phone's rows —
     * and only the delivered rows go: a failed or held file is still something to act on.
     */
    public fun clearCompleted() {
        val done = session.deliveriesTo(recipient.peerId)
            .filter { it.state == TransferState.DONE }
            .map { it.key }
            .toSet()
        if (done.isNotEmpty()) hiddenCompleted.value = hiddenCompleted.value + done
    }

    /** How many delivered rows the clear would remove, for the screen's own report. */
    public fun completedCount(): Int = session.deliveriesTo(recipient.peerId)
        .count { it.state == TransferState.DONE }

    /**
     * This phone's single control: hold every leg of the batch that can be held on this
     * phone, or let the held ones go again. Other phones' legs are not addressed.
     */
    public fun toggleAll() {
        val current = session
        val mine = current.deliveriesTo(recipient.peerId)
        val resume = current.allActionFor(recipient.peerId).label == TransferAllLabel.RESUME_ALL
        viewModelScope.launch {
            for (delivery in mine) {
                val transferId = transferIds[delivery.key] ?: continue
                if (resume) {
                    if (delivery.state == TransferState.PAUSED) gateway.resume(transferId)
                } else if (delivery.actions.pause) {
                    gateway.pause(transferId)
                }
            }
        }
    }

    public fun requestEnd() {
        endConfirmation.value = true
    }

    public fun dismissEnd() {
        endConfirmation.value = false
    }

    /** End this phone's share: its own session closes; every other phone keeps running. */
    public fun confirmEnd() {
        endConfirmation.value = false
        gateway.disconnectRecipient(RecipientId(recipient.peerId))
    }

    /** Add files to the batch this phone is part of, offered to every phone in it. */
    public fun addFiles(uris: List<Uri>, onResult: (Int) -> Unit) {
        val recipients = session.uniqueRecipients.map { it.peerId }
        val batchId = session.id.ifBlank { UUID.randomUUID().toString() }
        viewModelScope.launch {
            val report = gateway.enqueueBroadcast(uris, recipients, batchId)
            onResult(report.deliveriesEnqueued)
        }
    }

    /** Background: the foreground service carries this phone's legs without a screen. */
    public fun background() {
        gateway.ensureServiceRunning()
    }

    private val recipient: Peer
        get() = session.recipient(recipientId) ?: session.uniqueRecipients.firstOrNull() ?: localSenderPeer()

    private fun publish(current: BroadcastSession, endConfirmationVisible: Boolean): BroadcastReceiverUiState =
        if (current.uniqueRecipients.isEmpty()) {
            // Nothing is being broadcast yet: the screen still draws honestly (empty rows,
            // zeroed counts) rather than the builder's fallback picking a phone that is not here.
            BroadcastReceiverUiState(
                sessionId = current.id,
                recipient = localSenderPeer(),
                sender = current.sender,
                batchBytes = formatters.bytes(0L),
                rows = emptyList(),
                result = BroadcastMath.result(emptyList(), 0L, 0),
                averageSpeed = formatters.speed(0L),
                hasAverageSpeed = false,
                allAction = BroadcastAllAction.of(emptyList()),
                endConfirmationVisible = endConfirmationVisible,
            )
        } else {
            broadcastReceiverState(current, recipient.peerId, formatters, endConfirmationVisible)
        }
}

// ---------------------------------------------------------------- completions

/** One phone's result on the sender's completion screen. */
public data class BroadcastRecipientResultRow(
    public val peer: Peer,
    public val delivered: Int,
    public val expected: Int,
    public val bytes: String,
    public val failed: Int,
    public val skipped: Int,
    public val cancelled: Int,
    public val mismatched: Int,
    public val state: BroadcastGroupState,
) {
    /** Nothing stopped badly: this phone's files all arrived and every checksum agreed. */
    public val clean: Boolean get() = failed == 0 && skipped == 0 && cancelled == 0 && mismatched == 0
}

/** What the sender's completion screen draws. */
public data class BroadcastSentUiState(
    public val result: BroadcastResult,
    public val recipients: List<BroadcastRecipientResultRow>,
    public val recipientCount: Int,
    public val filesEach: Int,
    public val deliveredBytes: String,
    /** Disabled once the batch is over: there is nothing left to hold. */
    public val allAction: BroadcastAllAction,
    public val cleared: Boolean,
)

/** The sender's completion: every phone, what each of them got, and what the batch added up to. */
@HiltViewModel
public class BroadcastSentViewModel @Inject constructor(
    private val formatters: MorseFormatters,
    private val gateway: LanTransferGateway,
) : ViewModel() {

    private val sampler = BroadcastSpeedSampler()

    private var session: BroadcastSession = liveBroadcastSession(
        snapshots = gateway.snapshots.value,
        peers = gateway.peers.value,
        recipients = gateway.recipients.value,
        speedOf = sampler::speedOf,
    )

    private val cleared = MutableStateFlow(false)

    private val _state = MutableStateFlow(publish())

    public val state: StateFlow<BroadcastSentUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(gateway.snapshots, gateway.peers, gateway.recipients, cleared) { snapshots, peers, recipients, isCleared ->
                session = liveBroadcastSession(
                    snapshots = snapshots,
                    peers = peers,
                    recipients = recipients,
                    speedOf = sampler::speedOf,
                )
                broadcastSentState(session, formatters, isCleared)
            }.collect { published -> _state.value = published }
        }
    }

    /** Clear the delivered list: the rows go, and the report stays. */
    public fun clear() {
        cleared.value = true
    }

    /** Add files to the completed batch's fan-out: new legs on the same sessions. */
    public fun addFiles(uris: List<Uri>, onResult: (Int) -> Unit) {
        val recipients = session.uniqueRecipients.map { it.peerId }
        val batchId = session.id.ifBlank { UUID.randomUUID().toString() }
        viewModelScope.launch {
            val report = gateway.enqueueBroadcast(uris, recipients, batchId)
            onResult(report.deliveriesEnqueued)
        }
    }

    /** Background: the foreground service keeps any session this screen left running. */
    public fun background() {
        gateway.ensureServiceRunning()
    }

    private fun publish(): BroadcastSentUiState =
        broadcastSentState(session, formatters, cleared.value)
}

/** What one phone's completion screen draws: its own files, and what became of them. */
public data class BroadcastReceivedUiState(
    public val sender: Peer,
    public val recipient: Peer,
    public val rows: List<TransferRow>,
    public val result: BroadcastResult,
    public val deliveredBytes: String,
    public val fileCount: Int,
    /** Disabled once nothing is unfinished, which is the whole point of a completion screen. */
    public val allAction: BroadcastAllAction,
) {
    public val complete: Boolean get() = result.complete
}

/** One phone's completion: what arrived, what the checksums said, and where the files are. */
@HiltViewModel
public class BroadcastReceivedViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val formatters: MorseFormatters,
    private val gateway: LanTransferGateway,
) : ViewModel() {

    private val recipientId: String = savedStateHandle.get<String>(Routes.BROADCAST_RECIPIENT_ARG).orEmpty()

    private val sampler = BroadcastSpeedSampler()

    private var session: BroadcastSession = liveBroadcastSession(
        snapshots = gateway.snapshots.value,
        peers = gateway.peers.value,
        recipients = gateway.recipients.value,
        speedOf = sampler::speedOf,
    )

    private val _state = MutableStateFlow(publish())

    public val state: StateFlow<BroadcastReceivedUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(gateway.snapshots, gateway.peers, gateway.recipients) { snapshots, peers, recipients ->
                session = liveBroadcastSession(
                    snapshots = snapshots,
                    peers = peers,
                    recipients = recipients,
                    speedOf = sampler::speedOf,
                )
                publish()
            }.collect { published -> _state.value = published }
        }
    }

    /** Add files to the batch this phone is part of, offered to every phone in it. */
    public fun addFiles(uris: List<Uri>, onResult: (Int) -> Unit) {
        val recipients = session.uniqueRecipients.map { it.peerId }
        val batchId = session.id.ifBlank { UUID.randomUUID().toString() }
        viewModelScope.launch {
            val report = gateway.enqueueBroadcast(uris, recipients, batchId)
            onResult(report.deliveriesEnqueued)
        }
    }

    /** Background: the foreground service keeps any session this screen left running. */
    public fun background() {
        gateway.ensureServiceRunning()
    }

    private fun publish(): BroadcastReceivedUiState {
        val current = session
        val target = current.recipient(recipientId) ?: current.uniqueRecipients.firstOrNull()
            ?: return BroadcastReceivedUiState(
                sender = current.sender,
                recipient = localSenderPeer(),
                rows = emptyList(),
                result = BroadcastMath.result(emptyList(), 0L, 0),
                deliveredBytes = formatters.bytes(0L),
                fileCount = 0,
                allAction = BroadcastAllAction.of(emptyList()),
            )
        return broadcastReceivedState(current, target.peerId, formatters)
    }
}

// ---------------------------------------------------------------- state builders

/**
 * The five screens' states, built from a session and nothing else.
 *
 * These are top-level functions rather than private methods of each view model for the same
 * reason the duplex session has one: a screen test needs a state it can construct, and a
 * completion screen's partial case — a broadcast that finished with a failure and a skip —
 * only exists if a state can be built from a session that has one. Every screen draws exactly
 * what these return, so a test that asserts over one of these is asserting over the screen.
 *
 * Each builder derives everything from the deliveries: no count, total, percentage or speed is
 * stored beside them, which is what makes a state that contradicts its own rows impossible to
 * write down.
 */

/** What the picker draws: a selection, the batch it would send, and whether discovery is live. */
internal fun broadcastPickState(
    selection: BroadcastSelection,
    batch: List<BroadcastFile>,
    formatters: MorseFormatters,
): BroadcastPickUiState = BroadcastPickUiState(
    selection = selection,
    batchFileCount = BroadcastMath.distinctFiles(batch).size,
    batchBytes = formatters.bytes(BroadcastMath.batchBytes(batch)),
    discoveryLive = FeatureReadiness.isAvailable(FeatureArea.LAN_TRANSPORT) ||
        FeatureReadiness.isAvailable(FeatureArea.NEARBY_TRANSPORT),
)

/** What the sender draws: the batch, nested by file, with one row per phone beneath it. */
internal fun broadcastSenderState(
    session: BroadcastSession,
    formatters: MorseFormatters,
    endConfirmationVisible: Boolean = false,
): BroadcastSenderUiState {
    val result = session.result
    return BroadcastSenderUiState(
        sessionId = session.id,
        files = session.uniqueFiles.map { file -> broadcastFileRow(session, file, formatters) },
        result = result,
        recipientCount = session.uniqueRecipients.size,
        combinedThroughput = formatters.speed(result.combinedThroughput),
        hasThroughput = result.combinedThroughput > 0L,
        tiles = BroadcastTiles(
            phones = session.uniqueRecipients.size.toString(),
            filesEach = session.uniqueFiles.size.toString(),
            toSend = formatters.bytes(session.bytesToSend),
            delivered = formatters.bytes(result.confirmedBytes),
        ),
        allAction = session.allAction,
        endConfirmationVisible = endConfirmationVisible,
    )
}

/** One file of the batch, and where each phone is with it. */
internal fun broadcastFileRow(
    session: BroadcastSession,
    file: BroadcastFile,
    formatters: MorseFormatters,
): BroadcastFileRow {
    val deliveries = session.deliveriesFor(file.id)
    return BroadcastFileRow(
        file = file,
        size = formatters.bytes(file.sizeBytes),
        deliveredPhones = deliveries.count { it.state == TransferState.DONE },
        totalPhones = deliveries.size,
        state = BroadcastGroupState.of(deliveries),
        recipients = deliveries.mapNotNull { delivery ->
            session.recipient(delivery.recipientId)?.let { recipient ->
                broadcastDeliveryRow(delivery, file, recipient, formatters)
            }
        },
    )
}

/** One phone's row beneath a file: its own bytes, its own percentage, its own controls. */
internal fun broadcastDeliveryRow(
    delivery: BroadcastDelivery,
    file: BroadcastFile,
    recipient: Peer,
    formatters: MorseFormatters,
): BroadcastDeliveryRow = BroadcastDeliveryRow(
    key = delivery.key,
    fileName = file.fileName,
    recipient = recipient,
    transferred = formatters.bytes(delivery.transferred),
    total = formatters.bytes(delivery.totalBytes),
    percent = if (delivery.transferred <= 0L) "" else formatters.percent(delivery.fraction),
    fraction = delivery.fraction,
    state = delivery.state,
    actions = delivery.actions,
)

/**
 * What one phone's receiving screen draws: that phone's deliveries, read as incoming.
 *
 * Only that phone's deliveries are here — the screen cannot show another phone's progress even
 * by accident, which is the structural half of "one recipient's trouble does not touch
 * another's".
 */
internal fun broadcastReceiverState(
    session: BroadcastSession,
    recipientId: String,
    formatters: MorseFormatters,
    endConfirmationVisible: Boolean = false,
): BroadcastReceiverUiState {
    val recipient = session.recipient(recipientId) ?: session.uniqueRecipients.first()
    // What this phone's list draws is what the session has recorded for it: a receipt the
    // user cleared leaves the screen, and a pair the engine has not queued yet has nothing
    // to draw — the engine records QUEUED when it queues, rather than the screen inventing
    // a row from the pair's existence alone.
    val deliveries = session.uniqueFiles.mapNotNull { file ->
        session.deliveries[DeliveryKey(recipient.peerId, file.id)]
    }
    val moving = deliveries.filter { it.state.isActive && it.speedBytesPerSecond > 0L }
    val average = if (moving.isEmpty()) 0L else moving.sumOf { it.speedBytesPerSecond } / moving.size
    return BroadcastReceiverUiState(
        sessionId = session.id,
        recipient = recipient,
        sender = session.sender,
        batchBytes = formatters.bytes(session.batchBytes),
        rows = deliveries.mapNotNull { delivery ->
            session.file(delivery.fileId)?.let { file ->
                rowTo(delivery.asItem(session.id, file, TransferDirection.INCOMING), formatters)
            }
        },
        result = session.resultFor(recipient.peerId),
        averageSpeed = formatters.speed(average),
        hasAverageSpeed = average > 0L,
        allAction = session.allActionFor(recipient.peerId),
        endConfirmationVisible = endConfirmationVisible,
    )
}

/** What the sender's completion draws: every phone, and what the batch added up to. */
internal fun broadcastSentState(
    session: BroadcastSession,
    formatters: MorseFormatters,
    cleared: Boolean = false,
): BroadcastSentUiState {
    val result = session.result
    return BroadcastSentUiState(
        result = result,
        recipients = if (cleared) {
            emptyList()
        } else {
            session.uniqueRecipients.map { recipient -> broadcastRecipientResult(session, recipient, formatters) }
        },
        recipientCount = session.uniqueRecipients.size,
        filesEach = session.uniqueFiles.size,
        deliveredBytes = formatters.bytes(result.confirmedBytes),
        allAction = session.allAction,
        cleared = cleared,
    )
}

/** One phone's outcome, as the sender's completion lists it. */
internal fun broadcastRecipientResult(
    session: BroadcastSession,
    recipient: Peer,
    formatters: MorseFormatters,
): BroadcastRecipientResultRow {
    val result = session.resultFor(recipient.peerId)
    return BroadcastRecipientResultRow(
        peer = recipient,
        delivered = result.delivered,
        expected = result.expected,
        bytes = formatters.bytes(result.confirmedBytes),
        failed = result.failed,
        skipped = result.skipped,
        cancelled = result.cancelled,
        mismatched = result.mismatched,
        state = session.stateFor(recipient.peerId),
    )
}

/** What one phone's completion draws: what arrived, and what the checksums said. */
internal fun broadcastReceivedState(
    session: BroadcastSession,
    recipientId: String,
    formatters: MorseFormatters,
): BroadcastReceivedUiState {
    val recipient = session.recipient(recipientId) ?: session.uniqueRecipients.first()
    val deliveries = session.deliveriesTo(recipient.peerId)
    val result = session.resultFor(recipient.peerId)
    return BroadcastReceivedUiState(
        sender = session.sender,
        recipient = recipient,
        rows = deliveries.mapNotNull { delivery ->
            session.file(delivery.fileId)?.let { file ->
                rowTo(delivery.asItem(session.id, file, TransferDirection.INCOMING), formatters)
            }
        },
        result = result,
        deliveredBytes = formatters.bytes(result.confirmedBytes),
        fileCount = deliveries.size,
        allAction = session.allActionFor(recipient.peerId),
    )
}
