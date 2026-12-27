package app.morsecode.transport.nearby

import app.morsecode.transport.nearby.pipe.ChunkPipe
import app.morsecode.transport.nearby.pipe.ChunkRead
import app.morsecode.transport.nearby.pipe.NearbyEnvelopeCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Deterministic GMS seam double: records placements, lets the test fire callbacks by hand. */
private class FakeNearbyClient : NearbyClient {
    var discoveryCallback: NearbyDiscoveryCallback? = null
    var connectionCallback: NearbyConnectionCallback? = null
    val payloadListeners = mutableMapOf<String, NearbyPayloadListener>()
    val sentByEndpoint = mutableMapOf<String, MutableList<ByteArray>>()
    val disconnected = mutableListOf<String>()
    var failNextSendAsync: Boolean = false

    override fun startAdvertising(name: String, serviceId: String, callback: NearbyConnectionCallback) {
        connectionCallback = callback
    }

    override fun startDiscovery(serviceId: String, callback: NearbyDiscoveryCallback) {
        discoveryCallback = callback
    }

    override fun requestConnection(localName: String, endpointId: String, callback: NearbyConnectionCallback) {
        connectionCallback = callback
    }

    override fun acceptConnection(endpointId: String, payloadListener: NearbyPayloadListener) {
        payloadListeners[endpointId] = payloadListener
    }

    override fun rejectConnection(endpointId: String) = Unit

    override fun sendPayload(
        endpointId: String,
        bytes: ByteArray,
        budgetMillis: Long,
        onAsyncFailure: () -> Unit,
    ): Boolean {
        sentByEndpoint.getOrPut(endpointId) { mutableListOf() }.add(bytes.copyOf())
        if (failNextSendAsync) {
            failNextSendAsync = false
            onAsyncFailure()
        }
        return true
    }

    override fun disconnect(endpointId: String) {
        disconnected.add(endpointId)
    }

    override fun stopAdvertising() = Unit

    override fun stopDiscovery() = Unit

    override fun stopAllEndpoints() = Unit

    fun emitFound(endpointId: String, name: String) {
        requireNotNull(discoveryCallback).onEndpointFound(endpointId, name, NearbyConnectionsTransport.SERVICE_ID)
    }

    fun emitLost(endpointId: String) {
        requireNotNull(discoveryCallback).onEndpointLost(endpointId)
    }

    fun emitInitiated(endpointId: String, name: String) {
        requireNotNull(connectionCallback).onConnectionInitiated(endpointId, name)
    }

    fun emitResult(endpointId: String, success: Boolean) {
        requireNotNull(connectionCallback).onConnectionResult(endpointId, success)
    }

    fun emitDisconnected(endpointId: String) {
        requireNotNull(connectionCallback).onDisconnected(endpointId)
    }

    fun emitPayload(endpointId: String, kind: NearbyPayloadKind, bytes: ByteArray?) {
        requireNotNull(payloadListeners[endpointId]).onPayloadReceived(endpointId, kind, bytes)
    }

    fun emitTransferFailed(endpointId: String, payloadId: Long) {
        requireNotNull(payloadListeners[endpointId]).onPayloadTransferFailed(endpointId, payloadId)
    }
}

private class RecordingListener : NearbyTransportListener {
    val found = mutableListOf<Pair<String, String>>()
    val lost = mutableListOf<String>()
    val incoming = mutableListOf<Triple<String, String, ChunkPipe>>()
    val outgoing = mutableListOf<Pair<String, ChunkPipe>>()
    val failed = mutableListOf<String>()
    var startFailures: Int = 0

    override fun onEndpointFound(endpointId: String, endpointName: String) {
        found.add(endpointId to endpointName)
    }

    override fun onEndpointLost(endpointId: String) {
        lost.add(endpointId)
    }

    override fun onIncomingPipe(endpointId: String, endpointName: String, pipe: ChunkPipe) {
        incoming.add(Triple(endpointId, endpointName, pipe))
    }

    override fun onOutgoingPipe(endpointId: String, pipe: ChunkPipe) {
        outgoing.add(endpointId to pipe)
    }

    override fun onConnectionFailed(endpointId: String) {
        failed.add(endpointId)
    }

    override fun onStartFailed() {
        startFailures++
    }
}

public class NearbyConnectionsTransportTest {

    private fun setup(): Triple<FakeNearbyClient, NearbyConnectionsTransport, RecordingListener> {
        val fake = FakeNearbyClient()
        val transport = NearbyConnectionsTransport(fake)
        val listener = RecordingListener()
        return Triple(fake, transport, listener)
    }

    @Test
    public fun discoveryForwardsFoundAndLost() {
        val (fake, transport, listener) = setup()
        transport.startDiscovery(listener)
        fake.emitFound("ep1", "Pixel")
        fake.emitLost("ep1")
        assertEquals(listOf("ep1" to "Pixel"), listener.found)
        assertEquals(listOf("ep1"), listener.lost)
    }

    @Test
    public fun outgoingPipeArrivesOnlyAfterSuccessfulResultWithInitiatorDirection() {
        val (fake, transport, listener) = setup()
        transport.startAdvertising("local", listener)
        transport.startDiscovery(listener)
        transport.connect("ep1")
        fake.emitInitiated("ep1", "peer")
        assertTrue("no pipe before result", listener.outgoing.isEmpty())
        fake.emitResult("ep1", true)
        assertEquals(1, listener.outgoing.size)
        val pipe = listener.outgoing[0].second
        assertTrue(pipe.sendChunk(byteArrayOf(7), 1_000))
        val sent = fake.sentByEndpoint.getValue("ep1").single()
        val decoded = NearbyEnvelopeCodec.decode(sent) as NearbyEnvelopeCodec.DecodeResult.Valid
        assertEquals(NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER, decoded.envelope.direction)
        assertEquals(0L, decoded.envelope.sequence)
    }

