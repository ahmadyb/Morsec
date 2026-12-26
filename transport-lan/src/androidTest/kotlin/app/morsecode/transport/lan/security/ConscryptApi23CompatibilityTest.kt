package app.morsecode.transport.lan.security

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.morsecode.core.transfer.session.SecureSessionLimits
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.nio.ByteBuffer
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import org.conscrypt.Conscrypt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the real bundled provider, ephemeral certificate path, exporter and AES-GCM on API 23. */
@RunWith(AndroidJUnit4::class)
public class ConscryptApi23CompatibilityTest {
    @Test
    public fun bundledConscryptTls13ExporterAndAesGcmWorkOnApi23() {
        val server = ServerSocket().apply {
            reuseAddress = false
            bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
            soTimeout = SecureSessionLimits.TLS_HANDSHAKE_TIMEOUT_MILLIS
        }
        val executor = Executors.newSingleThreadExecutor()
        var clientTls: EstablishedTlsSession? = null
        var serverTls: EstablishedTlsSession? = null
        val transcript = ByteArray(SecureSessionLimits.TRANSCRIPT_HASH_BYTES) { (it + 7).toByte() }
        try {
            val serverHandshake = executor.submit<EstablishedTlsSession> {
                val raw = server.accept().apply { soTimeout = SecureSessionLimits.TLS_HANDSHAKE_TIMEOUT_MILLIS }
                ConscryptSecureSessionEngine(SecureRandom()).establish(raw, initiator = false)
            }
            val rawClient = Socket()
            rawClient.connect(server.localSocketAddress, SecureSessionLimits.TLS_HANDSHAKE_TIMEOUT_MILLIS)
            rawClient.soTimeout = SecureSessionLimits.TLS_HANDSHAKE_TIMEOUT_MILLIS
            clientTls = ConscryptSecureSessionEngine(SecureRandom()).establish(rawClient, initiator = true)
            serverTls = serverHandshake.get(15, TimeUnit.SECONDS)

            val client = requireNotNull(clientTls)
            val responder = requireNotNull(serverTls)
            assertEquals("TLSv1.3", client.protocol)
            assertEquals("TLSv1.3", responder.protocol)
            assertNotNull(client.cipherSuite)
            assertNotNull(responder.cipherSuite)

            val clientMaterial = client.export("EXPORTER-MORSEC-API23-TEST", transcript, 32)
            val serverMaterial = responder.export("EXPORTER-MORSEC-API23-TEST", transcript, 32)
            assertArrayEquals(clientMaterial, serverMaterial)
            val clientKey = clientMaterial.copyOfRange(0, SecureSessionLimits.AES_KEY_BYTES)
            val serverKey = serverMaterial.copyOfRange(0, SecureSessionLimits.AES_KEY_BYTES)
            clientMaterial.fill(0)
            serverMaterial.fill(0)
            val clientAead = client.createAead(clientKey)
            val serverAead = responder.createAead(serverKey)
            val nonce = ByteArray(SecureSessionLimits.NONCE_BYTES_FOR_AES_GCM) { (it + 11).toByte() }
            val aad = "api23-conscrypt-aead-test".toByteArray(Charsets.US_ASCII)
            val plaintext = "authenticated control record".toByteArray(Charsets.US_ASCII)
            var ciphertext: ByteArray? = null
            var decoded: ByteArray? = null
            try {
                ciphertext = clientAead.encrypt(nonce, aad, plaintext)
                decoded = serverAead.decrypt(nonce, aad, requireNotNull(ciphertext))
                assertNotNull(decoded)
                assertArrayEquals(plaintext, decoded)
                val tampered = requireNotNull(ciphertext).copyOf().also {
                    it[it.lastIndex] = (it.last().toInt() xor 1).toByte()
                }
                try {
                    assertTrue(serverAead.decrypt(nonce, aad, tampered) == null)
                } finally {
                    tampered.fill(0)
                }
            } finally {
                clientAead.close()
                serverAead.close()
                nonce.fill(0)
                aad.fill(0)
                plaintext.fill(0)
                ciphertext?.fill(0)
                decoded?.fill(0)
            }
        } finally {
            transcript.fill(0)
            clientTls?.clearFingerprints()
            serverTls?.clearFingerprints()
            try { clientTls?.socket?.close() } catch (_: Exception) { }
            try { serverTls?.socket?.close() } catch (_: Exception) { }
            try { server.close() } catch (_: Exception) { }
            executor.shutdownNow()
        }
    }

