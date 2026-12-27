/*
 * Milestone 10 — the sequencing endpoint behind every Nearby connection.
 *
 * GMS callback order is never trusted: BYTES payloads may be delivered late, duplicated, or (in
 * principle) out of order by the layer below. This pipe restores the ordered byte-chunk stream the
 * TLS pump above requires, under a documented policy:
 *
 *  - Duplicate sequences (already delivered or already buffered) are dropped silently.
 *  - Out-of-order chunks within a bounded reorder window are held until the gap fills.
 *  - A gap beyond the window, a reflection (own direction or own instance id), a cross-connection
 *    envelope (foreign instance id once bound), a structural violation, or a byte/entry cap breach
 *    is fatal: the pipe is Invalid forever after buffered chunks drain. It never scans forward
 *    looking for the next magic and never allocates from an unchecked declared length.
 *  - End of stream with a gap still open is Invalid, not a clean EOF: bytes were lost.
 *
 * The instance id and direction here are binding checks against confusion between connections.
 * They are not identity and are never persisted or shown as a peer.
 */
package app.morsecode.transport.nearby.pipe

import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Where encoded envelopes go: the GMS layer's sendPayload call, bounded by the caller's budget. */
public fun interface EnvelopeSink {
    /** Queues one encoded envelope for the peer. False means the transport refused it. */
    public fun send(envelope: ByteArray, budgetMillis: Long): Boolean
}

