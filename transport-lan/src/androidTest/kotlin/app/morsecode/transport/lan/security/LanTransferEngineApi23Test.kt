package app.morsecode.transport.lan.security

import android.content.Context
import android.os.Build
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.morsecode.core.data.db.MorseDatabase
import app.morsecode.core.data.di.DataModule
import app.morsecode.core.model.TransferState
import app.morsecode.core.storage.transfer.AppPrivatePartialStore
import app.morsecode.core.storage.transfer.FileBackedTransferSources
import app.morsecode.core.storage.transfer.SourceFingerprintResult
import app.morsecode.core.transfer.identity.BatchId
import app.morsecode.core.transfer.identity.FileId
import app.morsecode.core.transfer.identity.RelativeTransferPath
import app.morsecode.core.transfer.identity.TransferId
import app.morsecode.core.transfer.persistence.StoreReadResult
import app.morsecode.core.transfer.persistence.TransferSnapshotStore
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.core.transfer.session.SecureApprovalDecision
import app.morsecode.transport.lan.payload.LanOutboundSpec
import app.morsecode.transport.lan.payload.LanTransferCommandResult
import app.morsecode.transport.lan.payload.LanTransferEngine
import app.morsecode.transport.lan.payload.LanTransferSession
import app.morsecode.transport.lan.payload.lanSha256OfSource
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Production engine over a genuine two-coordinator Conscrypt/TLS 1.3 pairing,
 * real Room v2 snapshot stores and file-backed storage on API 23: the same
 * stack the app ships, driven only through the engine's public API.
 */
@RunWith(AndroidJUnit4::class)
class LanTransferEngineApi23Test {
    private lateinit var context: Context
    private lateinit var root: File
    private val databases = mutableListOf<MorseDatabase>()
    private val databaseNames = mutableListOf<String>()
    private val pairings = mutableListOf<Api23Pairing>()
    private val sessions = mutableListOf<LanTransferSession>()

    @Before
    fun setUp() {
        assertEquals(23, Build.VERSION.SDK_INT)
        context = InstrumentationRegistry.getInstrumentation().targetContext
        root = File(context.cacheDir, "lan-engine-composition")
        check(!root.exists() || root.deleteRecursively())
        check(root.mkdirs())
    }

    @After
    fun tearDown() {
        sessions.forEach { runCatching { it.close() } }
        pairings.forEach { it.close() }
        databases.forEach { it.close() }
        databases.clear()
        databaseNames.forEach { context.deleteDatabase(it) }
        check(!root.exists() || root.deleteRecursively())
    }

    private fun bytes(size: Int): ByteArray = ByteArray(size) { ((it * 29 + 7) and 255).toByte() }

    private fun database(name: String): MorseDatabase = Room.databaseBuilder(context, MorseDatabase::class.java, name)
        .build().also { databases += it }

    private fun newName(): String = "lan-engine-${UUID.randomUUID()}.db".also { databaseNames += it }

    private fun store(db: MorseDatabase): TransferSnapshotStore =
        DataModule.provideTransferSnapshotStore(db, Dispatchers.IO)

    private fun pairing(clock: MonotonicClock): Api23Pairing {
        val board = Api23CodeBoard()
        return api23RunPairing(
            initiatorHuman = Api23Human(board, true, emptyList(), SecureApprovalDecision.APPROVE),
            responderHuman = Api23Human(board, false, listOf({ board.await(10_000L)?.toCharArray() }), SecureApprovalDecision.APPROVE),
            board = board,
            clock = clock,
        ).also { pairings += it }
    }

