package app.morsecode.transport.lan.security

import android.content.Context
import android.os.Build
import android.os.Process
import android.provider.DocumentsContract
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.morsecode.core.data.db.MorseDatabase
import app.morsecode.core.data.di.DataModule
import app.morsecode.core.model.SafGrant
import app.morsecode.core.model.SessionDirection
import app.morsecode.core.model.TransferState
import app.morsecode.core.storage.transfer.AppPrivatePartialStore
import app.morsecode.core.storage.transfer.PartialIdentity
import app.morsecode.core.storage.transfer.PublicationOutcome
import app.morsecode.core.storage.transfer.SafDocumentTransferSources
import app.morsecode.core.storage.transfer.SafGrantChecker
import app.morsecode.core.storage.transfer.SafSourceResult
import app.morsecode.core.storage.transfer.SourceFingerprintResult
import app.morsecode.core.storage.transfer.TransferSource
import app.morsecode.core.storage.transfer.TransferStorageError
import app.morsecode.core.transfer.identity.BatchId
import app.morsecode.core.transfer.identity.ChunkSize
import app.morsecode.core.transfer.identity.FileId
import app.morsecode.core.transfer.identity.ProtocolVersion
import app.morsecode.core.transfer.identity.RelativeTransferPath
import app.morsecode.core.transfer.identity.TransferId
import app.morsecode.core.transfer.integrity.Sha256Accumulator
import app.morsecode.core.transfer.integrity.Sha256Digest
import app.morsecode.core.transfer.model.TransferFileDescriptor
import app.morsecode.core.transfer.persistence.StoreReadResult
import app.morsecode.core.transfer.persistence.TransferSnapshotStore
import app.morsecode.core.transfer.protocol.FrameType
import app.morsecode.core.transfer.runtime.PortResult
import app.morsecode.core.transfer.runtime.SingleFileObserver
import app.morsecode.core.transfer.runtime.SingleFileResult
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.core.transfer.session.PayloadTransferDecision
import app.morsecode.core.transfer.session.PayloadTransferGate
import app.morsecode.core.transfer.session.SecureApprovalDecision
import app.morsecode.core.transfer.session.SecureRecordType
import app.morsecode.core.transfer.session.SessionFailureCode
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Genuine two-coordinator Conscrypt/TLS pairing, test-only composition, Android storage and Room v2. */
@RunWith(AndroidJUnit4::class)
class Slice4bCompositionApi23Test {
    private lateinit var context: Context
    private lateinit var root: File
    private val databases = mutableListOf<MorseDatabase>()
    private val databaseNames = mutableListOf<String>()
    private val pairings = mutableListOf<Api23Pairing>()
    private val owners = mutableListOf<Slice4bComposition>()

    @Before
    fun setUp() {
        assertEquals(23, Build.VERSION.SDK_INT)
        context = InstrumentationRegistry.getInstrumentation().targetContext
        root = File(context.cacheDir, "slice4b-composition")
        check(!root.exists() || root.deleteRecursively())
        check(root.mkdirs())
        Slice4bProviderControls.cleanup(context)
    }

    @After
    fun tearDown() {
        owners.forEach { it.close() }
        pairings.forEach { it.close() }
        databases.forEach { it.close() }
        databases.clear()
        databaseNames.forEach { context.deleteDatabase(it) }
        Slice4bProviderControls.cleanup(context)
        check(!root.exists() || root.deleteRecursively())
    }

    private fun bytes(size: Int): ByteArray = ByteArray(size) { ((it * 29 + 7) and 255).toByte() }
    private fun digest(data: ByteArray): Sha256Digest = Sha256Accumulator().update(data).digest()
    private fun database(name: String): MorseDatabase = Room.databaseBuilder(context, MorseDatabase::class.java, name)
        .build().also { databases += it }
    private fun newName(): String = "slice4b-${UUID.randomUUID()}.db".also { databaseNames += it }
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

