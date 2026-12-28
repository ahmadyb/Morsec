/*
 * Milestone 10 — the wire contract both multiplexed record channels satisfy.
 *
 * [LanMultiplexedRecordChannel] carries control records and payload records over one TLS
 * socket; [PipeMultiplexedRecordChannel] carries the same two record formats over an
 * [EngineBytePump] on a Nearby pipe. The transfer session is written once against this contract,
 * so the delivery state machine, snapshot store and runtime composition exist in exactly one
 * implementation and only the framing transport differs underneath them.
 *
 * The receive/send outcome types are [LanMultiplexedReceive] and [LanMultiplexedSend], declared
 * beside the LAN channel. They are transport-neutral outcome vocabulary — one authenticated
 * control record, one authenticated payload frame, one terminal refusal — that predates the pipe
 * sibling, and both channels return them so the session's dispatch loop is shared rather than
 * translated. The "Lan" prefix is historical; renaming the types would churn every test that pins
 * them without changing a single behaviour.
 *
 * The contract carries no transport type in its signatures: no socket, no pump. A channel that
 * cannot honour the one-reader / one-arbiter / bounded-deadline discipline documented on the LAN
 * channel cannot implement this interface honestly, which is the point of the seam.
 *
 * STATUS
 *   Experimental, project-defined, not independently cryptographically reviewed. See
 *   doc/security/owner-risk-waiver-2026-10-19.md.
 */

package app.morsecode.transport.lan.security

import app.morsecode.core.transfer.protocol.TransferFrame
import app.morsecode.core.transfer.session.SecureRecordType
import java.io.Closeable

/**
 * One authenticated byte stream carrying interleaved control and payload records, with exactly
 * one reader and one writer arbiter. Implemented by the LAN socket channel and the Nearby pipe
 * channel; consumed by the transfer session through the engine attach paths only.
 */
internal interface MultiplexedRecordWire : Closeable {

    /**
     * Reads exactly one record and returns it typed.
     *
     * The deadline is absolute, in the same monotonic milliseconds as the session, and bounds how
     * long the caller waits for a record to START. Once its first byte lands the record is
     * guaranteed at least a full control-record budget from that byte to finish assembling; the
     * caller's deadline can only extend that, and the session expiry always caps it.
     */
    fun receiveNext(deadlineElapsedMillis: Long): LanMultiplexedReceive

    /**
     * Writes one control record. The record types are the post-pairing set; key confirmation is
     * not one of them, because a confirmed session has already spent it.
     */
    fun sendControl(type: SecureRecordType): LanMultiplexedSend

    /**
     * Writes one payload record carrying exactly one MSC1 frame. Payload is a [TransferFrame],
     * never arbitrary bytes: there is deliberately no raw-byte send anywhere in this contract.
     */
    fun sendPayloadFrame(frame: TransferFrame): LanMultiplexedSend

    /** True while the channel can still read and write. */
    fun isOpen(): Boolean

    /** Diagnostics only: the typed code that ended this channel, if any. Never sent on the wire. */
    fun terminalCodeForDiagnostics(): String?

    /** Diagnostics only: which record part the reader was last assembling. */
    fun diagnosticReadStage(): String
}
