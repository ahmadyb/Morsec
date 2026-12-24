package app.morsecode.transport.lan.security

import app.morsecode.core.model.TransferState
import app.morsecode.core.storage.transfer.AppPrivatePartialStore
import app.morsecode.core.storage.transfer.DestinationStrategy
import app.morsecode.core.storage.transfer.FileBackedTransferSources
import app.morsecode.core.storage.transfer.PartialIdentity
import app.morsecode.core.storage.transfer.SourceFingerprintResult
import app.morsecode.core.transfer.effect.TransferEffect
import app.morsecode.core.transfer.error.TransferError
import app.morsecode.core.transfer.identity.BatchId
import app.morsecode.core.transfer.identity.ConfirmedOffset
import app.morsecode.core.transfer.identity.FileId
import app.morsecode.core.transfer.identity.RelativeTransferPath
import app.morsecode.core.transfer.identity.SessionId
import app.morsecode.core.transfer.identity.TransferId
import app.morsecode.core.transfer.model.TransferSnapshot
import app.morsecode.core.transfer.model.VerificationInfo
import app.morsecode.core.transfer.persistence.RetentionPolicy
import app.morsecode.core.transfer.persistence.SessionSnapshot
import app.morsecode.core.transfer.persistence.StoreReadResult
import app.morsecode.core.transfer.persistence.StoreResult
import app.morsecode.core.transfer.persistence.TransferSnapshotStore
import app.morsecode.core.transfer.session.SecureRecordDirection
import app.morsecode.transport.lan.payload.LanOutboundSpec
import app.morsecode.transport.lan.payload.LanTransferCommandResult
import app.morsecode.transport.lan.payload.LanTransferRefusal
import app.morsecode.transport.lan.payload.LanTransferEngine
import app.morsecode.transport.lan.payload.LanTransferSession
import app.morsecode.transport.lan.payload.lanSha256OfSource
import app.morsecode.transport.lan.security.pairing.DeterministicPairingChannel
import app.morsecode.transport.lan.security.pairing.PakeLink
import app.morsecode.transport.lan.security.pairing.SocketPairingExchangeIo
import app.morsecode.transport.lan.security.pairing.SocketPairingRecordIo
import app.morsecode.transport.lan.security.pairing.authenticated
import app.morsecode.transport.lan.security.pairing.runPairing
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * Production engine over the same real PAKE/authority/AEAD/socket stack as the
 * Slice 4B composition suite, but driven only through the public engine API:
 * no test composition, no frame pumping by hand.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23])
@ConscryptMode(ConscryptMode.Mode.OFF)
class LanTransferEngineTest {
    private val roots = mutableListOf<File>()
    private val harnesses = mutableListOf<Harness>()

    @After
    fun cleanup() {
        harnesses.forEach { it.close() }
        roots.forEach { check(!it.exists() || it.deleteRecursively()) }
    }

    private fun bytes(size: Int): ByteArray = ByteArray(size) { ((it * 31 + 13) and 255).toByte() }
    private fun root(): File = Files.createTempDirectory("lan-engine-jvm-").toFile().also { roots += it }