    private fun safSource(data: ByteArray, pipe: Boolean = false, failAfter: Int? = null): TransferSource {
        val uri = Slice4bProviderControls.seed(context, data, pipe, data.size.toLong(), failAfter)
        val tree = DocumentsContract.buildTreeDocumentUri(Slice4bProviderControls.AUTHORITY, Slice4bProviderControls.ROOT_ID)
        val grant = SafGrant(treeUri = tree.toString(), displayName = "test tree", readWrite = false)
        val result = SafDocumentTransferSources.create(
            resolver = context.contentResolver,
            grants = listOf(grant),
            documentUri = uri,
            relativePath = RelativeTransferPath("fixture.bin"),
            grantChecker = SafGrantChecker { true },
        )
        assertTrue(result is SafSourceResult.Ready)
        return (result as SafSourceResult.Ready).source
    }

    private class OffsetClock(private val actual: MonotonicClock) : MonotonicClock {
        val extra = AtomicLong(0L)
        override fun nowMillis(): Long = actual.nowMillis() + extra.get()
    }

    private object Observer : SingleFileObserver {
        override fun notify(state: TransferState, snapshotVersion: Long): PortResult<Unit> = PortResult.Success(Unit)
        override fun schedule(): PortResult<Unit> = PortResult.Success(Unit)
    }

