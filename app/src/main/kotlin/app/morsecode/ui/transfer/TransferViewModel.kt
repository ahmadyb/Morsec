package app.morsecode.ui.transfer

import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.morsecode.core.model.MediaKind
import app.morsecode.core.model.MorseFormatters
import app.morsecode.core.model.SessionDirection
import app.morsecode.core.model.TransferState as CoreTransferState
import app.morsecode.core.transfer.identity.TransferId
import app.morsecode.core.transfer.model.TransferSnapshot
import app.morsecode.navigation.Routes
import app.morsecode.transfer.LanTransferCoordinator.ConnectionState
import app.morsecode.transfer.LanTransferGateway
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Which of the two whole-session controls the action bar is offering. */
public enum class TransferAllLabel {
    PAUSE_ALL,
    RESUME_ALL,
}

/**
 * One row as the views draw it: the item, and the numbers it prints.
 *
 * The numbers are formatted here rather than in the row because formatting is the view
 * model's business in this app — it holds the locale-aware [MorseFormatters] — while the
 * words around them belong to resources, which is why this carries "48.9 MB" and the row
 * decides that a queued file says "· waiting" after it. It also means the arithmetic a row
 * shows can be asserted without a screen: that the transferred figure never exceeds the
 * file, and that the percentage beside the bar agrees with the bar.
 */
public data class TransferSummaryLine(
    public val direction: TransferDirection,
    public val summary: TransferSummary,
    /** "6.2 MB/s", formatted the way every other speed on the screen is. */
    public val averageSpeed: String,
)

public data class TransferRow(
    public val item: TransferItem,
    /** "48.9 MB". */
    public val transferred: String,
    /** "144 MB". */
    public val total: String,
    /** "6.2 MB/s", or "0 B/s" for a row that is not moving. */
    public val speed: String,
    /** "34%" — the same fraction the progress bar draws. */
    public val percent: String,
)

/**
 * What the one whole-session control would do, and whether it can.
 *
 * [enabled] is false when there is nothing for the label to act on — a session of nothing
 * but delivered files has nothing to pause — and the button says so by being disabled
 * rather than by disappearing, which would move the other three actions around under the
 * user's thumb.
 */
public data class TransferAllAction(
    public val label: TransferAllLabel,
    public val enabled: Boolean,
) {
    public companion object {
        /**
         * What the control would do, and whether it can, decided once.
         *
         * It resumes when something is held and nothing is moving, and pauses otherwise. The
         * label and the enabled flag come from the same two counts, so a button that says
         * Resume all cannot be one that pauses, and the view model can ask this same question
         * to know what pressing it means.
         */
        public fun of(session: TransferSession): TransferAllAction {
            val paused = session.allItems.count { it.state == TransferState.PAUSED }
            val pausable = session.allItems.count { it.state.isPausable && it.pauseEligible }
            val resumeInstead = paused > 0 && session.allItems.none { it.state.isActive }
            return TransferAllAction(
                label = if (resumeInstead) TransferAllLabel.RESUME_ALL else TransferAllLabel.PAUSE_ALL,
                enabled = if (resumeInstead) paused > 0 else pausable > 0,
            )
        }

        /**
         * The session after the whole-session control is pressed.
         *
         * One click, one answer: whatever [of] said the label was, that is the transition
         * performed, so the control cannot do something other than what it says.
         */
        public fun toggled(session: TransferSession): TransferSession =
            if (of(session).label == TransferAllLabel.RESUME_ALL) {
                TransferRules.resumeAll(session)
            } else {
                TransferRules.pauseAll(session)
            }
    }
}

/**
 * Everything both duplex views draw, derived from the session.
 *
 * The rows are handed over as they are, in their directions, with their summaries already
 * counted: a screen here formats and draws, it does not decide. That is what keeps the two
 * views the same session read in two orders, and what lets a stateless screen be handed a
 * hand-written session in a test.
 */