    @Test
    public fun incomingPipeCarriesNameAndResponderDirection() {
        val (fake, transport, listener) = setup()
        transport.startAdvertising("local", listener)
        fake.emitInitiated("ep9", "Ravis Phone")
        fake.emitResult("ep9", true)
        assertEquals(1, listener.incoming.size)
        assertEquals("Ravis Phone", listener.incoming[0].second)
        val pipe = listener.incoming[0].third
        assertTrue(pipe.sendChunk(byteArrayOf(1), 1_000))
        val sent = fake.sentByEndpoint.getValue("ep9").single()
        val decoded = NearbyEnvelopeCodec.decode(sent) as NearbyEnvelopeCodec.DecodeResult.Valid
        assertEquals(NearbyEnvelopeCodec.DIRECTION_RESPONDER_TO_INITIATOR, decoded.envelope.direction)
    }

    @Test
    public fun failedResultReportsConnectionFailedAndNoPipe() {
        val (fake, transport, listener) = setup()
        transport.startAdvertising("local", listener)
        transport.connect("ep1")
        fake.emitInitiated("ep1", "peer")
        fake.emitResult("ep1", false)
        assertEquals(listOf("ep1"), listener.failed)
        assertTrue(listener.outgoing.isEmpty())
    }

    @Test
    public fun bytesPayloadRoutesIntoPipeInOrder() {
        val (fake, transport, listener) = setup()
        transport.startAdvertising("local", listener)
        fake.emitInitiated("ep1", "peer")
        fake.emitResult("ep1", true)
        val pipe = listener.incoming[0].third
        val peerInstance = ByteArray(16) { 0x77 }
        val env = NearbyEnvelopeCodec.encode(
            peerInstance, NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER, 0L, byteArrayOf(4, 5),
        ) ?: error("encode failed")
        fake.emitPayload("ep1", NearbyPayloadKind.BYTES, env)
        val read = pipe.pollChunk(1_000)
        assertTrue(read is ChunkRead.Chunk)
        assertArrayEquals(byteArrayOf(4, 5), (read as ChunkRead.Chunk).bytes)
    }

    @Test
    public fun filePayloadKillsPipeAndDisconnects() {
        val (fake, transport, listener) = setup()
        transport.startAdvertising("local", listener)
        fake.emitInitiated("ep1", "peer")
        fake.emitResult("ep1", true)
        val pipe = listener.incoming[0].third
        fake.emitPayload("ep1", NearbyPayloadKind.FILE, null)
        assertEquals(ChunkRead.Invalid, pipe.pollChunk(1_000))
        assertEquals(listOf("ep1"), fake.disconnected)
    }

    @Test
    public fun transferFailureKillsPipe() {
        val (fake, transport, listener) = setup()
        transport.startAdvertising("local", listener)
        fake.emitInitiated("ep1", "peer")
        fake.emitResult("ep1", true)
        val pipe = listener.incoming[0].third
        fake.emitTransferFailed("ep1", 42L)
        assertEquals(ChunkRead.Invalid, pipe.pollChunk(1_000))
    }

    @Test
    public fun asyncSendFailureKillsPipe() {
        val (fake, transport, listener) = setup()
        transport.startAdvertising("local", listener)
        fake.emitInitiated("ep1", "peer")
        fake.emitResult("ep1", true)
        val pipe = listener.incoming[0].third
        fake.failNextSendAsync = true
        assertTrue(pipe.sendChunk(byteArrayOf(1), 1_000))
        assertEquals(ChunkRead.Invalid, pipe.pollChunk(1_000))
    }

    @Test
    public fun acceptFailureReportsConnectionFailed() {
        val (fake, transport, listener) = setup()
        transport.startAdvertising("local", listener)
        fake.emitInitiated("ep1", "peer")
        fake.emitTransferFailed("ep1", -1L)
        assertEquals(listOf("ep1"), listener.failed)
    }

    @Test
    public fun rotationRebindsSingleLiveSession() {
        val (fake, transport, listener) = setup()
        transport.startAdvertising("local", listener)
        fake.emitInitiated("ep1", "peer")
        fake.emitResult("ep1", true)
        val pipe = listener.incoming[0].third
        val peerInstance = ByteArray(16) { 0x77 }
        val env = NearbyEnvelopeCodec.encode(
            peerInstance, NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER, 0L, byteArrayOf(8),
        ) ?: error("encode failed")
        // Payload arrives under the rotated id: with one live session the binding is unambiguous.
        fake.payloadListeners["rotated-id"] = fake.payloadListeners.getValue("ep1")
        fake.emitPayload("rotated-id", NearbyPayloadKind.BYTES, env)
        val read = pipe.pollChunk(1_000)
        assertTrue(read is ChunkRead.Chunk)
        assertArrayEquals(byteArrayOf(8), (read as ChunkRead.Chunk).bytes)
        // And sends now go out under the rotated id.
        assertTrue(pipe.sendChunk(byteArrayOf(1), 1_000))
        assertTrue(fake.sentByEndpoint.containsKey("rotated-id"))
    }

    @Test
    public fun disconnectClosesPipeAsEndOfStream() {
        val (fake, transport, listener) = setup()
        transport.startAdvertising("local", listener)
        fake.emitInitiated("ep1", "peer")
        fake.emitResult("ep1", true)
        val pipe = listener.incoming[0].third
        fake.emitDisconnected("ep1")
        assertEquals(ChunkRead.EndOfStream, pipe.pollChunk(1_000))
    }
}