    private inner class Harness(
        val data: ByteArray,
        overrideSource: TransferSource? = null,
        expected: Sha256Digest = digest(data),
        failPublication: Boolean = false,
        frameFault: Slice4bFrameFault = Slice4bFrameFault.NONE,
    ) {
        val clock = OffsetClock(api23Clock())
        val pair = pairing(clock)
        val initiator = pair.initiatorResult as? SecurePairingRunResult.Authenticated
            ?: throw AssertionError("initiator pairing failed: ${pair.describeOutcome()}")
        val responder = pair.responderResult as? SecurePairingRunResult.Authenticated
            ?: throw AssertionError("responder pairing failed: ${pair.describeOutcome()}")
        val transferId = TransferId("slice4b-transfer")
        val senderName = newName()
        val receiverName = newName()
        val senderDb = database(senderName)
        var receiverDb = database(receiverName)
        val senderStore = store(senderDb)
        var receiverStore = store(receiverDb)
        val sourceFile = File(root, "fixture.bin")
        val source: TransferSource
        val partialStore = AppPrivatePartialStore(File(root, "partials"))
        val identity = PartialIdentity("app_private:slice4b-fixture")
        val published = File(root, "published.bin")
        val senderFrames = mutableListOf<FrameType>()
        val receiverFrames = mutableListOf<FrameType>()
        val controlRecords = mutableListOf<SecureRecordType>()
        var publicationCalls = 0
        val sender: Slice4bComposition
        val receiver: Slice4bComposition

        init {
            assertEquals("TLSv1.3", initiator.secureSocket.session.protocol)
            assertEquals("TLSv1.3", responder.secureSocket.session.protocol)
            assertTrue(PayloadTransferGate.evaluate(initiator.authority.authenticatedControlSession) is PayloadTransferDecision.Refused)
            source = overrideSource ?: run {
                sourceFile.writeBytes(data)
                requireNotNull(app.morsecode.core.storage.transfer.FileBackedTransferSources(root, "slice4b")
                    .create(RelativeTransferPath("fixture.bin")))
            }
            val fingerprint = (source.fingerprint() as SourceFingerprintResult.Available).fingerprint
            val descriptor = TransferFileDescriptor(
                fileId = FileId("slice4b-file"), displayName = "fixture.bin",
                relativePath = RelativeTransferPath("fixture.bin"), mimeType = "application/octet-stream",
                totalBytes = data.size.toLong(), lastModifiedEpochMillis = null, isFolderArchive = false,
                expectedSha256 = expected, chunkSize = ChunkSize(65_536), protocolVersion = ProtocolVersion.CURRENT,
            )
            val destinationFactory = Slice4bDestinationFactory {
                Slice4bOpenedDestination.createFresh(
                    transferId = transferId, totalBytes = data.size.toLong(),
                    store = partialStore, identity = identity,
                    publisher = {
                        publicationCalls++
                        if (failPublication || !partialStore.fileFor(identity).renameTo(published)) {
                            PublicationOutcome.Failed(TransferStorageError.Io("publish"))
                        } else PublicationOutcome.Published
                    },
                )
            }
            val senderClaim = Slice4bComposition.claim(
                pairing = initiator, transferId = transferId, recipientId = null, batchId = BatchId("slice4b"),
                direction = SessionDirection.OUTBOUND, descriptor = descriptor,
                role = Slice4bStorageRole.Sender(source, fingerprint), store = senderStore, observer = Observer,
                clock = clock, onControl = { controlRecords += it.type }, onOutboundType = { senderFrames += it },
                frameFault = frameFault,
            )
            assertTrue("sender claim: $senderClaim", senderClaim is Slice4bClaim.Ready)
            sender = (senderClaim as Slice4bClaim.Ready).owner.also { owners += it }
            val receiverClaim = Slice4bComposition.claim(
                pairing = responder, transferId = transferId, recipientId = null, batchId = BatchId("slice4b"),
                direction = SessionDirection.INBOUND, descriptor = descriptor,
                role = Slice4bStorageRole.Receiver(destinationFactory), store = receiverStore, observer = Observer,
                clock = clock, onControl = { controlRecords += it.type }, onOutboundType = { type ->
                    if (type == FrameType.CHUNK_ACK) {
                        // This hook runs before the mux writes the ACK. Observe
                        // the real Room row and the same partial at that boundary.
                        val persisted = (receiverStore.loadTransfer(transferId) as? StoreReadResult.Found)?.value
                        val confirmed = requireNotNull(persisted).confirmedBytes
                        assertTrue(confirmed > 0L)
                        assertEquals(confirmed, partialStore.fileFor(identity).length())
                    }
                    receiverFrames += type
                },
            )
            assertTrue("receiver claim: $receiverClaim", receiverClaim is Slice4bClaim.Ready)
            receiver = (receiverClaim as Slice4bClaim.Ready).owner.also { owners += it }
        }

        fun receive(owner: Slice4bComposition): Slice4bDispatch = owner.receiveNext(clock.nowMillis() + 15_000L)
        fun payload(owner: Slice4bComposition, expected: SingleFileResult = SingleFileResult.Advanced) {
            val result = receive(owner)
            assertTrue("expected payload dispatch, got $result", result is Slice4bDispatch.Payload)
            assertEquals(expected, (result as Slice4bDispatch.Payload).result)
        }
        fun establish() {
            assertEquals(SingleFileResult.Advanced, receiver.start())
            assertEquals(SingleFileResult.Advanced, sender.start())
            payload(receiver, if (data.isEmpty()) SingleFileResult.WaitingForMetadata else SingleFileResult.Advanced)
            payload(sender)
            payload(receiver)
        }
        fun chunk() {
            assertEquals(SingleFileResult.Advanced, sender.sendNextChunk())
            payload(receiver)
            payload(sender)
        }
        fun finish() {
            while (sender.state() == TransferState.SENDING) chunk()
            assertEquals(TransferState.VERIFYING, sender.state())
            payload(sender) // matching verification, not completion
            assertEquals(TransferState.VERIFYING, sender.state())
            payload(sender) // matching receiver FILE_COMPLETE
            assertEquals(TransferState.COMPLETED, sender.state())
            assertEquals(TransferState.COMPLETED, receiver.state())
        }
        fun reopenReceiver() {
            receiverDb.close()
            databases.remove(receiverDb)
            receiverDb = database(receiverName)
            receiverStore = store(receiverDb)
        }
        fun confirmedInRoom(): Long =
            (receiverStore.loadTransfer(transferId) as StoreReadResult.Found).value.confirmedBytes
    }

    @Test(timeout = 360_000L)
    fun privateFilesOfEveryBoundarySizeCrossRealTlsMuxRuntimeStorageAndReopenRoom() {
        for (size in listOf(0, 1, 65_536, 65_537, 131_089)) {
            val h = Harness(bytes(size))
            h.establish()
            h.finish()
            assertEquals(1, h.publicationCalls)
            assertFalse(h.partialStore.exists(h.identity))
            assertEquals(size.toLong(), h.published.length())
            assertArrayEquals(h.data, h.published.inputStream().use { it.readBytes() })
            assertEquals(digest(h.data), digest(h.published.inputStream().use { it.readBytes() }))
            assertEquals(FrameType.VERIFICATION_RESULT, h.receiverFrames[h.receiverFrames.lastIndex - 1])
            assertEquals(FrameType.FILE_COMPLETE, h.receiverFrames.last())
            assertEquals(1, h.sender.socketCloseCount())
            assertEquals(1, h.receiver.socketCloseCount())
            h.reopenReceiver()
            assertEquals(size.toLong(), h.confirmedInRoom())
            assertEquals(TransferState.COMPLETED, (h.receiverStore.loadTransfer(h.transferId) as StoreReadResult.Found).value.state)
            check(h.published.delete())
        }
        Log.i("Morsec4B", "private_real_tls_runtime_mux_room boundary_sizes=ok reopen_length_digest=ok")
    }

