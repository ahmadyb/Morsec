/*
 * Milestone 10 — the Nearby sibling of [LanMultiplexedRecordChannel]: one established TLS
 * session (here, an [EngineBytePump] over a Nearby pipe instead of a TLS socket) carrying both
 * MSR1 control records and MPL1 payload records.
 *
 * The contract is the LAN channel's, unchanged, and this file mirrors its structure point for
 * point: one reader that reads a four-byte dispatch prefix and then exactly one record, bytes
 * already read never discarded, one writer arbiter with bounded control priority, a sealed
 * record never retried, and typed payload that crosses the boundary only as a [TransferFrame]
 * decoded with `FrameCodec.decodeSingle`. The transfer session drives both channels through
 * [MultiplexedRecordWire], so the delivery state machine above this file exists exactly once.
 *
 * What differs is only the transport under the same deadlines:
 *  - Reads poll the pump in cancellation slices. Each slice is a pump budget rather than a
 *    read timeout on a stream; a slice that expires with nothing returns to the same assembly
 *    loop with the same arrays, exactly as a timed-out stream slice does. End of stream from the
 *    pump is the peer's close (or the pipe's EOF) and is reported the same way the LAN channel
 *    reports a stream EOF.
 *  - Writes carry a bounded pump budget instead of blocking until the peer consumes. The budget
 *    is a fail-safe, not the normal completion condition: a write normally finishes as soon as
 *    the peer's reader consumes, and a local close wakes a blocked write immediately by closing
 *    the pipe. A record whose budget expires mid-flight is terminal either way, because its
 *    nonce is spent — the same rule the socket channel applies to a failed write.
 *  - Close is abortive at the transport: both record layers close first (keys destroyed while
 *    the pump still exists), then the pump's pipe closes. There is no close-notify flight here;
 *    an orderly SESSION_CLOSE record, when one is sent, has already reached the peer as a sealed
 *    control record before the close, and every other close path is a teardown where a notify
 *    flight would only delay the inevitable.
 *
 * STATUS
 *   Experimental, project-defined, not independently cryptographically reviewed. See
 *   doc/security/owner-risk-waiver-2026-10-19.md.
 */

package app.morsecode.transport.lan.security

import app.morsecode.core.transfer.protocol.FrameCodec
import app.morsecode.core.transfer.protocol.FrameDecodeResult
import app.morsecode.core.transfer.protocol.TransferFrame
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.core.transfer.session.SecureControlRecord
import app.morsecode.core.transfer.session.SecurePeerRole
import app.morsecode.core.transfer.session.SecureRecordCodec
import app.morsecode.core.transfer.session.SecureRecordDirection
import app.morsecode.core.transfer.session.SecureRecordLayer
import app.morsecode.core.transfer.session.SecureRecordResult
import app.morsecode.core.transfer.session.SecureRecordType
import app.morsecode.core.transfer.session.SecureSessionLimits
import app.morsecode.core.transfer.session.SessionFailure
import app.morsecode.core.transfer.session.SessionFailureCode
import app.morsecode.transport.lan.payload.LanPayloadRecordCodec
import app.morsecode.transport.lan.payload.LanPayloadRecordFormat
import app.morsecode.transport.lan.payload.LanPayloadProtectResult
import app.morsecode.transport.lan.payload.LanPayloadRecordLayer
import app.morsecode.transport.lan.payload.LanPayloadUnprotectResult
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * One established pipe TLS session carrying both control and payload records.
 *
 * This class owns the pump, both record layers, one reader and one writer arbiter, and one
 * close lifecycle. It is not a transfer engine: it has no file, no chunk loop and no storage.
 * The pipe transfer engine constructs it over surrendered authenticated inputs, exactly as the
 * LAN engine constructs the socket channel over its surrendered inputs.
 */
