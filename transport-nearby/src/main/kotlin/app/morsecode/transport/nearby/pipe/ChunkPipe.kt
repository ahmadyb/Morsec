/*
 * Milestone 10 — the bounded byte pipe the Nearby transport exposes to TLS.
 *
 * A ChunkPipe is a duplex, ordered, message-preserving byte channel with hard caps. It is the only
 * surface between Google Play services (below) and the Conscrypt SSLEngine pump (above): the engine
 * sees ciphertext chunks here, never GMS types, endpoint ids or payload objects. Callback order at
 * the GMS layer is never trusted — ordering, duplicate detection, bounds and connection binding are
 * enforced by SequencedNearbyPipe before anything reaches this interface's consumer.
 */
package app.morsecode.transport.nearby.pipe

/** One poll outcome from a [ChunkPipe]. Chunks are whole sender writes, delivered in send order. */
public sealed interface ChunkRead {
    /** One complete chunk, exactly as the peer's writer produced it (envelope already removed). */
    public class Chunk(public val bytes: ByteArray) : ChunkRead

    /** The peer closed after everything it sent; buffered chunks before this were already drained. */
    public data object EndOfStream : ChunkRead

    /** Nothing arrived within the budget. Nothing was consumed; polling again is safe. */
    public data object TimedOut : ChunkRead

    /**
     * The stream is unusable: protocol violation, gap at end of stream, transport failure, or a
     * bound was exceeded. Terminal for this pipe — a caller must refuse the session, never resync.
     */
    public data object Invalid : ChunkRead
}

/**
 * A bounded duplex chunk channel.
 *
 * Sends are whole chunks: a chunk is never split by this layer, and a refused send (returns false)
 * never emits a partial chunk. Reads honour the caller's budget in milliseconds. Implementations
 * must be safe for one writer thread and one reader thread concurrently, plus callback threads
 * delivering inbound chunks at any time.
 */
public interface ChunkPipe : AutoCloseable {
    /**
     * Queues [bytes] as one chunk for in-order delivery to the peer. Returns false — emitting
     * nothing — when the pipe is closed, dead, the chunk exceeds the bound, or [budgetMillis]
     * elapsed before the chunk could be queued.
     */
    public fun sendChunk(bytes: ByteArray, budgetMillis: Long): Boolean

    /** Takes the next in-order chunk within [budgetMillis], or the typed reason there is none. */
    public fun pollChunk(budgetMillis: Long): ChunkRead

    /** True once closed locally or terminally failed. */
    public val isClosed: Boolean

    /** Idempotent. Local sends refuse afterwards; buffered inbound chunks still drain first. */
    override fun close()
}
