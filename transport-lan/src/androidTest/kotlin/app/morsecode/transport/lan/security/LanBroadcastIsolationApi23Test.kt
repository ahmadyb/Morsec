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
import app.morsecode.core.transfer.identity.RecipientId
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Milestone 9 on a genuine API 23 stack: one sender engine pair fanning the same file out to
 * two independently paired recipients, each leg over its own Conscrypt/TLS 1.3 session with
 * its own Room v2 store.
 *
 * A real three-device broadcast is impossible on one emulator, so each recipient leg is a
 * separate production pairing (entered code carried across the board, both approvals, key
 * confirmation, per-session payload authority) — two independent loopback TLS sessions, which
 * is the honest stand-in: every byte of authority, keying and record protection is the shipped
 * code path, only the radios are absent. Faults injected into one leg (pause, disconnect,
 * cancel, re-pairing) must not reach the other leg's session, offsets or published bytes.
 */
@RunWith(AndroidJUnit4::class)
class LanBroadcastIsolationApi23Test {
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
        root = File(context.cacheDir, "lan-broadcast-isolation")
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

    private fun newName(): String = "lan-broadcast-${UUID.randomUUID()}.db".also { databaseNames += it }

    private fun store(db: MorseDatabase): TransferSnapshotStore =
        DataModule.provideTransferSnapshotStore(db, Dispatchers.IO)

    private fun pairing(): Api23Pairing {
        val board = Api23CodeBoard()
        return api23RunPairing(
            initiatorHuman = Api23Human(board, true, emptyList(), SecureApprovalDecision.APPROVE),
            responderHuman = Api23Human(board, false, listOf({ board.await(10_000L)?.toCharArray() }), SecureApprovalDecision.APPROVE),
            board = board,
            clock = api23Clock(),
        ).also { pairings += it }
    }

    /**
     * One recipient leg: a fresh production pairing surrendered to a sender/receiver engine
     * pair over caller-owned stores and directories, so a leg can be re-paired over the same
     * Room rows (the process-death shape) by constructing a second [Leg] with the same stores.
     */
    private inner class Leg(
        val senderStore: TransferSnapshotStore,
        val receiverStore: TransferSnapshotStore,
        val receivedDir: File,
        val receivedBackDir: File,
        val sourceRoot: File,
    ) {
        val clock: MonotonicClock = api23Clock()
        val pair: Api23Pairing = pairing()
        val initiator = pair.initiatorResult as? SecurePairingRunResult.Authenticated
            ?: throw AssertionError("initiator pairing failed: ${pair.describeOutcome()}")
        val responder = pair.responderResult as? SecurePairingRunResult.Authenticated
            ?: throw AssertionError("responder pairing failed: ${pair.describeOutcome()}")

        val sender: LanTransferSession
        val receiver: LanTransferSession

        init {
            assertEquals("TLSv1.3", initiator.secureSocket.session.protocol)
            assertEquals("TLSv1.3", responder.secureSocket.session.protocol)
            val senderEngine = LanTransferEngine(
                senderStore, AppPrivatePartialStore(File(sourceRoot, "sender-partials")), receivedDir, clock,
            )
            val receiverEngine = LanTransferEngine(
                receiverStore, AppPrivatePartialStore(File(sourceRoot, "receiver-partials")),
                receivedBackDir, clock,
            )
            sender = requireNotNull(senderEngine.attach(initiator.authority, initiator.secureSocket) { }) {
                "sender attach refused"
            }.also { sessions += it }
            receiver = requireNotNull(receiverEngine.attach(responder.authority, responder.secureSocket) { }) {
                "receiver attach refused"
            }.also { sessions += it }
        }

        fun spec(
            transferId: String,
            fileName: String,
            data: ByteArray,
            batch: String = "batch-9",
            recipientId: String? = null,
            rewriteFile: Boolean = true,
        ): LanOutboundSpec {
            // The retry-after-repairing spec must describe the untouched staged file: writing
            // it again would move its mtime and the engine would rightly refuse the adoption
            // as a changed source.
            if (rewriteFile) File(sourceRoot, fileName).writeBytes(data)
            val source = requireNotNull(FileBackedTransferSources(sourceRoot, "engine").create(RelativeTransferPath(fileName)))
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
                recipientId = recipientId?.let { RecipientId(it) },
            )
        }