internal class PipeMultiplexedRecordChannel(
    private val pump: EngineBytePump,
    private val controlLayer: SecureRecordLayer,
    private val payloadLayer: LanPayloadRecordLayer,
    private val role: SecurePeerRole,
    private val clock: MonotonicClock,
    private val expiresAtElapsedMillis: Long,
    /** Checked once per polling slice, so a blocked read can abandon a peer that went quiet. */
    private val isCancelled: () -> Boolean = { false },
    /** Runs once, after the layers and the pump are closed. Best effort, never rethrown. */
    private val onTerminal: () -> Unit = {},
) : MultiplexedRecordWire {

    private val closed = AtomicBoolean(false)

    /**
     * The failure that ended this channel, kept so every later caller sees the same one.
     *
     * A writer that was waiting for ownership when the transport died must not be told something
     * different from the writer that hit the failure, and a reader that arrives afterwards must
     * not be told the channel simply closed. First cause wins; nothing overwrites it.
     */
    private val terminal = AtomicReference<SessionFailure?>(null)

    /** One reader. Held for the whole of [receiveNext] so two callers cannot split a record. */
    private val readLock = Any()

    private val writeLock = ReentrantLock()
    private val writerAvailable = writeLock.newCondition()
    private var writing = false
    private var controlWaiting = 0
    private var payloadWaiting = 0
    private var consecutiveControlWrites = 0

    private var lastNowElapsedMillis: Long = -1L

    override fun isOpen(): Boolean = !closed.get()

    /** Diagnostics only: the typed code that ended this channel, if any. Never sent on the wire. */
    override fun terminalCodeForDiagnostics(): String? = terminal.get()?.code?.id

    /** Diagnostics only: which record part the reader was last assembling. */
    @Volatile private var readStageForDiagnostics: String = "prefix"

    override fun diagnosticReadStage(): String = readStageForDiagnostics

    // --- receive ---------------------------------------------------------------------------------

    /**
     * Reads exactly one record and returns it typed.
     *
     * The deadline is absolute, in the same monotonic milliseconds as the session, and bounds
     * how long the caller waits for a record to START. Once its first byte lands the record is
     * guaranteed at least a full control-record budget from that byte to finish assembling
     * (see [RecordDeadlineBox]); the caller's deadline can only extend that, and the session
     * expiry always caps it. The transfer session always supplies a deadline (its idle-wait
     * budget capped at the session expiry), so a record can never outlive the session that
     * authorises it.
     */
    override fun receiveNext(
        deadlineElapsedMillis: Long,
    ): LanMultiplexedReceive = synchronized(readLock) {
        // The caller's deadline bounds how long we wait for a record to START. The moment its
        // first byte lands, [readInto] re-anchors this box to at least a full control-record
        // budget from that byte (capped at the session expiry): a record that arrives just
        // inside an idle wait must not be killed mid-header for the sin of arriving late.
        val deadlineBox = RecordDeadlineBox(deadlineElapsedMillis)
        unavailableFailure()?.let { return@synchronized LanMultiplexedReceive.Refused(it) }

        val prefix = ByteArray(PREFIX_BYTES)
        try {
            when (val read = readInto(prefix, 0, PREFIX_BYTES, deadlineBox)) {
                is ReadOutcome.Partial -> return@synchronized interrupted(read.bytesRead, read.cancelled)
                is ReadOutcome.Complete -> Unit
            }
            return@synchronized when {
                matches(prefix, MSR1_MAGIC) -> readControl(prefix, deadlineBox)
                matches(prefix, LanPayloadRecordFormat.magicBytes()) ->
                    readPayload(prefix, deadlineBox)
                // A stream whose next four bytes are neither format has no boundary to resynchronise
                // to, so this is the end of the connection rather than a record to skip.
                else -> LanMultiplexedReceive.Refused(
                    terminate(SessionFailureCode.SECURE_SESSION_RECORD_INVALID),
                )
            }
        } catch (failure: TerminalReadFailure) {
            return@synchronized LanMultiplexedReceive.Refused(terminate(failure.code))
        } catch (_: PipeIoTimeoutException) {
            return@synchronized LanMultiplexedReceive.Refused(terminate(SessionFailureCode.CONTROL_TIMEOUT))
        } catch (_: EOFException) {
            return@synchronized LanMultiplexedReceive.Refused(terminate(SessionFailureCode.CONTROL_CONNECT_FAILED))
        } catch (_: PipeTransportException) {
            return@synchronized LanMultiplexedReceive.Refused(terminate(SessionFailureCode.CONTROL_CONNECT_FAILED))
        } catch (_: IOException) {
            return@synchronized LanMultiplexedReceive.Refused(terminate(SessionFailureCode.CONTROL_CONNECT_FAILED))
        } catch (_: RuntimeException) {
            return@synchronized LanMultiplexedReceive.Refused(
                terminate(SessionFailureCode.SECURE_SESSION_RECORD_INVALID),
            )
        } finally {
            prefix.fill(0)
        }
    }

    private fun readControl(
        prefix: ByteArray,
        deadlineBox: RecordDeadlineBox,
    ): LanMultiplexedReceive {
        readStageForDiagnostics = "control_header"
        val header = ByteArray(SecureRecordCodec.HEADER_SIZE_BYTES)
        prefix.copyInto(header)
        val restOfHeader = SecureRecordCodec.HEADER_SIZE_BYTES - PREFIX_BYTES
        when (val read = readInto(header, PREFIX_BYTES, restOfHeader, deadlineBox)) {
            is ReadOutcome.Partial -> {
                val consumed = PREFIX_BYTES + read.bytesRead
                header.fill(0)
                return interrupted(consumed, read.cancelled)
            }
            is ReadOutcome.Complete -> Unit
        }
        // The control codec validates magic, version, session, direction, sequence and type/length,
        // so a header that does not belong to this connection is refused before any body is sized.
        val decodedHeader = SecureRecordCodec.decodeHeader(
            header = header,
            expectedSessionId = controlLayer.sessionId,
            expectedDirection = receiveDirection(),
        )
        if (decodedHeader == null) {
            header.fill(0)
            return LanMultiplexedReceive.Refused(
                terminate(SessionFailureCode.SECURE_SESSION_RECORD_INVALID),
            )
        }
        readStageForDiagnostics = "control_body"
        val frameSize = decodedHeader.frameLength
        val frame = ByteArray(frameSize)
        header.copyInto(frame)
        header.fill(0)
        try {
            when (
                val read = readInto(
                    frame,
                    SecureRecordCodec.HEADER_SIZE_BYTES,
                    frameSize - SecureRecordCodec.HEADER_SIZE_BYTES,
                    deadlineBox,
                )
            ) {
                is ReadOutcome.Partial -> {
                    val consumed = SecureRecordCodec.HEADER_SIZE_BYTES + read.bytesRead
                    frame.fill(0)
                    return interrupted(consumed, read.cancelled)
                }
                is ReadOutcome.Complete -> Unit
            }
            return when (val decoded = controlLayer.unprotect(frame)) {
                is SecureRecordResult.Decoded -> {
                    if (decoded.record.type == SecureRecordType.KEY_CONFIRMATION) {
                        // Key confirmation is a pairing record. After pairing there is no sequence
                        // on which it is legal, so seeing one means the peer or the stream is wrong.
                        decoded.record.clearSensitive()
                        return LanMultiplexedReceive.Refused(
                            terminate(SessionFailureCode.SECURE_SESSION_RECORD_INVALID),
                        )
                    }
                    if (decoded.record.type == SecureRecordType.SESSION_CLOSE) {
                        // The peer's orderly close is terminal: there is no record after it, and
                        // handing the record back from a channel that is already closed would invite
                        // a caller to read again.
                        decoded.record.clearSensitive()
                        return LanMultiplexedReceive.Refused(
                            terminate(SessionFailureCode.OPERATION_CANCELLED),
                        )
                    }
                    LanMultiplexedReceive.Control(decoded.record)
                }
                is SecureRecordResult.Failed ->
                    LanMultiplexedReceive.Refused(terminate(decoded.failure.code))
                is SecureRecordResult.Encoded -> LanMultiplexedReceive.Refused(
                    terminate(SessionFailureCode.SECURE_SESSION_RECORD_INVALID),
                )
            }
        } finally {
            frame.fill(0)
        }
    }

    private fun readPayload(
        prefix: ByteArray,
        deadlineBox: RecordDeadlineBox,
    ): LanMultiplexedReceive {
        readStageForDiagnostics = "payload_header"
        val header = ByteArray(LanPayloadRecordFormat.PAYLOAD_RECORD_HEADER_BYTES)
        prefix.copyInto(header)
        val restOfHeader = LanPayloadRecordFormat.PAYLOAD_RECORD_HEADER_BYTES - PREFIX_BYTES
        when (val read = readInto(header, PREFIX_BYTES, restOfHeader, deadlineBox)) {
            is ReadOutcome.Partial -> {
                val consumed = PREFIX_BYTES + read.bytesRead
                header.fill(0)
                return interrupted(consumed, read.cancelled)
            }
            is ReadOutcome.Complete -> Unit
        }
        // The declared length is read as an unsigned 32-bit value and bounded by the format before a
        // single byte is allocated. A declared length outside the profile is a terminal framing
        // failure, not something to skip.
        val declaredLength = readUnsigned32(header, LanPayloadRecordFormat.OFF_DECLARED_LENGTH)
        val recordSize = LanPayloadRecordCodec.wireSizeFor(declaredLength)
        if (recordSize == null ||
            recordSize > LanPayloadRecordFormat.MAX_PAYLOAD_RECORD_WIRE_BYTES.toLong()
        ) {
            header.fill(0)
            return LanMultiplexedReceive.Refused(
                terminate(SessionFailureCode.SECURE_SESSION_RECORD_INVALID),
            )
        }
        readStageForDiagnostics = "payload_body"
        val total = recordSize.toInt()
        val record = ByteArray(total)
        header.copyInto(record)
        header.fill(0)
        try {
            when (
                val read = readInto(
                    record,
                    LanPayloadRecordFormat.PAYLOAD_RECORD_HEADER_BYTES,
                    total - LanPayloadRecordFormat.PAYLOAD_RECORD_HEADER_BYTES,
                    deadlineBox,
                )
            ) {
                is ReadOutcome.Partial -> {
                    val consumed = LanPayloadRecordFormat.PAYLOAD_RECORD_HEADER_BYTES + read.bytesRead
                    record.fill(0)
                    return interrupted(consumed, read.cancelled)
                }
                is ReadOutcome.Complete -> Unit
            }
            // The payload layer checks magic, version, session, direction, the exact expected
            // sequence and the tag, and closes itself on any failure.
            return when (val opened = payloadLayer.unprotect(record)) {
                is LanPayloadUnprotectResult.Opened -> {
                    val body = opened.body
                    try {
                        when (val decoded = FrameCodec.decodeSingle(body)) {
                            is FrameDecodeResult.Success -> LanMultiplexedReceive.Payload(decoded.frame)
                            is FrameDecodeResult.Invalid -> LanMultiplexedReceive.Refused(
                                terminate(SessionFailureCode.SECURE_SESSION_RECORD_INVALID),
                            )
                        }
                    } finally {
                        body.fill(0)
                    }
                }
                is LanPayloadUnprotectResult.Refused -> LanMultiplexedReceive.Refused(
                    terminate(SessionFailureCode.SECURE_SESSION_RECORD_INVALID),
                )
            }
        } finally {
            record.fill(0)
        }
    }

    // --- send ------------------------------------------------------------------------------------

    /**
     * Writes one control record. The record types are the post-pairing set; key confirmation is not
     * one of them, because a confirmed session has already spent it.
     */
    override fun sendControl(type: SecureRecordType): LanMultiplexedSend {
        if (type !in CONTROL_RECORD_TYPES) {
            return LanMultiplexedSend.Refused(SessionFailure(SessionFailureCode.INVALID_REQUEST))
        }
        return writeRecord(control = true) {
            when (val result = controlLayer.protect(type, EMPTY_PLAINTEXT)) {
                is SecureRecordResult.Encoded -> SealOutcome.Sealed(result.frameBytes())
                is SecureRecordResult.Failed -> SealOutcome.Refused(result.failure)
                is SecureRecordResult.Decoded -> SealOutcome.Refused(
                    SessionFailure(SessionFailureCode.SECURE_SESSION_RECORD_INVALID),
                )
            }
        }.also { outcome ->
            if (outcome is LanMultiplexedSend.Sent && type == SecureRecordType.SESSION_CLOSE) {
                // The layer closed itself when it sealed this record. Nothing after it may be sent.
                close()
            }
        }
    }

    /**
     * Writes one payload record carrying exactly one MSC1 frame.
     *
     * The frame is encoded before writer ownership is taken: encoding is pure and consumes no
     * sequence, so failing here costs nothing. Sealing happens under ownership, which is what makes
     * the layer's sequence order identical to the stream's byte order.
     */
    override fun sendPayloadFrame(frame: TransferFrame): LanMultiplexedSend {
        val encoded = try {
            FrameCodec.encode(frame)
        } catch (_: RuntimeException) {
            return LanMultiplexedSend.Refused(SessionFailure(SessionFailureCode.INVALID_REQUEST))
        }
        if (encoded.size > LanPayloadRecordFormat.MAX_PAYLOAD_RECORD_PLAINTEXT_BYTES) {
            encoded.fill(0)
            return LanMultiplexedSend.Refused(SessionFailure(SessionFailureCode.INVALID_REQUEST))
        }
        return writeRecord(control = false) {
            when (val result = payloadLayer.protect(encoded)) {
                is LanPayloadProtectResult.Protected -> SealOutcome.Sealed(result.wireRecord)
                is LanPayloadProtectResult.Refused -> SealOutcome.Refused(
                    SessionFailure(SessionFailureCode.SECURE_SESSION_RECORD_INVALID),
                )
            }
        }.also { encoded.fill(0) }
    }

    /**
     * The single write path.
     *
     * Ownership is taken before [seal] runs, so `protect` is never called by two writers at once and
     * a payload record consumes its sequence in the same order as its bytes reach the pipe. Every
     * failure after that point is terminal: the sequence is spent and the record is not retried.
     */
    private fun writeRecord(control: Boolean, seal: () -> SealOutcome): LanMultiplexedSend {
        unavailableFailure()?.let { return LanMultiplexedSend.Refused(it) }
        if (!acquireWriter(control)) {
            return LanMultiplexedSend.Refused(
                terminal.get() ?: SessionFailure(SessionFailureCode.OPERATION_CANCELLED),
            )
        }
        var wire: ByteArray? = null
        try {
            // The owner may have closed, or the lifetime may have run out, while this writer was
            // queued behind another record. Checked again under ownership, before a nonce is spent.
            unavailableFailure()?.let { return LanMultiplexedSend.Refused(it) }
            val sealed = try {
                seal()
            } catch (_: RuntimeException) {
                SealOutcome.Refused(SessionFailure(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE))
            }
            when (sealed) {
                is SealOutcome.Refused ->
                    return LanMultiplexedSend.Refused(terminate(sealed.failure.code))
                is SealOutcome.Sealed -> wire = sealed.bytes
            }
            // A record sealed at the very end of the lifetime is not written: the nonce is spent, so
            // the channel is terminal either way, but nothing reaches a session that has expired.
            val now = observeNow()
                ?: return LanMultiplexedSend.Refused(
                    terminate(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE),
                )
            if (now >= expiresAtElapsedMillis) {
                return LanMultiplexedSend.Refused(
                    terminate(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED),
                )
            }
            // The pump write is the flush: it wraps the whole record and hands every produced TLS
            // record to the pipe inside one budget. A local close wakes a blocked write by closing
            // the pipe; the budget is the fail-safe for a peer that stopped reading without closing.
            val budgetMillis = minOf(RECORD_WRITE_BUDGET_MILLIS, expiresAtElapsedMillis - now)
            val written = try {
                pump.writePlaintext(wire, 0, wire.size, budgetMillis)
            } catch (_: Exception) {
                false
            }
            if (!written) {
                // The pump reports a refused write and a budget-expired write the same way; the
                // clock says which one this was, exactly as the control-channel sibling decides.
                val expired = (observeNow() ?: Long.MAX_VALUE) >= now + budgetMillis
                return LanMultiplexedSend.Refused(
                    terminate(
                        if (expired) SessionFailureCode.CONTROL_TIMEOUT
                        else SessionFailureCode.CONTROL_CONNECT_FAILED,
                    ),
                )
            }
            return LanMultiplexedSend.Sent
        } finally {
            wire?.fill(0)
            releaseWriter()
        }
    }

    // --- writer arbitration ----------------------------------------------------------------------

    /**
     * Takes writer ownership, or returns false when the channel closed while waiting.
     *
     * Both callers register before they wait, so the other side can see them and step back. A payload
     * caller proceeds only when no control caller is waiting, or when the control burst has reached
     * [MAX_CONSECUTIVE_CONTROL_WRITES]. A control caller stops taking new slots at that same bound
     * while a payload record waits -- without that second half the counter would never matter: a
     * control thread that reacquired the lock first would keep winning and the waiting payload record
     * would never see its turn. The pair is the documented anti-starvation rule.
     */
    private fun acquireWriter(control: Boolean): Boolean {
        writeLock.lock()
        try {
            if (control) controlWaiting++ else payloadWaiting++
            var registered = true
            try {
                while (true) {
                    if (closed.get()) return false
                    if (!writing) {
                        if (control) {
                            if (consecutiveControlWrites < MAX_CONSECUTIVE_CONTROL_WRITES ||
                                payloadWaiting == 0
                            ) {
                                controlWaiting--
                                registered = false
                                consecutiveControlWrites++
                                writing = true
                                return true
                            }
                        } else if (controlWaiting == 0 ||
                            consecutiveControlWrites >= MAX_CONSECUTIVE_CONTROL_WRITES
                        ) {
                            payloadWaiting--
                            registered = false
                            consecutiveControlWrites = 0
                            writing = true
                            return true
                        }
                    }
                    try {
                        writerAvailable.await()
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return false
                    }
                }
            } finally {
                if (registered) {
                    if (control) controlWaiting-- else payloadWaiting--
                }
            }
        } finally {
            writeLock.unlock()
        }
    }

    private fun releaseWriter() {
        writeLock.lock()
        try {
            writing = false
            writerAvailable.signalAll()
        } finally {
            writeLock.unlock()
        }
    }

    // --- lifecycle -------------------------------------------------------------------------------

    /**
     * Closes everything this channel owns, exactly once.
     *
     * The order is deliberate: both record layers first, so their keys are destroyed while the
     * pump still exists to be closed; then the pump's pipe; then the parent's terminal hook. A
     * reader blocked in a pump poll is released by the pipe closing, and a writer waiting for
     * ownership is released by the signal below.
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Never block here. A writer inside a pump write holds the lock until its pipe call returns,
        // and waiting for the lock would deadlock the close that is supposed to release it. If
        // tryLock fails somebody is already inside the arbiter: a waiter re-reads `closed` before it
        // proceeds, and the record in progress releases the lock and signals as it unwinds.
        if (writeLock.tryLock()) {
            try {
                writerAvailable.signalAll()
            } finally {
                writeLock.unlock()
            }
        }
        try {
            controlLayer.close()
        } catch (_: RuntimeException) {
            // A layer that will not close is still closed to us; nothing is retried.
        }
        try {
            payloadLayer.close()
        } catch (_: RuntimeException) {
            // Same rule for the payload half.
        }
        try {
            pump.closeTransport()
        } catch (_: RuntimeException) {
            // Teardown is idempotent across cancellation and expiry.
        }
        try {
            onTerminal()
        } catch (_: RuntimeException) {
            // The terminal hook is best effort and carries no recoverable secret state.
        }
    }

    override fun toString(): String =
        "PipeMultiplexedRecordChannel(role=$role, open=${!closed.get()}, records=[redacted])"

    // --- reading ---------------------------------------------------------------------------------

    /** The result of sealing exactly one record, before any of it reaches the pipe. */
    private sealed interface SealOutcome {
        class Sealed(val bytes: ByteArray) : SealOutcome
        class Refused(val failure: SessionFailure) : SealOutcome
    }

    /**
     * How one read of a fixed byte count ended.
     *
     * [Partial] carries how far the read got, which is what decides whether the stream still has a
     * usable boundary. It never means the bytes should be re-read: the caller's array already holds
     * them and the operation is over.
     */
    private sealed interface ReadOutcome {
        class Complete : ReadOutcome
        class Partial(val bytesRead: Int, val cancelled: Boolean) : ReadOutcome
    }

    /**
     * A read that cannot continue for a reason the caller must report as a typed failure.
     *
     * Used for the monotonic clock going backwards or returning a negative value. It is not an
     * `IOException`: nothing about the transport is wrong, and reporting it as a connection failure
     * would blame the peer for a local fault.
     */
    private class TerminalReadFailure(val code: SessionFailureCode) : RuntimeException()

    /**
     * One record's assembly deadline, shared across its prefix/header/body stages.
     *
     * Starts at the caller's deadline (the bound on waiting for the record to start) and is
     * re-anchored by [readInto] when the record's first byte lands: from that moment the record
     * has at least a full control-record IO budget to finish assembling, never beyond the
     * session expiry. A peer that trickles a record is still cut off -- one budget from its
     * first byte, not one per byte.
     */
    private class RecordDeadlineBox(var value: Long) {
        var anchored: Boolean = false
    }

    /**
     * Fills `destination[from, from + count)` or reports why it stopped.
     *
     * One polling slice exists only so a blocked read can look at cancellation. A slice that expires
     * while bytes are still outstanding returns to the top of the same loop with `position` intact,
     * so a header or a body that arrived in pieces keeps being assembled into the same array. The
     * absolute deadline is the only thing that ends the operation, and a peer that is slow but
     * progressing runs until that deadline rather than until a slice.
     */
    private fun readInto(
        destination: ByteArray,
        from: Int,
        count: Int,
        deadlineBox: RecordDeadlineBox,
    ): ReadOutcome {
        var position = from
        val end = from + count
        while (position < end) {
            // Checked once a record has started, and again after every timed-out slice. A caller
            // that cancels at a clean boundary consumes nothing; one that cancels inside a record
            // stops promptly even while the peer keeps sending, because the loop below can otherwise
            // run without ever timing out.
            if (position > from && isCancelled()) {
                return ReadOutcome.Partial(position - from, cancelled = true)
            }
            val now = observeNow()
                ?: throw TerminalReadFailure(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
            val remaining = deadlineBox.value - now
            if (remaining <= 0L) {
                return ReadOutcome.Partial(position - from, cancelled = false)
            }
            val sliceBudget = remaining
                .coerceAtMost(MULTIPLEXED_POLL_SLICE_MILLIS.toLong())
                .coerceAtLeast(1L)
            val read = try {
                pump.readPlaintext(destination, position, end - position, sliceBudget)
            } catch (_: PipeIoTimeoutException) {
                if (isCancelled()) {
                    return ReadOutcome.Partial(position - from, cancelled = true)
                }
                continue
            }
            if (read < 0) throw EOFException()
            if (read > 0) {
                position += read
                if (!deadlineBox.anchored) {
                    // First byte of the record: the assembly budget runs from HERE, not from
                    // when the caller happened to start waiting. The caller's deadline can
                    // only extend it, and the session expiry always caps it.
                    deadlineBox.anchored = true
                    val firstByteAt = observeNow()
                        ?: throw TerminalReadFailure(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
                    val budgetDeadline = minOf(
                        saturatingAdd(
                            firstByteAt,
                            SecureSessionLimits.CONTROL_RECORD_IO_TIMEOUT_MILLIS.toLong(),
                        ),
                        expiresAtElapsedMillis,
                    )
                    if (budgetDeadline > deadlineBox.value) deadlineBox.value = budgetDeadline
                }
            }
        }
        return ReadOutcome.Complete()
    }

    /**
     * What a partial read means.
     *
     * With no byte consumed the record has not started, so the stream is still at a boundary and the
     * channel stays open. With any byte consumed the next record's first byte is somewhere inside
     * data this call has already eaten, so the connection is terminal -- including for a local
     * cancellation, which is a decision about this caller and not about the stream.
     */
    private fun interrupted(bytesRead: Int, cancelled: Boolean): LanMultiplexedReceive {
        if (bytesRead > 0) {
            terminate(
                if (cancelled) SessionFailureCode.OPERATION_CANCELLED
                else SessionFailureCode.CONTROL_TIMEOUT,
            )
            return if (cancelled) LanMultiplexedReceive.Cancelled(streamUsable = false)
            else LanMultiplexedReceive.TimedOut(streamUsable = false)
        }
        return if (cancelled) LanMultiplexedReceive.Cancelled(streamUsable = true)
        else LanMultiplexedReceive.TimedOut(streamUsable = true)
    }

    // --- helpers ---------------------------------------------------------------------------------

    private fun matches(prefix: ByteArray, magic: ByteArray): Boolean =
        prefix.size == 4 && magic.size == 4 && magic.indices.all { prefix[it] == magic[it] }

    /** The direction the peer's records must carry. */
    private fun receiveDirection(): SecureRecordDirection =
        if (role == SecurePeerRole.INITIATOR) SecureRecordDirection.RESPONDER_TO_INITIATOR
        else SecureRecordDirection.INITIATOR_TO_RESPONDER

    /** Four big-endian bytes as a non-negative Long, so a declared length is bounded before use. */
    private fun readUnsigned32(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 0 until 4) {
            value = (value shl 8) or (bytes[offset + index].toLong() and 0xFF)
        }
        return value
    }

    private fun observeNow(): Long? {
        val now = try {
            clock.nowMillis()
        } catch (_: RuntimeException) {
            return null
        }
        if (now < 0L || (lastNowElapsedMillis >= 0L && now < lastNowElapsedMillis)) return null
        lastNowElapsedMillis = now
        return now
    }

    private fun unavailableFailure(): SessionFailure? {
        terminal.get()?.let { return it }
        if (closed.get()) return SessionFailure(SessionFailureCode.OPERATION_CANCELLED)
        val now = observeNow() ?: return terminate(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
        if (now >= expiresAtElapsedMillis) return terminate(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED)
        return null
    }

    /** Records the first terminal cause, closes once, and reports that same cause to every caller. */
    private fun terminate(code: SessionFailureCode): SessionFailure {
        val failure = SessionFailure(code)
        terminal.compareAndSet(null, failure)
        close()
        return terminal.get() ?: failure
    }

    private fun saturatingAdd(left: Long, right: Long): Long =
        if (left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right

    private companion object {
        /** Four bytes: enough to name a format, not enough to parse one. */
        const val PREFIX_BYTES: Int = 4

        /**
         * A slice is a cancellation poll, not the operation's lifetime.
         *
         * It bounds how long a blocked read waits before it looks at [isCancelled]; the absolute
         * deadline given to [receiveNext] bounds the operation.
         */
        const val MULTIPLEXED_POLL_SLICE_MILLIS: Int = 50

        /**
         * The fail-safe budget for one record write.
         *
         * The socket sibling blocks a write until the peer consumes or the owner closes; the pipe
         * sibling must name a finite budget because every pump call carries one. Local close wakes
         * the write immediately, so this bound only ever fires for a peer that stopped reading
         * without closing — and by then the sealed record's nonce is spent, which is terminal
         * either way. Thirty seconds keeps a slow-but-live peer comfortably inside the bound while
         * still guaranteeing the writer eventually returns a typed refusal.
         */
        const val RECORD_WRITE_BUDGET_MILLIS: Long = 30_000L

        /**
         * How many control records may be written back to back while a payload record waits.
         *
         * Without a bound, a control caller that always has another record ready would keep a
         * payload writer waiting for as long as the session lasts. This is the documented
         * anti-starvation rule: at the next complete-record boundary the payload record is granted
         * the writer, and control resumes after it.
         */
        const val MAX_CONSECUTIVE_CONTROL_WRITES: Int = 32

        /**
         * The control record magic.
         *
         * `SecureRecordCodec` keeps its copy private, so this file names the four bytes it needs for
         * dispatch. A test asserts that these are the bytes the control codec actually writes, so
         * the duplication cannot drift. The LAN sibling names the same bytes; the two copies are
         * pinned by the same test.
         */
        val MSR1_MAGIC: ByteArray = byteArrayOf(0x4D, 0x53, 0x52, 0x31)

        val EMPTY_PLAINTEXT: ByteArray = ByteArray(0)

        /** The post-pairing control records this channel may send. */
        val CONTROL_RECORD_TYPES: Set<SecureRecordType> = setOf(
            SecureRecordType.PING,
            SecureRecordType.PONG,
            SecureRecordType.SESSION_CLOSE,
        )
    }
}
