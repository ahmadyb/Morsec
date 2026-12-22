package app.morsecode.transport.lan.security

import app.morsecode.core.model.SessionDirection
import app.morsecode.core.model.TransferState
import app.morsecode.core.storage.transfer.AppPrivatePartialStore
import app.morsecode.core.storage.transfer.FileBackedTransferSources
import app.morsecode.core.storage.transfer.PartialIdentity
import app.morsecode.core.storage.transfer.PublicationOutcome
import app.morsecode.core.storage.transfer.SourceFingerprintResult
import app.morsecode.core.storage.transfer.TransferStorageError
import app.morsecode.core.transfer.effect.TransferEffect
import app.morsecode.core.transfer.error.TransferError
import app.morsecode.core.transfer.identity.BatchId
import app.morsecode.core.transfer.identity.ChunkSize
import app.morsecode.core.transfer.identity.ConfirmedOffset
import app.morsecode.core.transfer.identity.FileId
import app.morsecode.core.transfer.identity.ProtocolVersion
import app.morsecode.core.transfer.identity.RecipientId
import app.morsecode.core.transfer.identity.RelativeTransferPath
import app.morsecode.core.transfer.identity.SessionId
import app.morsecode.core.transfer.identity.TransferId
import app.morsecode.core.transfer.integrity.Sha256Accumulator
import app.morsecode.core.transfer.integrity.Sha256Digest
import app.morsecode.core.transfer.model.TransferFileDescriptor
import app.morsecode.core.transfer.model.TransferSnapshot
import app.morsecode.core.transfer.model.VerificationInfo
import app.morsecode.core.transfer.persistence.RetentionPolicy
import app.morsecode.core.transfer.persistence.SessionSnapshot
import app.morsecode.core.transfer.persistence.StoreReadResult
import app.morsecode.core.transfer.persistence.StoreResult
import app.morsecode.core.transfer.persistence.TransferSnapshotStore
import app.morsecode.core.transfer.protocol.FrameType
import app.morsecode.core.transfer.runtime.PortResult
import app.morsecode.core.transfer.runtime.SingleFileObserver
import app.morsecode.core.transfer.runtime.SingleFileResult
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.core.transfer.session.PayloadTransferDecision
import app.morsecode.core.transfer.session.PayloadTransferGate
import app.morsecode.core.transfer.session.SecureRecordDirection
import app.morsecode.core.transfer.session.SecureRecordType
import app.morsecode.core.transfer.session.SessionFailureCode
import app.morsecode.transport.lan.security.pairing.DeterministicPairingChannel
import app.morsecode.transport.lan.security.pairing.PakeLink
import app.morsecode.transport.lan.security.pairing.SocketPairingExchangeIo
import app.morsecode.transport.lan.security.pairing.SocketPairingRecordIo
import app.morsecode.transport.lan.security.pairing.authenticated
import app.morsecode.transport.lan.security.pairing.runPairing
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * JVM composition test: real PAKE, authority, control/payload AEAD, MSC1/MPL1,
 * sockets, typed runtime and file-backed storage. TLS/exporter and Android APIs
 * are explicitly test substitutes; only the API-23 suite exercises Conscrypt.
 * The socket used for the PAKE framing is the same one handed to the mux.
 * Robolectric must not install the Android Conscrypt provider on the host JVM:
 * its native library is Android-only. The API-23 suite exercises real Conscrypt.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23])
@ConscryptMode(ConscryptMode.Mode.OFF)
class Slice4bCompositionTest {
    private val roots = mutableListOf<File>()
    private val harnesses = mutableListOf<Harness>()

    @After
    fun cleanup() {
        harnesses.forEach { it.close() }
        roots.forEach { check(!it.exists() || it.deleteRecursively()) }
    }

    private fun bytes(size: Int): ByteArray = ByteArray(size) { ((it * 31 + 13) and 255).toByte() }
    private fun digest(bytes: ByteArray): Sha256Digest = Sha256Accumulator().update(bytes).digest()
    private fun root(): File = Files.createTempDirectory("slice4b-jvm-").toFile().also { roots += it }

