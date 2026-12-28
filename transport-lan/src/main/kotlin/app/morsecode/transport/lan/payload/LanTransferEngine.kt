package app.morsecode.transport.lan.payload

import app.morsecode.core.model.SessionDirection
import app.morsecode.core.model.TransferState
import app.morsecode.core.storage.transfer.AppPrivatePartialStore
import app.morsecode.core.storage.transfer.DestinationPublisher
import app.morsecode.core.storage.transfer.DestinationStrategy
import app.morsecode.core.storage.transfer.PartialIdentity
import app.morsecode.core.storage.transfer.PublicationOutcome
import app.morsecode.core.storage.transfer.SourceFingerprint
import app.morsecode.core.storage.transfer.SourceReadResult
import app.morsecode.core.storage.transfer.TransferSource
import app.morsecode.core.storage.transfer.TransferStorageError
import app.morsecode.core.storage.transfer.TypedSourceOpen
import app.morsecode.core.storage.transfer.TypedSourceReader
import app.morsecode.core.transfer.identity.BatchId
import app.morsecode.core.transfer.identity.ChunkSize
import app.morsecode.core.transfer.identity.FileId
import app.morsecode.core.transfer.identity.RecipientId
import app.morsecode.core.transfer.identity.ProtocolVersion
import app.morsecode.core.transfer.identity.RelativeTransferPath
import app.morsecode.core.transfer.identity.SessionId
import app.morsecode.core.transfer.identity.TransferId
import app.morsecode.core.transfer.integrity.Sha256Accumulator
import app.morsecode.core.transfer.integrity.Sha256Digest
import app.morsecode.core.transfer.model.TransferFileDescriptor
import app.morsecode.core.transfer.model.TransferSnapshot
import app.morsecode.core.transfer.persistence.StoreReadResult
import app.morsecode.core.transfer.persistence.TransferSnapshotStore
import app.morsecode.core.transfer.protocol.FramePayload
import app.morsecode.core.transfer.protocol.FramePayloads
import app.morsecode.core.transfer.protocol.PayloadResult
import app.morsecode.core.transfer.protocol.TransferFrame
import app.morsecode.core.transfer.runtime.PortResult
import app.morsecode.core.transfer.runtime.SingleFileObserver
import app.morsecode.core.transfer.runtime.SingleFileResult
import app.morsecode.core.transfer.runtime.SingleFileRole
import app.morsecode.core.transfer.runtime.SingleFileRuntime
import app.morsecode.core.transfer.runtime.SingleFileTransport
import app.morsecode.core.transfer.command.TransferCommand
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.core.transfer.session.PairableControlSession
import app.morsecode.transport.lan.TransferSurrenderingSession
import app.morsecode.core.transfer.session.SecureControlRecord
import app.morsecode.core.transfer.session.PayloadTransferGate
import app.morsecode.core.transfer.session.PayloadTransferDecision
import app.morsecode.core.transfer.session.PayloadAuthority
import app.morsecode.core.transfer.session.SecureRecordType
import app.morsecode.core.transfer.session.SecureSessionLimits
import app.morsecode.transport.lan.security.AuthenticatedControlAuthority
import app.morsecode.transport.lan.security.DeadlineScheduler
import app.morsecode.transport.lan.security.LanMultiplexedReceive
import app.morsecode.transport.lan.security.LanMultiplexedRecordChannel
import app.morsecode.transport.lan.security.LanMultiplexedSend
import app.morsecode.transport.lan.security.MonotonicSocketDeadline
import app.morsecode.transport.lan.security.MultiplexedRecordWire
import app.morsecode.transport.lan.security.TransferSessionDeadline
import app.morsecode.transport.lan.security.SecureLanControlChannel
import app.morsecode.transport.lan.security.SharedDeadlineScheduler
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/*
 * The production LAN transfer engine. One authenticated control authority is
 * claimed exactly once by [LanTransferEngine.attach]; the payload key schedule
 * it carries becomes the only payload capability, and the claimed record layer
 * becomes the control half of one multiplexed channel over the same socket.
 * Nothing here manufactures authority: without a live claim there is no
 * session, no runtime and no frame path.
 *
 * Threading: the session owns one worker thread. Every runtime call, snapshot
 * store call and storage call runs on it; the public suspend API only posts
 * commands to a bounded queue. The worker is the sole socket reader (through
 * the multiplexer's receiveNext) and drives outbound chunks between receives,
 * so one outbound and one inbound delivery stream at a time while both
 * directions progress. Listener callbacks run on the worker thread and must
 * be fast and non-blocking.
 */

/** Why a command was refused. Refusals never mutate a delivery. */
public enum class LanTransferRefusal {
    SESSION_CLOSED,
    QUEUE_FULL,
    UNKNOWN_TRANSFER,
    SOURCE_CHANGED,
    UNSUPPORTED_PROFILE,
    INVALID_STATE,
}

/** The outcome of one engine command. */
public sealed interface LanTransferCommandResult {
    public data object Done : LanTransferCommandResult
    public data class Refused(public val code: LanTransferRefusal) : LanTransferCommandResult
}

/**
 * Everything needed to offer one outbound file. [expectedSha256] is the
 * whole-file digest the descriptor advertises (see [lanSha256OfSource]);
 * [storedFingerprint] is the source fingerprint captured when the file was
 * picked, revalidated on every open and again before any resume seek.
 */
public class LanOutboundSpec(
    public val transferId: TransferId,
    public val batchId: BatchId,
    public val fileId: FileId,
    public val displayName: String,
    public val relativePath: RelativeTransferPath,
    public val mimeType: String,
    public val lastModifiedEpochMillis: Long?,
    public val totalBytes: Long,
    public val expectedSha256: Sha256Digest,
    public val source: TransferSource,
    public val storedFingerprint: SourceFingerprint,
    /**
     * The broadcast recipient this leg belongs to, when it is one leg of a 1-to-N batch.
     * Stamped into the snapshot at enqueue so the durable store persists the isolation: a restored leg
     * keeps its recipient grouping without any key or authority being restored. Null for a
     * plain one-to-one send. The engine trusts this value only as a label -- authorization
     * still comes exclusively from this session's own payload authority.
     */
    public val recipientId: RecipientId? = null,
) {
    override fun toString(): String = "LanOutboundSpec([redacted])"
}

