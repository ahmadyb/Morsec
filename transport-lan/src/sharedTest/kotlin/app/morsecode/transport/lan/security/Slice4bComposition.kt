package app.morsecode.transport.lan.security

import app.morsecode.core.model.SessionDirection
import app.morsecode.core.model.TransferState
import app.morsecode.core.storage.transfer.SourceFingerprint
import app.morsecode.core.storage.transfer.TransferSource
import app.morsecode.core.transfer.command.TransferCommand
import app.morsecode.core.transfer.error.TransferError
import app.morsecode.core.transfer.identity.BatchId
import app.morsecode.core.transfer.identity.ProtocolVersion
import app.morsecode.core.transfer.identity.RecipientId
import app.morsecode.core.transfer.identity.TransferId
import app.morsecode.core.transfer.model.TransferFileDescriptor
import app.morsecode.core.transfer.persistence.TransferSnapshotStore
import app.morsecode.core.transfer.protocol.FrameType
import app.morsecode.core.transfer.protocol.TransferFrame
import app.morsecode.core.transfer.runtime.PortResult
import app.morsecode.core.transfer.runtime.SingleFileObserver
import app.morsecode.core.transfer.runtime.SingleFileResult
import app.morsecode.core.transfer.runtime.SingleFileRole
import app.morsecode.core.transfer.runtime.SingleFileRuntime
import app.morsecode.core.transfer.runtime.SingleFileTransport
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.core.transfer.session.SecureControlRecord
import app.morsecode.core.transfer.session.SecureRecordType
import app.morsecode.core.transfer.session.SessionFailureCode
import app.morsecode.transport.lan.payload.LanPayloadKeySchedule
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/*
 * Slice 4B's entire composition is test source, shared only by JVM and Android
 * tests. It is not a production factory or an alternative payload permission.
 * The caller supplies one completed pairing result. Its actual authority is
 * claimed once; the returned authenticated channel carries the only payload
 * capability used below. The live discovery provider remains control-only.
 *
 * Execution is caller-owned. receiveNext is the sole mixed-record receive
 * operation, and dispatches the decoded control or typed transfer frame. The
 * existing deadline scheduler can close the socket to interrupt a blocked call;
 * it never reads or dispatches a record. There is no detached transport reader.
 */
internal sealed interface Slice4bStorageRole {
    class Sender(val source: TransferSource, val fingerprint: SourceFingerprint) : Slice4bStorageRole
    class Receiver(val destination: Slice4bDestinationFactory) : Slice4bStorageRole
}

internal enum class Slice4bRefusal { UNSUPPORTED_PROFILE, AUTHORITY_UNAVAILABLE, SESSION_EXPIRED, INTERNAL_FAILURE }
internal enum class Slice4bUnsupported { PAUSE, RESUME, RECONNECT, RETRY, BATCH, BROADCAST, OTHER }
internal enum class Slice4bFrameFault { NONE, CORRUPT_DATA_CHUNK, WRONG_TRANSFER, WRONG_RECIPIENT }
internal data class Slice4bUnsupportedResult(val operation: Slice4bUnsupported)

internal sealed interface Slice4bClaim {
    class Ready(val owner: Slice4bComposition) : Slice4bClaim
    data class Refused(val reason: Slice4bRefusal) : Slice4bClaim
}

internal sealed interface Slice4bDispatch {
    data class Payload(val result: SingleFileResult) : Slice4bDispatch
    data class Control(val type: SecureRecordType) : Slice4bDispatch
    data class Terminal(val code: SessionFailureCode) : Slice4bDispatch
    data object Busy : Slice4bDispatch
}

/** A liveness check tied to the actual authority, multiplexer's lifecycle and authenticated deadline. */
internal class Slice4bLease(
    private val authority: AuthenticatedControlAuthority,
    private val mux: LanMultiplexedRecordChannel,
    private val clock: MonotonicClock,
    private val expiresAt: Long,
) {
    private var lastNow = -1L

    @Synchronized
    fun live(): Boolean {
        if (authority.isClosed() || !mux.isOpen()) return false
        val now = try { clock.nowMillis() } catch (_: Exception) { -1L }
        if (now < 0L || (lastNow >= 0L && now < lastNow) || now >= expiresAt) {
            mux.close()
            return false
        }
        lastNow = now
        return true
    }
}

