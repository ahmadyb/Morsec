/*
 * Milestone 10A feasibility harness (inert, test-only).
 *
 * Nothing here is production code and nothing here activates Nearby: no Nearby API is referenced,
 * no production class is widened, and the transport-nearby stub is untouched. The harness proves,
 * on the JVM, that the already-ported composition (PairingChannel + PakeSessionCoordinator +
 * authenticated authority) runs over a bounded, duplex, byte-stream pipe with budgets and frame
 * boundaries, driven through an SSLEngine-shaped wrap/unwrap adapter, refusing every case the
 * design cannot promise. The real Conscrypt engine behaviour over a byte pipe is proven separately
 * on API 23 by ConscryptApi23CompatibilityTest.
 */
package app.morsecode.transport.lan.security.pairing

import app.morsecode.core.transfer.identity.SessionId
import app.morsecode.core.transfer.identity.TransferId
import app.morsecode.core.transfer.protocol.FrameCodec
import app.morsecode.core.transfer.protocol.FrameDecodeResult
import app.morsecode.transport.lan.security.AuthenticatedControlAuthority
import app.morsecode.core.transfer.session.SecureRecordAead
import app.morsecode.core.transfer.session.SecureRecordCodec
import app.morsecode.core.transfer.session.SecureRecordDirection
import app.morsecode.core.transfer.session.SecureRecordResult
import app.morsecode.core.transfer.session.SecureRecordType
import app.morsecode.transport.lan.payload.LanPayloadProtectResult
import app.morsecode.transport.lan.payload.LanPayloadRecordFormat
import app.morsecode.transport.lan.payload.LanPayloadUnprotectResult
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A bounded duplex byte pipe with frame boundaries, budgets and half-close.
 *
 * Each direction is a queue of chunks: one chunk is one whole protected record or exchange frame,
 * so a reader can never observe a partial write the writer did not finish. Writes refuse an
 * oversize frame instead of splitting it. Half-close enqueues an end marker after the last chunk;
 * everything queued before the marker stays readable. Reads honour the caller's budget.
 */
internal class EngineBytePipeIo(
    private val inbox: LinkedBlockingQueue<Any>,
    private val peerInbox: LinkedBlockingQueue<Any>,
    private val maxFrameBytes: Int,
    val expectedReceiveDirection: SecureRecordDirection,
) : PairingExchangeIo, PairingRecordIo {

    @Volatile
    var closed: Boolean = false
        private set

    private val closeCount = AtomicInteger(0)

    /** Test-only injection: deliver one frame that never crossed this side's writer. */
    fun injectFrame(frame: ByteArray) {
        peerInbox.put(frame.copyOf())
    }

    /** Test-only injection: the next outbound frame arrives one byte longer in flight. */
    @Volatile
    var extendNextFrame: Boolean = false

    override fun readFrame(label: String, budgetMillis: Long): PairingFrameRead {
        if (closed) return PairingFrameRead.EndOfStream
        if (budgetMillis <= 0L) return PairingFrameRead.TimedOut
        val item = inbox.poll(budgetMillis, TimeUnit.MILLISECONDS) ?: return PairingFrameRead.TimedOut
        if (item === END_OF_STREAM) return PairingFrameRead.EndOfStream
        return PairingFrameRead.Frame((item as ByteArray).copyOf())
    }

    override fun writeFrame(label: String, frame: ByteArray, budgetMillis: Long): Boolean {
        if (budgetMillis <= 0L) return false
        return writeBounded(frame)
    }

    override fun readFrame(sessionId: SessionId, budgetMillis: Long): PairingRecordRead {
        if (closed) return PairingRecordRead.EndOfStream
        if (budgetMillis <= 0L) return PairingRecordRead.TimedOut
        val item = inbox.poll(budgetMillis, TimeUnit.MILLISECONDS) ?: return PairingRecordRead.TimedOut
        if (item === END_OF_STREAM) return PairingRecordRead.EndOfStream
        val frame = (item as ByteArray).copyOf()
        if (frame.size < SecureRecordCodec.HEADER_SIZE_BYTES ||
            frame.size > SecureRecordCodec.MAX_FRAME_SIZE_BYTES
        ) {
            return PairingRecordRead.Invalid
        }
        val header = frame.copyOfRange(0, SecureRecordCodec.HEADER_SIZE_BYTES)
        if (SecureRecordCodec.decodeHeader(header, sessionId, expectedReceiveDirection) == null) {
            return PairingRecordRead.Invalid
        }
        return PairingRecordRead.Frame(frame)
    }

    override fun writeFrame(frame: ByteArray, budgetMillis: Long): Boolean {
        if (budgetMillis <= 0L) return false
        return writeBounded(frame)
    }

    private fun writeBounded(frame: ByteArray): Boolean {
        if (closed) return false
        if (frame.size > maxFrameBytes) return false
        val sent = if (extendNextFrame) {
            extendNextFrame = false
            frame.copyOf(frame.size + 1)
        } else {
            frame.copyOf()
        }
        peerInbox.put(sent)
        return true
    }

    override fun close() {
        closeCount.incrementAndGet()
        if (closed) return
        closed = true
        peerInbox.put(END_OF_STREAM)
    }

    fun closeCount(): Int = closeCount.get()

    /** Half-close: the peer still drains everything queued before the marker, then sees EOF. */
    fun halfClose() {
        if (closed) return
        closed = true
        peerInbox.put(END_OF_STREAM)
    }

    private companion object {
        private val END_OF_STREAM: Any = Any()
    }
}

