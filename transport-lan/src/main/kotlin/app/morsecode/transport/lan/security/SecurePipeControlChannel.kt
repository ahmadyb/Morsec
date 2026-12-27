/*
 * Milestone 10 — the Nearby sibling of [SecureLanControlChannel]: bounded, authenticated
 * control-only access to one installed secure record layer over an [EngineBytePump].
 *
 * The contract is the LAN channel's, unchanged: no plaintext fallback, no file/data record type,
 * blocking calls on the caller's thread under separate read/write locks, absolute monotonic
 * deadlines, and a typed refusal (never an exception with peer detail) for every failure. What
 * differs is only the transport under the deadlines: instead of a socket whose read timeout and
 * abortive close unblock a parked thread, every pump call already carries its remaining budget,
 * and "close the socket to unblock" becomes "close the pipe" — the pump's polls wake immediately.
 * That is also why this sibling has no bounded-close timer and no close-deadline state: closing
 * the pipe side of a Nearby connection cannot block on the peer, so there is no close to time out.
 *
 * Surrender mirrors the LAN channel's exactly: [surrenderForTransfer] claims the payload layer
 * first and only then marks the channel closed without closing anything, so a failed claim leaves
 * the control channel fully live while a successful one moves ownership wholesale to the pipe
 * transfer sibling. The materials handed over differ in one field only — the pump stands where
 * the socket stood.
 *
 * STATUS
 *   Experimental, project-defined, not independently cryptographically reviewed. See
 *   doc/security/owner-risk-waiver-2026-10-19.md.
 */

package app.morsecode.transport.lan.security

import app.morsecode.core.transfer.session.ControlIoFailureContext
import app.morsecode.core.transfer.session.ControlIoOperation
import app.morsecode.core.transfer.session.ControlIoPhase
import app.morsecode.core.transfer.session.ControlIoRecordType
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.core.transfer.session.NegotiatedSession
import app.morsecode.core.transfer.session.SecureControlReceiveResult
import app.morsecode.core.transfer.session.SecureControlSendResult
import app.morsecode.core.transfer.session.SecurePeerRole
import app.morsecode.core.transfer.session.SecureRecordCodec
import app.morsecode.core.transfer.session.SecureRecordDirection
import app.morsecode.core.transfer.session.SecureRecordLayer
import app.morsecode.core.transfer.session.SecureRecordResult
import app.morsecode.core.transfer.session.SecureRecordType
import app.morsecode.core.transfer.session.SecureSessionLimits
import app.morsecode.core.transfer.session.SessionFailure
import app.morsecode.core.transfer.session.SessionFailureCode
import app.morsecode.core.transfer.session.controlIoRecordTypeOf
import app.morsecode.transport.lan.payload.LanPayloadKeySchedule
import app.morsecode.transport.lan.payload.LanPayloadRecordLayer
import java.io.EOFException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bounded authenticated control over one installed pipe session. Like its LAN sibling, this class
 * has no worker pool and creates no detached task: a call returns on the caller's thread, bounded
 * by its deadline, or not at all until the pump's own budgets expire (which is the same bound).
 */