    /** SSLSocket-shaped transport for the host JVM; never claims TLS. */
    private class PlainSocket(private val socket: Socket) : SSLSocket() {
        override fun getInputStream(): InputStream = socket.getInputStream()
        override fun getOutputStream(): OutputStream = socket.getOutputStream()
        override fun setSoTimeout(value: Int) { socket.soTimeout = value }
        override fun getSoTimeout(): Int = socket.soTimeout
        override fun setSoLinger(on: Boolean, linger: Int) = socket.setSoLinger(on, linger)
        override fun shutdownInput() = socket.shutdownInput()
        override fun shutdownOutput() = socket.shutdownOutput()
        override fun isClosed(): Boolean = socket.isClosed
        override fun close() = socket.close()
        override fun getSupportedCipherSuites(): Array<String> = emptyArray()
        override fun getEnabledCipherSuites(): Array<String> = emptyArray()
        override fun setEnabledCipherSuites(suites: Array<out String>?) = Unit
        override fun getSupportedProtocols(): Array<String> = emptyArray()
        override fun getEnabledProtocols(): Array<String> = emptyArray()
        override fun setEnabledProtocols(protocols: Array<out String>?) = Unit
        override fun getSession(): SSLSession = throw UnsupportedOperationException("no TLS in JVM fixture")
        override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit
        override fun startHandshake() = throw UnsupportedOperationException("no TLS in JVM fixture")
        override fun setUseClientMode(mode: Boolean) = Unit
        override fun getUseClientMode(): Boolean = false
        override fun setNeedClientAuth(need: Boolean) = Unit
        override fun getNeedClientAuth(): Boolean = false
        override fun setWantClientAuth(want: Boolean) = Unit
        override fun getWantClientAuth(): Boolean = false
        override fun setEnableSessionCreation(flag: Boolean) = Unit
        override fun getEnableSessionCreation(): Boolean = false
    }

    /** One row per transfer, with the same predecessor/checkpoint rules as the durable store. */
    private class EngineTestStore : TransferSnapshotStore {
        private val rows = ConcurrentHashMap<TransferId, TransferSnapshot>()

        override fun loadTransfer(transferId: TransferId): StoreReadResult<TransferSnapshot> =
            rows[transferId]?.let { StoreReadResult.Found(it) } ?: StoreReadResult.Missing

        override fun loadSession(sessionId: SessionId): StoreReadResult<SessionSnapshot> =
            StoreReadResult.Found(SessionSnapshot(sessionId, rows.values.filter { it.sessionId == sessionId }))

        override fun saveTransition(
            previous: TransferSnapshot?,
            current: TransferSnapshot,
            effects: List<TransferEffect>,
        ): StoreResult {
            synchronized(rows) {
                if (rows[current.transferId] != previous) {
                    return StoreResult.Failed(TransferError.PersistenceConflict("predecessor"))
                }
                rows[current.transferId] = current
            }
            return StoreResult.Ok
        }

        override fun saveCheckpoint(transferId: TransferId, confirmedOffset: ConfirmedOffset): StoreResult {
            synchronized(rows) {
                val current = rows[transferId]
                    ?: return StoreResult.Failed(TransferError.PersistenceConflict("missing"))
                if (confirmedOffset.value < current.confirmedBytes ||
                    confirmedOffset.value > current.optimisticBytes ||
                    confirmedOffset.value > current.totalBytes
                ) return StoreResult.Failed(TransferError.PersistenceConflict("checkpoint"))
                rows[transferId] = current.copy(confirmedBytes = confirmedOffset.value)
            }
            return StoreResult.Ok
        }

        override fun saveVerificationResult(transferId: TransferId, result: VerificationInfo): StoreResult =
            StoreResult.Ok

        override fun listResumable(sessionId: SessionId): StoreReadResult<List<TransferSnapshot>> =
            StoreReadResult.Found(rows.values.filter { it.sessionId == sessionId && !it.isTerminal })

        override fun removeTerminal(transferId: TransferId, policy: RetentionPolicy): StoreResult {
            rows.remove(transferId)
            return StoreResult.Ok
        }
    }

