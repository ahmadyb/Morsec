/*
 * Milestone 10 — the narrow seam between Morsecode and Google Play services.
 *
 * Everything above this file speaks only these types; everything below (GmsNearbyClient) is the
 * single place that touches GMS classes. The seam exists so JVM tests can drive deterministic fake
 * callbacks (discovery, connection lifecycle, payload delivery, rotation, failure) without a radio,
 * and so the mutation verifiers can prove no GMS type — and in particular no GMS connection token —
 * reaches identity, authority, or persistence code above.
 *
 * Deliberately absent: any accessor for the token GMS shows humans to compare during connection
 * setup. Morsecode never reads it, displays it, or maps it to identity; authentication is the TLS
 * handshake plus entered-code PAKE above this seam, exactly as on LAN.
 */
package app.morsecode.transport.nearby

/** Discovery events from the GMS layer, already stripped of GMS types. */
public interface NearbyDiscoveryCallback {
    public fun onEndpointFound(endpointId: String, endpointName: String, serviceId: String)

    public fun onEndpointLost(endpointId: String)

    /** Advertising/discovery failed to start (for example Play services reported an error). */
    public fun onStartFailed() {}
}

/** Connection lifecycle events. The endpoint name here is display data only — never identity. */
public interface NearbyConnectionCallback {
    public fun onConnectionInitiated(endpointId: String, endpointName: String)

    public fun onConnectionResult(endpointId: String, success: Boolean)

    public fun onDisconnected(endpointId: String)

    /** Advertising failed to start (for example Play services reported an error). */
    public fun onStartFailed() {}

    /**
     * GMS rotated the advertising endpoint id. Connected sessions are unaffected by policy in
     * NearbyConnectionsTransport (the id is remapped when unambiguously identifiable); this hook
     * exists so the adapter can keep the advertised info bytes current.
     */
    public fun onEndpointIdRotation(endpointId: String) {}
}

/** What kind of GMS payload arrived. Only BYTES is ever accepted above the seam. */
public enum class NearbyPayloadKind {
    BYTES,
    FILE,
    STREAM,
}

/** Payload delivery into an accepted connection. */
public interface NearbyPayloadListener {
    public fun onPayloadReceived(endpointId: String, kind: NearbyPayloadKind, bytes: ByteArray?)

    /** An in-flight payload failed or was canceled at the GMS layer. */
    public fun onPayloadTransferFailed(endpointId: String, payloadId: Long)
}

/**
 * The used subset of the GMS Connections client. All methods are non-blocking placements; async
 * failure is reported through the callbacks or by [sendPayload] returning false.
 */
public interface NearbyClient {
    public fun startAdvertising(name: String, serviceId: String, callback: NearbyConnectionCallback)

    public fun startDiscovery(serviceId: String, callback: NearbyDiscoveryCallback)

    public fun requestConnection(localName: String, endpointId: String, callback: NearbyConnectionCallback)

    public fun acceptConnection(endpointId: String, payloadListener: NearbyPayloadListener)

    public fun rejectConnection(endpointId: String)

    /**
     * Queues one BYTES payload. Implementations bound the number of uncompleted sends: when the
     * bound is reached this waits up to [budgetMillis] for a slot, then refuses (returns false)
     * rather than queueing without limit inside GMS. [onAsyncFailure] fires at most once if GMS
     * later reports the send itself failed (distinct from a transfer-update failure, which the
     * payload listener also forwards).
     */
    public fun sendPayload(
        endpointId: String,
        bytes: ByteArray,
        budgetMillis: Long,
        onAsyncFailure: () -> Unit,
    ): Boolean

    public fun disconnect(endpointId: String)

    public fun stopAdvertising()

    public fun stopDiscovery()

    public fun stopAllEndpoints()
}