internal class SecurePipeControlChannel(
    private val pump: EngineBytePump,
    private val recordLayer: SecureRecordLayer,
    private val role: SecurePeerRole,
    private val clock: MonotonicClock,
    private val expiresAtElapsedMillis: Long,
    /**
     * The dormant payload capability this channel owns until surrender. See the LAN sibling's
     * field: holding it enables nothing; only [surrenderForTransfer] moves it.
     */
    private val payloadKeys: LanPayloadKeySchedule?,
    private val onTerminal: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val writeLock = Any()
    private val readLock = Any()
    private var lastNowElapsedMillis: Long = -1L

    fun send(type: SecureRecordType, payload: ByteArray): SecureControlSendResult = synchronized(writeLock) {
        if (type !in CONTROL_RECORD_TYPES || payload.isNotEmpty()) {
            return@synchronized SecureControlSendResult.Refused(SessionFailure(SessionFailureCode.INVALID_REQUEST))
        }
        unavailableFailure()?.let { return@synchronized SecureControlSendResult.Refused(it) }

        val ownedPayload = payload.copyOf()
        val encoded = try {
            recordLayer.protect(type, ownedPayload)
        } catch (_: RuntimeException) {
            return@synchronized SecureControlSendResult.Refused(
                terminate(
                    SessionFailureCode.SECURE_SESSION_RECORD_INVALID,
                    ControlIoFailureContext(
                        operation = ControlIoOperation.SEND,
                        phase = ControlIoPhase.FRAME,
                        recordType = controlIoRecordTypeOf(type),
                    ),
                ),
            )
        } finally {
            ownedPayload.fill(0)
        }
        val encodedFrame = when (encoded) {
            is SecureRecordResult.Encoded -> encoded.frameBytes()
            is SecureRecordResult.Decoded -> {
                encoded.record.clearSensitive()
                return@synchronized SecureControlSendResult.Refused(
                    terminate(SessionFailureCode.SECURE_SESSION_RECORD_INVALID),
                )
            }
            is SecureRecordResult.Failed -> {
                return@synchronized SecureControlSendResult.Refused(terminate(encoded.failure.code))
            }
        }
        // One absolute deadline for the whole write, computed before the first byte goes out. The
        // pump enforces it internally as a budget; afterwards the clock says which refusal this
        // was — the same distinction the socket sibling draws with its armed deadline.
        val writeDeadlineAt = saturatingAdd(
            observeNow() ?: return@synchronized SecureControlSendResult.Refused(
                terminate(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE),
            ),
            SecureSessionLimits.CONTROL_RECORD_WRITE_DEADLINE_MILLIS,
        )
        val written = try {
            val remaining = writeDeadlineAt - clock.nowMillis()
            remaining > 0L && pump.writePlaintext(encodedFrame, 0, encodedFrame.size, remaining)
        } catch (_: Exception) {
            false
        } finally {
            encodedFrame.fill(0)
        }
        if (!written) {
            val expired = (observeNow() ?: Long.MAX_VALUE) >= writeDeadlineAt
            return@synchronized SecureControlSendResult.Refused(
                terminate(
                    if (expired) SessionFailureCode.CONTROL_TIMEOUT else SessionFailureCode.CONTROL_CONNECT_FAILED,
                    if (expired) sendTimeoutContext(type) else null,
                ),
            )
        }
        if (type == SecureRecordType.SESSION_CLOSE) terminate(SessionFailureCode.OPERATION_CANCELLED)
        SecureControlSendResult.Sent
    }

    fun receive(): SecureControlReceiveResult = synchronized(readLock) {
        unavailableFailure()?.let { return@synchronized SecureControlReceiveResult.Refused(it) }
        val initialNow = observeNow()
            ?: return@synchronized SecureControlReceiveResult.Refused(terminate(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE))
        val deadline = saturatingAdd(initialNow, SecureSessionLimits.CONTROL_RECORD_IO_TIMEOUT_MILLIS.toLong())

        val headerBytes = ByteArray(SecureRecordCodec.HEADER_SIZE_BYTES)
        // Phase tracking, as in the LAN sibling: a timeout is reported for the phase it actually
        // died in, with the record type if the header had already been decoded.
        var readPhase = ControlIoPhase.HEADER
        var knownType: SecureRecordType? = null
        val frame = try {
            if (!readExact(headerBytes, 0, headerBytes.size, deadline)) {
                return@synchronized SecureControlReceiveResult.Refused(
                    terminate(
                        SessionFailureCode.CONTROL_TIMEOUT,
                        ControlIoFailureContext(
                            operation = ControlIoOperation.RECEIVE,
                            phase = ControlIoPhase.HEADER,
                            recordType = ControlIoRecordType.UNKNOWN,
                        ),
                    ),
                )
            }
            val expectedDirection = if (role == SecurePeerRole.INITIATOR) {
                SecureRecordDirection.RESPONDER_TO_INITIATOR
            } else {
                SecureRecordDirection.INITIATOR_TO_RESPONDER
            }
            val header = SecureRecordCodec.decodeHeader(
                header = headerBytes,
                expectedSessionId = recordLayer.sessionId,
                expectedDirection = expectedDirection,
            ) ?: return@synchronized SecureControlReceiveResult.Refused(terminate(SessionFailureCode.SECURE_SESSION_RECORD_INVALID))
            readPhase = ControlIoPhase.BODY
            knownType = header.type
            val frameBytes = ByteArray(header.frameLength)
            headerBytes.copyInto(frameBytes)
            if (!readExact(frameBytes, headerBytes.size, frameBytes.size - headerBytes.size, deadline)) {
                frameBytes.fill(0)
                return@synchronized SecureControlReceiveResult.Refused(
                    terminate(
                        SessionFailureCode.CONTROL_TIMEOUT,
                        ControlIoFailureContext(
                            operation = ControlIoOperation.RECEIVE,
                            phase = ControlIoPhase.BODY,
                            recordType = controlIoRecordTypeOf(header.type),
                        ),
                    ),
                )
            }
            frameBytes
        } catch (_: PipeIoTimeoutException) {
            return@synchronized SecureControlReceiveResult.Refused(
                terminate(
                    SessionFailureCode.CONTROL_TIMEOUT,
                    ControlIoFailureContext(
                        operation = ControlIoOperation.RECEIVE,
                        phase = readPhase,
                        recordType = controlIoRecordTypeOf(knownType),
                    ),
                ),
            )
        } catch (_: EOFException) {
            return@synchronized SecureControlReceiveResult.Refused(terminate(SessionFailureCode.CONTROL_CONNECT_FAILED))
        } catch (_: PipeTransportException) {
            return@synchronized SecureControlReceiveResult.Refused(terminate(SessionFailureCode.CONTROL_CONNECT_FAILED))
        } catch (_: RuntimeException) {
            return@synchronized SecureControlReceiveResult.Refused(terminate(SessionFailureCode.SECURE_SESSION_RECORD_INVALID))
        } finally {
            headerBytes.fill(0)
        }

        try {
            when (val decoded = recordLayer.unprotect(frame)) {
                is SecureRecordResult.Decoded -> {
                    if (decoded.record.type == SecureRecordType.KEY_CONFIRMATION) {
                        decoded.record.clearSensitive()
                        return@synchronized SecureControlReceiveResult.Refused(terminate(SessionFailureCode.SECURE_SESSION_RECORD_INVALID))
                    }
                    if (decoded.record.type == SecureRecordType.SESSION_CLOSE) {
                        terminate(SessionFailureCode.OPERATION_CANCELLED)
                    }
                    SecureControlReceiveResult.Record(decoded.record)
                }
                is SecureRecordResult.Failed -> SecureControlReceiveResult.Refused(terminate(decoded.failure.code))
                is SecureRecordResult.Encoded -> SecureControlReceiveResult.Refused(terminate(SessionFailureCode.SECURE_SESSION_RECORD_INVALID))
            }
        } finally {
            frame.fill(0)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        recordLayer.close()
        releasePayloadKeys()
        pump.closeTransport()
    }

    /**
     * The one way the payload capability leaves this channel: package-internal and single-use,
     * mirroring the LAN sibling. Returns null when the channel never carried payload material,
     * is closed, or the capability has already been claimed.
     */
    internal fun claimPayloadLayer(): LanPayloadRecordLayer? {
        if (closed.get()) return null
        return payloadKeys?.claimRecordLayer()
    }

    /**
     * Hands this channel's pump, control record layer and claimed payload layer to the pipe
     * transfer sibling, exactly once. Atomic from the caller's point of view for the same reason
     * as the LAN original: claim first, then mark closed without closing anything.
     */
    internal fun surrenderForTransfer(controlSession: NegotiatedSession): SurrenderedPipeTransferInputs? {
        val keys = payloadKeys ?: return null
        val layer = claimPayloadLayer() ?: return null
        if (!closed.compareAndSet(false, true)) {
            runCatching { layer.close() }
            return null
        }
        return SurrenderedPipeTransferInputs(
            pump = pump,
            recordLayer = recordLayer,
            payloadLayer = layer,
            payloadKeys = keys,
            expiresAtElapsedMillis = expiresAtElapsedMillis,
            controlSession = controlSession,
        )
    }

    /**
     * Everything the pipe transfer engine needs to take over one authenticated session. The
     * negotiated control session travels with the materials so the engine presents the exact
     * session this channel was installed for at the payload gate.
     */
    internal class SurrenderedPipeTransferInputs(
        val pump: EngineBytePump,
        val recordLayer: SecureRecordLayer,
        val payloadLayer: LanPayloadRecordLayer,
        val payloadKeys: LanPayloadKeySchedule,
        val expiresAtElapsedMillis: Long,
        val controlSession: NegotiatedSession,
    )

    private fun releasePayloadKeys() {
        val keys = payloadKeys ?: return
        runCatching { keys.close() }
    }

    /**
     * Mirrors the LAN sibling's shape: false on deadline, [EOFException] on end-of-stream, and
     * [PipeTransportException] escapes for refusals — three distinguishable failures, collapsed
     * by the caller into the same typed results the socket path produces.
     */
    private fun readExact(
        destination: ByteArray,
        offset: Int,
        length: Int,
        deadlineElapsedMillis: Long,
    ): Boolean {
        var position = offset
        val end = offset + length
        while (position < end) {
            val now = observeNow() ?: return false
            val remaining = deadlineElapsedMillis - now
            if (remaining <= 0L) return false
            val read = pump.readPlaintext(destination, position, end - position, remaining)
            if (read < 0) throw EOFException()
            if (read > 0) position += read
        }
        return true
    }

    private fun unavailableFailure(): SessionFailure? {
        if (closed.get()) return SessionFailure(SessionFailureCode.OPERATION_CANCELLED)
        val now = observeNow()
            ?: return terminate(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
        if (now >= expiresAtElapsedMillis) return terminate(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED)
        return null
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

    /** A write-budget refusal: the frame was sealed (FLUSH phase in the model's terms), as in LAN. */
    private fun sendTimeoutContext(type: SecureRecordType): ControlIoFailureContext =
        ControlIoFailureContext(
            operation = ControlIoOperation.SEND,
            phase = ControlIoPhase.FLUSH,
            recordType = controlIoRecordTypeOf(type),
        )

    private fun terminate(
        code: SessionFailureCode,
        context: ControlIoFailureContext? = null,
    ): SessionFailure {
        if (closed.compareAndSet(false, true)) {
            recordLayer.close()
            releasePayloadKeys()
            pump.closeTransport()
            try {
                onTerminal()
            } catch (_: RuntimeException) {
                // Terminal teardown is best-effort and contains no recoverable secret state.
            }
        }
        return SessionFailure(code, context)
    }

    private fun saturatingAdd(left: Long, right: Long): Long =
        if (left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right

    private companion object {
        val CONTROL_RECORD_TYPES: Set<SecureRecordType> = setOf(
            SecureRecordType.PING,
            SecureRecordType.PONG,
            SecureRecordType.SESSION_CLOSE,
        )
    }
}