    /**
     * Milestone 10A feasibility proof: the pinned Conscrypt 2.7.0 `SSLEngine` exporter — the overload
     * a byte-pipe transport would use — agrees on both sides of one engine handshake, refuses (null)
     * before the handshake finishes, carries application data after it, and never finishes a
     * tampered handshake. The socket overload is already proven above; both delegate to the same
     * engine exporter native call, which this test exercises directly on API 23.
     */
    @Test
    public fun bundledConscryptEngineExporterWorksOverBytePipeOnApi23() {
        val random = SecureRandom()
        val factory = ConscryptPairingCryptoFactory(random)
        val clientKeys = factory.generateEphemeralKeyPair()
        val clientCert = factory.constructEphemeralCertificate(clientKeys)
        val clientContext = factory.createTlsContext(clientKeys, clientCert)
        val serverKeys = factory.generateEphemeralKeyPair()
        val serverCert = factory.constructEphemeralCertificate(serverKeys)
        val serverContext = factory.createTlsContext(serverKeys, serverCert)

        fun engine(context: javax.net.ssl.SSLContext, clientMode: Boolean): SSLEngine {
            val engine = context.createSSLEngine("localhost", 4433)
            engine.useClientMode = clientMode
            if (!clientMode) engine.needClientAuth = true
            engine.enabledProtocols = arrayOf("TLSv1.3")
            Conscrypt.setUseSessionTickets(engine, false)
            // A fresh engine reports NOT_HANDSHAKING until the handshake is begun; without this the
            // pump would wait forever for a NEED_WRAP that never arrives.
            engine.beginHandshake()
            return engine
        }

        val label = "EXPORTER-MORSEC-M10A-ENGINE-TEST"
        val context = ByteArray(32) { (it + 3).toByte() }
        try {
            val clientEngine = engine(clientContext, clientMode = true)
            val serverEngine = engine(serverContext, clientMode = false)
            assertTrue(Conscrypt.isConscrypt(clientEngine))
            assertTrue(Conscrypt.isConscrypt(serverEngine))

            // Before either handshake finishes the exporter refuses with null on both sides; it
            // never returns improvised material a caller could key from.
            assertNull(Conscrypt.exportKeyingMaterial(clientEngine, label, context, 32))
            assertNull(Conscrypt.exportKeyingMaterial(serverEngine, label, context, 32))

            val (clientDone, serverDone) =
                driveEngineHandshake(clientEngine, serverEngine, tamperServerFlight = false)
            assertTrue("client engine handshake finished", clientDone)
            assertTrue("server engine handshake finished", serverDone)
            assertEquals("TLSv1.3", clientEngine.session.protocol)
            assertEquals("TLSv1.3", serverEngine.session.protocol)
            assertEquals(1, clientEngine.session.peerCertificates.size)
            assertEquals(1, serverEngine.session.peerCertificates.size)

            val clientMaterial = Conscrypt.exportKeyingMaterial(clientEngine, label, context, 32)
            val serverMaterial = Conscrypt.exportKeyingMaterial(serverEngine, label, context, 32)
            assertNotNull(clientMaterial)
            assertNotNull(serverMaterial)
            assertArrayEquals(clientMaterial, serverMaterial)

            // Application data wraps and unwraps over the engine once the handshake has finished:
            // the protected-record carrier a byte-pipe transport would pump.
            val appData = "m10a-engine-app-data".toByteArray(Charsets.US_ASCII)
            val wrapped = engineWrap(clientEngine, appData)
            val opened = engineUnwrap(serverEngine, wrapped)
            assertArrayEquals(appData, opened)

            // One flipped byte in the server flight must refuse the handshake: it never finishes
            // and the exporter stays null, so no key material exists to key records from.
            val badClient = engine(clientContext, clientMode = true)
            val badServer = engine(serverContext, clientMode = false)
            var refused = false
            var badClientDone = false
            var badServerDone = false
            try {
                val done = driveEngineHandshake(badClient, badServer, tamperServerFlight = true)
                badClientDone = done.first
                badServerDone = done.second
            } catch (_: SSLHandshakeException) {
                refused = true
            }
            assertTrue(
                "tampered handshake must not finish on both sides",
                refused || !badClientDone || !badServerDone,
            )
            assertNull(Conscrypt.exportKeyingMaterial(badClient, label, context, 32))
            assertNull(Conscrypt.exportKeyingMaterial(badServer, label, context, 32))
        } finally {
            context.fill(0)
        }
    }