/** See the file header for the ordering, duplicate, gap and refusal policy this class enforces. */
public class SequencedNearbyPipe(
    connectionInstanceId: ByteArray,
    private val localDirection: Int,
    private val sink: EnvelopeSink,
) : ChunkPipe {

    private val localInstanceId: ByteArray = connectionInstanceId.copyOf()
    private val expectedPeerDirection: Int =
        if (localDirection == NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER) {
            NearbyEnvelopeCodec.DIRECTION_RESPONDER_TO_INITIATOR
        } else {
            NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER
        }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val sendLock = Any()

    // Receive state, all guarded by lock.
    private var boundPeerInstanceId: ByteArray? = null
    private var nextExpectedSequence: Long = 0L
    private val reorder = TreeMap<Long, ByteArray>()
    private val ready = ArrayDeque<ByteArray>()
    private var bufferedBytes: Long = 0L
    private var dead = false
    private var peerClosed = false
    private var locallyClosed = false

    // Send state, guarded by sendLock.
    private var nextSendSequence: Long = 0L

    init {
        require(localInstanceId.size == NearbyEnvelopeCodec.CONNECTION_INSTANCE_BYTES) {
            "connection instance id must be 16 bytes"
        }
        require(
            localDirection == NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER ||
                localDirection == NearbyEnvelopeCodec.DIRECTION_RESPONDER_TO_INITIATOR,
        ) { "local direction is invalid" }
    }

    override val isClosed: Boolean
        get() = lock.withLock { locallyClosed || dead }

    override fun sendChunk(bytes: ByteArray, budgetMillis: Long): Boolean {
        if (bytes.size > NearbyEnvelopeCodec.MAX_PAYLOAD_BYTES) return false
        if (budgetMillis <= 0L) return false
        synchronized(sendLock) {
            lock.withLock {
                if (locallyClosed || dead) return false
            }
            val envelope = NearbyEnvelopeCodec.encode(
                localInstanceId, localDirection, nextSendSequence, bytes,
            ) ?: return false
            val accepted = sink.send(envelope, budgetMillis)
            if (!accepted) {
                fail()
                return false
            }
            nextSendSequence++
            return true
        }
    }

    override fun pollChunk(budgetMillis: Long): ChunkRead {
        if (budgetMillis <= 0L) return ChunkRead.TimedOut
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis)
        lock.withLock {
            while (true) {
                val readyChunk = ready.pollFirst()
                if (readyChunk != null) {
                    bufferedBytes -= readyChunk.size
                    return ChunkRead.Chunk(readyChunk)
                }
                if (dead) return ChunkRead.Invalid
                if (peerClosed) {
                    return if (reorder.isEmpty()) ChunkRead.EndOfStream else ChunkRead.Invalid
                }
                if (locallyClosed) return ChunkRead.EndOfStream
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0L) return ChunkRead.TimedOut
                changed.await(remainingNanos, TimeUnit.NANOSECONDS)
            }
        }
    }

    /**
     * Feeds one raw BYTES payload from the GMS layer. Structural or binding violations are fatal
     * (see the file header); duplicates drop; in-window gaps reorder. Never blocks the caller
     * beyond brief lock holds — GMS delivers these on its callback thread.
     */
    public fun onEnvelopeReceived(bytes: ByteArray) {
        val decoded = when (val result = NearbyEnvelopeCodec.decode(bytes)) {
            is NearbyEnvelopeCodec.DecodeResult.Valid -> result.envelope
            is NearbyEnvelopeCodec.DecodeResult.Invalid -> {
                fail()
                return
            }
        }
        if (decoded.direction != expectedPeerDirection) {
            fail()
            return
        }
        if (decoded.connectionInstanceId.contentEquals(localInstanceId)) {
            fail()
            return
        }
        lock.withLock {
            if (dead) return
            val bound = boundPeerInstanceId
            if (bound == null) {
                boundPeerInstanceId = decoded.connectionInstanceId.copyOf()
            } else if (!bound.contentEquals(decoded.connectionInstanceId)) {
                dead = true
                changed.signalAll()
                return
            }
            val sequence = decoded.sequence
            when {
                sequence < nextExpectedSequence -> {
                    // Already delivered: a duplicate. Dropping it is the whole policy.
                    return
                }
                sequence == nextExpectedSequence -> {
                    if (!offerLocked(decoded.payload)) return
                    nextExpectedSequence++
                    while (true) {
                        val held = reorder.remove(nextExpectedSequence) ?: break
                        if (!offerLocked(held)) return
                        nextExpectedSequence++
                    }
                }
                else -> {
                    val gap = sequence - nextExpectedSequence
                    // A second copy of a chunk already held for reordering is a duplicate: drop.
                    if (reorder.containsKey(sequence)) return
                    // A gap beyond the window means bytes were lost below this layer. The stream
                    // can never be trusted again — GMS does not deliver with holes — so this is
                    // fatal (buffered in-order chunks still drain), never a silent drop.
                    if (gap > MAX_REORDER_ENTRIES) {
                        dead = true
                        changed.signalAll()
                        return
                    }
                    if (reorder.size >= MAX_REORDER_ENTRIES ||
                        bufferedBytes + decoded.payload.size > MAX_BUFFERED_BYTES
                    ) {
                        dead = true
                        changed.signalAll()
                        return
                    }
                    reorder[sequence] = decoded.payload
                    bufferedBytes += decoded.payload.size
                }
            }
            changed.signalAll()
        }
    }

    /** The GMS connection ended (peer disconnect). Buffered in-order chunks drain before EOF. */
    public fun onTransportClosed() {
        lock.withLock {
            peerClosed = true
            changed.signalAll()
        }
    }

    /** The transport below failed (send failure, FILE/STREAM payload, transfer failure): fatal. */
    public fun onTransportDead() = fail()

    override fun close() {
        lock.withLock {
            locallyClosed = true
            changed.signalAll()
        }
    }

    /** Caller holds [lock]. Returns false when the buffer cap tripped (pipe already failed). */
    private fun offerLocked(payload: ByteArray): Boolean {
        if (bufferedBytes + payload.size > MAX_BUFFERED_BYTES) {
            dead = true
            changed.signalAll()
            return false
        }
        ready.addLast(payload)
        bufferedBytes += payload.size
        return true
    }

    private fun fail() {
        lock.withLock {
            dead = true
            changed.signalAll()
        }
    }

    public companion object {
        /** Maximum sequence distance a gap may span before the stream is refused. */
        public const val MAX_REORDER_ENTRIES: Int = 64

        /** Maximum payload bytes held undelivered (ready + reordered) at any moment. */
        public const val MAX_BUFFERED_BYTES: Long = 8L * 1024L * 1024L

        /** A fresh per-connection instance id. Randomness is the caller's; tests supply fixtures. */
        public fun newConnectionInstanceId(random: SecureRandom): ByteArray {
            val id = ByteArray(NearbyEnvelopeCodec.CONNECTION_INSTANCE_BYTES)
            random.nextBytes(id)
            return id
        }
    }
}