    private inner class Harness : AutoCloseable {
        val clock = api23Clock()
        val pair = pairing(clock)
        val initiator = pair.initiatorResult as? SecurePairingRunResult.Authenticated
            ?: throw AssertionError("initiator pairing failed: ${pair.describeOutcome()}")
        val responder = pair.responderResult as? SecurePairingRunResult.Authenticated
            ?: throw AssertionError("responder pairing failed: ${pair.describeOutcome()}")
        val senderStore = store(database(newName()))
        val receiverStore = store(database(newName()))
        val receivedDir = File(root, "received").apply { mkdirs() }
        val receivedBackDir = File(root, "received-back").apply { mkdirs() }

        val sender: LanTransferSession
        val receiver: LanTransferSession

        init {
            assertEquals("TLSv1.3", initiator.secureSocket.session.protocol)
            assertEquals("TLSv1.3", responder.secureSocket.session.protocol)
            val senderEngine = LanTransferEngine(
                senderStore, AppPrivatePartialStore(File(root, "sender-partials")), receivedDir, clock,
            )
            val receiverEngine = LanTransferEngine(
                receiverStore, AppPrivatePartialStore(File(root, "receiver-partials")),
                receivedBackDir, clock,
            )
            sender = requireNotNull(senderEngine.attach(initiator.authority, initiator.secureSocket) { }) {
                "sender attach refused"
            }.also { sessions += it }
            receiver = requireNotNull(receiverEngine.attach(responder.authority, responder.secureSocket) { }) {
                "receiver attach refused"
            }.also { sessions += it }
        }

        fun spec(transferId: String, fileName: String, data: ByteArray): LanOutboundSpec {
            File(root, fileName).writeBytes(data)
            val source = requireNotNull(FileBackedTransferSources(root, "engine").create(RelativeTransferPath(fileName)))
            val fingerprint = (source.fingerprint() as SourceFingerprintResult.Available).fingerprint
            return LanOutboundSpec(
                transferId = TransferId(transferId),
                batchId = BatchId("batch"),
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

        override fun close() = Unit
    }

    private fun awaitState(description: String, timeoutMillis: Long = 120_000L, probe: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (probe()) return
            Thread.sleep(25L)
        }
        throw AssertionError("timed out waiting for $description")
    }

    private fun awaitCompleted(session: LanTransferSession, transferId: TransferId) {
        awaitState("$transferId COMPLETED") {
            session.snapshot(transferId)?.state == TransferState.COMPLETED
        }
    }

    @Test(timeout = 360_000L)
    fun multiChunkFileCompletesOverRealTlsWithRoomStores() {
        val h = Harness()
        val data = bytes(200_000)
        val spec = h.spec("api23-file", "fixture.bin", data)
        val result = runBlocking { h.sender.enqueueOutbound(spec) }
        assertEquals(LanTransferCommandResult.Done, result)
        awaitCompleted(h.sender, spec.transferId)
        awaitCompleted(h.receiver, spec.transferId)
        assertArrayEquals(data, File(h.receivedBackDir, "fixture.bin").readBytes())
        val persisted = h.receiverStore.loadTransfer(spec.transferId) as StoreReadResult.Found
        assertEquals(TransferState.COMPLETED, persisted.value.state)
        assertEquals(data.size.toLong(), persisted.value.confirmedBytes)
    }

    @Test(timeout = 360_000L)
    fun pauseAndResumeOnApi23CompletesFromConfirmedOffset() {
        val h = Harness()
        val data = bytes(400_000)
        val spec = h.spec("api23-pause", "pause.bin", data)
        runBlocking { assertEquals(LanTransferCommandResult.Done, h.sender.enqueueOutbound(spec)) }
        awaitState("receiver confirmed beyond first chunk") {
            (h.receiver.snapshot(spec.transferId)?.confirmedBytes ?: 0L) >= 65_536L
        }
        runBlocking { assertEquals(LanTransferCommandResult.Done, h.sender.pause(spec.transferId)) }
        awaitState("sender PAUSED_LOCAL") { h.sender.snapshot(spec.transferId)?.state == TransferState.PAUSED_LOCAL }
        awaitState("receiver PAUSED_REMOTE") { h.receiver.snapshot(spec.transferId)?.state == TransferState.PAUSED_REMOTE }
        runBlocking { assertEquals(LanTransferCommandResult.Done, h.sender.resume(spec.transferId)) }
        awaitCompleted(h.sender, spec.transferId)
        awaitCompleted(h.receiver, spec.transferId)
        assertArrayEquals(data, File(h.receivedBackDir, "pause.bin").readBytes())
    }
}