    @Test(timeout = 240_000L)
    fun safSourceAndInterleavedControlUseTheSameAuthenticatedReceiveOwner() {
        val provider = requireNotNull(context.packageManager.resolveContentProvider(Slice4bProviderControls.AUTHORITY, 0))
        assertEquals(Slice4bTestProvider::class.java.name, provider.name)
        assertEquals(Process.myUid(), provider.applicationInfo.uid)
        assertFalse(provider.exported)
        assertFalse(provider.grantUriPermissions)
        val data = bytes(65_537)
        val h = Harness(data, overrideSource = safSource(data))
        h.establish()
        assertEquals(LanMultiplexedSend.Sent, h.sender.sendControl(SecureRecordType.PING))
        val control = h.receive(h.receiver)
        assertEquals(Slice4bDispatch.Control(SecureRecordType.PING), control)
        assertEquals(listOf(SecureRecordType.PING), h.controlRecords)
        h.finish()
        assertArrayEquals(data, h.published.inputStream().use { it.readBytes() })
        assertEquals(2, h.senderFrames.count { it == FrameType.DATA_CHUNK })
        assertTrue(Slice4bProviderControls.readAttempts.get() > 0)
        Log.i("Morsec4B", "saf_source real_resolver typed_reader interleaved_control=ok")
    }

    @Test(timeout = 240_000L)
    fun peerLossAfterOneAcknowledgementRetainsTheReopenedRoomCheckpointAndPartial() {
        val h = Harness(bytes(131_073))
        h.establish()
        h.chunk()
        assertEquals(65_536L, h.receiver.confirmedBytes())
        h.sender.close()
        assertTrue(h.receive(h.receiver) is Slice4bDispatch.Terminal)
        assertFalse(h.receiver.isOpen())
        h.reopenReceiver()
        assertEquals(65_536L, h.confirmedInRoom())
        assertEquals(65_536L, h.partialStore.fileFor(h.identity).length())
        assertFalse(h.published.exists())
        assertEquals(1, h.sender.socketCloseCount())
        assertEquals(1, h.receiver.socketCloseCount())
        Log.i("Morsec4B", "peer_loss room_reopen_last_confirmed=ok unpublished_partial=retained")
    }

    @Test(timeout = 240_000L)
    fun authenticatedExpiryStopsAtTheReopenedLastConfirmedBoundary() {
        val h = Harness(bytes(131_073))
        h.establish()
        h.chunk()
        assertEquals(65_536L, h.receiver.confirmedBytes())
        val acknowledgements = h.receiverFrames.count { it == FrameType.CHUNK_ACK }
        h.clock.extra.addAndGet(1_000_000L)
        assertEquals(
            Slice4bDispatch.Terminal(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED),
            h.receive(h.receiver),
        )
        assertFalse(h.receiver.isOpen())
        // Both owners use this deliberately advanced clock. This local lease
        // check expires the sender; it does not assume that peer socket closure
        // is noticed without another read or write.
        assertFalse(h.sender.isOpen())
        assertEquals(1, h.sender.socketCloseCount())
        assertEquals(acknowledgements, h.receiverFrames.count { it == FrameType.CHUNK_ACK })
        h.reopenReceiver()
        assertEquals(65_536L, h.confirmedInRoom())
        assertEquals(65_536L, h.partialStore.fileFor(h.identity).length())
        assertFalse(h.published.exists())
        assertEquals(1, h.receiver.socketCloseCount())
        Log.i("Morsec4B", "expiry room_reopen_last_confirmed=ok no_late_ack=ok")
    }