    private inner class Harness : AutoCloseable {
        val directory = root()
        val link = PakeLink()
        val senderStore = EngineTestStore()
        val receiverStore = EngineTestStore()
        val senderPartials = AppPrivatePartialStore(File(directory, "sender-partials"))
        val receiverPartials = AppPrivatePartialStore(File(directory, "receiver-partials"))
        val receivedDir = File(directory, "received").apply { mkdirs() }
        val receivedDirBack = File(directory, "received-back").apply { mkdirs() }

        val sender: LanTransferSession
        val receiver: LanTransferSession
        val senderHistory = mutableListOf<String>()
        val receiverHistory = mutableListOf<String>()

        init {
            val listener = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)) }
            val client = Socket().apply { connect(listener.localSocketAddress, 5_000) }
            val peer = listener.accept()
            listener.close()
            val left = PlainSocket(client)
            val right = PlainSocket(peer)
            val secret = ByteArray(32) { 0x0a }
            val leftChannel = DeterministicPairingChannel(
                secret, SocketPairingExchangeIo(left, link.clock),
                SocketPairingRecordIo(left, link.clock, SecureRecordDirection.RESPONDER_TO_INITIATOR),
            )
            val rightChannel = DeterministicPairingChannel(
                secret, SocketPairingExchangeIo(right, link.clock),
                SocketPairingRecordIo(right, link.clock, SecureRecordDirection.INITIATOR_TO_RESPONDER),
            )
            val outcomes = runPairing(
                link.initiatorWith(leftChannel, link.initiatorInteraction()),
                link.responderWith(rightChannel, link.responderInteraction()),
            )
            val senderEngine = LanTransferEngine(
                senderStore, senderPartials, receivedDir, link.clock,
                listener = { snapshot -> synchronized(senderHistory) { senderHistory += describe(snapshot) } },
            )
            val receiverEngine = LanTransferEngine(
                receiverStore, receiverPartials, receivedDirBack, link.clock,
                listener = { snapshot -> synchronized(receiverHistory) { receiverHistory += describe(snapshot) } },
            )
            sender = requireNotNull(
                senderEngine.attach(authenticated(outcomes.first).authority, left) { },
            ) { "sender attach refused" }
            receiver = requireNotNull(
                receiverEngine.attach(authenticated(outcomes.second).authority, right) { },
            ) { "receiver attach refused" }
        }

        fun spec(transferId: String, fileName: String, data: ByteArray, batch: String = "batch"): LanOutboundSpec {
            File(directory, fileName).writeBytes(data)
            val source = requireNotNull(FileBackedTransferSources(directory, "engine").create(RelativeTransferPath(fileName)))
            val fingerprint = (source.fingerprint() as SourceFingerprintResult.Available).fingerprint
            return LanOutboundSpec(
                transferId = TransferId(transferId),
                batchId = BatchId(batch),
                fileId = FileId("file-$transferId"),
                displayName = fileName,
                relativePath = RelativeTransferPath(fileName),
                mimeType = "application/octet-stream",
                lastModifiedEpochMillis = null,
                totalBytes = data.size.toLong(),
                expectedSha256 = requireNotNull(lanSha256OfSource(source)),
                source = source,
                storedFingerprint = fingerprint,
            )
        }

        fun diagnose(transferId: TransferId): String {
            fun side(name: String, session: LanTransferSession, history: List<String>): String {
                val snapshot = session.snapshot(transferId)
                val tail = synchronized(history) { history.takeLast(6).joinToString(" -> ") }
                return "$name[state=${snapshot?.state} confirmed=${snapshot?.confirmedBytes}/${snapshot?.totalBytes} " +
                    "failure=${snapshot?.failure} open=${session.isOpen()} exit=${session.exitReason} " +
                    "muxTerm=${session.muxTerminalCode} stage=${session.muxReadStage} hist=$tail]"
            }
            return side("sender", sender, senderHistory) + " " + side("receiver", receiver, receiverHistory)
        }

        override fun close() {
            runCatching { sender.close() }
            runCatching { receiver.close() }
        }
    }

    private fun describe(snapshot: TransferSnapshot): String =
        "${snapshot.state}@${snapshot.confirmedBytes}/${snapshot.optimisticBytes}" +
            (snapshot.failure?.let { "/$it" } ?: "")

    private fun harness(): Harness = Harness().also { harnesses += it }

    private fun awaitState(description: String, timeoutMillis: Long = 60_000L, probe: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (probe()) return
            Thread.sleep(25L)
        }
        throw AssertionError("timed out waiting for $description")
    }

    private fun awaitCompleted(
        session: LanTransferSession,
        transferId: TransferId,
        diagnose: () -> String = { "" },
    ) {
        try {
            awaitState("$transferId COMPLETED") {
                session.snapshot(transferId)?.state == TransferState.COMPLETED
            }
        } catch (failure: AssertionError) {
            val snapshot = session.snapshot(transferId)
            throw AssertionError(
                "timed out waiting for $transferId COMPLETED; last snapshot: " +
                    "${snapshot?.state} confirmed=${snapshot?.confirmedBytes}/${snapshot?.totalBytes} " +
                    "failure=${snapshot?.failure} open=${session.isOpen()}; ${diagnose()}",
                failure,
            )
        }
        assertEquals(TransferState.COMPLETED, session.snapshot(transferId)?.state)
    }

    @Test
    fun multiChunkOutboundFileCompletesBothSidesAndPublishesReceivedBytes() {
        val h = harness()
        val data = bytes(200_000)
        val spec = h.spec("one-file", "source.bin", data)
        val result = runBlocking { h.sender.enqueueOutbound(spec) }
        assertEquals(LanTransferCommandResult.Done, result)
        awaitCompleted(h.sender, spec.transferId) { h.diagnose(spec.transferId) }
        awaitCompleted(h.receiver, spec.transferId) { h.diagnose(spec.transferId) }
        assertArrayEquals(data, File(h.receivedDirBack, "source.bin").readBytes())
        assertEquals(data.size.toLong(), h.receiver.snapshot(spec.transferId)?.confirmedBytes)
        assertEquals(
            TransferState.COMPLETED,
            (h.receiverStore.loadTransfer(spec.transferId) as StoreReadResult.Found).value.state,
        )
    }

    @Test
    fun emptyAndBoundaryFilesQueueSequentiallyInOneSession() {
        val h = harness()
        val empty = h.spec("empty-file", "empty.bin", ByteArray(0))
        val boundary = h.spec("boundary-file", "boundary.bin", bytes(65_537))
        val one = h.spec("one-byte-file", "one.bin", bytes(1))
        runBlocking {
            for (spec in listOf(empty, boundary, one)) {
                val result = h.sender.enqueueOutbound(spec)
                if (result != LanTransferCommandResult.Done) {
                    throw AssertionError("enqueue ${spec.transferId} refused: $result; ${h.diagnose(spec.transferId)}")
                }
            }
        }
        awaitCompleted(h.receiver, empty.transferId) { h.diagnose(empty.transferId) }
        awaitCompleted(h.receiver, boundary.transferId) { h.diagnose(boundary.transferId) }
        awaitCompleted(h.receiver, one.transferId) { h.diagnose(one.transferId) }
        awaitCompleted(h.sender, boundary.transferId) { h.diagnose(boundary.transferId) }
        assertEquals(0L, File(h.receivedDirBack, "empty.bin").length())
        assertArrayEquals(bytes(65_537), File(h.receivedDirBack, "boundary.bin").readBytes())
        assertArrayEquals(bytes(1), File(h.receivedDirBack, "one.bin").readBytes())
    }

    @Test
    fun pauseHaltsBothSidesAtConfirmedOffsetAndResumeCompletes() {
        val h = harness()
        val data = bytes(600_000)
        val spec = h.spec("pause-file", "pause.bin", data)
        runBlocking { assertEquals(LanTransferCommandResult.Done, h.sender.enqueueOutbound(spec)) }
        awaitState("receiver confirmed beyond first chunk") {
            (h.receiver.snapshot(spec.transferId)?.confirmedBytes ?: 0L) >= 65_536L
        }
        runBlocking { assertEquals(LanTransferCommandResult.Done, h.sender.pause(spec.transferId)) }
        awaitState("sender PAUSED_LOCAL") { h.sender.snapshot(spec.transferId)?.state == TransferState.PAUSED_LOCAL }
        awaitState("receiver PAUSED_REMOTE") { h.receiver.snapshot(spec.transferId)?.state == TransferState.PAUSED_REMOTE }
        val confirmedAtPause = h.receiver.snapshot(spec.transferId)?.confirmedBytes
        assertTrue((confirmedAtPause ?: 0L) > 0L)
        Thread.sleep(300L)
        assertEquals(confirmedAtPause, h.receiver.snapshot(spec.transferId)?.confirmedBytes)

        runBlocking { assertEquals(LanTransferCommandResult.Done, h.sender.resume(spec.transferId)) }
        awaitCompleted(h.sender, spec.transferId) { h.diagnose(spec.transferId) }
        awaitCompleted(h.receiver, spec.transferId) { h.diagnose(spec.transferId) }
        assertArrayEquals(data, File(h.receivedDirBack, "pause.bin").readBytes())
    }

    @Test
    fun cancelInboundDeletesPartialAndCancelsSenderWithoutPublishing() {
        val h = harness()
        val data = bytes(3_000_000)
        val spec = h.spec("cancel-file", "cancel.bin", data)
        runBlocking { assertEquals(LanTransferCommandResult.Done, h.sender.enqueueOutbound(spec)) }
        val identity = PartialIdentity.of(spec.transferId, DestinationStrategy.APP_PRIVATE)
        try {
            awaitState("receiver confirmed beyond first chunk with partial present") {
                (h.receiver.snapshot(spec.transferId)?.confirmedBytes ?: 0L) >= 65_536L &&
                    h.receiverPartials.fileFor(identity).exists()
            }
        } catch (failure: AssertionError) {
            val partial = h.receiverPartials.fileFor(identity)
            throw AssertionError(
                "timed out waiting for receiver progress; partialExists=${partial.exists()} " +
                    "partialLength=${if (partial.exists()) partial.length() else -1L}; ${h.diagnose(spec.transferId)}",
                failure,
            )
        }

        runBlocking {
            assertEquals(
                LanTransferCommandResult.Done,
                h.receiver.cancel(spec.transferId, "user"),
            )
        }
        awaitState("receiver CANCELLED") { h.receiver.snapshot(spec.transferId)?.state == TransferState.CANCELLED }
        awaitState("sender CANCELLED") { h.sender.snapshot(spec.transferId)?.state == TransferState.CANCELLED }
        assertFalse(
            "partial deleted by inbound cancel; receiver=${h.receiver.snapshot(spec.transferId)?.state}",
            h.receiverPartials.fileFor(identity).exists(),
        )
        assertFalse(
            "cancelled file never published",
            File(h.receivedDirBack, "cancel.bin").exists(),
        )
    }

    @Test
    fun simultaneousBidirectionalTransfersComplete() {
        val h = harness()
        val forward = h.spec("forward-file", "forward.bin", bytes(150_000))
        val backward = h.spec("backward-file", "backward.bin", bytes(90_001))
        runBlocking {
            assertEquals(LanTransferCommandResult.Done, h.sender.enqueueOutbound(forward))
            assertEquals(LanTransferCommandResult.Done, h.receiver.enqueueOutbound(backward))
        }
        awaitCompleted(h.sender, forward.transferId)
        awaitCompleted(h.receiver, forward.transferId)
        awaitCompleted(h.receiver, backward.transferId)
        awaitCompleted(h.sender, backward.transferId)
        assertArrayEquals(bytes(150_000), File(h.receivedDirBack, "forward.bin").readBytes())
        assertArrayEquals(bytes(90_001), File(h.receivedDir, "backward.bin").readBytes())
    }

    @Test
    fun commandsForUnknownTransfersAreRefusedWithoutDisturbingTheSession() {
        val h = harness()
        val unknown = TransferId("never-seen")
        runBlocking {
            assertEquals(
                LanTransferCommandResult.Refused(LanTransferRefusal.UNKNOWN_TRANSFER),
                h.sender.pause(unknown),
            )
            assertEquals(
                LanTransferCommandResult.Refused(LanTransferRefusal.UNKNOWN_TRANSFER),
                h.sender.cancel(unknown),
            )
        }
        assertTrue(h.sender.isOpen())
        assertTrue(h.receiver.isOpen())
    }
}
