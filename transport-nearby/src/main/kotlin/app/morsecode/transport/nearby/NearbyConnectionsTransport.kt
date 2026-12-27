/*
 * Milestone 10 — Nearby Connections as a set of bounded pipes, one per accepted connection.
 *
 * Policy, in one place:
 *  - GMS connection acceptance is plumbing, never trust. This transport accepts every initiated
 *    connection at the GMS layer so payload plumbing can start; authentication happens later,
 *    inside TLS + entered-code PAKE, and an unwanted pipe is simply closed by its consumer.
 *  - A pipe reaches the listener only after GMS reports the connection succeeded on both sides.
 *  - Only BYTES payloads are accepted. FILE or STREAM payloads are a protocol violation: the pipe
 *    dies and the endpoint is disconnected.
 *  - Endpoint ids are routing hints inside GMS only. They are never identity, never persisted by
 *    this layer, and rotation is handled by rebinding the single live session when unambiguous —
 *    otherwise payloads drop and the pipe's sequence policy fails the stream closed.
 *  - Strategy is P2P_STAR for every operation (see GmsNearbyClient): one hub role covers both the
 *    one-to-one and multi-recipient shapes, trading peak single-peer throughput for correctness.
 */
package app.morsecode.transport.nearby

import app.morsecode.transport.nearby.pipe.ChunkPipe
import app.morsecode.transport.nearby.pipe.EnvelopeSink
import app.morsecode.transport.nearby.pipe.NearbyEnvelopeCodec
import app.morsecode.transport.nearby.pipe.SequencedNearbyPipe
import java.security.SecureRandom

/** Events the discovery/pairing layer consumes. Endpoint ids here are GMS routing ids, not peers. */
public interface NearbyTransportListener {
    public fun onEndpointFound(endpointId: String, endpointName: String)

    public fun onEndpointLost(endpointId: String)

    /** A peer connected to our advertisement; the pipe is ready for the plain control handshake. */
    public fun onIncomingPipe(endpointId: String, endpointName: String, pipe: ChunkPipe)

    /** Our requested connection succeeded; the pipe is ready for the plain control handshake. */
    public fun onOutgoingPipe(endpointId: String, pipe: ChunkPipe)

    /** The connection attempt ended without a pipe (rejected, failed, or accept failed). */
    public fun onConnectionFailed(endpointId: String)

    /** Advertising or discovery failed to start at the GMS layer. */
    public fun onStartFailed()
}