public data class TransferUiState(
    public val layout: TransferLayout,
    public val sessionId: String,
    public val peer: TransferPeer,
    public val outbound: List<TransferRow>,
    public val inbound: List<TransferRow>,
    public val summaryOutbound: TransferSummary,
    public val summaryInbound: TransferSummary,
    /** The batch lines this layout's card prints, in its order. */
    public val summaryLines: List<TransferSummaryLine>,
    public val allAction: TransferAllAction,
    /** True while the End confirmation is on screen. */
    public val endConfirmationVisible: Boolean = false,
    /** How many files are still the engine's business, for the confirmation's wording. */
    public val unfinishedCount: Int = 0,
) {
    /** The rows going this way. */
    public fun items(direction: TransferDirection): List<TransferRow> =
        if (direction == TransferDirection.OUTGOING) outbound else inbound

    /** The batch line for this way. */
    public fun summary(direction: TransferDirection): TransferSummary =
        if (direction == TransferDirection.OUTGOING) summaryOutbound else summaryInbound
}

/**
 * The duplex session, as an explicit UI-state controller (master prompt §5 "Transfers").
 *
 * One view model for both approved views, because they are one session: which section leads
 * comes from the route's layout token. The session it publishes is the live one -- engine
 * snapshots through [LanTransferGateway], mapped field by field -- never a fixture, and
 * every control forwards to the engine through the same gateway: pause, resume, cancel and
 * retry act on exactly one delivery; the whole-session control pauses everything moving or
 * resumes everything held; confirming End disconnects the paired session through the
 * coordinator instead of repainting local state. Clearing completed rows is the one purely
 * local act (the engine keeps its rows; the screen hides the finished ones it was asked to
 * hide), which is why it reaches one direction only.
 *
 * Speeds are measured here from successive confirmed/optimistic byte counts: the engine
 * reports positions, not rates, and a rate invented from a single snapshot would be a lie
 * with a unit attached.
 */
