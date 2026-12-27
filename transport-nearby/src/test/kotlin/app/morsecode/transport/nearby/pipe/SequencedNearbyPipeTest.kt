package app.morsecode.transport.nearby.pipe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

public class SequencedNearbyPipeTest {

    private val localInstance = ByteArray(16) { 0x11 }
    private val peerInstance = ByteArray(16) { 0x22 }

    /** A sink that records envelopes and lets the test deliver them by hand. */
    private class RecordingSink : EnvelopeSink {
        val sent = mutableListOf<ByteArray>()
        var accept: Boolean = true

        override fun send(envelope: ByteArray, budgetMillis: Long): Boolean {
            if (!accept) return false
            sent.add(envelope.copyOf())
            return true
        }
    }

    private fun pipe(sink: RecordingSink = RecordingSink()): Pair<SequencedNearbyPipe, RecordingSink> {
        val pipe = SequencedNearbyPipe(
            connectionInstanceId = localInstance,
            localDirection = NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER,
            sink = sink,
        )
        return pipe to sink
    }

    private fun envelope(sequence: Long, payload: ByteArray, instance: ByteArray = peerInstance): ByteArray =
        NearbyEnvelopeCodec.encode(
            instance,
            NearbyEnvelopeCodec.DIRECTION_RESPONDER_TO_INITIATOR,
            sequence,
            payload,
        ) ?: error("encode failed")

    private fun chunkOf(read: ChunkRead): ByteArray {
        assertTrue("expected Chunk, was $read", read is ChunkRead.Chunk)
        return (read as ChunkRead.Chunk).bytes
    }

    @Test
    public fun inOrderChunksDeliverInOrder() {
        val (pipe, _) = pipe()
        pipe.onEnvelopeReceived(envelope(0, byteArrayOf(1)))
        pipe.onEnvelopeReceived(envelope(1, byteArrayOf(2)))
        pipe.onEnvelopeReceived(envelope(2, byteArrayOf(3)))
        assertArrayEquals(byteArrayOf(1), chunkOf(pipe.pollChunk(1_000)))
        assertArrayEquals(byteArrayOf(2), chunkOf(pipe.pollChunk(1_000)))
        assertArrayEquals(byteArrayOf(3), chunkOf(pipe.pollChunk(1_000)))
        assertEquals(ChunkRead.TimedOut, pipe.pollChunk(5))
    }

    @Test
    public fun outOfOrderWithinWindowReorders() {
        val (pipe, _) = pipe()
        pipe.onEnvelopeReceived(envelope(2, byteArrayOf(3)))
        pipe.onEnvelopeReceived(envelope(0, byteArrayOf(1)))
        // Seq 0 is deliverable immediately; seq 2 stays held behind the gap at seq 1.
        assertArrayEquals(byteArrayOf(1), chunkOf(pipe.pollChunk(1_000)))
        assertEquals(ChunkRead.TimedOut, pipe.pollChunk(5))
        pipe.onEnvelopeReceived(envelope(1, byteArrayOf(2)))
        assertArrayEquals(byteArrayOf(2), chunkOf(pipe.pollChunk(1_000)))
        assertArrayEquals(byteArrayOf(3), chunkOf(pipe.pollChunk(1_000)))
    }

    @Test
    public fun duplicatesDropSilently() {
        val (pipe, _) = pipe()
        pipe.onEnvelopeReceived(envelope(0, byteArrayOf(1)))
        pipe.onEnvelopeReceived(envelope(0, byteArrayOf(1)))
        pipe.onEnvelopeReceived(envelope(1, byteArrayOf(2)))
        pipe.onEnvelopeReceived(envelope(1, byteArrayOf(2)))
        assertArrayEquals(byteArrayOf(1), chunkOf(pipe.pollChunk(1_000)))
        assertArrayEquals(byteArrayOf(2), chunkOf(pipe.pollChunk(1_000)))
        assertEquals(ChunkRead.TimedOut, pipe.pollChunk(5))
    }

    @Test
    public fun gapBeyondWindowIsFatalAfterDrain() {
        val (pipe, _) = pipe()
        pipe.onEnvelopeReceived(envelope(0, byteArrayOf(1)))
        pipe.onEnvelopeReceived(
            envelope(SequencedNearbyPipe.MAX_REORDER_ENTRIES + 2L, byteArrayOf(9)),
        )
        assertArrayEquals(byteArrayOf(1), chunkOf(pipe.pollChunk(1_000)))
        assertEquals(ChunkRead.Invalid, pipe.pollChunk(1_000))
        assertEquals(ChunkRead.Invalid, pipe.pollChunk(1_000))
    }

    @Test
    public fun reflectedDirectionIsFatal() {
        val (pipe, _) = pipe()
        // Our own direction coming back at us: reflection, never a peer chunk.
        val reflected = NearbyEnvelopeCodec.encode(
            peerInstance, NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER, 0L, byteArrayOf(1),
        ) ?: error("encode failed")
        pipe.onEnvelopeReceived(reflected)
        assertEquals(ChunkRead.Invalid, pipe.pollChunk(1_000))
    }

    @Test
    public fun ownInstanceEchoIsFatal() {
        val (pipe, _) = pipe()
        pipe.onEnvelopeReceived(envelope(0, byteArrayOf(1), instance = localInstance))
        assertEquals(ChunkRead.Invalid, pipe.pollChunk(1_000))
    }