    /** SSLSocket-shaped transport used only to exercise the same socket without claiming TLS. */
    private class PlainSocket(private val socket: Socket) : SSLSocket() {
        val closeCalls = AtomicInteger()
        val blockedWriteEntered = CountDownLatch(1)
        private val blockedWriteReleased = CountDownLatch(1)
        private val readEntered = CountDownLatch(1)
        private val readThread = AtomicReference<Thread>()
        @Volatile var blockWrites = false
        @Volatile var observeReads = false
        private val input by lazy {
            val delegate = socket.getInputStream()
            object : InputStream() {
                private fun entered() {
                    if (observeReads) {
                        readThread.set(Thread.currentThread())
                        readEntered.countDown()
                    }
                }
                override fun read(): Int { entered(); return delegate.read() }
                override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                    entered()
                    return delegate.read(bytes, offset, count)
                }
            }
        }
        private val output by lazy {
            object : OutputStream() {
                override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                override fun write(bytes: ByteArray, offset: Int, count: Int) {
                    if (blockWrites) {
                        blockedWriteEntered.countDown()
                        if (!blockedWriteReleased.await(10, TimeUnit.SECONDS)) throw IOException("fixture timeout")
                        throw IOException("fixture socket closed")
                    }
                    socket.getOutputStream().write(bytes, offset, count)
                }
                override fun flush() = socket.getOutputStream().flush()
            }
        }
        /** Confirm the caller actually reached the JDK socket read, not just the executor. */
        fun awaitSocketRead(): Boolean {
            if (!readEntered.await(5, TimeUnit.SECONDS)) return false
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                if (readThread.get()?.stackTrace?.any { frame ->
                        (frame.className.startsWith("sun.nio.ch.") &&
                            (frame.methodName.contains("read", ignoreCase = true) || frame.methodName == "poll")) ||
                            (frame.className.contains("SocketInputStream") && frame.methodName == "read")
                    } == true
                ) return true
                Thread.yield()
            }
            return false
        }
        override fun getInputStream(): InputStream = input
        override fun getOutputStream(): OutputStream = output
        override fun setSoTimeout(value: Int) { socket.soTimeout = value }
        override fun getSoTimeout(): Int = socket.soTimeout
        override fun setSoLinger(on: Boolean, linger: Int) = socket.setSoLinger(on, linger)
        override fun shutdownInput() = socket.shutdownInput()
        override fun shutdownOutput() = socket.shutdownOutput()
        override fun isClosed(): Boolean = socket.isClosed
        override fun close() {
            closeCalls.incrementAndGet()
            try { socket.close() } finally { blockedWriteReleased.countDown() }
        }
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

    /** One-row test double with the same predecessor/checkpoint rules as the Room contract. */
    private class TestStore(private val label: String, private val trace: MutableList<String>) : TransferSnapshotStore {
        var row: TransferSnapshot? = null
        var failCheckpoint = false
        var failAfterCheckpoint = false
        var afterCheckpoint: (() -> Unit)? = null
        var afterTransition: ((TransferSnapshot) -> Unit)? = null
        var failAfterTransition: ((TransferSnapshot) -> Boolean)? = null
        override fun loadTransfer(transferId: TransferId): StoreReadResult<TransferSnapshot> =
            row?.takeIf { it.transferId == transferId }?.let { StoreReadResult.Found(it) } ?: StoreReadResult.Missing
        override fun saveTransition(previous: TransferSnapshot?, current: TransferSnapshot, effects: List<TransferEffect>): StoreResult {
            if (row != previous) return StoreResult.Failed(TransferError.PersistenceConflict("predecessor"))
            row = current
            trace += "$label.save.${current.state}.${current.confirmedBytes}"
            afterTransition?.invoke(current)
            return if (failAfterTransition?.invoke(current) == true) {
                StoreResult.Failed(TransferError.PersistenceFailure("saved", false))
            } else StoreResult.Ok
        }
        override fun saveCheckpoint(transferId: TransferId, confirmedOffset: ConfirmedOffset): StoreResult {
            val current = row ?: return StoreResult.Failed(TransferError.PersistenceConflict("missing"))
            if (failCheckpoint || transferId != current.transferId || confirmedOffset.value < current.confirmedBytes ||
                confirmedOffset.value > current.optimisticBytes || confirmedOffset.value > current.totalBytes
            ) return StoreResult.Failed(TransferError.PersistenceFailure("checkpointed", false))
            row = current.copy(confirmedBytes = confirmedOffset.value)
            trace += "$label.checkpoint.${confirmedOffset.value}"
            afterCheckpoint?.invoke()
            return if (failAfterCheckpoint) {
                StoreResult.Failed(TransferError.PersistenceFailure("checkpointed", false))
            } else StoreResult.Ok
        }
        override fun loadSession(sessionId: SessionId): StoreReadResult<SessionSnapshot> = StoreReadResult.Missing
        override fun saveVerificationResult(transferId: TransferId, result: VerificationInfo): StoreResult =
            StoreResult.Failed(TransferError.PersistenceConflict("unsupported"))
        override fun listResumable(sessionId: SessionId): StoreReadResult<List<TransferSnapshot>> = StoreReadResult.Missing
        override fun removeTerminal(transferId: TransferId, policy: RetentionPolicy): StoreResult =
            StoreResult.Failed(TransferError.PersistenceConflict("unsupported"))
    }

    private class OffsetClock(private val delegate: MonotonicClock) : MonotonicClock {
        val extra = AtomicLong(0L)
        override fun nowMillis(): Long = delegate.nowMillis() + extra.get()
    }

    private class ManualScheduler : DeadlineScheduler {
        private class Entry(val task: Runnable, val cancelled: AtomicBoolean = AtomicBoolean(false))
        private val entries = mutableListOf<Entry>()
        override fun schedule(delayMillis: Long, task: Runnable): DeadlineTask {
            val entry = Entry(task)
            synchronized(entries) { entries += entry }
            return DeadlineTask { entry.cancelled.set(true) }
        }
        fun expire(index: Int) {
            val entry = synchronized(entries) { entries[index] }
            if (!entry.cancelled.get()) entry.task.run()
        }
    }

    private object Observer : SingleFileObserver {
        override fun notify(state: TransferState, snapshotVersion: Long): PortResult<Unit> = PortResult.Success(Unit)
        override fun schedule(): PortResult<Unit> = PortResult.Success(Unit)
    }

    private inner class Harness(
        val data: ByteArray,
        expectedDigest: Sha256Digest = digest(data),
        val fault: Slice4bFrameFault = Slice4bFrameFault.NONE,
        var failPublication: Boolean = false,
        val opened: CountDownLatch? = null,
        val resumeOpen: CountDownLatch? = null,
        val scheduler: DeadlineScheduler = SharedDeadlineScheduler,
        val controlAction: (() -> Unit)? = null,
    ) : AutoCloseable {
        val directory = root()
        val trace = mutableListOf<String>()
        val link = PakeLink()
        val clock = OffsetClock(link.clock)
        val transferId = TransferId("one-file")
        val senderStore = TestStore("sender", trace)
        val receiverStore = TestStore("receiver", trace)
        val partialStore = AppPrivatePartialStore(File(directory, "partials"))
        val identity = PartialIdentity("app_private:one-file")
        val published = File(directory, "published.bin")
        val senderFrames = mutableListOf<FrameType>()
        val receiverFrames = mutableListOf<FrameType>()
        val controls = mutableListOf<SecureRecordType>()
        var publishCalls = 0
        val left: PlainSocket
        val right: PlainSocket
        val initiator: SecurePairingRunResult.Authenticated
        val responder: SecurePairingRunResult.Authenticated
        val descriptor: TransferFileDescriptor
        val sender: Slice4bComposition
        val receiver: Slice4bComposition

        init {
            val listener = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)) }
            val client = Socket().apply { connect(listener.localSocketAddress, 5_000) }
            val peer = listener.accept()
            listener.close()
            left = PlainSocket(client)
            right = PlainSocket(peer)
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
            initiator = SecurePairingRunResult.Authenticated(left, authenticated(outcomes.first).authority)
            responder = SecurePairingRunResult.Authenticated(right, authenticated(outcomes.second).authority)
            assertTrue(PayloadTransferGate.evaluate(initiator.authority.authenticatedControlSession) is PayloadTransferDecision.Refused)
            File(directory, "source.bin").writeBytes(data)
            val source = requireNotNull(FileBackedTransferSources(directory, "slice4b").create(RelativeTransferPath("source.bin")))
            val fingerprint = (source.fingerprint() as SourceFingerprintResult.Available).fingerprint
            descriptor = TransferFileDescriptor(
                fileId = FileId("file"), displayName = "source.bin", relativePath = RelativeTransferPath("source.bin"),
                mimeType = "application/octet-stream", totalBytes = data.size.toLong(), lastModifiedEpochMillis = null,
                isFolderArchive = false, expectedSha256 = expectedDigest, chunkSize = ChunkSize(65_536),
                protocolVersion = ProtocolVersion.CURRENT,
            )
            val factory = Slice4bDestinationFactory {
                val result = Slice4bOpenedDestination.createFresh(
                    transferId, data.size.toLong(), partialStore, identity,
                    publisher = {
                        trace += "receiver.commit"
                        publishCalls++
                        if (failPublication || !partialStore.fileFor(identity).renameTo(published)) {
                            PublicationOutcome.Failed(TransferStorageError.Io("publish"))
                        } else PublicationOutcome.Published
                    },
                )
                opened?.countDown()
                resumeOpen?.await(10, TimeUnit.SECONDS)
                result
            }
            val senderClaim = Slice4bComposition.claim(
                initiator, transferId, null, BatchId("batch"), SessionDirection.OUTBOUND, descriptor,
                Slice4bStorageRole.Sender(source, fingerprint), senderStore, Observer, clock,
                onControl = { controls += it.type; controlAction?.invoke() },
                onOutboundType = { senderFrames += it; trace += "sender.send.$it" },
                frameFault = fault, scheduler = scheduler,
            )
            assertTrue("sender claim: $senderClaim", senderClaim is Slice4bClaim.Ready)
            sender = (senderClaim as Slice4bClaim.Ready).owner
            val receiverClaim = Slice4bComposition.claim(
                responder, transferId, null, BatchId("batch"), SessionDirection.INBOUND, descriptor,
                Slice4bStorageRole.Receiver(factory), receiverStore, Observer, clock,
                onControl = { controls += it.type; controlAction?.invoke() }, onOutboundType = {
                    if (it == FrameType.CHUNK_ACK) {
                        val confirmed = requireNotNull(receiverStore.row).confirmedBytes
                        assertTrue("ACK requires checkpoint and flushed physical bytes", confirmed > 0L)
                        assertEquals(confirmed, partialStore.fileFor(identity).length())
                    }
                    receiverFrames += it
                    trace += "receiver.send.$it"
                }, scheduler = scheduler,
            )
            assertTrue("receiver claim: $receiverClaim", receiverClaim is Slice4bClaim.Ready)
            receiver = (receiverClaim as Slice4bClaim.Ready).owner
            harnesses += this
        }

        fun next(owner: Slice4bComposition): Slice4bDispatch = owner.receiveNext(clock.nowMillis() + 8_000L)
        fun payload(owner: Slice4bComposition, expected: SingleFileResult = SingleFileResult.Advanced) {
            val dispatch = next(owner)
            assertTrue("expected payload dispatch, got $dispatch", dispatch is Slice4bDispatch.Payload)
            assertEquals(expected, (dispatch as Slice4bDispatch.Payload).result)
        }
        fun begin() {
            assertEquals(SingleFileResult.Advanced, receiver.start())
            assertEquals(SingleFileResult.Advanced, sender.start())
        }
        fun establish() {
            begin()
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
            payload(sender)
            assertEquals(TransferState.VERIFYING, sender.state())
            payload(sender)
            assertEquals(TransferState.COMPLETED, sender.state())
            assertEquals(TransferState.COMPLETED, receiver.state())
        }
        override fun close() {
            sender.close()
            receiver.close()
            initiator.authority.close()
            responder.authority.close()
            left.close()
            right.close()
        }
    }

    @Test(timeout = 240_000L)
    fun boundarySizesUseRealPakeAuthorityMuxRuntimeAndPrivateFile() {
        for (size in listOf(0, 1, 65_536, 65_537, 131_089)) {
            val h = Harness(bytes(size))
            h.establish()
            h.finish()
            assertArrayEquals(h.data, h.published.readBytes())
            assertEquals(size.toLong(), h.published.length())
            assertEquals(1, h.publishCalls)
            assertEquals(size.toLong(), h.receiverStore.row?.confirmedBytes)
            assertEquals(FrameType.VERIFICATION_RESULT, h.receiverFrames[h.receiverFrames.lastIndex - 1])
            assertEquals(FrameType.FILE_COMPLETE, h.receiverFrames.last())
            assertFalse(h.partialStore.exists(h.identity))
            assertEquals(1, h.sender.socketCloseCount())
            assertEquals(1, h.receiver.socketCloseCount())
            assertEquals(1, h.left.closeCalls.get())
            assertEquals(1, h.right.closeCalls.get())
            if (size > 0) {
                val checkpoint = h.trace.indexOfFirst { it.startsWith("receiver.checkpoint.") }
                val ack = h.trace.indexOf("receiver.send.CHUNK_ACK")
                assertTrue(checkpoint >= 0 && checkpoint < ack)
            }
            assertTrue(h.trace.indexOf("receiver.commit") < h.trace.indexOf("receiver.send.VERIFICATION_RESULT"))
        }
    }

    @Test(timeout = 120_000L)
    fun oneReaderDispatchesInterleavedControlAndPayload() {
        val h = Harness(bytes(65_537))
        h.establish()
        assertTrue(h.sender.sendControl(SecureRecordType.PING) is LanMultiplexedSend.Sent)
        assertEquals(Slice4bDispatch.Control(SecureRecordType.PING), h.next(h.receiver))
        assertEquals(listOf(SecureRecordType.PING), h.controls)
        h.finish()
        assertArrayEquals(h.data, h.published.readBytes())
        assertEquals(2, h.senderFrames.count { it == FrameType.DATA_CHUNK })
    }

    @Test(timeout = 120_000L)
    fun authenticatedCorruptChunkIsRejectedBeforeWriteCheckpointAndAck() {
        val h = Harness(bytes(1_000), fault = Slice4bFrameFault.CORRUPT_DATA_CHUNK)
        h.establish()
        assertEquals(SingleFileResult.Advanced, h.sender.sendNextChunk())
        assertTrue(h.next(h.receiver) is Slice4bDispatch.Terminal)
        assertFalse(h.receiverFrames.contains(FrameType.CHUNK_ACK))
        assertEquals(0L, h.receiverStore.row?.confirmedBytes)
        assertFalse(h.partialStore.exists(h.identity))
        assertFalse(h.published.exists())
    }

    @Test(timeout = 120_000L)
    fun authenticatedFramesForAnotherTransferOrRecipientCannotReachStorage() {
        for (fault in listOf(Slice4bFrameFault.WRONG_TRANSFER, Slice4bFrameFault.WRONG_RECIPIENT)) {
            val h = Harness(bytes(1_000), fault = fault)
            h.establish()
            assertEquals(SingleFileResult.Advanced, h.sender.sendNextChunk())
            val result = h.next(h.receiver)
            assertTrue(result is Slice4bDispatch.Payload && result.result is SingleFileResult.Halted)
            assertEquals(0L, h.receiverStore.row?.confirmedBytes)
            assertFalse(h.receiverFrames.contains(FrameType.CHUNK_ACK))
            assertFalse(h.partialStore.exists(h.identity))
            assertFalse(h.published.exists())
        }
    }

    @Test(timeout = 120_000L)
    fun existingPartialCannotBeAdoptedOrDeletedByAFreshSession() {
        val h = Harness(bytes(1_000))
        val stale = h.partialStore.fileFor(h.identity)
        check(stale.parentFile!!.mkdirs())
        val retained = bytes(73)
        stale.writeBytes(retained)
        h.begin()
        val result = h.next(h.receiver)
        assertTrue(result is Slice4bDispatch.Payload && result.result is SingleFileResult.Halted)
        assertFalse(h.receiver.isOpen())
        assertArrayEquals(retained, stale.readBytes())
        assertFalse(h.published.exists())
    }

    @Test(timeout = 120_000L)
    fun sourceChangedBeforeOpenCannotSendFileBytes() {
        val h = Harness(bytes(1_000))
        h.begin()
        h.payload(h.receiver)
        File(h.directory, "source.bin").writeBytes(bytes(1_001))
        val result = h.next(h.sender)
        assertTrue(result is Slice4bDispatch.Payload && result.result is SingleFileResult.Halted)
        // The reducer emits metadata before opening the source; no file bytes follow.
        assertTrue(h.senderFrames.contains(FrameType.FILE_METADATA))
        assertFalse(h.senderFrames.contains(FrameType.DATA_CHUNK))
        assertFalse(h.published.exists())
    }

    @Test(timeout = 120_000L)
    fun digestMismatchSendsOnlyNegativeVerificationAndEndsWithoutPublication() {
        val h = Harness(bytes(1_000), expectedDigest = digest(bytes(999)))
        h.establish()
        h.chunk()
        assertEquals(TransferState.FAILED_RETRYABLE, h.receiver.state())
        assertFalse(h.receiver.isOpen())
        assertTrue(h.receiverFrames.contains(FrameType.VERIFICATION_RESULT))
        assertFalse(h.receiverFrames.contains(FrameType.FILE_COMPLETE))
        h.payload(h.sender)
        assertFalse(h.sender.isOpen())
        assertEquals(0, h.publishCalls)
        assertTrue(h.partialStore.exists(h.identity))
        assertFalse(h.published.exists())
    }

    @Test(timeout = 120_000L)
    fun checkpointFailureCannotSendAckOrPublish() {
        val h = Harness(bytes(1_000))
        h.establish()
        h.receiverStore.failCheckpoint = true
        assertEquals(SingleFileResult.Advanced, h.sender.sendNextChunk())
        val result = h.next(h.receiver)
        assertTrue(result is Slice4bDispatch.Payload && result.result is SingleFileResult.Halted)
        assertEquals(0L, h.receiverStore.row?.confirmedBytes)
        assertFalse(h.receiverFrames.contains(FrameType.CHUNK_ACK))
        assertEquals(0, h.publishCalls)
        // A refusal may have an ambiguous persistence outcome; do not delete
        // the physical partial solely because this fixture returned failure.
        assertTrue(h.partialStore.exists(h.identity))
        assertFalse(h.published.exists())
    }

    @Test(timeout = 120_000L)
    fun checkpointExceptionAfterCommitRetainsPartialWithoutSendingAck() {
        val h = Harness(bytes(1_000))
        h.establish()
        h.receiverStore.afterCheckpoint = { throw IOException("deliberately ambiguous") }
        assertEquals(SingleFileResult.Advanced, h.sender.sendNextChunk())
        val result = h.next(h.receiver)
        assertTrue(result is Slice4bDispatch.Payload && result.result is SingleFileResult.Halted)
        assertEquals(1_000L, h.receiverStore.row?.confirmedBytes)
        assertEquals(1_000L, h.partialStore.fileFor(h.identity).length())
        assertTrue(h.partialStore.exists(h.identity))
        assertFalse(h.receiverFrames.contains(FrameType.CHUNK_ACK))
        assertFalse(h.published.exists())
    }

    @Test(timeout = 120_000L)
    fun typedCheckpointFailureAfterCommitRemainsUnknownAndNeverAcknowledges() {
        val h = Harness(bytes(1_000))
        h.establish()
        h.receiverStore.failAfterCheckpoint = true
        assertEquals(SingleFileResult.Advanced, h.sender.sendNextChunk())
        val dispatch = h.next(h.receiver)
        assertTrue(dispatch is Slice4bDispatch.Payload && dispatch.result is SingleFileResult.Halted)
        val result = (dispatch as Slice4bDispatch.Payload).result as SingleFileResult.Halted
        assertEquals(null, result.reportedEvent)
        assertTrue(result.requiresReconciliation)
        assertEquals(1_000L, h.receiverStore.row?.confirmedBytes)
        assertEquals(1_000L, h.partialStore.fileFor(h.identity).length())
        assertTrue(h.partialStore.exists(h.identity))
        assertFalse(h.receiverFrames.contains(FrameType.CHUNK_ACK))
        assertFalse(h.published.exists())
    }

    @Test(timeout = 120_000L)
    fun changedSourceIsRejectedByWholeFileVerificationDespiteValidChunkCrc() {
        val h = Harness(bytes(1_000))
        h.establish()
        File(h.directory, "source.bin").writeBytes(bytes(1_000).also { it[0] = (it[0].toInt() xor 1).toByte() })
        h.chunk()
        assertEquals(TransferState.FAILED_RETRYABLE, h.receiver.state())
        assertFalse(h.receiverFrames.contains(FrameType.FILE_COMPLETE))
        assertEquals(0, h.publishCalls)
        assertFalse(h.published.exists())
    }

    @Test(timeout = 120_000L)
    fun verifiedPartialChangedBeforeCommitCannotBePublished() {
        val h = Harness(bytes(1_000))
        h.establish()
        var changed = false
        h.receiverStore.afterTransition = { snapshot ->
            if (!changed && snapshot.state == TransferState.VERIFYING && snapshot.verification?.allowsCommit == true) {
                changed = true
                h.partialStore.fileFor(h.identity).writeBytes(ByteArray(1_000) { 9 })
            }
        }
        assertEquals(SingleFileResult.Advanced, h.sender.sendNextChunk())
        val result = h.next(h.receiver)
        assertTrue(changed)
        assertTrue(result is Slice4bDispatch.Payload && result.result is SingleFileResult.Halted)
        assertEquals(0, h.publishCalls)
        assertFalse(h.receiverFrames.contains(FrameType.VERIFICATION_RESULT))
        assertFalse(h.receiverFrames.contains(FrameType.FILE_COMPLETE))
        assertFalse(h.published.exists())
    }

    @Test(timeout = 120_000L)
    fun commitFailureKeepsProvisionalStateAndNeverReportsSuccess() {
        val h = Harness(bytes(1_000), failPublication = true)
        h.establish()
        assertEquals(SingleFileResult.Advanced, h.sender.sendNextChunk())
        val result = h.next(h.receiver)
        assertTrue(result is Slice4bDispatch.Payload && result.result is SingleFileResult.Halted)
        h.payload(h.sender) // ACK precedes verification and publication.
        assertTrue(h.next(h.sender) is Slice4bDispatch.Terminal)
        assertEquals(1, h.publishCalls)
        assertEquals(TransferState.VERIFYING, h.receiverStore.row?.state)
        assertTrue(h.receiverStore.row?.verification?.allowsCommit == true)
        assertFalse(h.receiverFrames.contains(FrameType.VERIFICATION_RESULT))
        assertFalse(h.receiverFrames.contains(FrameType.FILE_COMPLETE))
        assertFalse(h.published.exists())
    }

    @Test(timeout = 120_000L)
    fun typedFailureAfterPublishedCompletionRemainsUnknownAndNeverSendsSuccess() {
        val h = Harness(bytes(1_000))
        h.establish()
        h.receiverStore.failAfterTransition = { it.state == TransferState.COMPLETED }
        assertEquals(SingleFileResult.Advanced, h.sender.sendNextChunk())
        val dispatch = h.next(h.receiver)
        assertTrue(dispatch is Slice4bDispatch.Payload && dispatch.result is SingleFileResult.Halted)
        val result = (dispatch as Slice4bDispatch.Payload).result as SingleFileResult.Halted
        assertEquals(null, result.reportedEvent)
        assertTrue(result.requiresReconciliation)
        h.payload(h.sender) // The already-checkpointed ACK preceded publication.
        assertTrue(h.next(h.sender) is Slice4bDispatch.Terminal)
        assertEquals(TransferState.COMPLETED, h.receiverStore.row?.state)
        assertArrayEquals(h.data, h.published.readBytes())
        assertEquals(1, h.publishCalls)
        assertFalse(h.receiverFrames.contains(FrameType.VERIFICATION_RESULT))
        assertFalse(h.receiverFrames.contains(FrameType.FILE_COMPLETE))
    }

    @Test(timeout = 120_000L)
    fun expiryDuringSuccessfulCheckpointKeepsThePersistedPartialAndSendsNoAck() {
        val h = Harness(bytes(65_537))
        h.establish()
        h.receiverStore.afterCheckpoint = { h.clock.extra.addAndGet(1_000_000L) }
        assertEquals(SingleFileResult.Advanced, h.sender.sendNextChunk())
        val result = h.next(h.receiver)
        assertEquals(Slice4bDispatch.Terminal(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED), result)
        assertEquals(65_536L, h.receiverStore.row?.confirmedBytes)
        assertTrue(h.partialStore.exists(h.identity))
        assertEquals(65_536L, h.partialStore.fileFor(h.identity).length())
        assertFalse(h.receiverFrames.contains(FrameType.CHUNK_ACK))
        assertFalse(h.published.exists())
        assertEquals(1, h.receiver.socketCloseCount())
    }

    @Test(timeout = 120_000L)
    fun cancellationWhileDestinationOpenIsInFlightDisposesTheLateSession() {
        val opened = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val h = Harness(bytes(1_000), opened = opened, resumeOpen = resume)
        h.begin()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val received = executor.submit<Slice4bDispatch> { h.next(h.receiver) }
            assertTrue(opened.await(10, TimeUnit.SECONDS))
            assertTrue(h.partialStore.exists(h.identity))
            h.receiver.close()
            resume.countDown()
            received.get(10, TimeUnit.SECONDS)
            assertFalse(h.partialStore.exists(h.identity))
            assertEquals(1, h.receiver.socketCloseCount())
            assertTrue(h.responder.authority.isClosed())
        } finally {
            resume.countDown()
            executor.shutdownNow()
        }
    }

    @Test(timeout = 120_000L)
    fun cancellationUnblocksTheOnlyReceiveOwnerAndClosesOnce() {
        val h = Harness(bytes(1_000))
        h.establish()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val entered = CountDownLatch(1)
            val received = executor.submit<Slice4bDispatch> { entered.countDown(); h.next(h.receiver) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            h.receiver.close()
            assertTrue(received.get(10, TimeUnit.SECONDS) is Slice4bDispatch.Terminal)
            h.receiver.close()
            assertEquals(1, h.receiver.socketCloseCount())
            assertTrue(h.responder.authority.isClosed())
            assertFalse(h.partialStore.exists(h.identity))
        } finally { executor.shutdownNow() }
    }

    @Test(timeout = 120_000L)
    fun controlCallbackCannotAuthorizeWorkAfterExpiry() {
        lateinit var h: Harness
        h = Harness(bytes(1_000), controlAction = { h.clock.extra.addAndGet(1_000_000L) })
        h.establish()
        assertTrue(h.sender.sendControl(SecureRecordType.PING) is LanMultiplexedSend.Sent)
        assertEquals(
            Slice4bDispatch.Terminal(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED),
            h.next(h.receiver),
        )
        assertFalse(h.receiver.isOpen())
        assertEquals(1, h.receiver.socketCloseCount())
        assertFalse(h.published.exists())
    }

    @Test(timeout = 120_000L)
    fun scheduledExpiryInterruptsAnAlreadyBlockedSocketReadAndClosesOnce() {
        val scheduler = ManualScheduler()
        val h = Harness(bytes(1_000), scheduler = scheduler)
        h.establish()
        h.right.observeReads = true
        val executor = Executors.newSingleThreadExecutor()
        try {
            val received = executor.submit<Slice4bDispatch> { h.next(h.receiver) }
            // This observes the actual loopback socket read, not merely the
            // worker starting or a synthetic latch in place of socket I/O.
            assertTrue("receiver did not enter the JDK socket read", h.right.awaitSocketRead())
            assertFalse(received.isDone)
            h.clock.extra.addAndGet(1_000_000L)
            scheduler.expire(1) // the receiver's lifetime task
            assertTrue(received.get(10, TimeUnit.SECONDS) is Slice4bDispatch.Terminal)
            assertFalse(h.receiver.isOpen())
            assertEquals(1, h.receiver.socketCloseCount())
            assertEquals(1, h.right.closeCalls.get())
            assertTrue(h.responder.authority.isClosed())
            assertEquals(0L, h.receiverStore.row?.confirmedBytes)
            assertFalse(h.partialStore.exists(h.identity))
            assertFalse(h.published.exists())
        } finally {
            h.receiver.close()
            executor.shutdownNow()
        }
    }

    @Test(timeout = 120_000L)
    fun concurrentClosesDuringCommittedCheckpointRetainPartialAndNeverAcknowledge() {
        val h = Harness(bytes(65_537))
        h.establish()
        val checkpointEntered = CountDownLatch(1)
        val releaseCheckpoint = CountDownLatch(1)
        h.receiverStore.afterCheckpoint = {
            checkpointEntered.countDown()
            if (!releaseCheckpoint.await(10, TimeUnit.SECONDS)) throw IOException("fixture timeout")
        }
        assertEquals(SingleFileResult.Advanced, h.sender.sendNextChunk())
        val executor = Executors.newFixedThreadPool(5)
        try {
            val received = executor.submit<Slice4bDispatch> { h.next(h.receiver) }
            assertTrue(checkpointEntered.await(10, TimeUnit.SECONDS))
            assertEquals(65_536L, h.receiverStore.row?.confirmedBytes)
            assertTrue(h.partialStore.exists(h.identity))
            // One caller owns receive and all runtime effects. A second reader
            // and a competing sender cannot interleave with the blocked save.
            assertEquals(Slice4bDispatch.Busy, h.next(h.receiver))
            assertTrue(h.receiver.sendControl(SecureRecordType.PING) is LanMultiplexedSend.Refused)
            val ready = CountDownLatch(4)
            val race = CountDownLatch(1)
            val closers = (0 until 4).map {
                executor.submit {
                    ready.countDown()
                    check(race.await(10, TimeUnit.SECONDS))
                    h.receiver.close()
                }
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            race.countDown()
            closers.forEach { it.get(10, TimeUnit.SECONDS) }
            assertFalse(h.receiver.isOpen())
            assertFalse(received.isDone)
            assertTrue(h.partialStore.exists(h.identity))
            releaseCheckpoint.countDown()
            assertTrue(received.get(10, TimeUnit.SECONDS) is Slice4bDispatch.Terminal)
            assertTrue(h.responder.authority.isClosed())
            assertEquals(1, h.receiver.socketCloseCount())
            assertEquals(1, h.right.closeCalls.get())
            assertEquals(65_536L, h.receiverStore.row?.confirmedBytes)
            assertEquals(65_536L, h.partialStore.fileFor(h.identity).length())
            assertFalse(h.receiverFrames.contains(FrameType.CHUNK_ACK))
            assertFalse(h.published.exists())
            assertTrue(h.next(h.sender) is Slice4bDispatch.Terminal)
        } finally {
            releaseCheckpoint.countDown()
            executor.shutdownNow()
        }
    }

    @Test(timeout = 120_000L)
    fun scheduledExpiryInterruptsAnInFlightWriteAndClosesTheUnderlyingSocketOnce() {
        val scheduler = ManualScheduler()
        val h = Harness(bytes(65_537), scheduler = scheduler)
        h.establish()
        h.left.blockWrites = true
        val executor = Executors.newSingleThreadExecutor()
        try {
            val sending = executor.submit<SingleFileResult> { h.sender.sendNextChunk() }
            assertTrue(h.left.blockedWriteEntered.await(10, TimeUnit.SECONDS))
            h.clock.extra.addAndGet(1_000_000L)
            scheduler.expire(0)
            assertTrue(sending.get(10, TimeUnit.SECONDS) is SingleFileResult.Halted)
            assertFalse(h.sender.isOpen())
            assertEquals(1, h.sender.socketCloseCount())
            assertEquals(1, h.left.closeCalls.get())
            assertTrue(h.initiator.authority.isClosed())
            assertEquals(0L, h.receiverStore.row?.confirmedBytes)
            assertFalse(h.published.exists())
        } finally {
            h.sender.close()
            executor.shutdownNow()
        }
    }

    @Test(timeout = 120_000L)
    fun sessionCloseAndTimeoutEndTheWholeOwner() {
        val h = Harness(bytes(1_000))
        h.establish()
        assertTrue(h.sender.sendControl(SecureRecordType.SESSION_CLOSE) is LanMultiplexedSend.Sent)
        assertEquals(Slice4bDispatch.Terminal(SessionFailureCode.OPERATION_CANCELLED), h.next(h.receiver))
        assertFalse(h.sender.isOpen())
        assertFalse(h.receiver.isOpen())
        assertEquals(1, h.sender.socketCloseCount())
        assertEquals(1, h.receiver.socketCloseCount())
        val other = Harness(bytes(1_000))
        other.establish()
        val result = other.receiver.receiveNext(other.clock.nowMillis() + 100L)
        assertEquals(Slice4bDispatch.Terminal(SessionFailureCode.CONTROL_TIMEOUT), result)
        assertFalse(other.receiver.isOpen())
    }

    @Test(timeout = 120_000L)
    fun singleUseAuthorityAndUnsupportedOperationsCannotCreateAnotherDelivery() {
        val h = Harness(bytes(1))
        for (operation in Slice4bUnsupported.entries) assertEquals(Slice4bUnsupportedResult(operation), h.sender.refuse(operation))
        val source = requireNotNull(FileBackedTransferSources(h.directory, "slice4b").create(RelativeTransferPath("source.bin")))
        val fingerprint = (source.fingerprint() as SourceFingerprintResult.Available).fingerprint
        val duplicate = Slice4bComposition.claim(
            h.initiator, h.transferId, null, BatchId("batch"), SessionDirection.OUTBOUND, h.descriptor,
            Slice4bStorageRole.Sender(source, fingerprint), h.senderStore, Observer, h.clock, onControl = {},
        )
        assertEquals(Slice4bClaim.Refused(Slice4bRefusal.AUTHORITY_UNAVAILABLE), duplicate)
        assertFalse(h.sender.isOpen())
        val rejected = Slice4bComposition.claim(
            h.responder, h.transferId, RecipientId("broadcast"), BatchId("batch"), SessionDirection.INBOUND, h.descriptor,
            Slice4bStorageRole.Receiver(Slice4bDestinationFactory { null }), h.receiverStore, Observer, h.clock, onControl = {},
        )
        assertEquals(Slice4bClaim.Refused(Slice4bRefusal.UNSUPPORTED_PROFILE), rejected)
        assertTrue(h.responder.authority.isClosed())
    }
}