    /**
     * Pumps two engines against each other through in-memory chunks until both report FINISHED.
     * Each wrap becomes one chunk; each unwrap consumes chunk bytes and keeps any unconsumed
     * remainder for the next step, exactly the buffer discipline a byte pipe must keep. Bounded:
     * a handshake that does not converge within the guard fails instead of spinning.
     */
    private fun driveEngineHandshake(
        client: SSLEngine,
        server: SSLEngine,
        tamperServerFlight: Boolean,
    ): Pair<Boolean, Boolean> {
        val toServer = mutableListOf<ByteArray>()
        val toClient = mutableListOf<ByteArray>()
        val clientPending = ByteBuffer.allocate(256 * 1024)
        val serverPending = ByteBuffer.allocate(256 * 1024)
        val plain = ByteBuffer.allocate(64 * 1024)
        val out = ByteBuffer.allocate(256 * 1024)
        var tampered = false
        var clientDone = false
        var serverDone = false
        var guard = 0
        // Completion is latched, never re-polled for: an engine may report FINISHED only
        // transiently (in the completing step's result, or at one poll) before settling to
        // NOT_HANDSHAKING, so waiting to observe FINISHED on both sides at the same instant
        // can miss it forever. The exporter itself is the final proof, asserted by the caller.
        while (!clientDone || !serverDone) {
            if (++guard > 512) {
                if (tamperServerFlight) return clientDone to serverDone
                fail("engine handshake did not converge")
            }
            if (client.handshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED) clientDone = true
            if (server.handshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED) serverDone = true
            if (!clientDone) {
                when (client.handshakeStatus) {
                    SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                        val (bytes, result) = engineWrapStep(client, out)
                        if (result.handshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED) {
                            clientDone = true
                        }
                        bytes?.let { toServer.add(it) }
                    }
                    SSLEngineResult.HandshakeStatus.FINISHED -> clientDone = true
                    SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING -> Unit
                    else -> {
                        // NEED_UNWRAP (and its again-variant): consume whatever is queued.
                        val result = engineUnwrapStep(client, clientPending, toClient, plain)
                        if (result.handshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED) {
                            clientDone = true
                        }
                        if (result.status == SSLEngineResult.Status.CLOSED) {
                            if (tamperServerFlight) return clientDone to serverDone
                            fail("client engine closed during honest handshake")
                        }
                    }
                }
            }
            if (!serverDone) {
                when (server.handshakeStatus) {
                    SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                        val (flight, result) = engineWrapStep(server, out)
                        if (result.handshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED) {
                            serverDone = true
                        }
                        flight?.let { bytes ->
                            if (tamperServerFlight && !tampered && bytes.isNotEmpty()) {
                                tampered = true
                                val copy = bytes.copyOf()
                                val at = copy.size / 2
                                copy[at] = (copy[at].toInt() xor 0x01).toByte()
                                toClient.add(copy)
                            } else {
                                toClient.add(bytes)
                            }
                        }
                    }
                    SSLEngineResult.HandshakeStatus.FINISHED -> serverDone = true
                    SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING -> Unit
                    else -> {
                        val result = engineUnwrapStep(server, serverPending, toServer, plain)
                        if (result.handshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED) {
                            serverDone = true
                        }
                        if (result.status == SSLEngineResult.Status.CLOSED) {
                            if (tamperServerFlight) return clientDone to serverDone
                            fail("server engine closed during honest handshake")
                        }
                    }
                }
            }
        }
        return clientDone to serverDone
    }

    private fun engineWrapStep(engine: SSLEngine, out: ByteBuffer): Pair<ByteArray?, SSLEngineResult> {
        out.clear()
        val result = engine.wrap(ByteBuffer.allocate(0), out)
        assertEquals(SSLEngineResult.Status.OK, result.status)
        if (result.bytesProduced() == 0) return null to result
        out.flip()
        val produced = ByteArray(out.remaining())
        out.get(produced)
        return produced to result
    }

    private fun engineUnwrapStep(
        engine: SSLEngine,
        pending: ByteBuffer,
        queue: MutableList<ByteArray>,
        plain: ByteBuffer,
    ): SSLEngineResult {
        // pending is kept in write mode between steps, unconsumed bytes at the front.
        if (pending.position() == 0 && queue.isNotEmpty()) {
            pending.put(queue.removeAt(0))
        } else if (queue.isNotEmpty() && pending.remaining() > 0) {
            // Append more ciphertext only when the buffer has room beyond the remainder.
            val chunk = queue.first()
            if (chunk.size <= pending.remaining()) {
                queue.removeAt(0)
                pending.put(chunk)
            }
        }
        if (pending.position() == 0) {
            return SSLEngineResult(
                SSLEngineResult.Status.BUFFER_UNDERFLOW, engine.handshakeStatus, 0, 0,
            )
        }
        pending.flip()
        plain.clear()
        val result = engine.unwrap(pending, plain)
        pending.compact()
        if (result.status == SSLEngineResult.Status.BUFFER_UNDERFLOW ||
            result.status == SSLEngineResult.Status.CLOSED
        ) {
            return result
        }
        assertEquals(SSLEngineResult.Status.OK, result.status)
        return result
    }

    private fun engineWrap(engine: SSLEngine, plaintext: ByteArray): ByteArray {
        val dst = ByteBuffer.allocate(64 * 1024)
        val result = engine.wrap(ByteBuffer.wrap(plaintext), dst)
        assertEquals(SSLEngineResult.Status.OK, result.status)
        dst.flip()
        val produced = ByteArray(dst.remaining())
        dst.get(produced)
        return produced
    }

    private fun engineUnwrap(engine: SSLEngine, ciphertext: ByteArray): ByteArray {
        val dst = ByteBuffer.allocate(64 * 1024)
        val result = engine.unwrap(ByteBuffer.wrap(ciphertext), dst)
        assertEquals(SSLEngineResult.Status.OK, result.status)
        dst.flip()
        val opened = ByteArray(dst.remaining())
        dst.get(opened)
        return opened
    }
}
