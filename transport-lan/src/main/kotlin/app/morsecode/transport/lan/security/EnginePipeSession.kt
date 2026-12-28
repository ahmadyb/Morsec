/*
 * Milestone 10 — Conscrypt TLS 1.3 over a bounded Nearby byte pipe.
 *
 * This is the SSLEngine sibling of [ConscryptSecureSessionEngine]. The socket engine creates an
 * SSLSocket over a TCP socket and lets Conscrypt drive the handshake; there is no socket under a
 * Nearby connection, so this engine owns the pump itself: it wraps plaintext into TLS records,
 * hands each record to the pipe as one bounded chunk, unwraps inbound chunks in order, and refuses
 * every state the design cannot promise — renegotiation, a second handshake, close-notify treated
 * as data, input buffered past the caps, or plaintext before the handshake finished.
 *
 * The pump is the only place in the Nearby path that touches an SSLEngine. Everything above it
 * (pairing channel, control channel, transfer multiplexer sibling) speaks buffered plaintext with
 * budgets, exactly as the socket siblings speak streams. The exporter primitive is unchanged:
 * [EstablishedEngineTlsSession.export] is [EstablishedTlsSession.export] over the engine overload,
 * with the same argument validation and the same key hygiene, so the entered-code PAKE chain
 * above this file is byte-for-byte the chain LAN uses.
 *
 * TLS semantics this file is built around (each one was observed against the bundled Conscrypt on
 * API 23 during Milestone 10A):
 *  - A fresh engine reports NOT_HANDSHAKING until `beginHandshake()` is called explicitly.
 *  - FINISHED is transient: it appears in the completing step's result (and may be polled once),
 *    then the status becomes NOT_HANDSHAKING. Completion is therefore latched, never re-polled as
 *    a standing condition, and the two peers are never required to show FINISHED simultaneously.
 *  - BUFFER_UNDERFLOW means "bring more ciphertext", with unconsumed bytes retained in the pending
 *    buffer between steps; BUFFER_OVERFLOW means the target buffer is too small and must grow,
 *    bounded. Neither is ever treated as data.
 *  - Delegated tasks run inline on the driving thread, bounded in count. They are never detached
 *    to a pool: a detached task could outlive the deadline that bounds the whole handshake.
 *
 * STATUS
 *   Experimental, project-defined, not independently cryptographically reviewed. See
 *   doc/security/owner-risk-waiver-2026-10-19.md.
 */

package app.morsecode.transport.lan.security

import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.core.transfer.session.SecurePairingTranscript
import app.morsecode.core.transfer.session.SecureRecordAead
import app.morsecode.core.transfer.session.SecureSessionLimits
import app.morsecode.transport.nearby.pipe.ChunkPipe
import app.morsecode.transport.nearby.pipe.ChunkRead
import org.conscrypt.Conscrypt
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.Provider
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult

/** The pump's budget elapsed with the operation incomplete. Recoverable only where the caller says so. */
internal class PipeIoTimeoutException : Exception("pipe operation budget elapsed")

/** The pipe or engine reached a state this design refuses. Terminal for the session. */
internal class PipeTransportException : Exception("pipe transport refused")

/**
 * The SSLEngine pump over one [ChunkPipe]. One instance owns one engine and one pipe for the life
 * of a connection.
 *
 * Threading: plaintext reads and writes may proceed concurrently (the control channel holds a
 * read lock and a write lock separately), so engine calls are serialised on a short lock that is
 * never held across a pipe poll. Direction state (pending ciphertext, leftover plaintext) is
 * read-side only; the wrap scratch buffer is write-side only.
 */
