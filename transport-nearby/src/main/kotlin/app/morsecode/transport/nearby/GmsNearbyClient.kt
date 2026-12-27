/*
 * Milestone 10 — the single adapter over Google Play services Nearby Connections (19.3.0).
 *
 * This file is the only production file that references GMS Connections classes. Everything above
 * speaks the NearbyClient seam, so the GMS surface (and its callback threading) stays contained
 * here. Callbacks from GMS arrive on the application's main thread by default; every bridge here
 * is a short non-blocking enqueue into transport state — no bridge waits on a budget or a lock
 * that a worker thread holds while polling the pipe.
 *
 * Strategy is fixed to P2P_STAR for the first production version: one strategy supports both the
 * one-to-one and the multi-recipient (hub) shapes the transfer model requires, at some peak
 * one-to-one throughput cost that correctness and broadcast compatibility outrank.
 */
package app.morsecode.transport.nearby

import android.content.Context
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The GMS-backed [NearbyClient]. Constructed only when availability reports Available. */
public class GmsNearbyClient(
    context: Context,
    private val strategy: Strategy = Strategy.P2P_STAR,
) : NearbyClient {

    private val client: ConnectionsClient = Nearby.getConnectionsClient(context.applicationContext)

    private val inFlightSends = AtomicInteger(0)
    private val sendSlotLock = Object()

    override fun startAdvertising(name: String, serviceId: String, callback: NearbyConnectionCallback) {
        val options = AdvertisingOptions.Builder().setStrategy(strategy).build()
        client.startAdvertising(name, serviceId, lifecycleBridge(callback), options)
            .addOnCompleteListener { task ->
                if (!task.isSuccessful) callback.onStartFailed()
            }
    }

    override fun startDiscovery(serviceId: String, callback: NearbyDiscoveryCallback) {
        val options = DiscoveryOptions.Builder().setStrategy(strategy).build()
        val bridge = object : EndpointDiscoveryCallback() {
            override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
                callback.onEndpointFound(endpointId, info.endpointName, info.serviceId)
            }

            override fun onEndpointLost(endpointId: String) {
                callback.onEndpointLost(endpointId)
            }
        }
        client.startDiscovery(serviceId, bridge, options)
            .addOnCompleteListener { task ->
                if (!task.isSuccessful) callback.onStartFailed()
            }
    }

    override fun requestConnection(localName: String, endpointId: String, callback: NearbyConnectionCallback) {
        // Strategy is an advertise/discover setting in this API version; the connection request
        // itself carries no strategy. The 3-argument overload exists in every supported version.
        client.requestConnection(localName, endpointId, lifecycleBridge(callback))
            .addOnCompleteListener { task ->
                if (!task.isSuccessful) callback.onConnectionResult(endpointId, false)
            }
    }

    override fun acceptConnection(endpointId: String, payloadListener: NearbyPayloadListener) {
        client.acceptConnection(endpointId, payloadBridge(payloadListener))
            .addOnCompleteListener { task ->
                if (!task.isSuccessful) {
                    payloadListener.onPayloadTransferFailed(endpointId, ACCEPT_FAILURE_PAYLOAD_ID)
                }
            }
    }

    override fun rejectConnection(endpointId: String) {
        client.rejectConnection(endpointId)
    }

    override fun sendPayload(
        endpointId: String,
        bytes: ByteArray,
        budgetMillis: Long,
        onAsyncFailure: () -> Unit,
    ): Boolean {
        if (budgetMillis <= 0L) return false
        if (!awaitSendSlot(budgetMillis)) return false
        val payload = Payload.fromBytes(bytes)
        inFlightSends.incrementAndGet()
        val task = try {
            client.sendPayload(endpointId, payload)
        } catch (_: RuntimeException) {
            releaseSendSlot()
            return false
        }
        task.addOnCompleteListener { completed ->
            releaseSendSlot()
            if (!completed.isSuccessful) {
                // The exception may carry endpoint detail; it is never logged. The transport
                // layer treats async send failure as pipe death (fail-closed).
                onAsyncFailure()
            }
        }
        return true
    }

    override fun disconnect(endpointId: String) {
        try {
            client.disconnectFromEndpoint(endpointId)
        } catch (_: RuntimeException) {
            // Teardown is best-effort and idempotent; the pipe side is already closed.
        }
    }

    override fun stopAdvertising() {
        try {
            client.stopAdvertising()
        } catch (_: RuntimeException) {
            // Best-effort teardown.
        }
    }

    override fun stopDiscovery() {
        try {
            client.stopDiscovery()
        } catch (_: RuntimeException) {
            // Best-effort teardown.
        }
    }

    override fun stopAllEndpoints() {
        try {
            client.stopAllEndpoints()
        } catch (_: RuntimeException) {
            // Best-effort teardown.
        }
    }

    private fun awaitSendSlot(budgetMillis: Long): Boolean {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis)
        synchronized(sendSlotLock) {
            while (inFlightSends.get() >= MAX_IN_FLIGHT_SENDS) {
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0L) return false
                try {
                    TimeUnit.NANOSECONDS.timedWait(sendSlotLock, remainingNanos)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return true
        }
    }

    private fun releaseSendSlot() {
        inFlightSends.decrementAndGet()
        synchronized(sendSlotLock) {
            sendSlotLock.notifyAll()
        }
    }

    private fun lifecycleBridge(callback: NearbyConnectionCallback): ConnectionLifecycleCallback =
        object : ConnectionLifecycleCallback() {
            override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
                // Only the endpoint name is read — display data. The connection token GMS offers
                // for human comparison is never read, stored, or shown by Morsecode.
                callback.onConnectionInitiated(endpointId, info.endpointName)
            }

            override fun onConnectionResult(endpointId: String, resolution: ConnectionResolution) {
                callback.onConnectionResult(
                    endpointId,
                    resolution.status.statusCode == CommonStatusCodes.SUCCESS,
                )
            }

            override fun onDisconnected(endpointId: String) {
                callback.onDisconnected(endpointId)
            }

            // play-services-nearby 19.3.0 has no endpoint-id-rotation callback (it arrived in a
            // later release), so there is deliberately no override here. If GMS rotates an id at
            // runtime, payloads still arrive under the new id and the transport layer rebinds the
            // single unambiguous live session (see NearbyConnectionsTransport.resolveSession).
        }

    private fun payloadBridge(listener: NearbyPayloadListener): PayloadCallback =
        object : PayloadCallback() {
            override fun onPayloadReceived(endpointId: String, payload: Payload) {
                when (payload.type) {
                    Payload.Type.BYTES -> listener.onPayloadReceived(
                        endpointId, NearbyPayloadKind.BYTES, payload.asBytes(),
                    )
                    Payload.Type.FILE -> listener.onPayloadReceived(endpointId, NearbyPayloadKind.FILE, null)
                    Payload.Type.STREAM -> listener.onPayloadReceived(endpointId, NearbyPayloadKind.STREAM, null)
                    else -> listener.onPayloadReceived(endpointId, NearbyPayloadKind.STREAM, null)
                }
            }

            override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
                val status = update.status
                if (status == PayloadTransferUpdate.Status.FAILURE ||
                    status == PayloadTransferUpdate.Status.CANCELED
                ) {
                    listener.onPayloadTransferFailed(endpointId, update.payloadId)
                }
            }
        }

    private companion object {
        /** Bound on sendPayload operations GMS has accepted but not completed. */
        private const val MAX_IN_FLIGHT_SENDS: Int = 128

        /** Sentinel payload id for an acceptConnection task failure (never a real payload id). */
        private const val ACCEPT_FAILURE_PAYLOAD_ID: Long = -1L
    }
}