        fun closeEngines() {
            runCatching { sender.close() }
            runCatching { receiver.close() }
        }
    }

    private fun freshLeg(tag: String): Leg {
        val dir = File(root, tag).apply { mkdirs() }
        return Leg(
            senderStore = store(database(newName())),
            receiverStore = store(database(newName())),
            receivedDir = File(dir, "received").apply { mkdirs() },
            receivedBackDir = File(dir, "received-back").apply { mkdirs() },
            sourceRoot = dir,
        )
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

    @Test(timeout = 600_000L)
    fun oneSenderTwoRecipientsIdenticalBytesOverRealTls() {
        val a = freshLeg("leg-a")
        val b = freshLeg("leg-b")
        val data = bytes(300_000)
        val specA = a.spec("api23-leg-a", "shared.bin", data, recipientId = "peer-a")
        val specB = b.spec("api23-leg-b", "shared.bin", data, recipientId = "peer-b")
        runBlocking {
            assertEquals(LanTransferCommandResult.Done, a.sender.enqueueOutbound(specA))
            assertEquals(LanTransferCommandResult.Done, b.sender.enqueueOutbound(specB))
        }
        awaitCompleted(a.sender, specA.transferId)
        awaitCompleted(b.sender, specB.transferId)
        awaitCompleted(a.receiver, specA.transferId)
        awaitCompleted(b.receiver, specB.transferId)

        assertArrayEquals(data, File(a.receivedBackDir, "shared.bin").readBytes())
        assertArrayEquals(data, File(b.receivedBackDir, "shared.bin").readBytes())

        // The Room rows carry each leg's own recipient stamp and confirmed frontier.
        val persistedA = a.senderStore.loadTransfer(specA.transferId) as StoreReadResult.Found
        val persistedB = b.senderStore.loadTransfer(specB.transferId) as StoreReadResult.Found
        assertEquals(RecipientId("peer-a"), persistedA.value.recipientId)
        assertEquals(RecipientId("peer-b"), persistedB.value.recipientId)
        assertEquals(data.size.toLong(), persistedA.value.confirmedBytes)
        assertEquals(data.size.toLong(), persistedB.value.confirmedBytes)
        assertEquals(TransferState.COMPLETED, persistedA.value.state)
        assertEquals(TransferState.COMPLETED, persistedB.value.state)
    }

    @Test(timeout = 600_000L)
    fun pauseOneRecipientWhileTheOtherCompletes() {
        val a = freshLeg("leg-a")
        val b = freshLeg("leg-b")
        val data = bytes(600_000)
        val specA = a.spec("api23-pause-a", "shared.bin", data, recipientId = "peer-a")
        val specB = b.spec("api23-pause-b", "shared.bin", data, recipientId = "peer-b")
        runBlocking {
            assertEquals(LanTransferCommandResult.Done, a.sender.enqueueOutbound(specA))
            assertEquals(LanTransferCommandResult.Done, b.sender.enqueueOutbound(specB))
        }
        awaitState("A receiver progressed") {
            (a.receiver.snapshot(specA.transferId)?.confirmedBytes ?: 0L) >= 65_536L
        }
        runBlocking { assertEquals(LanTransferCommandResult.Done, a.sender.pause(specA.transferId)) }
        awaitState("A sender paused") { a.sender.snapshot(specA.transferId)?.state == TransferState.PAUSED_LOCAL }
        awaitState("A receiver paused") { a.receiver.snapshot(specA.transferId)?.state == TransferState.PAUSED_REMOTE }
        val confirmedAtPause = a.receiver.snapshot(specA.transferId)?.confirmedBytes ?: 0L
        assertTrue(confirmedAtPause > 0L)

        awaitCompleted(b.sender, specB.transferId)
        awaitCompleted(b.receiver, specB.transferId)
        assertArrayEquals(data, File(b.receivedBackDir, "shared.bin").readBytes())
        assertEquals(confirmedAtPause, a.receiver.snapshot(specA.transferId)?.confirmedBytes)

        runBlocking { assertEquals(LanTransferCommandResult.Done, a.sender.resume(specA.transferId)) }
        awaitCompleted(a.receiver, specA.transferId)
        assertArrayEquals(data, File(a.receivedBackDir, "shared.bin").readBytes())
    }

    @Test(timeout = 600_000L)
    fun disconnectOneRecipientWhileTheOtherCompletes() {
        val a = freshLeg("leg-a")
        val b = freshLeg("leg-b")
        val data = bytes(600_000)
        val specA = a.spec("api23-drop-a", "shared.bin", data, recipientId = "peer-a")
        val specB = b.spec("api23-drop-b", "shared.bin", data, recipientId = "peer-b")
        runBlocking {
            assertEquals(LanTransferCommandResult.Done, a.sender.enqueueOutbound(specA))
            assertEquals(LanTransferCommandResult.Done, b.sender.enqueueOutbound(specB))
        }
        awaitState("A receiver progressed") {
            (a.receiver.snapshot(specA.transferId)?.confirmedBytes ?: 0L) >= 65_536L
        }
        a.sender.close()

        awaitCompleted(b.sender, specB.transferId)
        awaitCompleted(b.receiver, specB.transferId)
        assertArrayEquals(data, File(b.receivedBackDir, "shared.bin").readBytes())

        val persistedA = a.senderStore.loadTransfer(specA.transferId) as? StoreReadResult.Found
        assertFalse(
            "A leg never completed",
            persistedA?.value?.state == TransferState.COMPLETED,
        )
        assertFalse("A published nothing", File(a.receivedBackDir, "shared.bin").exists())
    }

    @Test(timeout = 600_000L)
    fun cancelOneRecipientWhileTheOtherCompletes() {
        val a = freshLeg("leg-a")
        val b = freshLeg("leg-b")
        val data = bytes(600_000)
        val specA = a.spec("api23-cancel-a", "shared.bin", data, recipientId = "peer-a")
        val specB = b.spec("api23-cancel-b", "shared.bin", data, recipientId = "peer-b")
        runBlocking {
            assertEquals(LanTransferCommandResult.Done, a.sender.enqueueOutbound(specA))
            assertEquals(LanTransferCommandResult.Done, b.sender.enqueueOutbound(specB))
        }
        awaitState("A receiver progressed") {
            (a.receiver.snapshot(specA.transferId)?.confirmedBytes ?: 0L) >= 65_536L
        }
        runBlocking { assertEquals(LanTransferCommandResult.Done, a.sender.cancel(specA.transferId, "user")) }
        awaitState("A sender cancelled") { a.sender.snapshot(specA.transferId)?.state == TransferState.CANCELLED }

        awaitCompleted(b.sender, specB.transferId)
        awaitCompleted(b.receiver, specB.transferId)
        assertArrayEquals(data, File(b.receivedBackDir, "shared.bin").readBytes())
        assertFalse("A published nothing", File(a.receivedBackDir, "shared.bin").exists())
    }

    @Test(timeout = 900_000L)
    fun retryAfterRepairingResumesAtConfirmedOffsetInRoom() {
        val first = freshLeg("leg-a")
        val data = bytes(900_000)
        val spec = first.spec("api23-retry-a", "shared.bin", data, recipientId = "peer-a")
        runBlocking { assertEquals(LanTransferCommandResult.Done, first.sender.enqueueOutbound(spec)) }
        awaitState("receiver confirmed beyond first chunk") {
            (first.receiver.snapshot(spec.transferId)?.confirmedBytes ?: 0L) >= 65_536L
        }
        val confirmedBeforeDeath = first.receiver.snapshot(spec.transferId)?.confirmedBytes ?: 0L
        assertTrue(confirmedBeforeDeath > 0L)

        // Process-death shape: engines die, a brand-new pairing is established, and the same
        // Room stores are handed to fresh engines. Nothing secret is restored — the new leg
        // re-authenticates from scratch and adopts the persisted rows.
        first.closeEngines()
        // close() only requests a stop, and teardown cannot persist its fold (the
        // snapshot port refuses writes once the lease is dead), so the rows below
        // stay in their mid-stream states at their durable frontiers: exactly what
        // process death leaves behind. Wait until both rows stop changing (no dying
        // writer can still commit), or the fresh engines could adopt a row the old
        // ones are still rewriting and lose the CAS race.
        var lastSenderVersion = -1L
        var lastReceiverVersion = -1L
        var stableSinceNanos = 0L
        awaitState("both persisted rows stable at their durable frontiers") {
            val senderRow = (first.senderStore.loadTransfer(spec.transferId) as? StoreReadResult.Found)?.value
            val receiverRow = (first.receiverStore.loadTransfer(spec.transferId) as? StoreReadResult.Found)?.value
            val now = System.nanoTime()
            if (senderRow != null && receiverRow != null &&
                senderRow.snapshotVersion == lastSenderVersion &&
                receiverRow.snapshotVersion == lastReceiverVersion &&
                receiverRow.confirmedBytes >= 65_536L
            ) {
                if (stableSinceNanos == 0L) stableSinceNanos = now
                now - stableSinceNanos >= 500_000_000L
            } else {
                lastSenderVersion = senderRow?.snapshotVersion ?: -1L
                lastReceiverVersion = receiverRow?.snapshotVersion ?: -1L
                stableSinceNanos = 0L
                false
            }
        }
        // The receiver's durable frontier survived the death in Room (nothing is
        // cancelled or rewound).
        val persistedBeforeDeath =
            (first.receiverStore.loadTransfer(spec.transferId) as? StoreReadResult.Found)?.value
        assertTrue(
            "receiver frontier persisted before death",
            (persistedBeforeDeath?.confirmedBytes ?: 0L) >= 65_536L,
        )
        val second = Leg(
            senderStore = first.senderStore,
            receiverStore = first.receiverStore,
            receivedDir = first.receivedDir,
            receivedBackDir = first.receivedBackDir,
            sourceRoot = first.sourceRoot,
        )
        // The identical spec (same transfer id, descriptor and fingerprint) adopts the row.
        val resumedSpec = second.spec("api23-retry-a", "shared.bin", data, recipientId = "peer-a", rewriteFile = false)
        val enqueueResult = runBlocking { second.sender.enqueueOutbound(resumedSpec) }
        fun durableState(store: app.morsecode.core.transfer.persistence.TransferSnapshotStore) =
            (store.loadTransfer(spec.transferId) as? StoreReadResult.Found)?.value?.let {
                "${it.state} v${it.snapshotVersion} confirmed=${it.confirmedBytes}/${it.totalBytes}"
            } ?: "missing"
        assertEquals(
            "re-enqueue after re-pairing refused; senderRow=${durableState(second.senderStore)} " +
                "receiverRow=${durableState(second.receiverStore)} " +
                "senderSnapshot=${second.sender.snapshot(spec.transferId)?.state}",
            LanTransferCommandResult.Done,
            enqueueResult,
        )
        // Adoption folds each interrupted row back through disconnect and retry, then
        // re-negotiates at the receiver's confirmed offset on its own: no user action
        // beyond re-offering the identical delivery is needed for the leg to continue
        // exactly where the durable frontier stopped.
        awaitCompleted(second.sender, spec.transferId)
        awaitCompleted(second.receiver, spec.transferId)
        assertArrayEquals(data, File(second.receivedBackDir, "shared.bin").readBytes())
        // The frontier in Room only ever moved forward from the pre-death confirmed offset.
        val persisted = second.receiverStore.loadTransfer(spec.transferId) as StoreReadResult.Found
        assertEquals(TransferState.COMPLETED, persisted.value.state)
        assertEquals(data.size.toLong(), persisted.value.confirmedBytes)
        assertEquals(RecipientId("peer-a"), persisted.value.recipientId)
    }

    @Test(timeout = 600_000L)
    fun simultaneousInboundWhileBroadcastingToTwoRecipients() {
        val a = freshLeg("leg-a")
        val b = freshLeg("leg-b")
        val data = bytes(400_000)
        val back = bytes(150_000)
        val specA = a.spec("api23-sim-a", "shared.bin", data, recipientId = "peer-a")
        val specB = b.spec("api23-sim-b", "shared.bin", data, recipientId = "peer-b")
        // On leg A the receiver simultaneously sends a file back: one inbound transfer must
        // not stall or corrupt the broadcast leg sharing its session.
        val backSpec = a.spec("api23-back-a", "reply.bin", back, recipientId = null)
        runBlocking {
            assertEquals(LanTransferCommandResult.Done, a.sender.enqueueOutbound(specA))
            assertEquals(LanTransferCommandResult.Done, b.sender.enqueueOutbound(specB))
            assertEquals(LanTransferCommandResult.Done, a.receiver.enqueueOutbound(backSpec))
        }
        awaitCompleted(a.sender, specA.transferId)
        awaitCompleted(b.sender, specB.transferId)
        awaitCompleted(a.receiver, specA.transferId)
        awaitCompleted(b.receiver, specB.transferId)
        awaitCompleted(a.sender, backSpec.transferId)
        awaitCompleted(a.receiver, backSpec.transferId)
        assertArrayEquals(data, File(a.receivedBackDir, "shared.bin").readBytes())
        assertArrayEquals(data, File(b.receivedBackDir, "shared.bin").readBytes())
        assertArrayEquals(back, File(a.receivedDir, "reply.bin").readBytes())
    }

    @Test(timeout = 600_000L)
    fun crossRecipientAuthorityIsRefusedAtAttach() {
        val a = freshLeg("leg-a")
        val b = freshLeg("leg-b")
        val data = bytes(50_000)
        // B proves its own leg works first, so a refusal below is about the authority, not
        // about a broken fixture.
        val specB = b.spec("api23-auth-b", "shared.bin", data, recipientId = "peer-b")
        runBlocking { assertEquals(LanTransferCommandResult.Done, b.sender.enqueueOutbound(specB)) }
        awaitCompleted(b.receiver, specB.transferId)

        // A fresh pairing whose initiator socket is offered to an engine holding B's payload
        // authority: the gate must refuse, because authority is bound to its own session.
        val orphanPair = pairing()
        val orphanInitiator = orphanPair.initiatorResult as? SecurePairingRunResult.Authenticated
            ?: throw AssertionError("orphan initiator pairing failed: ${orphanPair.describeOutcome()}")
        val impostor = LanTransferEngine(
            a.senderStore, AppPrivatePartialStore(File(a.sourceRoot, "impostor-partials")),
            a.receivedDir, api23Clock(),
        )
        val refused = impostor.attach(b.initiator.authority, orphanInitiator.secureSocket) { }
        assertNull("B's authority must not open a session on another pairing's wire", refused)
    }
}