/** Reads a whole source once and returns its SHA-256, or null when it cannot be read fully. */
public fun lanSha256OfSource(source: TransferSource): Sha256Digest? {
    val opened = try { TypedSourceReader.openAt(source, 0L) } catch (_: Exception) { return null }
    val reader = (opened as? TypedSourceOpen.Opened)?.reader ?: return null
    val accumulator = Sha256Accumulator()
    val buffer = ByteArray(64 * 1024)
    try {
        while (true) {
            when (val result = reader.read(buffer, 0, buffer.size)) {
                is SourceReadResult.Data -> accumulator.update(buffer, 0, result.count)
                SourceReadResult.EndOfSource -> return accumulator.digest()
                is SourceReadResult.Failure -> return null
            }
        }
    } catch (_: Exception) {
        return null
    } finally {
        runCatching { reader.close() }
    }
}

/**
 * Adapts the one socket deadline to the surface the transfer session arms. The deadline fires
 * its abortive socket close itself; the session only ever arms it and completes it.
 */
private class SocketTransferDeadline(
    private val delegate: MonotonicSocketDeadline,
) : TransferSessionDeadline {
    override fun arm(onExpiry: () -> Unit) {
        delegate.arm(onExpiry)
    }

    override fun complete() {
        delegate.complete()
    }
}

/** Makes the deadline and multiplexer share one physical close of the authenticated socket. */
internal class LanOwnedSocket(private val delegate: Socket) : Socket() {
    private val closedOnce = AtomicBoolean(false)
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
        runCatching { delegate.close() }
    }
}

/**
 * Claims authenticated sessions and runs transfer engines over them. The
 * engine is transport-facing only: which peer, which files and which pairing
 * produced the authority are the caller's facts, carried into specs.
 *
 * [listener] receives every observer notification snapshot on the session
 * worker thread; it must be fast, non-blocking and must not call back into
 * the session synchronously.
 */
/**
 * The production [PayloadAuthority]: minted only here, at engine attach, from the materials
 * of a claimed authenticated channel -- never from a negotiated session alone.
 *
 * [attemptId] is the claimed session's own attempt id, so the gate's binding check compares
 * the token against the session presented at attach: presenting any other session (a stale
 * one, a peer's, a fabricated one) is refused even with a genuine token in hand. Liveness is
 * the underlying authority's own verdict, re-read on every gate check.
 */
internal class EnginePayloadAuthority(
    override val attemptId: SessionId,
    override val expiresAtElapsedMillis: Long,
    private val live: () -> Boolean,
) : PayloadAuthority {
    override fun isLive(nowElapsedMillis: Long): Boolean =
        nowElapsedMillis >= 0L && nowElapsedMillis < expiresAtElapsedMillis && live()

    override fun toString(): String = "EnginePayloadAuthority(attempt=[redacted], live=${live()})"
}

internal class LanTransferEngine(
    private val store: TransferSnapshotStore,
    private val partialStore: AppPrivatePartialStore,
    private val receivedDir: File,
    private val clock: MonotonicClock,
    private val scheduler: DeadlineScheduler = SharedDeadlineScheduler,
    private val listener: (TransferSnapshot) -> Unit = {},
) {
    /**
     * Claims [authority] once and starts a transfer session over [socket].
     * Any refusal spends the authority and closes the socket: the caller must
     * treat a null result as "this authenticated session carries no payload",
     * never retry the same authority.
     */
    fun attach(
        authority: AuthenticatedControlAuthority,
        socket: Socket,
        onControl: (SecureControlRecord) -> Unit,
    ): LanTransferSession? {
        val ownedSocket = LanOwnedSocket(socket)
        var capability: LanPayloadKeySchedule? = null
        var mux: LanMultiplexedRecordChannel? = null
        fun refused(): LanTransferSession? {
            runCatching { mux?.close() }
            runCatching { capability?.close() }
            runCatching { authority.close() }
            runCatching { ownedSocket.close() }
            return null
        }
        try {
            val claimed = authority.claim() ?: return refused()
            val keys = claimed.payload ?: return refused()
            capability = keys
            val now = clock.nowMillis()
            if (now < 0L || now >= claimed.expiresAtElapsedMillis) return refused()
            if (claimed.recordLayer.sessionId != keys.sessionId ||
                keys.expiryElapsedMillis != claimed.expiresAtElapsedMillis
            ) return refused()
            // The payload gate, consulted with the one token this attach can mint: from the
            // claimed channel's own materials. A session object alone never suffices.
            val authorityToken = EnginePayloadAuthority(
                attemptId = claimed.controlSession.attemptId,
                expiresAtElapsedMillis = claimed.expiresAtElapsedMillis,
                live = { !authority.isClosed() },
            )
            if (PayloadTransferGate.evaluate(claimed.controlSession, authorityToken, now) !is
                PayloadTransferDecision.Authorized
            ) return refused()
            val payloadLayer = keys.claimRecordLayer() ?: return refused()
            val channel = LanMultiplexedRecordChannel(
                socket = ownedSocket, controlLayer = claimed.recordLayer, payloadLayer = payloadLayer,
                role = keys.localRole, clock = clock, expiresAtElapsedMillis = claimed.expiresAtElapsedMillis,
            )
            mux = channel
            val lease = LanTransferLease({ authority.isClosed() }, channel, clock, claimed.expiresAtElapsedMillis)
            val session = LanTransferSession(
                authority = authority, capability = keys, mux = channel,
                lease = lease,
                deadline = SocketTransferDeadline(
                    MonotonicSocketDeadline(
                        label = "lan-transfer-authenticated-lifetime", socket = ownedSocket,
                        budgetMillis = claimed.expiresAtElapsedMillis - now,
                        monotonicMillis = clock::nowMillis, scheduler = scheduler,
                    ),
                ),
                closeWire = { ownedSocket.close() },
                clock = clock,
                store = store, partialStore = partialStore, receivedDir = receivedDir,
                logicalSessionId = keys.sessionId, expiresAtElapsedMillis = claimed.expiresAtElapsedMillis,
                onControl = onControl, listener = listener,
            )
            session.startDeadline()
            if (!session.isOpen()) {
                session.close()
                return null
            }
            session.startWorker()
            return session
        } catch (_: Exception) {
            return refused()
        }
    }

    /**
     * Starts a transfer session over inputs surrendered by an installed
     * control channel (the production pairing path, where the authority was
     * already claimed inside the provider). The surrender is single-use: any
     * refusal here destroys the inputs rather than returning them, because a
     * half-started multiplexer must never be handed back to control-only use.
     */
    fun attachSurrendered(
        inputs: SecureLanControlChannel.SurrenderedTransferInputs,
        onControl: (SecureControlRecord) -> Unit,
    ): LanTransferSession? {
        val ownedSocket = LanOwnedSocket(inputs.socket)
        val keys = inputs.payloadKeys
        var mux: LanMultiplexedRecordChannel? = null
        fun refused(): LanTransferSession? {
            runCatching { mux?.close() }
            runCatching { inputs.payloadLayer.close() }
            runCatching { keys.close() }
            runCatching { inputs.recordLayer.close() }
            runCatching { ownedSocket.close() }
            return null
        }
        try {
            val now = clock.nowMillis()
            if (now < 0L || now >= inputs.expiresAtElapsedMillis) return refused()
            if (inputs.recordLayer.sessionId != keys.sessionId ||
                keys.expiryElapsedMillis != inputs.expiresAtElapsedMillis
            ) return refused()
            // Same gate, same rule: the surrendered materials must present a live authority
            // bound to the exact session they were installed for.
            val authorityToken = EnginePayloadAuthority(
                attemptId = inputs.controlSession.attemptId,
                expiresAtElapsedMillis = inputs.expiresAtElapsedMillis,
                live = { inputs.payloadLayer.isOpen() && !keys.isClosed() },
            )
            if (PayloadTransferGate.evaluate(inputs.controlSession, authorityToken, now) !is
                PayloadTransferDecision.Authorized
            ) return refused()
            val channel = LanMultiplexedRecordChannel(
                socket = ownedSocket, controlLayer = inputs.recordLayer, payloadLayer = inputs.payloadLayer,
                role = keys.localRole, clock = clock, expiresAtElapsedMillis = inputs.expiresAtElapsedMillis,
            )
            mux = channel
            val lease = LanTransferLease({ false }, channel, clock, inputs.expiresAtElapsedMillis)
            val session = LanTransferSession(
                authority = null, capability = keys, mux = channel,
                lease = lease,
                deadline = SocketTransferDeadline(
                    MonotonicSocketDeadline(
                        label = "lan-transfer-authenticated-lifetime", socket = ownedSocket,
                        budgetMillis = inputs.expiresAtElapsedMillis - now,
                        monotonicMillis = clock::nowMillis, scheduler = scheduler,
                    ),
                ),
                closeWire = { ownedSocket.close() },
                clock = clock,
                store = store, partialStore = partialStore, receivedDir = receivedDir,
                logicalSessionId = keys.sessionId, expiresAtElapsedMillis = inputs.expiresAtElapsedMillis,
                onControl = onControl, listener = listener,
            )
            session.startDeadline()
            if (!session.isOpen()) {
                session.close()
                return null
            }
            session.startWorker()
            return session
        } catch (_: Exception) {
            return refused()
        }
    }
}