/** Owns the GMS client and one [SequencedNearbyPipe] per live connection. */
public class NearbyConnectionsTransport(
    private val client: NearbyClient,
    private val random: SecureRandom = SecureRandom(),
) {
    /** One live connection: its pipe plus the side of the connection we are on. */
    private class Session(
        val pipe: SequencedNearbyPipe,
        val outgoing: Boolean,
        var endpointId: String,
    )

    private val lock = Any()
    private val sessions = HashMap<String, Session>()
    private val pendingOutgoing = HashSet<String>()

    @Volatile
    private var listener: NearbyTransportListener? = null

    @Volatile
    private var localName: String = ""

    private val connectionCallback = object : NearbyConnectionCallback {
        override fun onConnectionInitiated(endpointId: String, endpointName: String) {
            onInitiated(endpointId, endpointName)
        }

        override fun onConnectionResult(endpointId: String, success: Boolean) {
            onResult(endpointId, success)
        }

        override fun onDisconnected(endpointId: String) {
            onTransportDisconnected(endpointId)
        }

        override fun onEndpointIdRotation(endpointId: String) {
            // Routing only: payloads arriving under a rotated id are rebound (or dropped) by the
            // payload path. Nothing here is identity-bearing, so there is nothing to update.
        }
    }

    private val discoveryCallback = object : NearbyDiscoveryCallback {
        override fun onEndpointFound(endpointId: String, endpointName: String, serviceId: String) {
            listener?.onEndpointFound(endpointId, endpointName)
        }

        override fun onEndpointLost(endpointId: String) {
            listener?.onEndpointLost(endpointId)
        }

        override fun onStartFailed() {
            listener?.onStartFailed()
        }
    }

    /** Starts (or restarts) advertising under [advertisedName] and records it for outgoing connects. */
    public fun startAdvertising(advertisedName: String, listener: NearbyTransportListener) {
        this.listener = listener
        localName = advertisedName
        client.startAdvertising(advertisedName, SERVICE_ID, connectionCallback)
    }

    /** Starts discovery for the Morsecode service id. */
    public fun startDiscovery(listener: NearbyTransportListener) {
        this.listener = listener
        client.startDiscovery(SERVICE_ID, discoveryCallback)
    }

    /** Requests a connection to a discovered endpoint. The pipe arrives via the listener. */
    public fun connect(endpointId: String) {
        synchronized(lock) {
            pendingOutgoing.add(endpointId)
        }
        client.requestConnection(localName, endpointId, connectionCallback)
    }

    /** Tears one endpoint down locally and remotely. Idempotent. */
    public fun closeEndpoint(endpointId: String) {
        val session = synchronized(lock) {
            pendingOutgoing.remove(endpointId)
            sessions.remove(endpointId)
        }
        session?.pipe?.close()
        client.disconnect(endpointId)
    }

    /** Closes every pipe and every GMS endpoint. The transport may be started again afterwards. */
    public fun stop() {
        val pipes = synchronized(lock) {
            val drained = sessions.values.map { it.pipe }
            sessions.clear()
            pendingOutgoing.clear()
            drained
        }
        pipes.forEach { it.close() }
        client.stopAllEndpoints()
    }

    private fun onInitiated(endpointId: String, endpointName: String) {
        val outgoing = synchronized(lock) { pendingOutgoing.remove(endpointId) }
        val direction = if (outgoing) {
            NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER
        } else {
            NearbyEnvelopeCodec.DIRECTION_RESPONDER_TO_INITIATOR
        }
        lateinit var session: Session
        val pipe = SequencedNearbyPipe(
            connectionInstanceId = SequencedNearbyPipe.newConnectionInstanceId(random),
            localDirection = direction,
            sink = EnvelopeSink { envelope, budgetMillis ->
                client.sendPayload(session.endpointId, envelope, budgetMillis) {
                    session.pipe.onTransportDead()
                }
            },
        )
        session = Session(pipe, outgoing, endpointId)
        synchronized(lock) {
            sessions[endpointId] = session
        }
        // Plumbing acceptance only (see the header): authentication is PAKE above this layer.
        client.acceptConnection(endpointId, payloadListenerFor(session))
        if (outgoing) {
            // No listener event yet: the pipe is handed over at onConnectionResult(success), when
            // GMS confirms both sides accepted and payloads may actually flow.
        } else {
            // Remember the name for the result callback, which carries no name.
            synchronized(lock) {
                initiatedNames[endpointId] = endpointName
            }
        }
    }

    private fun onResult(endpointId: String, success: Boolean) {
        val session = synchronized(lock) { sessions[endpointId] }
        if (!success || session == null) {
            synchronized(lock) {
                sessions.remove(endpointId)
                initiatedNames.remove(endpointId)
            }
            session?.pipe?.close()
            listener?.onConnectionFailed(endpointId)
            return
        }
        val target = listener ?: run {
            session.pipe.close()
            return
        }
        if (session.outgoing) {
            target.onOutgoingPipe(endpointId, session.pipe)
        } else {
            val name = synchronized(lock) { initiatedNames.remove(endpointId) } ?: ""
            target.onIncomingPipe(endpointId, name, session.pipe)
        }
    }

    private fun onTransportDisconnected(endpointId: String) {
        val session = synchronized(lock) { sessions.remove(endpointId) }
        session?.pipe?.onTransportClosed()
    }

    private fun payloadListenerFor(session: Session): NearbyPayloadListener =
        object : NearbyPayloadListener {
            override fun onPayloadReceived(endpointId: String, kind: NearbyPayloadKind, bytes: ByteArray?) {
                val target = resolveSession(endpointId) ?: return
                when (kind) {
                    NearbyPayloadKind.BYTES -> {
                        if (bytes != null) target.pipe.onEnvelopeReceived(bytes)
                    }
                    NearbyPayloadKind.FILE, NearbyPayloadKind.STREAM -> {
                        // Only BYTES is the Morsecode pipe. Anything else kills the stream and the
                        // endpoint: accepting it would mean trusting GMS payload semantics.
                        target.pipe.onTransportDead()
                        client.disconnect(target.endpointId)
                    }
                }
            }

            override fun onPayloadTransferFailed(endpointId: String, payloadId: Long) {
                val target = resolveSession(endpointId) ?: return
                if (payloadId == ACCEPT_FAILURE_PAYLOAD_ID) {
                    synchronized(lock) { sessions.remove(target.endpointId) }
                    target.pipe.close()
                    listener?.onConnectionFailed(target.endpointId)
                } else {
                    target.pipe.onTransportDead()
                }
            }
        }

    /**
     * Finds the session an endpoint id belongs to. GMS may rotate endpoint ids mid-connection;
     * when the arriving id is unknown and exactly one session is live, the rotation is unambiguous
     * and the session is rebound. With several live sessions the arrival is dropped — the pipe
     * sequence policy then fails that stream closed rather than guessing.
     */
    private fun resolveSession(endpointId: String): Session? {
        synchronized(lock) {
            sessions[endpointId]?.let { return it }
            if (sessions.size == 1) {
                val only = sessions.values.single()
                sessions.remove(only.endpointId)
                only.endpointId = endpointId
                sessions[endpointId] = only
                return only
            }
            return null
        }
    }

    private val initiatedNames = HashMap<String, String>()

    public companion object {
        /** The one service id Morsecode advertises and discovers. Scoping is GMS-level filtering. */
        public const val SERVICE_ID: String = "app.morsecode.nearby.v1"

        /** Sentinel payload id the GMS adapter reports for an acceptConnection task failure. */
        private const val ACCEPT_FAILURE_PAYLOAD_ID: Long = -1L
    }
}
