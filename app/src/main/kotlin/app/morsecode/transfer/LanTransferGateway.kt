package app.morsecode.transfer

import android.net.Uri
import app.morsecode.core.transfer.identity.TransferId
import app.morsecode.core.transfer.model.TransferSnapshot
import app.morsecode.core.transfer.persistence.TransferSnapshotStore
import app.morsecode.core.transfer.session.DiscoveredPeer
import app.morsecode.transport.lan.payload.LanTransferCommandResult
import app.morsecode.core.storage.transfer.TransferSource
import app.morsecode.core.transfer.identity.RecipientId
import app.morsecode.core.transfer.identity.RelativeTransferPath
import kotlinx.coroutines.flow.StateFlow

/**
 * Where one recipient's session stands, independently of every other recipient.
 *
 * A broadcast leg's truth lives here and in that recipient's snapshots: this enum never
 * collapses several recipients into one session state, because a failure to pair with the
 * second phone must not repaint the first phone's live session as broken.
 */
public enum class RecipientSessionState(public val id: String) {
    /** A control connection to this recipient is being established. */
    CONNECTING("connecting"),

    /** Entered-code pairing with this recipient is waiting on the human. */
    PAIRING("pairing"),

    /** Paired and surrendered: this recipient's own engine owns its wire. */
    CONNECTED("connected"),

    /** The last attempt for this recipient failed; others are unaffected. */
    FAILED("failed"),
    ;

    public companion object {
        public fun fromId(id: String?): RecipientSessionState =
            entries.firstOrNull { it.id == id } ?: FAILED
    }
}

/** One recipient the coordinator is engaged with: identity, name and independent state. */
public data class RecipientInfo(
    public val recipientId: RecipientId,
    public val peerName: String,
    public val state: RecipientSessionState,
)

/**
 * What a broadcast enqueue actually did, counted honestly.
 *
 * [deliveriesEnqueued] counts legs (files x recipients reached); [recipientsReached] counts
 * recipients whose session activated and accepted at least one leg. A recipient that could
 * not be paired is counted nowhere -- the caller says so rather than pretending it was sent.
 */
public data class BroadcastEnqueueReport(
    public val deliveriesEnqueued: Int,
    public val recipientsReached: Int,
    public val recipientsRequested: Int,
)

/**
 * Everything a screen is allowed to ask the live LAN transfer stack to do.
 *
 * The view models depend on this seam, not on [LanTransferCoordinator] itself, for one
 * reason: a view-model test must be able to script peers, prompts and snapshots without a
 * socket, a pairing exchange or a Room database. Production has exactly one implementation
 * ([LanTransferCoordinator]); every other implementation is a test double that lives under
 * `src/test` and cannot reach the wire -- the gateway exposes commands and flows only, never
 * a socket, a record layer or an authority.
 */
public interface LanTransferGateway {

    /** Peers seen by the current discovery lease. */
    public val peers: StateFlow<List<DiscoveredPeer>>

    /** The outstanding pairing prompt, if a human question is waiting. */
    public val prompts: StateFlow<PairingPromptState.Prompt?>

    /** Latest engine snapshot per transfer, inbound and outbound together. */
    public val snapshots: StateFlow<Map<TransferId, TransferSnapshot>>

    /** The session lifecycle state, for screens to render honestly. */
    public val connection: StateFlow<LanTransferCoordinator.ConnectionState>

    /**
     * Every recipient this coordinator is engaged with, each in its own independent state.
     *
     * Milestone 9: up to the transport's control-session permit bound. Paired recipients stay
     * listed (CONNECTED) until disconnected; a failed pairing stays listed as FAILED so the
     * UI can show which phone refused without disturbing the others.
     */
    public val recipients: StateFlow<List<RecipientInfo>>

    /** The durable snapshot store, for screens that seed from persisted rows. */
    public val store: TransferSnapshotStore

    /** Starts discovery. No-op when already running or paired. */
    public fun startDiscovery()

    /** Stops discovery and releases its lease. A live paired session is not affected. */
    public fun stopDiscovery()

    /** Connects to a discovered peer and begins entered-code pairing once connected. */
    public fun connectSelected(peer: DiscoveredPeer)

    /** The display name for a peer instance id from the latest discovery snapshot, if known. */
    public fun peerNameFor(peerInstanceId: String): String?

    /** Withdraws the visible pairing prompt without answering it. */
    public fun dismissPrompt()

    /**
     * Offers one picked file to the paired peer.
     *
     * The source is fingerprinted and hashed by the implementation, off the caller's thread;
     * a source that cannot be read fully is refused before anything reaches the engine.
     */
    public suspend fun enqueue(
        source: TransferSource,
        displayName: String,
        relativePath: RelativeTransferPath,
        mimeType: String,
    ): LanTransferCommandResult

    /**
     * Stages each picked document into app-private storage and offers it to the paired peer.
     *
     * Returns how many files were actually enqueued; a document that cannot be read, or a
     * session that is not connected, enqueues nothing and is counted nowhere -- screens say
     * so rather than pretending a file was sent.
     */
    public suspend fun enqueuePickedUris(uris: List<Uri>): Int

    /** Pauses one delivery. Refused (SESSION_CLOSED) when no engine session is live. */
    public suspend fun pause(transferId: TransferId): LanTransferCommandResult

    /** Resumes one paused delivery through re-negotiation at its confirmed offset. */
    public suspend fun resume(transferId: TransferId): LanTransferCommandResult

    /** Cancels one delivery; an inbound partial is deleted, never published. */
    public suspend fun cancel(transferId: TransferId, reason: String = ""): LanTransferCommandResult

    /** Re-queues a retryable delivery at its confirmed offset. */
    public suspend fun retry(transferId: TransferId): LanTransferCommandResult

    /** Pauses every delivery that is currently moving or queued. Returns how many were addressed. */
    public suspend fun pauseAll(): Int

    /** Resumes every locally paused delivery. Returns how many were addressed. */
    public suspend fun resumeAllPaused(): Int

    /** True while an engine session is attached and its worker is alive. */
    public fun engineOpen(): Boolean

    /** Makes sure the foreground transfer service is running (idempotent). */
    public fun ensureServiceRunning()

    /**
     * Broadcasts picked documents to several recipients, pairing any that are not paired yet.
     *
     * Recipients are paired one at a time (each pairing is a human question answered through
     * the prompts flow); a recipient that cannot be paired is skipped and reported in the
     * returned counts, never silently counted as sent. Already-connected recipients are used
     * immediately. Every leg gets its own transfer id, engine session, payload authority and
     * recipient stamp; the same staged file feeds each leg through an independent source
     * handle. [batchId] is supplied by the caller so leg ids are deterministic: after process
     * death, re-pairing and re-sending the same batch adopts each leg's persisted row and
     * resumes from its confirmed offset instead of restarting bytes.
     */
    public suspend fun enqueueBroadcast(
        uris: List<Uri>,
        peerInstanceIds: List<String>,
        batchId: String,
    ): BroadcastEnqueueReport

    /**
     * Ends one recipient's session only: its engine, pairing operation and control session.
     *
     * Other recipients' sessions, deliveries and confirmed offsets are untouched. Ending the
     * last live recipient stops the foreground service.
     */
    public fun disconnectRecipient(recipientId: RecipientId)

    /** Ends every paired session: engines first, then pairing operations and control sessions. */
    public fun disconnect()
}