internal class EngineBytePump(
    internal val engine: SSLEngine,
    private val pipe: ChunkPipe,
    private val clock: MonotonicClock,
) {
    private val engineLock = Any()

    // Read-side state (single reader at a time, by the callers' locking discipline).
    private val pending: ByteBuffer = ByteBuffer.allocate(MAX_PENDING_BYTES)
    private var leftover: ByteArray = ByteArray(0)
    private var leftoverOffset: Int = 0

    // Write-side scratch.
    private var outBuffer: ByteBuffer =
        ByteBuffer.allocate(initialBufferSize(runCatching { engine.session.packetBufferSize }.getOrDefault(MIN_BUFFER_BYTES)))

    // Plaintext scratch for one unwrap step.
    private var plainBuffer: ByteBuffer =
        ByteBuffer.allocate(initialBufferSize(runCatching { engine.session.applicationBufferSize }.getOrDefault(MIN_BUFFER_BYTES)))

    @Volatile
    private var handshakeFinished: Boolean = false

    /** The peer's close-notify has been consumed. No more plaintext will ever arrive. */
    @Volatile
    private var engineClosed: Boolean = false

    @Volatile
    private var closedLocally: Boolean = false

    val isHandshakeFinished: Boolean get() = handshakeFinished

    val isClosedLocally: Boolean get() = closedLocally

    /**
     * Drives the handshake to completion under one total deadline. Throws [PipeIoTimeoutException]
     * when the deadline elapses and [PipeTransportException] for every refusal. On success the
     * engine is in its authenticated state and any plaintext the final flight carried (there is
     * none in this protocol, but the pump does not assume so) is buffered as leftover.
     */
    fun driveHandshake(totalBudgetMillis: Long) {
        if (closedLocally) throw PipeTransportException()
        val deadline = saturatingAdd(clock.nowMillis(), totalBudgetMillis)
        var needsMoreCiphertext = true
        while (!handshakeFinished) {
            val remaining = deadline - clock.nowMillis()
            if (remaining <= 0L) throw PipeIoTimeoutException()
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.FINISHED -> handshakeFinished = true
                SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING ->
                    throw PipeTransportException()
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    val result = wrapStep(ByteBuffer.allocate(0))
                    if (result.status == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                        if (!growOutBuffer()) throw PipeTransportException()
                    } else {
                        noteHandshakeResult(result)
                        if (result.status == SSLEngineResult.Status.CLOSED) throw PipeTransportException()
                        val produced = takeProduced()
                        if (produced != null && !sendProduced(produced, remaining)) {
                            throw PipeTransportException()
                        }
                    }
                }
                SSLEngineResult.HandshakeStatus.NEED_TASK -> runDelegatedTasks()
                else -> {
                    // NEED_UNWRAP, plus NEED_UNWRAP_AGAIN where the runtime knows that constant
                    // (it is absent from this compile stub — the M10A feasibility harness proved
                    // the else-form behaves identically on API 23, where the engine reports the
                    // again-variant as NEED_UNWRAP). Any future unwrap variant lands here too.
                    // Poll only when the engine has told us buffered ciphertext is exhausted
                    // (underflow) or nothing is buffered at all. Polling unconditionally would
                    // park here for the whole remaining budget while flights already in hand
                    // could complete the handshake.
                    if (needsMoreCiphertext || pending.position() == 0) {
                        if (!fillPending(remaining)) throw PipeTransportException()
                        needsMoreCiphertext = false
                    }
                    val result = unwrapStep()
                    noteHandshakeResult(result)
                    when (result.status) {
                        SSLEngineResult.Status.OK -> Unit
                        SSLEngineResult.Status.BUFFER_UNDERFLOW -> needsMoreCiphertext = true
                        SSLEngineResult.Status.BUFFER_OVERFLOW ->
                            if (!growPlainBuffer()) throw PipeTransportException()
                        SSLEngineResult.Status.CLOSED -> throw PipeTransportException()
                    }
                    stashProducedPlaintext()
                }
            }
        }
    }

    /**
     * Reads up to `length` plaintext bytes into [destination] at [offset] within [budgetMillis].
     *
     * Returns the byte count (at least 1), or -1 at end of stream: the peer's close-notify consumed
     * and every buffered byte already delivered, or the pipe at EOF. Throws [PipeIoTimeoutException]
     * when the budget elapses with nothing to return — bytes already copied in earlier calls are
     * the caller's, and assembly state above this layer decides what a timeout mid-frame means,
     * exactly as the socket siblings do. Throws [PipeTransportException] for every refusal,
     * including a re-handshake demand after completion.
     */
    fun readPlaintext(destination: ByteArray, offset: Int, length: Int, budgetMillis: Long): Int {
        if (length == 0) return 0
        require(offset >= 0 && length >= 0 && offset + length <= destination.size)
        drainLeftover(destination, offset, length)?.let { return it }
        if (engineClosed || closedLocally) return -1
        if (budgetMillis <= 0L) throw PipeIoTimeoutException()
        val deadline = saturatingAdd(clock.nowMillis(), budgetMillis)
        var needsMoreCiphertext = pending.position() == 0
        while (true) {
            val remaining = deadline - clock.nowMillis()
            if (remaining <= 0L) throw PipeIoTimeoutException()
            // Post-completion, any handshake demand is a renegotiation attempt. TLS 1.3 has none;
            // an engine asking again is a state this design refuses outright.
            if (handshakeFinished && engine.handshakeStatus != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING) {
                throw PipeTransportException()
            }
            if (needsMoreCiphertext || pending.position() == 0) {
                when (fillPending(remaining)) {
                    true -> needsMoreCiphertext = false
                    false -> {
                        // Pipe EOF: deliver nothing more. The IO layers above distinguish a clean
                        // boundary from a truncation by what they had already assembled.
                        drainLeftover(destination, offset, length)?.let { return it }
                        return -1
                    }
                }
            }
            val result = unwrapStep()
            when (result.status) {
                SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                    if (pending.position() == pending.capacity()) throw PipeTransportException()
                    // The engine has told us the buffered ciphertext is an incomplete record:
                    // fetch more before unwrapping again, never spin on the same bytes.
                    needsMoreCiphertext = true
                    continue
                }
                SSLEngineResult.Status.BUFFER_OVERFLOW ->
                    if (!growPlainBuffer()) throw PipeTransportException()
                SSLEngineResult.Status.CLOSED -> {
                    engineClosed = true
                    stashProducedPlaintext()
                    drainLeftover(destination, offset, length)?.let { return it }
                    return -1
                }
                SSLEngineResult.Status.OK -> {
                    if (result.bytesProduced() > 0) {
                        stashProducedPlaintext()
                        drainLeftover(destination, offset, length)?.let { return it }
                    }
                    if (engineClosed) return -1
                    if (result.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                        runDelegatedTasks()
                    }
                    // Zero produced (a pure handshake or task step): loop for more ciphertext.
                }
            }
        }
    }

    /**
     * Wraps `length` plaintext bytes from [source] at [offset] and sends every produced record as
     * one pipe chunk, within [budgetMillis] total. False when the peer or transport refused, the
     * budget elapsed, or the session is closing — a partial write is never reported as success,
     * and bytes the engine consumed but the pipe refused are a dead session, which the caller
     * terminates rather than resynchronises.
     */
    fun writePlaintext(source: ByteArray, offset: Int, length: Int, budgetMillis: Long): Boolean {
        if (closedLocally || engineClosed) return false
        if (budgetMillis <= 0L) return false
        val deadline = saturatingAdd(clock.nowMillis(), budgetMillis)
        val input = ByteBuffer.wrap(source, offset, length)
        try {
            while (input.hasRemaining()) {
                val remaining = deadline - clock.nowMillis()
                if (remaining <= 0L) return false
                val wasFinished = handshakeFinished
                val result = wrapStep(input)
                // Renegotiation check BEFORE any delegated task runs: if completion was already
                // latched before this call and the engine now wants handshake work again, refuse
                // without driving it — running its tasks would begin honouring the demand.
                if (wasFinished &&
                    result.handshakeStatus != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING &&
                    result.handshakeStatus != SSLEngineResult.HandshakeStatus.FINISHED
                ) {
                    return false
                }
                when (result.status) {
                    SSLEngineResult.Status.CLOSED -> {
                        engineClosed = true
                        return false
                    }
                    SSLEngineResult.Status.BUFFER_OVERFLOW -> if (!growOutBuffer()) return false
                    SSLEngineResult.Status.BUFFER_UNDERFLOW -> return false
                    SSLEngineResult.Status.OK -> Unit
                }
                noteHandshakeResult(result)
                val produced = takeProduced()
                if (produced != null && !sendProduced(produced, remaining)) return false
            }
        } catch (_: PipeTransportException) {
            return false
        }
        return true
    }

    /**
     * Graceful local close: one bounded close-notify flight, then the pipe closes. Idempotent.
     * Used on orderly session teardown; fatal paths use [closeTransport] instead.
     */
    fun closeGracefully() {
        synchronized(engineLock) {
            if (closedLocally) return
            closedLocally = true
            try {
                engine.closeOutbound()
                val deadline = saturatingAdd(clock.nowMillis(), CLOSE_NOTIFY_BUDGET_MILLIS)
                while (clock.nowMillis() < deadline) {
                    outBuffer.clear()
                    val result = engine.wrap(ByteBuffer.allocate(0), outBuffer)
                    if (result.status == SSLEngineResult.Status.CLOSED) break
                    outBuffer.flip()
                    val produced = ByteArray(outBuffer.remaining())
                    outBuffer.get(produced)
                    outBuffer.clear()
                    if (produced.isEmpty()) break
                    val remaining = deadline - clock.nowMillis()
                    if (remaining <= 0L || !pipe.sendChunk(produced, remaining)) break
                    if (result.status != SSLEngineResult.Status.OK) break
                }
            } catch (_: Exception) {
                // Close-notify is best-effort; the pipe close below is the authoritative teardown.
            }
        }
        pipe.close()
    }

    /** Abortive local close: the pipe closes now. Idempotent. */
    fun closeTransport() {
        closedLocally = true
        runCatching { pipe.close() }
    }

    private fun noteHandshakeResult(result: SSLEngineResult) {
        if (result.handshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED) {
            handshakeFinished = true
        } else if (result.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_TASK) {
            runDelegatedTasks()
        }
    }

    private fun runDelegatedTasks() {
        var task = engine.delegatedTask
        var ran = 0
        while (task != null) {
            if (++ran > MAX_DELEGATED_TASKS) throw PipeTransportException()
            task.run()
            task = synchronized(engineLock) { engine.delegatedTask }
        }
    }

    /**
     * One wrap under the engine lock. [input] is consumed in place.
     *
     * A tampered or truncated record surfaces from Conscrypt as an [javax.net.ssl.SSLException]
     * rather than a status code; it is translated here so every caller above sees exactly two
     * refusal shapes: [PipeTransportException] or a typed result.
     */
    private fun wrapStep(input: ByteBuffer): SSLEngineResult {
        outBuffer.clear()
        return try {
            synchronized(engineLock) { engine.wrap(input, outBuffer) }
        } catch (_: Exception) {
            throw PipeTransportException()
        }
    }

    /** Copies whatever the last wrap produced out of the scratch buffer and resets it. */
    private fun takeProduced(): ByteArray? {
        // The scratch buffer holds exactly the last wrap's output (cleared before each wrap).
        val produced = ByteArray(outBuffer.position())
        outBuffer.flip()
        outBuffer.get(produced)
        outBuffer.clear()
        return produced.takeIf { it.isNotEmpty() }
    }

    private fun sendProduced(produced: ByteArray, budgetMillis: Long): Boolean {
        if (produced.size > MAX_CIPHERTEXT_CHUNK_BYTES) return false
        return pipe.sendChunk(produced, budgetMillis)
    }

    /**
     * Tops up the pending ciphertext buffer with one pipe chunk.
     *
     * False only on pipe end-of-stream. A chunk that cannot fit the remaining pending capacity is
     * refused rather than truncated — the buffer's capacity is sized so one legitimate record
     * always fits, so this can only be a peer flooding without completing records.
     */
    private fun fillPending(budgetMillis: Long): Boolean {
        return when (val read = pipe.pollChunk(budgetMillis)) {
            is ChunkRead.Chunk -> {
                if (read.bytes.size > pending.remaining()) throw PipeTransportException()
                pending.put(read.bytes)
                true
            }
            ChunkRead.EndOfStream -> false
            ChunkRead.TimedOut -> throw PipeIoTimeoutException()
            ChunkRead.Invalid -> throw PipeTransportException()
        }
    }

    /**
     * One unwrap into the plain scratch buffer, retaining unconsumed ciphertext in [pending].
     * Engine exceptions (tampered records surface as SSLException, not a status) are translated
     * to [PipeTransportException], as in [wrapStep].
     */
    private fun unwrapStep(): SSLEngineResult {
        plainBuffer.clear()
        pending.flip()
        val result = try {
            synchronized(engineLock) { engine.unwrap(pending, plainBuffer) }
        } catch (_: Exception) {
            pending.compact()
            throw PipeTransportException()
        }
        pending.compact()
        return result
    }

    private fun stashProducedPlaintext() {
        plainBuffer.flip()
        val produced = ByteArray(plainBuffer.remaining())
        plainBuffer.get(produced)
        plainBuffer.clear()
        if (produced.isEmpty()) return
        // Any earlier leftover precedes this block on the stream.
        val merged = ByteArray((leftover.size - leftoverOffset) + produced.size)
        leftover.copyInto(merged, 0, leftoverOffset, leftover.size)
        produced.copyInto(merged, leftover.size - leftoverOffset)
        leftover = merged
        leftoverOffset = 0
    }

    private fun drainLeftover(destination: ByteArray, offset: Int, length: Int): Int? {
        val available = leftover.size - leftoverOffset
        if (available <= 0) return null
        val count = minOf(length, available)
        leftover.copyInto(destination, offset, leftoverOffset, leftoverOffset + count)
        leftoverOffset += count
        if (leftoverOffset == leftover.size) {
            leftover = ByteArray(0)
            leftoverOffset = 0
        }
        return count
    }

    private fun growOutBuffer(): Boolean {
        val doubled = outBuffer.capacity() * 2
        if (doubled > MAX_PACKET_BYTES || doubled <= outBuffer.capacity()) return false
        outBuffer = ByteBuffer.allocate(doubled)
        return true
    }

    private fun growPlainBuffer(): Boolean {
        // Unwrap targets are per-step scratch: whatever the last step produced was already
        // stashed or is about to be, so replacing the buffer loses nothing unconsumed.
        val doubled = plainBuffer.capacity() * 2
        if (doubled > MAX_PLAIN_BYTES || doubled <= plainBuffer.capacity()) return false
        plainBuffer = ByteBuffer.allocate(doubled)
        return true
    }

    private fun initialBufferSize(preferred: Int): Int =
        preferred.coerceIn(MIN_BUFFER_BYTES, MAX_PACKET_BYTES)

    private fun saturatingAdd(value: Long, duration: Long): Long =
        if (value > Long.MAX_VALUE - duration) Long.MAX_VALUE else value + duration

    private companion object {
        const val MIN_BUFFER_BYTES: Int = 16_384

        /** One TLS record is at most ~16.5 KiB; the caps allow generous growth, never unbounded. */
        const val MAX_PACKET_BYTES: Int = 131_072

        const val MAX_PLAIN_BYTES: Int = 131_072

        /** Ciphertext held awaiting a completed record. Several records of headroom, hard cap. */
        const val MAX_PENDING_BYTES: Int = 1_048_576

        /** A wrapped flight must fit one bounded envelope payload. */
        const val MAX_CIPHERTEXT_CHUNK_BYTES: Int = 131_072

        /** Delegated tasks per driving step, run inline. Conscrypt needs a handful; 128 is a cap. */
        const val MAX_DELEGATED_TASKS: Int = 128

        const val CLOSE_NOTIFY_BUDGET_MILLIS: Long = 1_000L
    }

}

