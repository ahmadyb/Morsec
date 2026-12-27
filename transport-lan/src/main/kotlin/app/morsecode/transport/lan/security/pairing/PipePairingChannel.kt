/*
 * Milestone 10 — the pairing channel over a Nearby pipe: [SocketPairingChannel]'s sibling.
 *
 * The composed PAKE path consumes nothing but this interface — protocol, cipher suite, exporter,
 * AEAD factory, and the two framings — so the entire entered-code exchange, record-layer key
 * derivation and authority issuance run here unchanged. What differs is only where plaintext comes
 * from: an [EngineBytePump] over a bounded chunk pipe instead of a socket's streams.
 *
 * The two framings mirror their socket siblings' contracts exactly, because the exchange above
 * them depends on subtler points than "read some bytes":
 *  - A read slice that expires mid-frame keeps the bytes already taken. Returning "nothing yet"
 *    and restarting at a fresh length prefix would desynchronise a stream the peer wrote
 *    correctly; the assembly state therefore survives across calls, as in [SocketPairingExchangeIo].
 *  - A record frame begun but not finished is fatal, never a timeout: the read cursor has already
 *    advanced past a validated header, and retrying would read the frame's continuation as a new
 *    header. As in [SocketPairingRecordIo], half a frame is Invalid.
 *  - The record header is validated (magic, version, this session, expected direction, bounded
 *    length) before the body is read, so a peer cannot make this layer allocate its declared size.
 *
 * Ownership mirrors the socket channel: [close] releases the framings and nothing else. The pump
 * (and the pipe under it) outlives pairing — the control session takes over the same pump for
 * secure control records, and the coordinator closes it only when pairing fails.
 *
 * STATUS
 *   Experimental, project-defined, not independently cryptographically reviewed. See
 *   doc/security/owner-risk-waiver-2026-10-19.md.
 */

package app.morsecode.transport.lan.security.pairing

import app.morsecode.core.transfer.identity.SessionId
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.core.transfer.session.SecureRecordAead
import app.morsecode.core.transfer.session.SecurePeerRole
import app.morsecode.core.transfer.session.SecureRecordCodec
import app.morsecode.core.transfer.session.SecureRecordDirection
import app.morsecode.transport.lan.security.EngineBytePump
import app.morsecode.transport.lan.security.EstablishedEngineTlsSession
import app.morsecode.transport.lan.security.PipeIoTimeoutException
import app.morsecode.transport.lan.security.PipeTransportException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The exchange framing over decrypted pipe plaintext: [SocketPairingExchangeIo]'s sibling.
 *
 * Deadlines are computed against the injected monotonic clock and handed to the pump as budgets,
 * so every read slice is bounded and expiry is a typed outcome. Nothing here arms a timer or
 * closes the transport: the pump's pipe polls are already budget-bounded, and the assembly state
 * below is what makes a mid-frame slice expiry safe to retry.
 */