/**
 * Everything a caller must supply to run transfers over a paired LAN
 * session. The store is the durable snapshot store, [partialStore] stages
 * inbound partials app-privately, and [receivedDir] is where verified
 * inbound files are published. [listener] receives every observer snapshot
 * on the session worker thread and must be fast and non-blocking.
 */
public class LanTransferSessionConfig(
    public val store: TransferSnapshotStore,
    public val partialStore: AppPrivatePartialStore,
    public val receivedDir: File,
    public val clock: MonotonicClock,
    public val onControl: (SecureControlRecord) -> Unit = {},
    public val listener: (TransferSnapshot) -> Unit = {},
) {
    override fun toString(): String = "LanTransferSessionConfig([redacted])"
}

/**
 * Opens the transfer session for one paired control session.
 *
 * Succeeds only when [session] is a LAN control session whose pairing
 * completed and whose payload capability has not been surrendered yet: the
 * surrender moves the socket, the control record layer and the claimed
 * payload layer into the engine atomically, and afterwards this session's
 * control-only record API refuses every call. Returns null for any other
 * session, an unpaired session, or an already-surrendered one. A null here
 * never partially consumes the session -- refusal before surrender leaves
 * the control channel live; refusal after surrender destroys the inputs.
 */
public fun openLanTransferSession(
    session: PairableControlSession,
    config: LanTransferSessionConfig,
): LanTransferSession? {
    val surrendering = session as? TransferSurrenderingSession ?: return null
    val inputs = surrendering.surrenderTransferInputs() ?: return null
    val engine = LanTransferEngine(
        store = config.store,
        partialStore = config.partialStore,
        receivedDir = config.receivedDir,
        clock = config.clock,
        listener = config.listener,
    )
    return engine.attachSurrendered(inputs, config.onControl)
}

/**
 * One claimed authenticated session running any number of queued deliveries
 * (one outbound and one inbound streaming at a time). All mutating calls are
 * suspending posts to the session worker; [snapshot] reads are lock-free
 * snapshots of the last observer-reported state.
 */