/**
 * TLS facts and the exporter primitive for an engine-established session: the exact sibling of
 * [EstablishedTlsSession], with the SSLEngine exporter overload in place of the socket one.
 * Argument validation, context hygiene and AEAD key zeroing are identical, so the composed path
 * above cannot tell — and does not need to know — which transport carried the handshake.
 */
internal class EstablishedEngineTlsSession(
    val pump: EngineBytePump,
    val protocol: String,
    val cipherSuite: String,
    localCertificateFingerprint: ByteArray,
    peerCertificateFingerprint: ByteArray,
    val provider: Provider,
) {
    private val localFingerprint: ByteArray = localCertificateFingerprint.copyOf()
    private val peerFingerprint: ByteArray = peerCertificateFingerprint.copyOf()

    fun localFingerprintBytes(): ByteArray = localFingerprint.copyOf()
    fun peerFingerprintBytes(): ByteArray = peerFingerprint.copyOf()

    fun export(label: String, context: ByteArray, length: Int): ByteArray {
        require(label.isNotBlank() && label.all { it.code in 0x21..0x7E })
        require(context.size == SecureSessionLimits.TRANSCRIPT_HASH_BYTES)
        require(length in 1..64)
        if (!pump.isHandshakeFinished) throw SecureSessionCryptoException()
        if (!Conscrypt.isConscrypt(pump.engine)) throw SecureSessionCryptoException()
        val contextCopy = context.copyOf()
        val output = try {
            Conscrypt.exportKeyingMaterial(pump.engine, label, contextCopy, length)
        } finally {
            contextCopy.fill(0)
        }
        // The engine overload returns null before handshake completion rather than material with
        // invented entropy. Null here — after our own finished latch already passed — means the
        // engine state disagrees with the pump; refuse either way.
        if (output == null || output.size != length) {
            output?.fill(0)
            throw SecureSessionCryptoException()
        }
        return output
    }

    fun createAead(exportedKey: ByteArray): SecureRecordAead {
        if (exportedKey.size != SecureSessionLimits.AES_KEY_BYTES) {
            exportedKey.fill(0)
            throw SecureSessionCryptoException()
        }
        return try {
            EngineAesGcmAead(exportedKey, provider)
        } finally {
            exportedKey.fill(0)
        }
    }

    fun clearFingerprints() {
        localFingerprint.fill(0)
        peerFingerprint.fill(0)
    }
}