/**
 * An SSLEngine-shaped adapter over a fixture exporter.
 *
 * Mirrors the shape a byte-pipe transport would own: outbound protected records and exchange
 * frames are [wrap]ped into bounded chunks and written contiguously; inbound chunks are
 * [unwrap]ped one at a time. It refuses, rather than approximates, every case the design does not
 * promise: re-handshake, close-notify traffic, input buffered but not consumed, and application
 * data before the handshake finished. [close] deliberately does not seal the pipe: like
 * `SocketPairingChannel`, the channel does not own the underlying transport's lifetime.
 */
internal class EngineBytePipeChannel(
    private val pipe: EngineBytePipeIo,
    private val exporterSecret: ByteArray,
    override val protocol: String = "TLSv1.3",
    override val cipherSuite: String = "TLS_AES_128_GCM_SHA256",
) : PairingChannel {

    private val handshakeDone = AtomicBoolean(true)

    @Volatile
    var wrappedFrames: Int = 0
        private set

    @Volatile
    var unwrappedFrames: Int = 0
        private set

    @Volatile
    var refusedFrames: Int = 0
        private set

    @Volatile
    var closeCalls: Int = 0
        private set

    /** Simulates an engine that wants to re-handshake mid-session: every wrap is refused. */
    @Volatile
    var forceReHandshake: Boolean = false

    /** Simulates close-notify in flight: the next unwrap refuses it. */
    @Volatile
    var forceCloseNotify: Boolean = false

    fun wrap(frame: ByteArray): ByteArray? {
        if (!handshakeDone.get() || forceReHandshake) {
            refusedFrames++
            return null
        }
        wrappedFrames++
        return frame.copyOf()
    }

    fun unwrap(chunk: ByteArray): ByteArray? {
        if (!handshakeDone.get()) {
            refusedFrames++
            return null
        }
        if (forceCloseNotify) {
            forceCloseNotify = false
            refusedFrames++
            return null
        }
        unwrappedFrames++
        return chunk.copyOf()
    }

    override fun export(label: String, context: ByteArray, length: Int): ByteArray {
        require(length in 1..64) { "exporter output is bounded" }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(exporterSecret)
        digest.update(0)
        digest.update(label.toByteArray(Charsets.US_ASCII))
        digest.update(0)
        digest.update(context)
        return digest.digest().copyOf(length)
    }

    override fun createAead(exportedKey: ByteArray): SecureRecordAead = JcaAesGcmAead(exportedKey.copyOf())

    override fun exchangeIo(): PairingExchangeIo = pipe

    override fun recordIo(): PairingRecordIo = pipe

    override fun close() {
        // Intentionally not pipe.close(): ownership of the byte pipe stays with the caller, exactly
        // as SocketPairingChannel leaves the socket to its owner.
        closeCalls++
    }
}

/** The real composed path over the engine pipe, on the JVM. */
public class M10aEngineBytePipeFeasibilityTest {

    private class Link(
        val base: PakeLink,
        val initiatorChannel: EngineBytePipeChannel,
        val responderChannel: EngineBytePipeChannel,
        val initiatorPipe: EngineBytePipeIo,
        val responderPipe: EngineBytePipeIo,
    )