    @Test(timeout = 240_000L)
    fun cancellationBeforeFirstCheckpointAbortsTheFreshPartialExactlyOnce() {
        val h = Harness(bytes(1_000))
        h.establish()
        assertTrue(h.partialStore.exists(h.identity))
        h.receiver.close()
        h.receiver.close()
        h.sender.close()
        assertFalse(h.partialStore.exists(h.identity))
        assertFalse(h.published.exists())
        assertEquals(1, h.receiver.socketCloseCount())
        assertTrue(h.responder.authority.isClosed())
        h.reopenReceiver()
        assertEquals(0L, h.confirmedInRoom())
    }

    @Test(timeout = 240_000L)
    fun authenticatedCorruptChunkFailsCrcBeforeDestinationWriteOrAcknowledgement() {
        val h = Harness(bytes(1_000), frameFault = Slice4bFrameFault.CORRUPT_DATA_CHUNK)
        h.establish()
        assertEquals(SingleFileResult.Advanced, h.sender.sendNextChunk())
        assertTrue(h.receive(h.receiver) is Slice4bDispatch.Terminal)
        assertFalse(h.receiverFrames.contains(FrameType.CHUNK_ACK))
        assertFalse(h.published.exists())
        h.reopenReceiver()
        assertEquals(0L, h.confirmedInRoom())
        Log.i("Morsec4B", "authenticated_corrupt_chunk crc_before_write_ack=ok")
    }

    @Test(timeout = 240_000L)
    fun digestMismatchNeverPublishesOrProducesSuccessCompletion() {
        val h = Harness(bytes(1_000), expected = digest(bytes(999)))
        h.establish()
        h.chunk()
        assertEquals(TransferState.FAILED_RETRYABLE, h.receiver.state())
        assertTrue(h.receiverFrames.contains(FrameType.VERIFICATION_RESULT))
        assertFalse(h.receiverFrames.contains(FrameType.FILE_COMPLETE))
        h.payload(h.sender)
        assertFalse(h.sender.state() == TransferState.COMPLETED)
        assertEquals(0, h.publicationCalls)
        assertFalse(h.published.exists())
        h.reopenReceiver()
        assertEquals(1_000L, h.confirmedInRoom())
    }

    @Test(timeout = 240_000L)
    fun failedCommitLeavesProvisionalRoomStateAndNeverEmitsSuccess() {
        val h = Harness(bytes(1_000), failPublication = true)
        h.establish()
        assertEquals(SingleFileResult.Advanced, h.sender.sendNextChunk())
        val delivery = h.receive(h.receiver)
        assertTrue(delivery is Slice4bDispatch.Payload)
        assertTrue((delivery as Slice4bDispatch.Payload).result is SingleFileResult.Halted)
        h.payload(h.sender) // acknowledgement was already sent before verification
        assertTrue(h.receive(h.sender) is Slice4bDispatch.Terminal)
        assertEquals(1, h.publicationCalls)
        assertFalse(h.receiverFrames.contains(FrameType.VERIFICATION_RESULT))
        assertFalse(h.receiverFrames.contains(FrameType.FILE_COMPLETE))
        assertFalse(h.published.exists())
        h.reopenReceiver()
        val snapshot = (h.receiverStore.loadTransfer(h.transferId) as StoreReadResult.Found).value
        assertEquals(TransferState.VERIFYING, snapshot.state)
        assertTrue(snapshot.verification?.allowsCommit == true)
        assertEquals(1_000L, snapshot.confirmedBytes)
        Log.i("Morsec4B", "commit_failure room_reopen_provisional no_success=ok")
    }

    @Test(timeout = 240_000L)
    fun safProviderPrematureEofStopsWithoutCheckpointOrPublication() {
        val data = bytes(1_000)
        val h = Harness(data, overrideSource = safSource(data, pipe = true, failAfter = 400))
        h.establish()
        val result = h.sender.sendNextChunk()
        assertTrue(result is SingleFileResult.Halted)
        assertFalse(h.senderFrames.contains(FrameType.DATA_CHUNK))
        assertTrue(h.receive(h.receiver) is Slice4bDispatch.Terminal)
        assertFalse(h.published.exists())
        h.reopenReceiver()
        assertEquals(0L, h.confirmedInRoom())
        assertNotNull(Slice4bProviderControls.row)
    }
}