/**
 * Establishes TLS 1.3 over a [ChunkPipe]: the engine sibling of [ConscryptSecureSessionEngine].
 * Operations one to three (key pair, certificate, context) come from the same [PairingCryptoFactory]
 * the socket engine uses; the handshake itself is driven by [EngineBytePump] because there is no
 * socket for Conscrypt to drive it over.
 */
internal class PipeSecureSessionEngine(
    private val random: SecureRandom,
    private val cryptoFactory: PairingCryptoFactory = ConscryptPairingCryptoFactory(random),
) {
    private val provider: Provider = cryptoFactory.securityProvider

    fun establish(pipe: ChunkPipe, initiator: Boolean, clock: MonotonicClock): EstablishedEngineTlsSession {
        val keyPair = cryptoFactory.generateEphemeralKeyPair()
        val certificate = cryptoFactory.constructEphemeralCertificate(keyPair)
        val context = cryptoFactory.createTlsContext(keyPair, certificate)
        val engine = context.createSSLEngine()
        var pump: EngineBytePump? = null
        try {
            engine.useClientMode = initiator
            engine.enabledProtocols = arrayOf(SecurePairingTranscript.TLS_1_3)
            engine.enableSessionCreation = true
            Conscrypt.setUseSessionTickets(engine, false)
            if (!initiator) engine.needClientAuth = true
            if (!Conscrypt.isConscrypt(engine)) throw SecureSessionCryptoException()
            // Explicit start: a fresh engine sits at NOT_HANDSHAKING until begun.
            engine.beginHandshake()
            val createdPump = EngineBytePump(engine, pipe, clock)
            pump = createdPump
            createdPump.driveHandshake(SecureSessionLimits.TLS_HANDSHAKE_DEADLINE_MILLIS)
            if (!Conscrypt.isConscrypt(engine) ||
                engine.session.protocol != SecurePairingTranscript.TLS_1_3 ||
                engine.session.cipherSuite !in SecurePairingTranscript.TLS_1_3_CIPHER_SUITES
            ) throw SecureSessionCryptoException()

            val peerChain = engine.session.peerCertificates
            if (peerChain.size != 1) throw SecureSessionCryptoException()
            val peerCertificate = peerChain[0] as? X509Certificate ?: throw SecureSessionCryptoException()
            val localFingerprint = fingerprint(certificate)
            val peerFingerprint = fingerprint(peerCertificate)
            try {
                return EstablishedEngineTlsSession(
                    pump = createdPump,
                    protocol = engine.session.protocol,
                    cipherSuite = engine.session.cipherSuite,
                    localCertificateFingerprint = localFingerprint,
                    peerCertificateFingerprint = peerFingerprint,
                    provider = provider,
                )
            } finally {
                localFingerprint.fill(0)
                peerFingerprint.fill(0)
            }
        } catch (failure: Exception) {
            runCatching { pump?.closeTransport() }
            if (failure is SecureSessionCryptoException) throw failure
            throw SecureSessionCryptoException()
        }
    }

    private fun fingerprint(certificate: X509Certificate): ByteArray =
        MessageDigest.getInstance("SHA-256", provider).digest(certificate.encoded)
}