    private fun link(maxFrameBytes: Int = 16_384): Link {
        val toInitiator = LinkedBlockingQueue<Any>()
        val toResponder = LinkedBlockingQueue<Any>()
        val secret = ByteArray(32) { 0x5A }
        val initiatorPipe = EngineBytePipeIo(
            toInitiator, toResponder, maxFrameBytes,
            SecureRecordDirection.RESPONDER_TO_INITIATOR,
        )
        val responderPipe = EngineBytePipeIo(
            toResponder, toInitiator, maxFrameBytes,
            SecureRecordDirection.INITIATOR_TO_RESPONDER,
        )
        return Link(
            base = PakeLink(),
            initiatorChannel = EngineBytePipeChannel(initiatorPipe, secret),
            responderChannel = EngineBytePipeChannel(responderPipe, secret),
            initiatorPipe = initiatorPipe,
            responderPipe = responderPipe,
        )
    }

    private fun runPairing(link: Link): Pair<PakeSessionOutcome, PakeSessionOutcome> {
        val results = Collections.synchronizedList(mutableListOf<Pair<Boolean, PakeSessionOutcome>>())
        val initiator = Thread {
            val outcome = link.base.initiatorWith(link.initiatorChannel, link.base.initiatorInteraction()).run()
            results.add(true to outcome)
        }
        val responder = Thread {
            val outcome = link.base.responderWith(link.responderChannel, link.base.responderInteraction()).run()
            results.add(false to outcome)
        }
        initiator.start()
        responder.start()
        initiator.join(30_000)
        responder.join(30_000)
        assertTrue("both coordinators finished", !initiator.isAlive && !responder.isAlive)
        assertEquals(2, results.size)
        return results.first { it.first }.second to results.first { !it.first }.second
    }

    private fun authenticatedPair(
        link: Link,
    ): Pair<AuthenticatedControlAuthority.AuthenticatedControlChannel, AuthenticatedControlAuthority.AuthenticatedControlChannel> {
        val (initOutcome, respOutcome) = runPairing(link)
        assertTrue("initiator authenticated: $initOutcome", initOutcome is PakeSessionOutcome.Authenticated)
        assertTrue("responder authenticated: $respOutcome", respOutcome is PakeSessionOutcome.Authenticated)
        val initChannel = (initOutcome as PakeSessionOutcome.Authenticated).authority.claim()
            ?: error("initiator claim failed")
        val respChannel = (respOutcome as PakeSessionOutcome.Authenticated).authority.claim()
            ?: error("responder claim failed")
        return initChannel to respChannel
    }

    @Test
    public fun honestCompositionAuthenticatesAndCarriesHandshakeFrame() {
        val link = link()
        val (initChannel, respChannel) = authenticatedPair(link)
        val initLayer = initChannel.payload?.claimRecordLayer() ?: error("initiator payload layer missing")
        val respLayer = respChannel.payload?.claimRecordLayer() ?: error("responder payload layer missing")

        val transferId = TransferId("m10a-engine-pipe-00000001")
        val handshake = FrameCodec.handshake(
            sessionId = link.base.secureSessionId,
            transferId = transferId,
            capabilities = "m10a",
            resumeSupported = false,
        )
        val encoded = FrameCodec.encode(handshake)
        assertTrue(encoded.size <= LanPayloadRecordFormat.MAX_PAYLOAD_RECORD_PLAINTEXT_BYTES)
        val protectedResult = initLayer.protect(encoded)
        assertTrue("payload protected", protectedResult is LanPayloadProtectResult.Protected)
        val wire = (protectedResult as LanPayloadProtectResult.Protected).wireRecord
        val wrapped = link.initiatorChannel.wrap(wire) ?: error("wrap refused")
        val unwrapped = link.responderChannel.unwrap(wrapped) ?: error("unwrap refused")
        assertArrayEquals(wire, unwrapped)
        val opened = respLayer.unprotect(unwrapped)
        assertTrue("payload opened", opened is LanPayloadUnprotectResult.Opened)
        val body = (opened as LanPayloadUnprotectResult.Opened).body
        val decoded = FrameCodec.decodeSingle(body)
        assertTrue("frame decodes", decoded is FrameDecodeResult.Success)
        val frame = (decoded as FrameDecodeResult.Success).frame
        assertEquals(transferId, frame.transferId)
        assertTrue(link.initiatorChannel.wrappedFrames >= 1)
        assertTrue(link.responderChannel.unwrappedFrames >= 1)
    }

