/*
 * Milestone 10B phase 3 — real-engine tests for [EngineBytePump] over an in-memory pipe pair.
 *
 * These run the production pump against real Conscrypt SSLEngines in both roles over a bounded
 * in-memory [ChunkPipe] pair: handshake completion and exporter parity, plaintext round trips in
 * both directions (including a multi-record payload), budget timeout with no data, abortive and
 * graceful close signalling end-of-stream, and refusal when ciphertext is tampered with in flight
 * — both after establishment and during the handshake itself.
 *
 * They live on device (API 23) because the desktop JVM has no Conscrypt native library to load:
 * the androidTest classpath is the only CI surface where the bundled provider's engines run for
 * real. The simulated-engine JVM harness (M10aEngineBytePipeFeasibilityTest) covers the same
 * state machine shape without native code.
 *
 * STATUS
 *   Experimental, project-defined, not independently cryptographically reviewed. See
 *   doc/security/owner-risk-waiver-2026-10-19.md.
 */

package app.morsecode.transport.lan.security

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.transport.nearby.pipe.ChunkPipe
import app.morsecode.transport.nearby.pipe.ChunkRead
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real-engine pump proof on API 23, matching [ConscryptApi23CompatibilityTest]'s harness style. */
@RunWith(AndroidJUnit4::class)
class EnginePipePumpApi23Test {

    // --- the in-memory pipe pair -----------------------------------------------------------------