/**
 * The engine session's AES-GCM AEAD. Byte-identical in contract to the socket session's
 * implementation (same cipher, provider binding, nonce bound and key zeroing); duplicated here
 * because the socket one is private to its file and the LAN path stays untouched.
 */
private class EngineAesGcmAead(key: ByteArray, private val provider: Provider) : SecureRecordAead {
    private val keyBytes: ByteArray = key.copyOf()
    @Volatile
    private var destroyed: Boolean = false

    override fun encrypt(nonce: ByteArray, associatedData: ByteArray, plaintext: ByteArray): ByteArray =
        crypt(Cipher.ENCRYPT_MODE, nonce, associatedData, plaintext)

    override fun decrypt(nonce: ByteArray, associatedData: ByteArray, ciphertext: ByteArray): ByteArray? =
        try {
            crypt(Cipher.DECRYPT_MODE, nonce, associatedData, ciphertext)
        } catch (_: Exception) {
            null
        }

    @Synchronized
    override fun close() {
        if (destroyed) return
        destroyed = true
        keyBytes.fill(0)
    }

    @Synchronized
    private fun crypt(mode: Int, nonce: ByteArray, associatedData: ByteArray, input: ByteArray): ByteArray {
        if (destroyed || nonce.size != SecureSessionLimits.NONCE_BYTES_FOR_AES_GCM) {
            throw SecureSessionCryptoException()
        }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding", provider)
            cipher.init(
                mode,
                SecretKeySpec(keyBytes, "AES"),
                GCMParameterSpec(128, nonce),
            )
            cipher.updateAAD(associatedData)
            return cipher.doFinal(input)
        } catch (_: Exception) {
            throw SecureSessionCryptoException()
        }
    }
}