    @Test
    public fun foreignInstanceAfterBindIsFatal() {
        val (pipe, _) = pipe()
        pipe.onEnvelopeReceived(envelope(0, byteArrayOf(1)))
        pipe.onEnvelopeReceived(envelope(1, byteArrayOf(2), instance = ByteArray(16) { 0x33 }))
        assertArrayEquals(byteArrayOf(1), chunkOf(pipe.pollChunk(1_000)))
        assertEquals(ChunkRead.Invalid, pipe.pollChunk(1_000))
    }

    @Test
    public fun structuralGarbageIsFatalNotResynced() {
        val (pipe, _) = pipe()
        pipe.onEnvelopeReceived(byteArrayOf(1, 2, 3))
        assertEquals(ChunkRead.Invalid, pipe.pollChunk(1_000))
        // A later valid envelope does not resurrect the pipe.
        pipe.onEnvelopeReceived(envelope(0, byteArrayOf(1)))
        assertEquals(ChunkRead.Invalid, pipe.pollChunk(1_000))
    }

    @Test
    public fun cleanEofDrainsThenEnds() {
        val (pipe, _) = pipe()
        pipe.onEnvelopeReceived(envelope(0, byteArrayOf(1)))
        pipe.onTransportClosed()
        assertArrayEquals(byteArrayOf(1), chunkOf(pipe.pollChunk(1_000)))
        assertEquals(ChunkRead.EndOfStream, pipe.pollChunk(1_000))
    }

    @Test
    public fun eofWithOpenGapIsInvalidNotClean() {
        val (pipe, _) = pipe()
        pipe.onEnvelopeReceived(envelope(1, byteArrayOf(2)))
        pipe.onTransportClosed()
        assertEquals(ChunkRead.Invalid, pipe.pollChunk(1_000))
    }

    @Test
    public fun sendAssignsMonotonicSequencesAndRefusesOversize() {
        val (pipe, sink) = pipe()
        assertTrue(pipe.sendChunk(byteArrayOf(1), 1_000))
        assertTrue(pipe.sendChunk(byteArrayOf(2, 3), 1_000))
        assertEquals(2, sink.sent.size)
        val first = NearbyEnvelopeCodec.decode(sink.sent[0]) as NearbyEnvelopeCodec.DecodeResult.Valid
        val second = NearbyEnvelopeCodec.decode(sink.sent[1]) as NearbyEnvelopeCodec.DecodeResult.Valid
        assertEquals(0L, first.envelope.sequence)
        assertEquals(1L, second.envelope.sequence)
        assertEquals(NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER, first.envelope.direction)
        assertTrue(!pipe.sendChunk(ByteArray(NearbyEnvelopeCodec.MAX_PAYLOAD_BYTES + 1), 1_000))
        assertEquals(2, sink.sent.size)
    }

    @Test
    public fun sinkRefusalKillsThePipe() {
        val sink = RecordingSink().apply { accept = false }
        val (pipe, _) = pipe(sink)
        assertTrue(!pipe.sendChunk(byteArrayOf(1), 1_000))
        assertEquals(ChunkRead.Invalid, pipe.pollChunk(1_000))
        assertTrue(pipe.isClosed)
    }

    @Test
    public fun localCloseDrainsThenEndsAndRefusesSends() {
        val (pipe, _) = pipe()
        pipe.onEnvelopeReceived(envelope(0, byteArrayOf(1)))
        pipe.close()
        assertArrayEquals(byteArrayOf(1), chunkOf(pipe.pollChunk(1_000)))
        assertEquals(ChunkRead.EndOfStream, pipe.pollChunk(1_000))
        assertTrue(!pipe.sendChunk(byteArrayOf(2), 1_000))
    }

    @Test
    public fun bufferedByteCapIsFatal() {
        val (pipe, _) = pipe()
        val payload = ByteArray(NearbyEnvelopeCodec.MAX_PAYLOAD_BYTES) { 1 }
        // 64 max-size in-order chunks fill the 8 MiB ready buffer exactly; the 65th trips the cap.
        for (sequence in 0L..64L) {
            pipe.onEnvelopeReceived(envelope(sequence, payload))
        }
        repeat(64) {
            assertTrue(pipe.pollChunk(1_000) is ChunkRead.Chunk)
        }
        assertEquals(ChunkRead.Invalid, pipe.pollChunk(1_000))
    }

    @Test
    public fun loopbackPairExchangesChunksBothWays() {
        lateinit var a: SequencedNearbyPipe
        lateinit var b: SequencedNearbyPipe
        a = SequencedNearbyPipe(
            ByteArray(16) { 0x0A.toByte() },
            NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER,
            EnvelopeSink { env, _ -> b.onEnvelopeReceived(env); true },
        )
        b = SequencedNearbyPipe(
            ByteArray(16) { 0x0B.toByte() },
            NearbyEnvelopeCodec.DIRECTION_RESPONDER_TO_INITIATOR,
            EnvelopeSink { env, _ -> a.onEnvelopeReceived(env); true },
        )
        assertTrue(a.sendChunk(byteArrayOf(1, 2, 3), 1_000))
        assertTrue(b.sendChunk(byteArrayOf(9), 1_000))
        assertArrayEquals(byteArrayOf(1, 2, 3), chunkOf(b.pollChunk(1_000)))
        assertArrayEquals(byteArrayOf(9), chunkOf(a.pollChunk(1_000)))
    }
}