/** Makes the deadline and multiplexer share one physical close of the authenticated socket. */
private class Slice4bOwnedSocket(private val delegate: Socket) : Socket() {
    private val closedOnce = AtomicBoolean(false)
    val closeCount = AtomicInteger()
    override fun getInputStream(): InputStream = delegate.getInputStream()
    override fun getOutputStream(): OutputStream = delegate.getOutputStream()
    override fun setSoTimeout(timeout: Int) { delegate.soTimeout = timeout }
    override fun getSoTimeout(): Int = delegate.soTimeout
    override fun setSoLinger(on: Boolean, linger: Int) { delegate.setSoLinger(on, linger) }
    override fun shutdownInput() = delegate.shutdownInput()
    override fun shutdownOutput() = delegate.shutdownOutput()
    override fun isClosed(): Boolean = closedOnce.get() || delegate.isClosed
    override fun close() {
        if (!closedOnce.compareAndSet(false, true)) return
        closeCount.incrementAndGet()
        delegate.close()
    }
}

internal class Slice4bComposition private constructor(
    private val authority: AuthenticatedControlAuthority,
    private val capability: LanPayloadKeySchedule,
    private val socket: Slice4bOwnedSocket,
    private val mux: LanMultiplexedRecordChannel,
    private val lease: Slice4bLease,
    private val source: Slice4bSourcePort?,
    private val destination: Slice4bDestinationPort?,
    private val runtime: SingleFileRuntime,
    private val deadline: MonotonicSocketDeadline,
    private val onControl: (SecureControlRecord) -> Unit,
) : AutoCloseable {
    private val stopping = AtomicBoolean(false)
    private val busy = AtomicBoolean(false)
    private val cleaned = AtomicBoolean(false)
    private val terminal = AtomicReference<SessionFailureCode?>(null)

    fun isOpen(): Boolean {
        if (stopping.get()) return false
        if (lease.live()) return true
        requestStop(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED)
        return false
    }

    fun state(): TransferState? = runtime.snapshot()?.state
    fun confirmedBytes(): Long? = runtime.snapshot()?.confirmedBytes
    fun socketCloseCount(): Int = socket.closeCount.get()

    /** These operations cannot turn this one-file, one-session profile into a broader one. */
    fun refuse(operation: Slice4bUnsupported): Slice4bUnsupportedResult = Slice4bUnsupportedResult(operation)

    fun start(): SingleFileResult = runtimeEntry {
        val result = runtime.start()
        if (result is SingleFileResult.Refused) requestStop(SessionFailureCode.INVALID_REQUEST)
        stopOnTerminal(result)
        result
    }

    fun sendNextChunk(): SingleFileResult = runtimeEntry {
        val result = runtime.sendNextChunk()
        stopOnTerminal(result)
        result
    }

    /** A control send and payload sends share the mux's complete-record writer. */
    fun sendControl(type: SecureRecordType): LanMultiplexedSend {
        if (!busy.compareAndSet(false, true)) return LanMultiplexedSend.Refused(
            app.morsecode.core.transfer.session.SessionFailure(SessionFailureCode.OPERATION_QUEUE_FULL),
        )
        try {
            if (stopping.get() || !lease.live()) {
                requestStop(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED)
                return LanMultiplexedSend.Refused(
                    app.morsecode.core.transfer.session.SessionFailure(terminal.get() ?: SessionFailureCode.OPERATION_CANCELLED),
                )
            }
            val result = mux.sendControl(type)
            if (result is LanMultiplexedSend.Refused) {
                requestStop(result.failure.code)
                return result
            }
            if (type == SecureRecordType.SESSION_CLOSE) {
                requestStop(SessionFailureCode.OPERATION_CANCELLED)
                return result
            }
            if (!lease.live()) {
                requestStop(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED)
                return LanMultiplexedSend.Refused(
                    app.morsecode.core.transfer.session.SessionFailure(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED),
                )
            }
            return result
        } finally {
            leave()
        }
    }

    /** Read exactly one authenticated record and dispatch it on this caller's thread. */
    fun receiveNext(deadlineElapsedMillis: Long): Slice4bDispatch {
        if (!busy.compareAndSet(false, true)) return Slice4bDispatch.Busy
        try {
            if (stopping.get() || !lease.live()) {
                requestStop(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED)
                return Slice4bDispatch.Terminal(terminal.get() ?: SessionFailureCode.OPERATION_CANCELLED)
            }
            return when (val received = mux.receiveNext(deadlineElapsedMillis)) {
                is LanMultiplexedReceive.Payload -> try {
                    val result = runtime.receive(received.frame)
                    val expired = !lease.live()
                    // A frame arriving outside the runtime's lifecycle is not
                    // a recoverable local API refusal: the shared stream has
                    // already consumed it, so fail this composition closed.
                    if (result is SingleFileResult.Refused) requestStop(SessionFailureCode.SECURE_SESSION_RECORD_INVALID)
                    stopOnTerminal(result)
                    if (expired) Slice4bDispatch.Terminal(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED)
                    else Slice4bDispatch.Payload(result)
                } finally {
                    received.frame.payload.fill(0)
                }
                is LanMultiplexedReceive.Control -> try {
                    if (!lease.live()) {
                        requestStop(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED)
                        Slice4bDispatch.Terminal(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED)
                    } else {
                        onControl(received.record)
                        if (!lease.live()) {
                            requestStop(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED)
                            Slice4bDispatch.Terminal(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED)
                        } else Slice4bDispatch.Control(received.record.type)
                    }
                } catch (_: Exception) {
                    requestStop(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
                    Slice4bDispatch.Terminal(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
                } finally {
                    received.record.clearSensitive()
                }
                is LanMultiplexedReceive.Refused -> {
                    requestStop(received.failure.code)
                    Slice4bDispatch.Terminal(received.failure.code)
                }
                is LanMultiplexedReceive.TimedOut -> {
                    requestStop(SessionFailureCode.CONTROL_TIMEOUT)
                    Slice4bDispatch.Terminal(SessionFailureCode.CONTROL_TIMEOUT)
                }
                is LanMultiplexedReceive.Cancelled -> {
                    requestStop(SessionFailureCode.OPERATION_CANCELLED)
                    Slice4bDispatch.Terminal(SessionFailureCode.OPERATION_CANCELLED)
                }
            }
        } catch (_: Exception) {
            requestStop(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
            return Slice4bDispatch.Terminal(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
        } finally {
            leave()
        }
    }

    private inline fun runtimeEntry(block: () -> SingleFileResult): SingleFileResult {
        if (!busy.compareAndSet(false, true)) return SingleFileResult.Refused("composition busy")
        try {
            if (stopping.get() || !lease.live()) {
                requestStop(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED)
                return SingleFileResult.Refused("composition closed")
            }
            return block()
        } catch (_: Exception) {
            requestStop(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
            return SingleFileResult.Refused("composition failed")
        } finally {
            leave()
        }
    }

    private fun stopOnTerminal(result: SingleFileResult) {
        val snapshot = runtime.snapshot()
        // FAILED_RETRYABLE is intentionally not globally terminal in the model,
        // but this profile does not support retries or reconnects. It must end
        // this one-session owner after its negative verification was sent.
        if (result is SingleFileResult.Halted || snapshot?.isTerminal == true ||
            snapshot?.state == TransferState.FAILED_RETRYABLE || !lease.live()
        ) requestStop(SessionFailureCode.OPERATION_CANCELLED)
    }

    private fun requestStop(code: SessionFailureCode) {
        terminal.compareAndSet(null, code)
        if (stopping.compareAndSet(false, true)) {
            deadline.complete()
            // Socket first: this unblocks a blocked read or write. The typed
            // reader can also be closed concurrently to cancel a provider read.
            mux.close()
            source?.close()
        }
        if (!busy.get()) finishTeardown()
    }

    private fun leave() {
        busy.set(false)
        if (stopping.get()) finishTeardown()
    }

    private fun finishTeardown() {
        if (!cleaned.compareAndSet(false, true)) return
        runCatching { runtime.cancel() }
        runCatching { destination?.close() }
        runCatching { capability.close() }
        runCatching { authority.close() }
    }

    override fun close() = requestStop(SessionFailureCode.OPERATION_CANCELLED)
    override fun toString(): String = "Slice4bComposition(open=${!stopping.get()}, [redacted])"

    companion object {
        private const val CHUNK_BYTES = 65_536

        /**
         * The only construction path, deliberately compiled only into tests.
         * Failure spends the real authority and closes the entire claimed chain.
         */
        fun claim(
            pairing: SecurePairingRunResult.Authenticated,
            transferId: TransferId,
            recipientId: RecipientId?,
            batchId: BatchId,
            direction: SessionDirection,
            descriptor: TransferFileDescriptor,
            role: Slice4bStorageRole,
            store: TransferSnapshotStore,
            observer: SingleFileObserver,
            clock: MonotonicClock,
            onControl: (SecureControlRecord) -> Unit,
            onOutboundType: (FrameType) -> Unit = {},
            frameFault: Slice4bFrameFault = Slice4bFrameFault.NONE,
            scheduler: DeadlineScheduler = SharedDeadlineScheduler,
        ): Slice4bClaim {
            val authority = pairing.authority
            val socket = Slice4bOwnedSocket(pairing.secureSocket)
            var capability: LanPayloadKeySchedule? = null
            var mux: LanMultiplexedRecordChannel? = null
            fun refused(reason: Slice4bRefusal): Slice4bClaim.Refused {
                runCatching { mux?.close() }
                runCatching { capability?.close() }
                runCatching { authority.close() }
                runCatching { socket.close() }
                return Slice4bClaim.Refused(reason)
            }
            try {
                if (recipientId != null || descriptor.expectedSha256 == null || descriptor.isFolderArchive ||
                    descriptor.protocolVersion != ProtocolVersion.CURRENT || descriptor.chunkSize.value != CHUNK_BYTES ||
                    (direction == SessionDirection.OUTBOUND && role !is Slice4bStorageRole.Sender) ||
                    (direction == SessionDirection.INBOUND && role !is Slice4bStorageRole.Receiver)
                ) return refused(Slice4bRefusal.UNSUPPORTED_PROFILE)

                val claimed = authority.claim() ?: return refused(Slice4bRefusal.AUTHORITY_UNAVAILABLE)
                val keys = claimed.payload ?: return refused(Slice4bRefusal.AUTHORITY_UNAVAILABLE)
                capability = keys
                val now = clock.nowMillis()
                if (now < 0L || now >= claimed.expiresAtElapsedMillis) return refused(Slice4bRefusal.SESSION_EXPIRED)
                if (claimed.recordLayer.sessionId != keys.sessionId ||
                    keys.expiryElapsedMillis != claimed.expiresAtElapsedMillis
                ) return refused(Slice4bRefusal.AUTHORITY_UNAVAILABLE)
                // The secure session id comes from the claimed capability, not
                // from a caller-supplied identifier or a second authority.
                val command = TransferCommand.Enqueue(keys.sessionId, transferId, recipientId, batchId, direction, descriptor)
                val payloadLayer = keys.claimRecordLayer() ?: return refused(Slice4bRefusal.AUTHORITY_UNAVAILABLE)
                val channel = LanMultiplexedRecordChannel(
                    socket = socket, controlLayer = claimed.recordLayer, payloadLayer = payloadLayer,
                    role = keys.localRole, clock = clock, expiresAtElapsedMillis = claimed.expiresAtElapsedMillis,
                )
                mux = channel
                val lease = Slice4bLease(authority, channel, clock, claimed.expiresAtElapsedMillis)
                val source = (role as? Slice4bStorageRole.Sender)?.let {
                    Slice4bSourcePort(it.source, it.fingerprint, descriptor.totalBytes, lease)
                }
                val destination = (role as? Slice4bStorageRole.Receiver)?.let {
                    // The descriptor is declared in another Gradle module, so
                    // its nullable public property cannot be smart-cast here.
                    Slice4bDestinationPort(command.transferId, descriptor.totalBytes, requireNotNull(descriptor.expectedSha256), it.destination, lease)
                }
                val storage = Slice4bSnapshotPort(store, destination, lease)
                val transport = object : SingleFileTransport {
                    override fun send(frame: TransferFrame): PortResult<Unit> {
                        if (!lease.live()) return PortResult.Cancelled
                        // Tests observe only the type, never the frame or its
                        // bytes. Fixed faults exercise CRC and delivery identity
                        // rejection after real authenticated record I/O.
                        try { onOutboundType(frame.type) } catch (_: Exception) { return PortResult.Indeterminate }
                        val outbound = if (frame.type == FrameType.DATA_CHUNK) {
                            when (frameFault) {
                                Slice4bFrameFault.CORRUPT_DATA_CHUNK -> {
                                    if (frame.payload.isNotEmpty()) frame.payload[0] = (frame.payload[0].toInt() xor 1).toByte()
                                    frame
                                }
                                Slice4bFrameFault.WRONG_TRANSFER -> frame.copy(transferId = TransferId("wrong-transfer"))
                                Slice4bFrameFault.WRONG_RECIPIENT -> frame.copy(recipientId = RecipientId("wrong-recipient"))
                                Slice4bFrameFault.NONE -> frame
                            }
                        } else frame
                        if (!lease.live()) return PortResult.Cancelled
                        val result = channel.sendPayloadFrame(outbound)
                        if (!lease.live()) return PortResult.Indeterminate
                        // A failed write may have sent part or all of the record.
                        return if (result is LanMultiplexedSend.Sent) PortResult.Success(Unit) else PortResult.Indeterminate
                    }
                }
                val runtimeRole = if (source != null) SingleFileRole.Sender(source)
                else SingleFileRole.Receiver(requireNotNull(destination))
                val guardedObserver = object : SingleFileObserver {
                    override fun notify(state: TransferState, snapshotVersion: Long): PortResult<Unit> =
                        guarded { observer.notify(state, snapshotVersion) }
                    override fun schedule(): PortResult<Unit> = guarded { observer.schedule() }
                    private fun guarded(action: () -> PortResult<Unit>): PortResult<Unit> {
                        if (!lease.live()) return PortResult.Cancelled
                        val result = try { action() } catch (_: Exception) { return PortResult.Indeterminate }
                        return if (lease.live()) result else PortResult.Indeterminate
                    }
                }
                val runtime = SingleFileRuntime(command, runtimeRole, storage, transport, guardedObserver)
                val deadline = MonotonicSocketDeadline(
                    label = "slice4b-authenticated-lifetime", socket = socket,
                    budgetMillis = claimed.expiresAtElapsedMillis - now, monotonicMillis = clock::nowMillis,
                    scheduler = scheduler,
                )
                val owner = Slice4bComposition(authority, keys, socket, channel, lease, source, destination, runtime, deadline, onControl)
                deadline.arm { owner.requestStop(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED) }
                if (!owner.isOpen()) return Slice4bClaim.Refused(Slice4bRefusal.SESSION_EXPIRED)
                return Slice4bClaim.Ready(owner)
            } catch (_: Exception) {
                return refused(Slice4bRefusal.INTERNAL_FAILURE)
            }
        }
    }
}