internal class PipePairingExchangeIo(
    private val pump: EngineBytePump,
    private val clock: MonotonicClock,
) : PairingExchangeIo {

    private val closed = AtomicBoolean(false)

    /** The frame currently being assembled, prefix first. Survives slice expiry (see file header). */
    private var assembling: ByteArray? = null

    /** Bytes of [assembling] already filled. */
    private var assembled: Int = 0

    /** Declared payload length, or -1 until the prefix has been read and validated. */
    private var declaredLength: Int = -1

    override fun readFrame(label: String, budgetMillis: Long): PairingFrameRead {
        if (closed.get() || budgetMillis <= 0L) return PairingFrameRead.TimedOut
        val deadlineAt = saturatingAdd(clock.nowMillis(), budgetMillis)
        var buffer = assembling ?: ByteArray(PairingExchangeWire.LENGTH_PREFIX_BYTES).also {
            assembling = it
            assembled = 0
            declaredLength = -1
        }
        // Phase one: the four-byte length prefix.
        if (declaredLength < 0) {
            when (fill(buffer, deadlineAt, cleanEofWhenEmpty = assembled == 0)) {
                Fill.END_OF_STREAM -> {
                    discardAssembly()
                    return PairingFrameRead.EndOfStream
                }
                Fill.TIMED_OUT -> return PairingFrameRead.TimedOut
                Fill.INVALID -> {
                    discardAssembly()
                    return PairingFrameRead.Invalid
                }
                Fill.DONE -> Unit
            }
            val length = PairingExchangeWire.declaredLength(buffer) ?: run {
                discardAssembly()
                return PairingFrameRead.Invalid
            }
            val whole = ByteArray(PairingExchangeWire.LENGTH_PREFIX_BYTES + length)
            buffer.copyInto(whole, 0)
            buffer.fill(0)
            buffer = whole
            assembling = whole
            assembled = PairingExchangeWire.LENGTH_PREFIX_BYTES
            declaredLength = length
        }
        // Phase two: the declared payload. A frame begun and not finished is never a clean close.
        when (fill(buffer, deadlineAt, cleanEofWhenEmpty = false)) {
            Fill.TIMED_OUT -> return PairingFrameRead.TimedOut
            Fill.END_OF_STREAM, Fill.INVALID -> {
                discardAssembly()
                return PairingFrameRead.Invalid
            }
            Fill.DONE -> Unit
        }
        releaseAssembly()
        return PairingFrameRead.Frame(buffer)
    }

    override fun writeFrame(label: String, frame: ByteArray, budgetMillis: Long): Boolean {
        if (closed.get() || budgetMillis <= 0L) return false
        if (frame.size > PairingExchangeWire.MAX_FRAME_BYTES) return false
        return try {
            pump.writePlaintext(frame, 0, frame.size, budgetMillis)
        } catch (_: PipeTransportException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        discardAssembly()
        // The pump is not closed here: it belongs to the pairing coordinator / control session,
        // exactly as SocketPairingChannel leaves the socket to its owner.
    }

    override fun toString(): String = "PipePairingExchangeIo(closed=${closed.get()})"

    private enum class Fill { DONE, TIMED_OUT, END_OF_STREAM, INVALID }

    /**
     * Fills the frame under construction, recording progress in [assembled] whatever the outcome.
     * A slice expiry part-way through keeps the bytes taken, so the next call resumes the same
     * frame — the exchange's total budget, not any single slice, is what bounds a slow peer.
     */
    private fun fill(buffer: ByteArray, deadlineAt: Long, cleanEofWhenEmpty: Boolean): Fill {
        while (assembled < buffer.size) {
            val remaining = deadlineAt - clock.nowMillis()
            if (remaining <= 0L) return Fill.TIMED_OUT
            val read = try {
                pump.readPlaintext(buffer, assembled, buffer.size - assembled, remaining)
            } catch (_: PipeIoTimeoutException) {
                return Fill.TIMED_OUT
            } catch (_: PipeTransportException) {
                return Fill.INVALID
            } catch (_: RuntimeException) {
                return Fill.INVALID
            }
            if (read < 0) {
                return when {
                    assembled == 0 && cleanEofWhenEmpty -> Fill.END_OF_STREAM
                    assembled == 0 -> Fill.TIMED_OUT
                    else -> Fill.INVALID
                }
            }
            if (read == 0) continue
            assembled += read
        }
        return Fill.DONE
    }

    /** Drops a refused or abandoned frame, wiping whatever was read into it. */
    private fun discardAssembly() {
        assembling?.fill(0)
        releaseAssembly()
    }

    /** Forgets the frame under construction without touching its bytes. */
    private fun releaseAssembly() {
        assembling = null
        assembled = 0
        declaredLength = -1
    }

    private fun saturatingAdd(value: Long, duration: Long): Long =
        if (value > Long.MAX_VALUE - duration) Long.MAX_VALUE else value + duration
}

/**
 * The record framing over decrypted pipe plaintext: [SocketPairingRecordIo]'s sibling.
 *
 * One deliberate difference from the exchange framing above: a record read that times out after
 * the header was validated is Invalid, not "try again" — the stream position has advanced, and
 * retrying would misread the frame's continuation. That is the socket sibling's rule, kept.
 */
internal class PipePairingRecordIo(
    private val pump: EngineBytePump,
    private val clock: MonotonicClock,
    private val expectedDirection: SecureRecordDirection,
) : PairingRecordIo {

    @Volatile
    private var closed: Boolean = false

    override fun readFrame(sessionId: SessionId, budgetMillis: Long): PairingRecordRead {
        if (closed) return PairingRecordRead.EndOfStream
        if (budgetMillis <= 0L) return PairingRecordRead.TimedOut
        val deadlineAt = saturatingAdd(clock.nowMillis(), budgetMillis)
        val header = ByteArray(SecureRecordCodec.HEADER_SIZE_BYTES)
        when (readFully(header, 0, header.size, deadlineAt, allowCleanEof = true)) {
            ReadOutcome.CLEAN_EOF -> return PairingRecordRead.EndOfStream
            ReadOutcome.TIMED_OUT_EMPTY -> return PairingRecordRead.TimedOut
            ReadOutcome.SHORT -> return PairingRecordRead.Invalid
            ReadOutcome.DONE -> Unit
        }
        val decoded = SecureRecordCodec.decodeHeader(header, sessionId, expectedDirection)
        if (decoded == null) {
            header.fill(0)
            return PairingRecordRead.Invalid
        }
        val body = ByteArray(decoded.frameLength - header.size)
        if (readFully(body, 0, body.size, deadlineAt, allowCleanEof = false) != ReadOutcome.DONE) {
            body.fill(0)
            header.fill(0)
            return PairingRecordRead.Invalid
        }
        val frame = ByteArray(decoded.frameLength)
        header.copyInto(frame, 0)
        body.copyInto(frame, header.size)
        body.fill(0)
        header.fill(0)
        return PairingRecordRead.Frame(frame)
    }

    override fun writeFrame(frame: ByteArray, budgetMillis: Long): Boolean {
        if (closed || budgetMillis <= 0L) return false
        if (frame.size > SecureRecordCodec.MAX_FRAME_SIZE_BYTES) return false
        return try {
            pump.writePlaintext(frame, 0, frame.size, budgetMillis)
        } catch (_: Exception) {
            false
        }
    }

    override fun close() {
        if (closed) return
        closed = true
    }

    override fun toString(): String = "PipePairingRecordIo(closed=$closed)"

    private enum class ReadOutcome {
        DONE,

        /** The peer closed before a single byte arrived. */
        CLEAN_EOF,

        /** The budget ran out before a single byte arrived. Nothing was consumed; a retry is safe. */
        TIMED_OUT_EMPTY,

        /** A frame was begun and not finished. Never retryable. */
        SHORT,
    }

    private fun readFully(
        buffer: ByteArray,
        offset: Int,
        length: Int,
        deadlineAt: Long,
        allowCleanEof: Boolean,
    ): ReadOutcome {
        var position = offset
        val end = offset + length
        var readAny = false
        while (position < end) {
            val remaining = deadlineAt - clock.nowMillis()
            if (remaining <= 0L) {
                return if (readAny) ReadOutcome.SHORT else ReadOutcome.TIMED_OUT_EMPTY
            }
            val read = try {
                pump.readPlaintext(buffer, position, end - position, remaining)
            } catch (_: PipeIoTimeoutException) {
                return if (readAny) ReadOutcome.SHORT else ReadOutcome.TIMED_OUT_EMPTY
            } catch (_: Exception) {
                return ReadOutcome.SHORT
            }
            if (read < 0) {
                if (readAny) return ReadOutcome.SHORT
                return if (allowCleanEof) ReadOutcome.CLEAN_EOF else ReadOutcome.TIMED_OUT_EMPTY
            }
            if (read == 0) continue
            readAny = true
            position += read
        }
        return ReadOutcome.DONE
    }

    private fun saturatingAdd(value: Long, duration: Long): Long =
        if (value > Long.MAX_VALUE - duration) Long.MAX_VALUE else value + duration
}

/**
 * The production pipe channel: the engine session's exporter facts plus both framings over its
 * pump. The receive direction is the peer's send direction, the mirror of this role's — the same
 * derivation the socket channel makes.
 */
internal class PipePairingChannel(
    private val session: EstablishedEngineTlsSession,
    private val clock: MonotonicClock,
    private val localRole: SecurePeerRole,
) : PairingChannel {
    private var records: PairingRecordIo? = null
    private var exchange: PairingExchangeIo? = null

    override val protocol: String get() = session.protocol

    override val cipherSuite: String get() = session.cipherSuite

    override fun export(label: String, context: ByteArray, length: Int): ByteArray =
        session.export(label, context, length)

    override fun createAead(exportedKey: ByteArray): SecureRecordAead = session.createAead(exportedKey)

    override fun exchangeIo(): PairingExchangeIo =
        PipePairingExchangeIo(session.pump, clock).also { exchange = it }

    override fun recordIo(): PairingRecordIo {
        val expected = if (localRole == SecurePeerRole.INITIATOR) {
            SecureRecordDirection.RESPONDER_TO_INITIATOR
        } else {
            SecureRecordDirection.INITIATOR_TO_RESPONDER
        }
        return PipePairingRecordIo(session.pump, clock, expected).also { records = it }
    }

    override fun close() {
        // The pump owns the pipe; closing it here would kill a session the control layer still
        // owns. The framings are released and the caller closes the pump.
        records?.close()
        records = null
        exchange?.close()
        exchange = null
    }

    override fun toString(): String = "PipePairingChannel(protocol=$protocol)"
}