    /**
     * One end of an in-memory pipe pair. Sends queue whole chunks to the peer end; close enqueues
     * an end marker after everything already queued, mirroring the production pipe's drain-then-EOF
     * semantics. Budgets are honoured with timed queue operations.
     */
    private class MemoryEnd(
        private val inbox: LinkedBlockingQueue<Any>,
        private val peerInbox: LinkedBlockingQueue<Any>,
    ) : ChunkPipe {
        @Volatile
        private var locallyClosed = false

        override val isClosed: Boolean get() = locallyClosed

        override fun sendChunk(bytes: ByteArray, budgetMillis: Long): Boolean {
            if (locallyClosed || budgetMillis <= 0L) return false
            if (bytes.size > MAX_CHUNK_BYTES) return false
            return try {
                peerInbox.offer(bytes.copyOf(), budgetMillis, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }

        override fun pollChunk(budgetMillis: Long): ChunkRead {
            if (budgetMillis <= 0L) return ChunkRead.TimedOut
            val item = try {
                inbox.poll(budgetMillis, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            }
            if (item == null) {
                return if (locallyClosed) ChunkRead.EndOfStream else ChunkRead.TimedOut
            }
            if (item === END_OF_STREAM) return ChunkRead.EndOfStream
            return ChunkRead.Chunk(item as ByteArray)
        }

        override fun close() {
            if (locallyClosed) return
            locallyClosed = true
            peerInbox.offer(END_OF_STREAM)
        }

        private companion object {
            val END_OF_STREAM: Any = Any()
            const val MAX_CHUNK_BYTES: Int = 131_072
        }
    }

    private class MemoryPipePair {
        val initiatorInbox = LinkedBlockingQueue<Any>()
        val responderInbox = LinkedBlockingQueue<Any>()
        val initiatorEnd = MemoryEnd(initiatorInbox, responderInbox)
        val responderEnd = MemoryEnd(responderInbox, initiatorInbox)

        fun closeAll() {
            runCatching { initiatorEnd.close() }
            runCatching { responderEnd.close() }
        }
    }

    /**
     * A pipe wrapper that flips one bit in selected chunks. With [tamperEnabled] false it is a
     * transparent pass-through, so a test can establish a clean handshake first and only then
     * start tampering with the ciphertext in flight.
     */
    private class TamperingPipe(
        private val delegate: ChunkPipe,
    ) : ChunkPipe {
        @Volatile
        var tamperEnabled: Boolean = false

        private val sentCount = AtomicInteger(0)

        override fun sendChunk(bytes: ByteArray, budgetMillis: Long): Boolean {
            val out = if (tamperEnabled && bytes.isNotEmpty()) {
                val copy = bytes.copyOf()
                val index = copy.size / 2
                copy[index] = (copy[index].toInt() xor 0x01).toByte()
                copy
            } else {
                bytes
            }
            sentCount.incrementAndGet()
            return delegate.sendChunk(out, budgetMillis)
        }

        override fun pollChunk(budgetMillis: Long): ChunkRead = delegate.pollChunk(budgetMillis)

        override val isClosed: Boolean get() = delegate.isClosed

        override fun close() = delegate.close()
    }

    // --- helpers ---------------------------------------------------------------------------------

    private fun testClock(): MonotonicClock =
        MonotonicClock { System.nanoTime() / 1_000_000L + CLOCK_OFFSET_MILLIS }

    private class EstablishOutcome(
        val initiator: EstablishedEngineTlsSession?,
        val responder: EstablishedEngineTlsSession?,
        val initiatorError: Throwable?,
        val responderError: Throwable?,
    )

    private fun establishPair(
        initiatorPipe: ChunkPipe,
        responderPipe: ChunkPipe,
        joinTimeoutMillis: Long = 20_000L,
    ): EstablishOutcome {
        val clock = testClock()
        val sessions = arrayOfNulls<EstablishedEngineTlsSession>(2)
        val errors = arrayOfNulls<Throwable>(2)
        val initiatorThread = Thread {
            try {
                sessions[0] = PipeSecureSessionEngine(SecureRandom()).establish(initiatorPipe, true, clock)
            } catch (failure: Throwable) {
                errors[0] = failure
            }
        }.apply { isDaemon = true }
        val responderThread = Thread {
            try {
                sessions[1] = PipeSecureSessionEngine(SecureRandom()).establish(responderPipe, false, clock)
            } catch (failure: Throwable) {
                errors[1] = failure
            }
        }.apply { isDaemon = true }
        initiatorThread.start()
        responderThread.start()
        initiatorThread.join(joinTimeoutMillis)
        responderThread.join(joinTimeoutMillis)
        return EstablishOutcome(sessions[0], sessions[1], errors[0], errors[1])
    }

    private fun establishedPair(
        initiatorPipe: ChunkPipe,
        responderPipe: ChunkPipe,
    ): Pair<EstablishedEngineTlsSession, EstablishedEngineTlsSession> {
        val outcome = establishPair(initiatorPipe, responderPipe)
        assertNull("initiator establish failed: ${outcome.initiatorError}", outcome.initiatorError)
        assertNull("responder establish failed: ${outcome.responderError}", outcome.responderError)
        assertNotNull(outcome.initiator)
        assertNotNull(outcome.responder)
        return outcome.initiator!! to outcome.responder!!
    }

    private fun readExact(pump: EngineBytePump, size: Int): ByteArray {
        val out = ByteArray(size)
        var position = 0
        while (position < size) {
            val read = pump.readPlaintext(out, position, size - position, READ_BUDGET_MILLIS)
            assertTrue("unexpected end of stream at $position of $size", read > 0)
            position += read
        }
        return out
    }

    private fun payload(size: Int, seed: Int): ByteArray =
        ByteArray(size) { index -> ((index * 31 + seed * 17) % 251).toByte() }

    // --- tests -----------------------------------------------------------------------------------

    @Test
    fun handshakeCompletesInBothRolesWithExporterParity() {
        val pipes = MemoryPipePair()
        try {
            val (initiator, responder) = establishedPair(pipes.initiatorEnd, pipes.responderEnd)
            assertTrue(initiator.pump.isHandshakeFinished)
            assertTrue(responder.pump.isHandshakeFinished)
            assertEquals("TLSv1.3", initiator.protocol)
            assertEquals("TLSv1.3", responder.protocol)
            val context = ByteArray(32) { (it * 7 + 3).toByte() }
            val initiatorExport = initiator.export("morse-test-export", context, 32)
            val responderExport = responder.export("morse-test-export", context, 32)
            assertArrayEquals(initiatorExport, responderExport)
            // Each side's local fingerprint is the peer's view of it: the ephemeral certificates
            // were really exchanged and bound to the engines.
            assertArrayEquals(initiator.localFingerprintBytes(), responder.peerFingerprintBytes())
            assertArrayEquals(responder.localFingerprintBytes(), initiator.peerFingerprintBytes())
        } finally {
            pipes.closeAll()
        }
    }

    @Test
    fun plaintextRoundTripsInBothDirections() {
        val pipes = MemoryPipePair()
        try {
            val (initiator, responder) = establishedPair(pipes.initiatorEnd, pipes.responderEnd)
            val small = payload(37, 1)
            assertTrue(initiator.pump.writePlaintext(small, 0, small.size, WRITE_BUDGET_MILLIS))
            assertArrayEquals(small, readExact(responder.pump, small.size))

            val reply = payload(128, 2)
            assertTrue(responder.pump.writePlaintext(reply, 0, reply.size, WRITE_BUDGET_MILLIS))
            assertArrayEquals(reply, readExact(initiator.pump, reply.size))
        } finally {
            pipes.closeAll()
        }
    }

    @Test
    fun multiRecordPlaintextRoundTripsIntact() {
        val pipes = MemoryPipePair()
        try {
            val (initiator, responder) = establishedPair(pipes.initiatorEnd, pipes.responderEnd)
            // Well past one TLS record: the pump must fragment and reassemble transparently.
            val large = payload(40_000, 3)
            assertTrue(initiator.pump.writePlaintext(large, 0, large.size, WRITE_BUDGET_MILLIS))
            assertArrayEquals(large, readExact(responder.pump, large.size))
        } finally {
            pipes.closeAll()
        }
    }

    @Test
    fun readWithNoDataTimesOutWithinBudget() {
        val pipes = MemoryPipePair()
        try {
            val (_, responder) = establishedPair(pipes.initiatorEnd, pipes.responderEnd)
            val sink = ByteArray(16)
            val startedNanos = System.nanoTime()
            assertThrows(PipeIoTimeoutException::class.java) {
                responder.pump.readPlaintext(sink, 0, sink.size, 120L)
            }
            val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)
            assertTrue("timeout fired suspiciously early: ${elapsedMillis}ms", elapsedMillis >= 100L)
        } finally {
            pipes.closeAll()
        }
    }

    @Test
    fun abortiveCloseSignalsEndOfStreamAfterBufferedPlaintext() {
        val pipes = MemoryPipePair()
        try {
            val (initiator, responder) = establishedPair(pipes.initiatorEnd, pipes.responderEnd)
            val message = payload(64, 4)
            assertTrue(initiator.pump.writePlaintext(message, 0, message.size, WRITE_BUDGET_MILLIS))
            assertArrayEquals(message, readExact(responder.pump, message.size))
            initiator.pump.closeTransport()
            val sink = ByteArray(8)
            assertEquals(-1, responder.pump.readPlaintext(sink, 0, sink.size, READ_BUDGET_MILLIS))
        } finally {
            pipes.closeAll()
        }
    }

    @Test
    fun gracefulCloseDeliversBufferedPlaintextThenEndOfStream() {
        val pipes = MemoryPipePair()
        try {
            val (initiator, responder) = establishedPair(pipes.initiatorEnd, pipes.responderEnd)
            val message = payload(64, 5)
            assertTrue(initiator.pump.writePlaintext(message, 0, message.size, WRITE_BUDGET_MILLIS))
            initiator.pump.closeGracefully()
            assertArrayEquals(message, readExact(responder.pump, message.size))
            val sink = ByteArray(8)
            assertEquals(-1, responder.pump.readPlaintext(sink, 0, sink.size, READ_BUDGET_MILLIS))
        } finally {
            pipes.closeAll()
        }
    }

    @Test
    fun tamperedCiphertextAfterEstablishmentIsRefused() {
        val pipes = MemoryPipePair()
        val tamperingInitiatorEnd = TamperingPipe(pipes.initiatorEnd)
        try {
            val (initiator, responder) = establishedPair(tamperingInitiatorEnd, pipes.responderEnd)
            // Clean traffic first, so the refusal is attributable to the tamper alone.
            val clean = payload(32, 6)
            assertTrue(initiator.pump.writePlaintext(clean, 0, clean.size, WRITE_BUDGET_MILLIS))
            assertArrayEquals(clean, readExact(responder.pump, clean.size))

            tamperingInitiatorEnd.tamperEnabled = true
            val forged = payload(32, 7)
            assertTrue(initiator.pump.writePlaintext(forged, 0, forged.size, WRITE_BUDGET_MILLIS))
            val sink = ByteArray(forged.size)
            assertThrows(PipeTransportException::class.java) {
                responder.pump.readPlaintext(sink, 0, sink.size, READ_BUDGET_MILLIS)
            }
        } finally {
            pipes.closeAll()
        }
    }

    @Test
    fun tamperedHandshakeFlightIsRefused() {
        val pipes = MemoryPipePair()
        // Flip a bit in the responder's very first chunk (its handshake flight): the initiator
        // must refuse the handshake rather than complete it over corrupted ciphertext.
        val tamperingResponderEnd = TamperingPipe(pipes.responderEnd).apply { tamperEnabled = true }
        val outcome = establishPair(pipes.initiatorEnd, tamperingResponderEnd)
        try {
            assertNull("initiator must not establish over a tampered flight", outcome.initiator)
            assertNotNull("initiator establish must fail", outcome.initiatorError)
            assertTrue(
                "refusal must be a typed transport/crypto failure, was " +
                    outcome.initiatorError?.javaClass?.simpleName,
                outcome.initiatorError is PipeTransportException ||
                    outcome.initiatorError is SecureSessionCryptoException,
            )
        } finally {
            pipes.closeAll()
        }
    }

    @Test
    fun writeAfterLocalCloseIsRefused() {
        val pipes = MemoryPipePair()
        try {
            val (initiator, _) = establishedPair(pipes.initiatorEnd, pipes.responderEnd)
            initiator.pump.closeTransport()
            val message = payload(16, 8)
            val refused = AtomicBoolean(
                !initiator.pump.writePlaintext(message, 0, message.size, WRITE_BUDGET_MILLIS),
            )
            assertTrue(refused.get())
        } finally {
            pipes.closeAll()
        }
    }

    private companion object {
        const val CLOCK_OFFSET_MILLIS: Long = 1_000_000_000_000L
        const val READ_BUDGET_MILLIS: Long = 5_000L
        const val WRITE_BUDGET_MILLIS: Long = 5_000L
    }
}