@HiltViewModel
public class TransferViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val formatters: MorseFormatters,
    private val gateway: LanTransferGateway,
) : ViewModel() {

    private val layout: TransferLayout =
        TransferLayout.fromId(savedStateHandle.get<String>(Routes.TRANSFER_ARG))

    private val endConfirmationVisible = MutableStateFlow(false)
    private val hiddenCompleted = MutableStateFlow<Set<TransferId>>(emptySet())
    private val speedSamples = mutableMapOf<TransferId, Pair<Long, Long>>()
    private var lastPeerName: String = ""

    private val _state = MutableStateFlow(
        publish(gateway.snapshots.value, gateway.connection.value, endVisible = false, hidden = emptySet()),
    )

    /** What both views draw. */
    public val state: StateFlow<TransferUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(gateway.snapshots, gateway.connection, endConfirmationVisible, hiddenCompleted) { snapshots, connection, endVisible, hidden ->
                publish(snapshots, connection, endVisible, hidden)
            }.collect { published -> _state.value = published }
        }
    }

    /** Pause one row through the engine, if its state allows it. */
    public fun pause(id: String) {
        launchCommand { gateway.pause(TransferId(id)); Unit }
    }

    /** Set one held row going again through re-negotiation at its confirmed offset. */
    public fun resume(id: String) {
        launchCommand { gateway.resume(TransferId(id)); Unit }
    }

    /** Stop one row the user no longer wants; an inbound partial is deleted, never published. */
    public fun cancel(id: String) {
        launchCommand { gateway.cancel(TransferId(id)); Unit }
    }

    /** Send one failed row again, from its confirmed offset, file by file. */
    public fun retry(id: String) {
        launchCommand { gateway.retry(TransferId(id)); Unit }
    }

    /**
     * The action bar's single whole-session control.
     *
     * It pauses when the session is running and resumes when it is held, which is the
     * reference's own toggle (`S.tx.paused=!S.tx.paused`). Which of the two it is comes from
     * the same [TransferAllAction.of] the screen reads to label the button, so the label and
     * the action cannot disagree.
     */
    public fun toggleAll() {
        val action = _state.value.allAction
        if (!action.enabled) return
        viewModelScope.launch {
            if (action.label == TransferAllLabel.RESUME_ALL) gateway.resumeAllPaused() else gateway.pauseAll()
        }
    }

    /**
     * Hide the completed rows of one section.
     *
     * The direction is the section, so this cannot reach the other one: clearing what has
     * been sent leaves what has been received exactly where it was.
     */
    public fun clearCompleted(direction: TransferDirection) {
        val ids = gateway.snapshots.value.values
            .filter { it.state == CoreTransferState.COMPLETED && it.direction.toUi() == direction }
            .map { it.transferId }
        hiddenCompleted.update { current -> current + ids }
    }

    /** Ask to end the session. Nothing changes until the question is answered. */
    public fun requestEnd() {
        endConfirmationVisible.value = true
    }

    /** Keep transferring: the question closes and the session is untouched. */
    public fun dismissEnd() {
        endConfirmationVisible.value = false
    }

    /**
     * End the session for real: the coordinator closes the engine, which folds every
     * unfinished delivery back to its durable confirmed frontier. Nothing is repainted
     * locally to look ended -- the snapshots the engine folds are what the screen shows.
     */
    public fun confirmEnd() {
        endConfirmationVisible.value = false
        gateway.disconnect()
    }

    /**
     * Background this session: the foreground service (already running since pairing) is
     * asked to stay up, and the screen leaves. Transfers continue without a screen; the
     * notification is where their progress lives until the user returns.
     */
    public fun background() {
        gateway.ensureServiceRunning()
    }

    /** Stages and enqueues picked documents; [onResult] receives how many were enqueued. */
    public fun addFiles(uris: List<Uri>, onResult: (Int) -> Unit) {
        viewModelScope.launch {
            onResult(gateway.enqueuePickedUris(uris))
        }
    }

    private fun launchCommand(block: suspend () -> Unit) {
        viewModelScope.launch { block() }
    }

    private fun publish(
        snapshots: Map<TransferId, TransferSnapshot>,
        connection: ConnectionState,
        endVisible: Boolean,
        hidden: Set<TransferId>,
    ): TransferUiState {
        if (connection is ConnectionState.Connected) {
            lastPeerName = connection.peerName
        }
        val ordered = snapshots.values
            .filter { it.transferId !in hidden || it.state != CoreTransferState.COMPLETED }
            .sortedWith(compareBy<TransferSnapshot> { it.queueOrder }.thenBy { it.descriptor.displayName })
        speedSamples.keys.retainAll(ordered.map { it.transferId }.toSet())
        val items = ordered.map { it.toItem() }
        val sessionId = ordered.firstOrNull()?.sessionId?.value.orEmpty()
        val session = TransferSession(
            id = sessionId,
            peer = TransferPeer(
                id = sessionId,
                name = lastPeerName,
                letter = lastPeerName.firstOrNull()?.uppercaseChar()?.toString() ?: "?",
                transport = "LAN",
                address = "",
            ),
            outbound = items.filter { it.direction == TransferDirection.OUTGOING },
            inbound = items.filter { it.direction == TransferDirection.INCOMING },
        )
        return transferUiStateTo(session, layout, formatters, endVisible)
    }

    private fun TransferSnapshot.toItem(): TransferItem {
        val outbound = direction == SessionDirection.OUTBOUND
        val transferred = if (outbound) optimisticBytes else confirmedBytes
        return TransferItem(
            id = transferId.value,
            sessionId = sessionId.value,
            direction = if (outbound) TransferDirection.OUTGOING else TransferDirection.INCOMING,
            fileName = descriptor.displayName,
            kind = mediaKindOf(descriptor.mimeType),
            totalBytes = descriptor.totalBytes,
            transferredBytes = transferred,
            speedBytesPerSecond = speedFor(transferId, transferred),
            state = state.toUiState(),
            verification = verificationOutcome(),
            retryEligible = state == CoreTransferState.FAILED_RETRYABLE,
        )
    }

    private fun TransferSnapshot.verificationOutcome(): VerificationOutcome {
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

    /** A measured rate from consecutive byte reports; zero when nothing moved or nothing is known yet. */
    private fun speedFor(transferId: TransferId, bytes: Long): Long {
        val now = SystemClock.elapsedRealtime()
        val previous = speedSamples[transferId]
        if (previous == null) {
            speedSamples[transferId] = bytes to now
            return 0L
        }
        val (previousBytes, previousAt) = previous
        val elapsed = now - previousAt
        if (bytes != previousBytes || elapsed >= SPEED_SAMPLE_REFRESH_MILLIS) {
            speedSamples[transferId] = bytes to now
        }
        if (elapsed <= 0L || bytes <= previousBytes) return 0L
        return (bytes - previousBytes) * 1_000L / elapsed
    }

    private fun CoreTransferState.toUiState(): TransferState = when (this) {
        // Negotiation is the wire asking permission; on screen it is still waiting its turn.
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

    private fun SessionDirection.toUi(): TransferDirection =
        if (this == SessionDirection.OUTBOUND) TransferDirection.OUTGOING else TransferDirection.INCOMING

    private fun mediaKindOf(mimeType: String): MediaKind = when {
        mimeType.startsWith("image/") -> MediaKind.IMAGE
        mimeType.startsWith("video/") -> MediaKind.VIDEO
        mimeType.startsWith("audio/") -> MediaKind.AUDIO
        mimeType == "application/vnd.android.package-archive" -> MediaKind.APK
        mimeType.contains("zip") -> MediaKind.ZIP
        mimeType.startsWith("text/") || mimeType == "application/pdf" || mimeType == "application/json" -> MediaKind.DOC
        else -> MediaKind.OTHER
    }

    private companion object {
        const val SPEED_SAMPLE_REFRESH_MILLIS: Long = 1_000L
    }
}

/**
 * The session as the views read it.
 *
 * A function rather than a private method because it is the rule the screens depend on — which
 * batch line is offered, what the single whole-session control would do, how many files are
 * unfinished — and a rule that can only be reached through a view model can only be tested
 * through one. Everything decided here is decided once: neither duplex view counts a state for
 * itself.
 */
internal fun transferUiStateTo(
    session: TransferSession,
    layout: TransferLayout,
    formatters: MorseFormatters,
    endConfirmationVisible: Boolean = false,
): TransferUiState = TransferUiState(
    layout = layout,
    sessionId = session.id,
    peer = session.peer,
    outbound = session.outbound.map { rowTo(it, formatters) },
    inbound = session.inbound.map { rowTo(it, formatters) },
    summaryOutbound = session.summary(TransferDirection.OUTGOING),
    summaryInbound = session.summary(TransferDirection.INCOMING),
    summaryLines = layout.summaryDirections.map { direction ->
        val summary = session.summary(direction)
        TransferSummaryLine(
            direction = direction,
            summary = summary,
            averageSpeed = formatters.speed(summary.averageSpeedBytesPerSecond),
        )
    },
    allAction = TransferAllAction.of(session),
    endConfirmationVisible = endConfirmationVisible,
    unfinishedCount = session.allItems.count { it.state.isUnfinished },
)

/** One item with the four numbers its row prints. */
internal fun rowTo(item: TransferItem, formatters: MorseFormatters): TransferRow = TransferRow(
    item = item,
    transferred = formatters.bytes(item.transferred),
    total = formatters.bytes(item.totalBytes),
    speed = formatters.speed(item.speedBytesPerSecond),
    percent = formatters.percent(item.fraction),
)