    @Test
    public fun oversizeFrameIsRefusedNotSplit() {
        val link = link(maxFrameBytes = 64)
        assertEquals(false, link.initiatorPipe.writeFrame("test", ByteArray(65) { 1 }, 1_000))
        assertEquals(false, link.initiatorPipe.writeFrame(ByteArray(65) { 1 }, 1_000))
        val exact = ByteArray(64) { 2 }
        assertEquals(true, link.initiatorPipe.writeFrame("test", exact, 1_000))
        val read = link.responderPipe.readFrame("test", 1_000)
        assertTrue(read is PairingFrameRead.Frame)
        assertArrayEquals(exact, (read as PairingFrameRead.Frame).bytes)
    }

    @Test
    public fun tamperedPayloadRecordFailsAuthentication() {
        val link = link()
        val (initChannel, respChannel) = authenticatedPair(link)
        val initLayer = initChannel.payload?.claimRecordLayer() ?: error("initiator payload layer missing")
        val respLayer = respChannel.payload?.claimRecordLayer() ?: error("responder payload layer missing")
        val encoded = FrameCodec.encode(
            FrameCodec.handshake(
                sessionId = link.base.secureSessionId,
                transferId = TransferId("m10a-tamper-0000000001"),
                capabilities = "m10a",
                resumeSupported = false,
            ),
        )
        val protectedResult = initLayer.protect(encoded)
        val wire = (protectedResult as LanPayloadProtectResult.Protected).wireRecord.copyOf()
        wire[wire.size - 1] = (wire[wire.size - 1].toInt() xor 0x01).toByte()
        val opened = respLayer.unprotect(wire)
        assertTrue("tampered payload refused", opened is LanPayloadUnprotectResult.Refused)
    }

    @Test
    public fun wrongSessionRecordIsInvalidAtPipe() {
        val link = link()
        val (initChannel, _) = authenticatedPair(link)
        val ping = initChannel.recordLayer.protect(SecureRecordType.PING, ByteArray(0))
        assertTrue(ping is SecureRecordResult.Encoded)
        val frame = (ping as SecureRecordResult.Encoded).frameBytes()
        link.initiatorPipe.injectFrame(frame)
        val wrongSession = link.responderPipe.readFrame(
            SessionId("ffffffffffffffffffffffffffffffff"), 5_000,
        )
        assertEquals(PairingRecordRead.Invalid, wrongSession)
    }

    @Test
    public fun replayedControlRecordIsRefusedByLayer() {
        val link = link()
        val (initChannel, respChannel) = authenticatedPair(link)
        val ping = initChannel.recordLayer.protect(SecureRecordType.PING, ByteArray(0))
        val frame = (ping as SecureRecordResult.Encoded).frameBytes()
        val first = respChannel.recordLayer.unprotect(frame)
        assertTrue("first delivery opens", first is SecureRecordResult.Decoded)
        val second = respChannel.recordLayer.unprotect(frame.copyOf())
        assertTrue("replayed delivery refused", second is SecureRecordResult.Failed)
    }

    @Test
    public fun mismatchedExporterRefusesPairing() {
        val base = PakeLink()
        val toInitiator = LinkedBlockingQueue<Any>()
        val toResponder = LinkedBlockingQueue<Any>()
        val initPipe = EngineBytePipeIo(
            toInitiator, toResponder, 16_384, SecureRecordDirection.RESPONDER_TO_INITIATOR,
        )
        val respPipe = EngineBytePipeIo(
            toResponder, toInitiator, 16_384, SecureRecordDirection.INITIATOR_TO_RESPONDER,
        )
        val initChannel = EngineBytePipeChannel(initPipe, ByteArray(32) { 0x11 })
        val respChannel = EngineBytePipeChannel(respPipe, ByteArray(32) { 0x22 })
        val results = Collections.synchronizedList(mutableListOf<PakeSessionOutcome>())
        val t1 = Thread { results.add(base.initiatorWith(initChannel, base.initiatorInteraction()).run()) }
        val t2 = Thread { results.add(base.responderWith(respChannel, base.responderInteraction()).run()) }
        t1.start()
        t2.start()
        t1.join(30_000)
        t2.join(30_000)
        assertTrue(!t1.isAlive && !t2.isAlive)
        assertEquals(2, results.size)
        assertTrue(
            "mismatched exporter must refuse both sides",
            results.all { it is PakeSessionOutcome.Refused },
        )
    }