public class LanTransferSession internal constructor(
    private val authority: AuthenticatedControlAuthority?,
    private val capability: LanPayloadKeySchedule,
    private val mux: MultiplexedRecordWire,
    private val lease: LanTransferLease,
    /**
     * The authenticated-lifetime deadline for this session's wire, already constructed by the
     * engine that attached the session (socket deadline on LAN, pipe deadline on Nearby). The
     * session arms it in [startDeadline] and completes it on every stop path; expiry closes the
     * underlying transport, which releases the worker's blocked read.
     */
    private val deadline: TransferSessionDeadline,
    /**
     * The last physical close of the wire, shared with the deadline and the multiplexer. Called
     * once at teardown, after the layers and capability are destroyed; every close underneath it
     * is idempotent.
     */
    private val closeWire: () -> Unit,
    private val clock: MonotonicClock,
    private val store: TransferSnapshotStore,
    private val partialStore: AppPrivatePartialStore,
    private val receivedDir: File,
    private val logicalSessionId: SessionId,
    private val expiresAtElapsedMillis: Long,
    private val onControl: (SecureControlRecord) -> Unit,
    private val listener: (TransferSnapshot) -> Unit,
) : AutoCloseable {

    private sealed interface SessionCommand {
        val deferred: CompletableDeferred<LanTransferCommandResult>
        class EnqueueOutbound(val spec: LanOutboundSpec, override val deferred: CompletableDeferred<LanTransferCommandResult>) : SessionCommand
        class Pause(val transferId: TransferId, override val deferred: CompletableDeferred<LanTransferCommandResult>) : SessionCommand
        class Resume(val transferId: TransferId, override val deferred: CompletableDeferred<LanTransferCommandResult>) : SessionCommand
        class Cancel(val transferId: TransferId, val reason: String, override val deferred: CompletableDeferred<LanTransferCommandResult>) : SessionCommand
        class Retry(val transferId: TransferId, override val deferred: CompletableDeferred<LanTransferCommandResult>) : SessionCommand
    }

    private class Delivery(
        val transferId: TransferId,
        val direction: SessionDirection,
        val sequence: Long,
    ) {
        @Volatile var runtime: SingleFileRuntime? = null
        @Volatile var sourcePort: LanTransferSourcePort? = null
        @Volatile var destinationPort: LanTransferDestinationPort? = null
        @Volatile var lastSnapshot: TransferSnapshot? = null

        /**
         * True between this engine beginning an inbound negotiation and the
         * peer's HANDSHAKE being fed. While true a NEGOTIATING receiver is
         * waiting for that handshake; when false and the receiver is
         * NEGOTIATING (reached via the peer's RESUME), the engine drives the
         * accept itself.
         */
        @Volatile var awaitingHandshake: Boolean = false
        val cleaned: AtomicBoolean = AtomicBoolean(false)
        fun state(): TransferState? = lastSnapshot?.state
        fun isActive(): Boolean = !cleaned.get() && state() in ACTIVE_STATES
        companion object {
            val ACTIVE_STATES: Set<TransferState> = setOf(
                TransferState.NEGOTIATING, TransferState.SENDING,
                TransferState.RECEIVING, TransferState.VERIFYING,
            )
        }
    }

    private val stopping = AtomicBoolean(false)
    private val tornDown = AtomicBoolean(false)
    private val commands = LinkedBlockingQueue<SessionCommand>(COMMAND_QUEUE_CAPACITY)
    private val deliveries = ConcurrentHashMap<TransferId, Delivery>()
    private val pendingHandshakes = LinkedHashMap<TransferId, TransferFrame>()
    private val pendingMetadata = LinkedHashMap<TransferId, TransferFrame>()
    private val pendingResumeIds = LinkedHashSet<TransferId>()
    private val pendingPauseIds = LinkedHashSet<TransferId>()
    private val sequence = AtomicLong(0L)
    @Volatile private var peerDone: Boolean = false
    @Volatile private var worker: Thread? = null

    /**
     * Why the worker loop ended, as a stable code (a session-failure id or a
     * site name -- never exception text, which can carry peer-controlled
     * bytes). First cause wins. Diagnostics and tests read this; the wire
     * never sees it.
     */
    @Volatile
    internal var exitReason: String? = null
        private set

    private fun noteExit(reason: String) {
        if (exitReason == null) exitReason = reason
    }

    /** Diagnostics only: why the multiplexer ended, if it has. Never sent on the wire. */
    internal val muxTerminalCode: String? get() = mux.terminalCodeForDiagnostics()

    /** Diagnostics only: which record part the reader was last assembling. */
    internal val muxReadStage: String get() = mux.diagnosticReadStage()

    internal fun startDeadline() {
        deadline.arm { requestStop() }
    }

    internal fun startWorker() {
        val thread = Thread({ runLoop() }, "lan-transfer-session")
        thread.isDaemon = true
        worker = thread
        thread.start()
    }

    public fun isOpen(): Boolean = !stopping.get() && lease.live()

    public fun snapshot(transferId: TransferId): TransferSnapshot? {
        val delivery = deliveries[transferId] ?: return null
        return delivery.lastSnapshot ?: delivery.runtime?.snapshot()
    }

    public fun snapshots(): List<TransferSnapshot> =
        deliveries.values.mapNotNull { it.lastSnapshot ?: it.runtime?.snapshot() }

    public suspend fun enqueueOutbound(spec: LanOutboundSpec): LanTransferCommandResult =
        submit { SessionCommand.EnqueueOutbound(spec, it) }

    public suspend fun pause(transferId: TransferId): LanTransferCommandResult =
        submit { SessionCommand.Pause(transferId, it) }

    public suspend fun resume(transferId: TransferId): LanTransferCommandResult =
        submit { SessionCommand.Resume(transferId, it) }

    public suspend fun cancel(transferId: TransferId, reason: String = ""): LanTransferCommandResult =
        submit { SessionCommand.Cancel(transferId, reason, it) }

    public suspend fun retry(transferId: TransferId): LanTransferCommandResult =
        submit { SessionCommand.Retry(transferId, it) }

    private suspend fun submit(
        build: (CompletableDeferred<LanTransferCommandResult>) -> SessionCommand,
    ): LanTransferCommandResult {
        if (stopping.get() || tornDown.get()) {
            return LanTransferCommandResult.Refused(LanTransferRefusal.SESSION_CLOSED)
        }
        val deferred = CompletableDeferred<LanTransferCommandResult>()
        val command = build(deferred)
        if (!commands.offer(command)) {
            return LanTransferCommandResult.Refused(LanTransferRefusal.QUEUE_FULL)
        }
        if (tornDown.get() && commands.remove(command)) {
            return LanTransferCommandResult.Refused(LanTransferRefusal.SESSION_CLOSED)
        }
        return deferred.await()
    }

    override fun close() = requestStop()

    private fun requestStop() {
        if (stopping.compareAndSet(false, true)) {
            noteExit("stop_requested")
            runCatching { deadline.complete() }
            runCatching { mux.close() }
        }
    }

    // --- session worker ----------------------------------------------------

    private fun runLoop() {
        try {
            while (!stopping.get()) {
                drainCommands()
                processPendingResumes()
                processPendingPauses()
                tryStartPendingInbound()
                driveOutbound()
                cleanupTerminals()
                if (stopping.get()) break
                if (peerDone && deliveries.values.none { it.isActive() } &&
                    deliveries.values.none { it.state() == TransferState.QUEUED }
                ) {
                    noteExit("peer_session_complete")
                    break
                }
                val now = clock.nowMillis()
                if (!lease.live()) {
                    noteExit("lease_expired")
                    break
                }
                // The deadline bounds the IDLE wait: submissions drain at
                // least this often while the peer is silent. Once a record's
                // first byte lands the multiplexer re-anchors its budget to
                // that byte, so a record arriving just inside the window
                // still assembles fully. (Waking the read through the mux's
                // cancellation hook would race arriving records: cancellation
                // inside a record is terminal by design.)
                val readDeadline = minOf(
                    now + SecureSessionLimits.CONTROL_RECORD_IO_TIMEOUT_MILLIS,
                    expiresAtElapsedMillis,
                )
                when (val received = mux.receiveNext(readDeadline)) {
                    is LanMultiplexedReceive.Payload -> {
                        try {
                            dispatchPayload(received.frame)
                        } catch (failure: Exception) {
                            noteExit("dispatch_" + failure.javaClass.simpleName)
                            break
                        } finally {
                            received.frame.payload.fill(0)
                        }
                    }
                    is LanMultiplexedReceive.Control -> {
                        val type = received.record.type
                        try {
                            onControl(received.record)
                        } catch (failure: Exception) {
                            received.record.clearSensitive()
                            noteExit("control_" + failure.javaClass.simpleName)
                            break
                        }
                        received.record.clearSensitive()
                        if (type == SecureRecordType.SESSION_CLOSE) {
                            noteExit("session_close_record")
                            break
                        }
                    }
                    is LanMultiplexedReceive.TimedOut -> if (!received.streamUsable) {
                        noteExit("timed_out_unusable")
                        break
                    }
                    is LanMultiplexedReceive.Refused -> {
                        noteExit("refused_" + received.failure.code.id)
                        break
                    }
                    // A usable cancellation is the command wakeup: loop back and
                    // drain the queue. An unusable one means a record was cut in
                    // half, which no resynchronisation can repair.
                    is LanMultiplexedReceive.Cancelled -> if (!received.streamUsable) {
                        noteExit("cancelled_unusable")
                        break
                    }
                }
            }
        } catch (failure: Exception) {
            noteExit("loop_" + failure.javaClass.simpleName)
            // Fail closed: whatever went wrong, teardown below folds every
            // delivery back to its durable confirmed frontier.
        } finally {
            stopping.set(true)
            teardown()
        }
    }

    private fun teardown() {
        if (!tornDown.compareAndSet(false, true)) return
        // Refuse everything still queued exactly once.
        while (true) {
            val pending = commands.poll() ?: break
            pending.deferred.complete(LanTransferCommandResult.Refused(LanTransferRefusal.SESSION_CLOSED))
        }
        for (delivery in deliveries.values) {
            if (delivery.cleaned.get()) continue
            val runtime = delivery.runtime
            if (runtime != null) {
                val state = delivery.state()
                if (state == TransferState.NEGOTIATING || state == TransferState.SENDING ||
                    state == TransferState.RECEIVING || state == TransferState.VERIFYING
                ) {
                    runCatching { runtime.transportLost() }
                }
                runCatching { runtime.cancel() }
                delivery.lastSnapshot = runtime.snapshot() ?: delivery.lastSnapshot
            }
            runCatching { delivery.destinationPort?.close() }
            runCatching { delivery.sourcePort?.close() }
            delivery.cleaned.set(true)
        }
        runCatching { deadline.complete() }
        runCatching { capability.close() }
        runCatching { authority?.close() }
        runCatching { closeWire() }
    }

    private fun drainCommands() {
        var budget = 32
        while (budget-- > 0 && !stopping.get()) {
            val command = commands.poll() ?: return
            execute(command)
        }
    }

    private fun execute(command: SessionCommand) {
        val result = try {
            when (command) {
                is SessionCommand.EnqueueOutbound -> executeEnqueueOutbound(command.spec)
                is SessionCommand.Pause -> executePause(command.transferId)
                is SessionCommand.Resume -> executeResume(command.transferId)
                is SessionCommand.Cancel -> executeCancel(command.transferId, command.reason)
                is SessionCommand.Retry -> executeRetry(command.transferId)
            }
        } catch (_: Exception) {
            LanTransferCommandResult.Refused(LanTransferRefusal.INVALID_STATE)
        }
        command.deferred.complete(result)
    }

    private fun refused(code: LanTransferRefusal): LanTransferCommandResult =
        LanTransferCommandResult.Refused(code)

    private fun executeEnqueueOutbound(spec: LanOutboundSpec): LanTransferCommandResult {
        if (peerDone) return refused(LanTransferRefusal.SESSION_CLOSED)
        val existing = deliveries[spec.transferId]
        if (existing != null && !existing.cleaned.get()) return refused(LanTransferRefusal.INVALID_STATE)
        if (spec.totalBytes < 0L || spec.source.sizeBytes != spec.totalBytes) {
            return refused(LanTransferRefusal.SOURCE_CHANGED)
        }
        val candidate = TransferFileDescriptor(
            fileId = spec.fileId, displayName = spec.displayName, relativePath = spec.relativePath,
            mimeType = spec.mimeType, totalBytes = spec.totalBytes,
            lastModifiedEpochMillis = spec.lastModifiedEpochMillis, isFolderArchive = false,
            expectedSha256 = spec.expectedSha256, chunkSize = ChunkSize.DEFAULT,
            protocolVersion = ProtocolVersion.CURRENT,
        )
        val loaded = try { store.loadTransfer(spec.transferId) } catch (_: Exception) { null }
        val persisted = (loaded as? StoreReadResult.Found)?.value
        if (persisted != null && persisted.descriptor != candidate) {
            return refused(LanTransferRefusal.SOURCE_CHANGED)
        }
        val delivery = Delivery(spec.transferId, SessionDirection.OUTBOUND, sequence.getAndIncrement())
        val sourcePort = LanTransferSourcePort(
            spec.source, spec.storedFingerprint, spec.totalBytes, spec.expectedSha256, lease,
        )
        // Sender always travels with its metadata: a fresh receiver builds
        // its delivery from the authenticated FILE_METADATA that follows the
        // HANDSHAKE on the same ordered stream.
        val runtime = buildRuntime(
            delivery = delivery,
            command = if (persisted != null) {
                TransferCommand.Enqueue(
                    persisted.sessionId, spec.transferId, persisted.recipientId,
                    persisted.batchId, SessionDirection.OUTBOUND, persisted.descriptor,
                )
            } else {
                TransferCommand.Enqueue(
                    logicalSessionId, spec.transferId, spec.recipientId,
                    spec.batchId, SessionDirection.OUTBOUND, candidate,
                )
            },
            role = SingleFileRole.Sender(sourcePort),
            metadataWithHandshake = true,
            destinationPort = null,
        )
        delivery.runtime = runtime
        delivery.sourcePort = sourcePort
        deliveries[spec.transferId] = delivery
        val result = if (persisted != null) runtime.adopt(persisted) else runtime.prepare()
        if (result is SingleFileResult.Halted || result is SingleFileResult.Refused) {
            deliveries.remove(spec.transferId)
            cleanupDelivery(delivery)
            return refused(LanTransferRefusal.INVALID_STATE)
        }
        afterRuntime(delivery, result)
        return LanTransferCommandResult.Done
    }

    private fun executePause(transferId: TransferId): LanTransferCommandResult {
        val delivery = activeDelivery(transferId) ?: return refused(LanTransferRefusal.UNKNOWN_TRANSFER)
        // Pausing a sender mid-chunk would strand its confirmed offset behind
        // the receiver's (the in-flight chunk is checkpointed before the PAUSE
        // frame is read), and the later RESUME would arrive regressed. Park
        // the pause until the in-flight ACK lands, then pause quiescent:
        // driveOutbound sends nothing while a pause is parked.
        if (isMidFlightOutbound(delivery)) {
            pendingPauseIds += transferId
            return LanTransferCommandResult.Done
        }
        return performPause(delivery)
    }

    private fun performPause(delivery: Delivery): LanTransferCommandResult {
        val result = delivery.runtime?.pause() ?: return refused(LanTransferRefusal.INVALID_STATE)
        afterRuntime(delivery, result)
        return if (result is SingleFileResult.Refused) refused(LanTransferRefusal.INVALID_STATE) else LanTransferCommandResult.Done
    }

    private fun isMidFlightOutbound(delivery: Delivery): Boolean {
        if (delivery.direction != SessionDirection.OUTBOUND) return false
        val snapshot = delivery.runtime?.snapshot() ?: return false
        return snapshot.state == TransferState.SENDING &&
            snapshot.optimisticBytes != snapshot.confirmedBytes
    }

    private fun processPendingPauses() {
        if (pendingPauseIds.isEmpty()) return
        val iterator = pendingPauseIds.iterator()
        while (iterator.hasNext()) {
            val transferId = iterator.next()
            val delivery = activeDelivery(transferId)
            if (delivery == null) {
                iterator.remove()
                continue
            }
            if (isMidFlightOutbound(delivery)) continue
            iterator.remove()
            performPause(delivery)
        }
    }

    private fun executeResume(transferId: TransferId): LanTransferCommandResult {
        val delivery = activeDelivery(transferId) ?: return refused(LanTransferRefusal.UNKNOWN_TRANSFER)
        if (delivery.direction == SessionDirection.INBOUND && inboundSlotBusyByOther(transferId)) {
            pendingResumeIds += transferId
            return LanTransferCommandResult.Done
        }
        performResume(delivery)
        return LanTransferCommandResult.Done
    }

    private fun performResume(delivery: Delivery) {
        val runtime = delivery.runtime ?: return
        val result = runtime.resume()
        if (result is SingleFileResult.Advanced) {
            // A handshake buffered while this delivery was paused is stale:
            // the resume re-agrees the offset without one.
            pendingHandshakes.remove(delivery.transferId)
            val metadata = pendingMetadata.remove(delivery.transferId)
            if (metadata != null && runtime.snapshot()?.state == TransferState.RECEIVING) {
                afterRuntime(delivery, runtime.receive(metadata), stopOnRefused = true)
            }
        }
        afterRuntime(delivery, result)
    }

    private fun executeCancel(transferId: TransferId, reason: String): LanTransferCommandResult {
        val delivery = activeDelivery(transferId) ?: return refused(LanTransferRefusal.UNKNOWN_TRANSFER)
        val runtime = delivery.runtime ?: return refused(LanTransferRefusal.INVALID_STATE)
        val result = runtime.cancelTransfer(reason)
        afterRuntime(delivery, result)
        return if (result is SingleFileResult.Refused) refused(LanTransferRefusal.INVALID_STATE) else LanTransferCommandResult.Done
    }

    private fun executeRetry(transferId: TransferId): LanTransferCommandResult {
        val delivery = activeDelivery(transferId) ?: return refused(LanTransferRefusal.UNKNOWN_TRANSFER)
        val result = delivery.runtime?.retryTransfer() ?: return refused(LanTransferRefusal.INVALID_STATE)
        afterRuntime(delivery, result)
        return if (result is SingleFileResult.Refused) refused(LanTransferRefusal.INVALID_STATE) else LanTransferCommandResult.Done
    }

    private fun activeDelivery(transferId: TransferId): Delivery? =
        deliveries[transferId]?.takeIf { !it.cleaned.get() && it.runtime != null }

    // --- driving -----------------------------------------------------------

    private fun processPendingResumes() {
        if (pendingResumeIds.isEmpty()) return
        val iterator = pendingResumeIds.iterator()
        while (iterator.hasNext()) {
            val transferId = iterator.next()
            val delivery = activeDelivery(transferId)
            if (delivery == null) {
                iterator.remove()
                continue
            }
            if (delivery.direction == SessionDirection.INBOUND && inboundSlotBusyByOther(transferId)) continue
            iterator.remove()
            performResume(delivery)
        }
    }

    private fun driveOutbound() {
        // A parked pause means the active sender is waiting for its in-flight
        // ACK: sending the next chunk now would only widen the offset gap the
        // pause is waiting to close.
        if (deliveries.values.any {
                it.direction == SessionDirection.OUTBOUND && it.isActive() &&
                    it.transferId in pendingPauseIds
            }
        ) {
            return
        }
        var guard = 0
        while (!stopping.get() && guard++ < MAX_DRIVE_PASSES) {
            val active = deliveries.values
                .filter { it.direction == SessionDirection.OUTBOUND && it.isActive() }
                .minByOrNull { it.sequence }
            if (active == null) {
                val next = deliveries.values
                    .filter { it.direction == SessionDirection.OUTBOUND && !it.cleaned.get() && it.state() == TransferState.QUEUED }
                    .minByOrNull { it.sequence }
                if (next == null) return
                val runtime = next.runtime ?: return
                afterRuntime(next, runtime.beginNegotiationNow())
                continue
            }
            val runtime = active.runtime ?: return
            val snapshot = runtime.snapshot() ?: return
            if (snapshot.state != TransferState.SENDING) return
            if (snapshot.optimisticBytes != snapshot.confirmedBytes) return
            afterRuntime(active, runtime.sendNextChunk())
        }
    }

    private fun cleanupTerminals() {
        for (delivery in deliveries.values) {
            val snapshot = delivery.runtime?.snapshot() ?: delivery.lastSnapshot
            if (snapshot?.isTerminal == true && !delivery.cleaned.get()) {
                cleanupDelivery(delivery)
            }
        }
    }

    private fun tryStartPendingInbound() {
        if (inboundSlotBusy()) return
        val candidate = deliveries.values
            .filter {
                it.direction == SessionDirection.INBOUND && !it.cleaned.get() &&
                    it.state() == TransferState.QUEUED &&
                    pendingHandshakes.containsKey(it.transferId) &&
                    pendingMetadata.containsKey(it.transferId)
            }
            .minByOrNull { it.sequence }
            ?: return
        val runtime = candidate.runtime ?: return
        candidate.awaitingHandshake = true
        val began = runtime.beginNegotiationNow()
        afterRuntime(candidate, began)
        if (began !is SingleFileResult.Advanced) {
            pendingHandshakes.remove(candidate.transferId)
            return
        }
        val handshake = pendingHandshakes.remove(candidate.transferId) ?: return
        val handshakeResult = runtime.receive(handshake)
        // The buffered handshake has been fed: this delivery is no longer
        // waiting for one. Leaving the flag set would suppress the accept
        // drive on every later resume negotiation.
        candidate.awaitingHandshake = false
        afterRuntime(candidate, handshakeResult, stopOnRefused = true)
        if (handshakeResult is SingleFileResult.Halted || handshakeResult is SingleFileResult.Refused) {
            pendingMetadata.remove(candidate.transferId)
            if (handshakeResult is SingleFileResult.Refused) requestStop()
            return
        }
        val metadata = pendingMetadata.remove(candidate.transferId) ?: return
        afterRuntime(candidate, runtime.receive(metadata), stopOnRefused = true)
    }

    private fun inboundSlotBusy(): Boolean = deliveries.values.any {
        it.direction == SessionDirection.INBOUND && it.isActive()
    }

    private fun inboundSlotBusyByOther(transferId: TransferId): Boolean = deliveries.values.any {
        it.direction == SessionDirection.INBOUND && it.transferId != transferId && it.isActive()
    }

    // --- frame dispatch ------------------------------------------------------

    private fun dispatchPayload(frame: TransferFrame) {
        val parsed = FramePayloads.parse(frame)
        val payload = (parsed as? PayloadResult.Success)?.payload
        if (payload == null) {
            requestStop()
            return
        }
        if (payload is FramePayload.SessionComplete) {
            peerDone = true
            return
        }
        val transferId = frame.transferId
        if (transferId == null) {
            // Every payload frame except SESSION_COMPLETE names its delivery;
            // a nameless one cannot be routed and stops the session.
            requestStop()
            return
        }
        when (payload) {
            is FramePayload.Handshake -> {
                val delivery = deliveries[transferId]?.takeIf { !it.cleaned.get() }
                if (delivery != null && delivery.state() == TransferState.NEGOTIATING) {
                    delivery.awaitingHandshake = false
                    feed(delivery, frame)
                } else if (deliveries.containsKey(transferId) && delivery == null) {
                    return // already terminal here
                } else {
                    if (!pendingHandshakes.containsKey(transferId) &&
                        pendingHandshakes.size >= MAX_PENDING_INBOUND
                    ) {
                        requestStop()
                        return
                    }
                    // The sender emits metadata right behind its handshake.
                    // Hold the handshake until the delivery exists, is
                    // negotiating, and the inbound slot is free to start it.
                    pendingHandshakes[transferId] = frame.copy(payload = frame.payload.copyOf())
                }
            }
            is FramePayload.FileMetadata -> {
                val delivery = deliveries[transferId]?.takeIf { !it.cleaned.get() }
                if (delivery != null && delivery.state() == TransferState.RECEIVING) {
                    feed(delivery, frame)
                } else if (deliveries.containsKey(transferId) && delivery == null) {
                    return
                } else if (delivery != null) {
                    // Not yet receiving (queued behind the inbound slot, or
                    // paused for adoption): keep the first copy for the start
                    // sequence or the resume path to feed.
                    if (!pendingMetadata.containsKey(transferId)) {
                        pendingMetadata[transferId] = frame.copy(payload = frame.payload.copyOf())
                    }
                } else {
                    val descriptor = payload.descriptor
                    if (descriptor.expectedSha256 == null || descriptor.isFolderArchive ||
                        descriptor.protocolVersion != ProtocolVersion.CURRENT
                    ) {
                        requestStop()
                        return
                    }
                    if (!createInboundDelivery(transferId, descriptor, frame.recipientId)) {
                        requestStop()
                        return
                    }
                    pendingMetadata[transferId] = frame.copy(payload = frame.payload.copyOf())
                    tryStartPendingInbound()
                }
            }
            else -> {
                val delivery = deliveries[transferId]?.takeIf { !it.cleaned.get() }
                if (delivery == null) {
                    if (deliveries.containsKey(transferId)) return
                    requestStop()
                    return
                }
                feed(delivery, frame)
            }
        }
    }

    private fun createInboundDelivery(
        transferId: TransferId,
        descriptor: TransferFileDescriptor,
        frameRecipientId: RecipientId?,
    ): Boolean {
        val loaded = try { store.loadTransfer(transferId) } catch (_: Exception) { return false }
        val persisted = (loaded as? StoreReadResult.Found)?.value
        if (persisted != null && persisted.descriptor != descriptor) return false
        val digest = descriptor.expectedSha256 ?: return false
        val identity = PartialIdentity.of(transferId, DestinationStrategy.APP_PRIVATE)
        val delivery = Delivery(transferId, SessionDirection.INBOUND, sequence.getAndIncrement())
        val factory = LanTransferDestinationFactory { confirmed ->
            openLanTransferDestination(
                transferId = transferId, identity = identity,
                totalBytes = descriptor.totalBytes, expectedSha256 = digest,
                confirmedBytes = confirmed, partialStore = partialStore,
                publisher = receivedPublisher(identity, descriptor.displayName, descriptor.totalBytes),
            )
        }
        val destinationPort = LanTransferDestinationPort(
            transferId = transferId, totalBytes = descriptor.totalBytes, expected = digest,
            factory = factory,
            deleteStrayPartial = { runCatching { partialStore.delete(identity) }.getOrDefault(false) },
            lease = lease,
        )
        val runtime = buildRuntime(
            delivery = delivery,
            command = if (persisted != null) {
                TransferCommand.Enqueue(
                    persisted.sessionId, transferId, persisted.recipientId,
                    persisted.batchId, SessionDirection.INBOUND, persisted.descriptor,
                )
            } else {
                // The sender stamps its recipient identity on every frame of the leg, and
                // frame identity includes it: a fresh inbound delivery adopts the stamp from
                // the wire (its persisted row then carries it for every later incarnation,
                // which is what the adopt branch above reads back). Without this a broadcast
                // leg's first payload frame would fail the identity check against a null
                // stamp the receiver invented for itself.
                TransferCommand.Enqueue(
                    logicalSessionId, transferId, frameRecipientId,
                    BatchId("inbound-${delivery.sequence}"), SessionDirection.INBOUND, descriptor,
                )
            },
            role = SingleFileRole.Receiver(destinationPort),
            metadataWithHandshake = true,
            destinationPort = destinationPort,
        )
        delivery.runtime = runtime
        delivery.destinationPort = destinationPort
        deliveries[transferId] = delivery
        val result = if (persisted != null) runtime.adopt(persisted) else runtime.prepare()
        afterRuntime(delivery, result)
        return result is SingleFileResult.Advanced || result is SingleFileResult.WaitingForMetadata
    }

    private fun receivedPublisher(
        identity: PartialIdentity,
        displayName: String,
        totalBytes: Long,
    ): DestinationPublisher = DestinationPublisher {
        publishReceived(identity, displayName, totalBytes)
    }

    private fun publishReceived(identity: PartialIdentity, displayName: String, totalBytes: Long): PublicationOutcome {
        val partial = partialStore.fileFor(identity)
        if (!receivedDir.isDirectory && !receivedDir.mkdirs()) {
            return PublicationOutcome.Failed(TransferStorageError.Io("publish"))
        }
        val target = lanCollisionFreeReceivedFile(receivedDir, displayName)
        return try {
            if (partial.renameTo(target)) {
                if (target.length() == totalBytes) return PublicationOutcome.Published
                target.delete()
                return PublicationOutcome.Failed(TransferStorageError.Io("publish"))
            }
            FileInputStream(partial).use { input ->
                FileOutputStream(target).use { output ->
                    input.copyTo(output)
                    output.flush()
                    output.fd.sync()
                }
            }
            if (target.length() == totalBytes && partial.delete()) {
                PublicationOutcome.Published
            } else {
                target.delete()
                PublicationOutcome.Failed(TransferStorageError.Io("publish"))
            }
        } catch (_: Exception) {
            runCatching { target.delete() }
            PublicationOutcome.Failed(TransferStorageError.Io("publish"))
        }
    }

    private fun feed(delivery: Delivery, frame: TransferFrame) {
        val runtime = delivery.runtime ?: return
        afterRuntime(delivery, runtime.receive(frame), stopOnRefused = true)
    }

    private fun afterRuntime(delivery: Delivery, result: SingleFileResult, stopOnRefused: Boolean = false) {
        val runtime = delivery.runtime
        delivery.lastSnapshot = runtime?.snapshot() ?: delivery.lastSnapshot
        when (result) {
            is SingleFileResult.Halted -> cleanupDelivery(delivery)
            is SingleFileResult.Refused -> if (stopOnRefused) {
                // A frame the runtime refuses was already consumed from the
                // shared stream; the session cannot resynchronise, so it ends.
                // Local command refusals are reported to their caller instead.
                cleanupDelivery(delivery)
                requestStop()
            }
            else -> if (delivery.lastSnapshot?.isTerminal == true) {
                cleanupDelivery(delivery)
            } else if (delivery.direction == SessionDirection.INBOUND &&
                delivery.lastSnapshot?.state == TransferState.NEGOTIATING && !delivery.awaitingHandshake
            ) {
                // The peer's RESUME brought this receiver back to NEGOTIATING:
                // re-agree the confirmed offset by driving the local accept.
                val runtime = delivery.runtime
                if (runtime != null) {
                    val accepted = runtime.acceptNegotiation()
                    delivery.lastSnapshot = runtime.snapshot() ?: delivery.lastSnapshot
                    if (accepted is SingleFileResult.Halted) cleanupDelivery(delivery)
                }
            }
        }
    }

    private fun cleanupDelivery(delivery: Delivery) {
        if (!delivery.cleaned.compareAndSet(false, true)) return
        pendingHandshakes.remove(delivery.transferId)
        pendingMetadata.remove(delivery.transferId)
        pendingResumeIds.remove(delivery.transferId)
        pendingPauseIds.remove(delivery.transferId)
        val runtime = delivery.runtime
        if (runtime != null) {
            runCatching { runtime.cancel() }
            delivery.lastSnapshot = runtime.snapshot() ?: delivery.lastSnapshot
        }
        runCatching { delivery.destinationPort?.close() }
        runCatching { delivery.sourcePort?.close() }
    }

    // --- runtime construction ------------------------------------------------

    private fun buildRuntime(
        delivery: Delivery,
        command: TransferCommand.Enqueue,
        role: SingleFileRole,
        metadataWithHandshake: Boolean,
        destinationPort: LanTransferDestinationPort?,
    ): SingleFileRuntime {
        val destination = destinationPort
        val storePort = LanTransferSnapshotPort(store, destination, lease)
        val transport = object : SingleFileTransport {
            override fun send(frame: TransferFrame): PortResult<Unit> {
                if (stopping.get() || !lease.live()) return PortResult.Cancelled
                val result = mux.sendPayloadFrame(frame)
                if (result is LanMultiplexedSend.Refused) {
                    noteExit("send_refused_" + result.failure.code.id)
                }
                if (!lease.live()) return PortResult.Indeterminate
                // A refused write may have sent part or all of the record.
                return if (result is LanMultiplexedSend.Sent) PortResult.Success(Unit) else PortResult.Indeterminate
            }
        }
        val observer = object : SingleFileObserver {
            override fun notify(state: TransferState, snapshotVersion: Long): PortResult<Unit> {
                if (stopping.get() || !lease.live()) return PortResult.Cancelled
                val snapshot = delivery.runtime?.snapshot() ?: delivery.lastSnapshot
                if (snapshot != null) {
                    delivery.lastSnapshot = snapshot
                    try { listener(snapshot) } catch (_: Exception) { /* listener faults never fail a delivery */ }
                }
                return PortResult.Success(Unit)
            }
            override fun schedule(): PortResult<Unit> = PortResult.Success(Unit)
        }
        return SingleFileRuntime(
            command, role, storePort, transport, observer,
            metadataWithHandshake = metadataWithHandshake,
        )
    }

    override fun toString(): String =
        "LanTransferSession(session=[redacted], open=${!stopping.get()}, deliveries=${deliveries.size})"

    private companion object {
        const val COMMAND_QUEUE_CAPACITY: Int = 128
        const val MAX_PENDING_INBOUND: Int = 4
        const val MAX_DRIVE_PASSES: Int = 65
    }
}