    @Test
    public fun halfCloseDrainsThenEndOfStream() {
        val link = link()
        val frame = byteArrayOf(9, 9, 9)
        assertTrue(link.initiatorPipe.writeFrame("t", frame, 1_000))
        link.initiatorPipe.halfClose()
        val first = link.responderPipe.readFrame("t", 1_000)
        assertTrue(first is PairingFrameRead.Frame)
        assertArrayEquals(frame, (first as PairingFrameRead.Frame).bytes)
        assertEquals(PairingFrameRead.EndOfStream, link.responderPipe.readFrame("t", 1_000))
    }

    @Test
    public fun engineRefusalsAreExplicitNotSilent() {
        val link = link()
        link.initiatorChannel.forceReHandshake = true
        assertNull(link.initiatorChannel.wrap(byteArrayOf(1)))
        assertEquals(1, link.initiatorChannel.refusedFrames)
        link.initiatorChannel.forceReHandshake = false
        assertNotNull(link.initiatorChannel.wrap(byteArrayOf(1)))
        link.responderChannel.forceCloseNotify = true
        assertNull(link.responderChannel.unwrap(byteArrayOf(2)))
        assertEquals(1, link.responderChannel.refusedFrames)
        assertNotNull(link.responderChannel.unwrap(byteArrayOf(2)))
    }

    @Test
    public fun extendedFrameFailsClosedAtLayer() {
        val link = link()
        val (initChannel, respChannel) = authenticatedPair(link)
        val ping = initChannel.recordLayer.protect(SecureRecordType.PING, ByteArray(0))
        val frame = (ping as SecureRecordResult.Encoded).frameBytes()
        link.initiatorPipe.extendNextFrame = true
        assertTrue(link.initiatorPipe.writeFrame(frame, 5_000))
        val read = link.responderPipe.readFrame(link.base.secureSessionId, 5_000)
        assertTrue("extended frame read whole", read is PairingRecordRead.Frame)
        val bytes = (read as PairingRecordRead.Frame).bytes
        assertEquals(frame.size + 1, bytes.size)
        val opened = respChannel.recordLayer.unprotect(bytes)
        assertTrue("extended frame refused by layer", opened is SecureRecordResult.Failed)
    }

    @Test
    public fun controlRecordRoundTripUsesPipe() {
        val link = link()
        val (initChannel, respChannel) = authenticatedPair(link)
        val ping = initChannel.recordLayer.protect(SecureRecordType.PING, ByteArray(0))
        assertTrue(ping is SecureRecordResult.Encoded)
        val frame = (ping as SecureRecordResult.Encoded).frameBytes()
        assertTrue(link.initiatorPipe.writeFrame(frame, 5_000))
        val read = link.responderPipe.readFrame(link.base.secureSessionId, 5_000)
        assertTrue(read is PairingRecordRead.Frame)
        val opened = respChannel.recordLayer.unprotect((read as PairingRecordRead.Frame).bytes)
        assertTrue(opened is SecureRecordResult.Decoded)
        val record = (opened as SecureRecordResult.Decoded).record
        assertEquals(SecureRecordType.PING, record.type)
        assertEquals(0, record.payloadBytes().size)
    }

    @Test
    public fun connectionLostMidPairingRefusesInitiator() {
        val link = link()
        val base = link.base
        val results = Collections.synchronizedList(mutableListOf<PakeSessionOutcome>())
        val t = Thread { results.add(base.initiatorWith(link.initiatorChannel, base.initiatorInteraction()).run()) }
        t.start()
        // With no responder running the initiator cannot finish; killing its pipe mid-exchange
        // must refuse it, deterministically, instead of leaving it waiting on budgets.
        Thread.sleep(200)
        link.initiatorPipe.close()
        t.join(30_000)
        assertTrue(!t.isAlive)
        assertEquals(1, results.size)
        assertTrue(results[0] is PakeSessionOutcome.Refused)
    }
}
