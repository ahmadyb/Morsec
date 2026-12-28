/*
 * Milestone 10 — Nearby Connections peer discovery and the plain (Part A) control handshake.
 *
 * This provider is the Nearby sibling of [LanPeerDiscoveryProvider]: same lease shape, same
 * bounded executors and permits, same registry, same admission scope, same handshake validation
 * against the discovered advertisement — over [ChunkPipe]s grouped by the GMS layer instead of
 * UDP beacons and TCP sockets. Everything downstream of the plain handshake (TLS pairing over the
 * engine pump, entered-code PAKE, the authority, transfer surrender) is the shared machinery the
 * LAN path already uses; this file owns only discovery, connection plumbing and the plain
 * control-session lifecycle.
 *
 * IDENTITY, STATED PLAINLY. A GMS endpoint id is a routing hint inside one discovery run — it
 * rotates, it is shared with no other app state, and it is never peer identity here. What binds a
 * connection to a discovered peer is the same thing that binds it on LAN: the advertisement's
 * peer instance id, echoed in the encoded advertised name and re-asserted in the peer's handshake
 * profile, which this file validates field-by-field before a session is delivered. The display
 * name inside that encoding is display data only (it may be truncated for advertising length and
 * is never compared against the handshake profile's name); the instance id, app version and
 * protocol range are compared, and a mismatch is a typed identity refusal.
 *
 * The encoded advertised name is `MRV1|<instance-id>|<app-version>|<min>-<max>|<display-name>`.
 * Encoding at most 128 characters keeps the string inside the lengths GMS carries as endpoint
 * names in practice; a peer whose encoding does not parse is not a Morsecode peer under this
 * service id and is rejected as a beacon, never shown.
 *
 * PRECONDITIONS. The caller must have granted the versioned Nearby permission matrix before
 * calling [start]: this provider never requests permissions, never deep-links to settings, and
 * never falls back to a lesser transport when they are missing. If GMS refuses to advertise or
 * discover for any reason (including missing grants arriving here anyway), the lease stops with
 * NETWORK_UNAVAILABLE and the UI explains from its own availability check — there is no silent
 * degradation path.
 *
 * CALLBACK THREADS. GMS delivers its callbacks on the application main thread by default. Every
 * callback in this file therefore only enqueues: registry updates are brief, notifications go
 * through the lease's bounded callback executor, and handshakes run on the bounded control
 * executor. Nothing here blocks a GMS callback.
 *
 * STATUS
 *   Experimental, project-defined, not independently cryptographically reviewed. See
 *   doc/security/owner-risk-waiver-2026-10-19.md.
 */

package app.morsecode.transport.lan

import app.morsecode.core.model.TransportKind
import app.morsecode.core.transfer.identity.SessionId
import app.morsecode.core.transfer.session.ControlConnectionListener
import app.morsecode.core.transfer.session.ControlConnectionResult
import app.morsecode.core.transfer.session.CancellableOperation
import app.morsecode.core.transfer.session.DiscoveredPeer
import app.morsecode.core.transfer.session.DiscoveryDiagnostics
import app.morsecode.core.transfer.session.DiscoveryLease
import app.morsecode.core.transfer.session.DiscoveryListener
import app.morsecode.core.transfer.session.DiscoveryPhase
import app.morsecode.core.transfer.session.DiscoveryRequest
import app.morsecode.core.transfer.session.DiscoveryStartResult
import app.morsecode.core.transfer.session.EncryptionCapability
import app.morsecode.core.transfer.session.EnteredPairingCode
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.core.transfer.session.NegotiatedSession
import app.morsecode.core.transfer.session.PairableControlSession
import app.morsecode.core.transfer.session.PeerAdvertisement
import app.morsecode.core.transfer.session.PeerDiscoveryProvider
import app.morsecode.core.transfer.session.PeerInstanceId
import app.morsecode.core.transfer.session.PeerRegistry
import app.morsecode.core.transfer.session.ProtocolRange
import app.morsecode.core.transfer.session.SessionCapabilities
import app.morsecode.core.transfer.session.SessionFailure
import app.morsecode.core.transfer.session.SessionFailureCode
import app.morsecode.core.transfer.session.SessionFeature
import app.morsecode.core.transfer.session.SessionAccept
import app.morsecode.core.transfer.session.SessionHandshakeCodec
import app.morsecode.core.transfer.session.SessionHandshakeDecodeResult
import app.morsecode.core.transfer.session.SessionHandshakeDecision
import app.morsecode.core.transfer.session.SessionHandshakeHeaderResult
import app.morsecode.core.transfer.session.SessionHandshakeMessage
import app.morsecode.core.transfer.session.SessionHandshakeNegotiator
import app.morsecode.core.transfer.session.SessionHello
import app.morsecode.core.transfer.session.SessionPeerProfile
import app.morsecode.core.transfer.session.SessionReject
import app.morsecode.core.transfer.session.MAX_APP_VERSION_BYTES
import app.morsecode.core.transfer.session.MAX_DISPLAY_NAME_BYTES
import app.morsecode.core.transfer.session.SecureApprovalDecision
import app.morsecode.core.transfer.session.SecureApprovalHandle
import app.morsecode.core.transfer.session.SecureApprovalResult
import app.morsecode.core.transfer.session.SecureControlReceiveResult
import app.morsecode.core.transfer.session.SecureControlSendResult
import app.morsecode.core.transfer.session.SecurePairingListener
import app.morsecode.core.transfer.session.SecurePairingResult
import app.morsecode.core.transfer.session.SecurePeerRole
import app.morsecode.core.transfer.session.SecureRecordType
import app.morsecode.core.transfer.session.SecureSessionOperation
import app.morsecode.core.transfer.session.TransportEndpoint
import app.morsecode.transport.lan.security.AdmissionDecision
import app.morsecode.transport.lan.security.AuthenticatedControlAuthority
import app.morsecode.transport.lan.security.PairingAdmissionScope
import app.morsecode.transport.lan.security.PipeIoTimeoutException
import app.morsecode.transport.lan.security.PipeSecurePairingCoordinator
import app.morsecode.transport.lan.security.PipeSecurePairingRunResult
import app.morsecode.transport.lan.security.SecurePipeControlChannel
import app.morsecode.transport.lan.security.pairing.EnteredCodePairingInteraction
import app.morsecode.transport.lan.security.pairing.EnteredCodePairingPrompter
import app.morsecode.transport.lan.security.pairing.EnteredCodePairingSlot
import app.morsecode.transport.lan.security.pairing.EnteredCodeChallenge
import app.morsecode.transport.lan.security.pairing.IntendedPeerContext
import app.morsecode.transport.lan.security.pairing.LanPairingPrompter
import app.morsecode.transport.lan.security.pairing.LanPairingPrompterAdapter
import app.morsecode.transport.nearby.NearbyAvailability
import app.morsecode.transport.nearby.NearbyAvailabilityChecker
import app.morsecode.transport.nearby.NearbyConnectionsTransport
import app.morsecode.transport.nearby.NearbyUnavailableReason
import app.morsecode.transport.nearby.NearbyTransportListener
import app.morsecode.transport.nearby.pipe.ChunkPipe
import app.morsecode.transport.nearby.pipe.ChunkRead
import android.os.SystemClock
import java.io.EOFException
import java.io.IOException
import java.security.SecureRandom
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** A process-local peer instance id for a Nearby lease. Same shape as the LAN generator's. */
private fun newNearbyPeerInstanceId(): PeerInstanceId =
    PeerInstanceId(UUID.randomUUID().toString().replace("-", "").lowercase())

private fun nearbyDaemonThread(name: String, action: () -> Unit): Thread =
    Thread(action, name).apply { isDaemon = true }

private fun nearbyBoundedExecutor(threadName: String, threads: Int, queueCapacity: Int): ThreadPoolExecutor =
    ThreadPoolExecutor(
        threads,
        threads,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(queueCapacity),
        ThreadFactory { runnable -> nearbyDaemonThread(threadName, runnable::run) },
        ThreadPoolExecutor.AbortPolicy(),
    )

/**
 * The fields of an advertised Nearby endpoint name that bind to the handshake profile.
 *
 * [displayName] is deliberately excluded from identity binding: it may be truncated to fit the
 * advertised-name cap, and it is display data. The other three fields must match the handshake
 * profile exactly or the connection is refused as an identity mismatch.
 */
internal class ParsedNearbyAdvertisedName(
    val peerInstanceId: PeerInstanceId,
    val appVersion: String,
    val protocolRange: ProtocolRange,
    val displayName: String,
)

/**
 * Encodes the identity-binding fields plus display name into one endpoint name.
 *
 * The name field is last and may itself contain the separator: parsing consumes exactly the
 * first four separators and treats the remainder as the name, so display names containing '|'
 * survive the round trip. The whole encoding is capped at [MAX_ADVERTISED_NAME_CHARS]; only the
 * display name is ever truncated (surrogate-safely), never an identity field.
 */
internal fun encodeNearbyAdvertisedName(profile: SessionPeerProfile): String {
    val prefix = "$ADVERTISED_NAME_PREFIX|${profile.peerInstanceId.value}|${profile.appVersion}|" +
        "${profile.protocolRange.minimum}-${profile.protocolRange.maximum}|"
    val budget = (MAX_ADVERTISED_NAME_CHARS - prefix.length).coerceAtLeast(0)
    var name = profile.displayName
    if (name.length > budget) {
        name = name.substring(0, budget)
        // Never split a surrogate pair: a dangling high surrogate would make the name unparseable
        // as a safe display name on the receiving side.
        if (name.isNotEmpty() && name.last().code in 0xD800..0xDBFF) {
            name = name.dropLast(1)
        }
    }
    return prefix + name
}

/**
 * Parses [encodeNearbyAdvertisedName]'s output, or null when the name is not a Morsecode Nearby
 * advertisement under this format. Construction of the candidate profile is the validation: its
 * init re-checks name safety, app-version charset and ranges, so a malformed encoding is rejected
 * by the same rules a real profile must satisfy.
 */
internal fun parseNearbyAdvertisedName(endpointName: String): ParsedNearbyAdvertisedName? {
    val first = endpointName.indexOf('|')
    if (first < 0 || !endpointName.substring(0, first).contentEquals(ADVERTISED_NAME_PREFIX)) return null
    val second = endpointName.indexOf('|', first + 1)
    if (second < 0) return null
    val third = endpointName.indexOf('|', second + 1)
    if (third < 0) return null
    val fourth = endpointName.indexOf('|', third + 1)
    if (fourth < 0) return null
    val instanceId = PeerInstanceId.orNull(endpointName.substring(first + 1, second)) ?: return null
    val appVersion = endpointName.substring(second + 1, third)
    val rangeText = endpointName.substring(third + 1, fourth)
    val dash = rangeText.indexOf('-')
    if (dash <= 0) return null
    val minimum = rangeText.substring(0, dash).toIntOrNull() ?: return null
    val maximum = rangeText.substring(dash + 1).toIntOrNull() ?: return null
    val protocolRange = try {
        ProtocolRange(minimum, maximum)
    } catch (_: IllegalArgumentException) {
        return null
    }
    val displayName = endpointName.substring(fourth + 1)
    // Validate through the profile's own rules (name safety, version charset) without needing a
    // capabilities value: controlOnly(NEARBY) is the only capabilities a Part A peer advertises.
    try {
        SessionPeerProfile(
            peerInstanceId = instanceId,
            displayName = displayName,
            appVersion = appVersion,
            protocolRange = protocolRange,
            capabilities = SessionCapabilities.controlOnly(TransportKind.NEARBY),
        )
    } catch (_: IllegalArgumentException) {
        return null
    }
    return ParsedNearbyAdvertisedName(instanceId, appVersion, protocolRange, displayName)
}

private const val ADVERTISED_NAME_PREFIX: String = "MRV1"
private const val MAX_ADVERTISED_NAME_CHARS: Int = 128

/**
 * Sanitizes a GMS endpoint id into the contract's opaque-endpoint alphabet.
 *
 * The sanitized value is diagnostic routing data inside the advertisement record only — the lease
 * routes by the real endpoint id held in its own maps, never by this string, and it is never
 * peer identity.
 */
private fun sanitizedNearbyEndpointValue(endpointId: String): String {
    val mapped = buildString {
        for (ch in endpointId) {
            append(if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == ':' || ch == '.' || ch == '_' || ch == '-') ch else '-')
        }
    }
    if (mapped.isNotEmpty() && mapped.length <= 128) return mapped
    // Unreachable for real GMS ids; hash keeps the value inside the pattern without inventing one.
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(endpointId.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }.substring(0, 32)
}

/**
 * Nearby Connections discovery provider. Construction is inert; nothing touches the radio until
 * [start] is explicitly called with a NEARBY Part A request.
 *
 * [connectionsTransport] and [availabilityChecker] are injected so the production wiring (GMS
 * client, real Play services probe) and deterministic test wiring share this exact lease logic.
 * [pairingPrompter] is the same entered-code surface the LAN provider uses; the default shows
 * nothing and answers nothing.
 */
public class NearbyPeerDiscoveryProvider(
    private val connectionsTransport: NearbyConnectionsTransport,
    private val availabilityChecker: NearbyAvailabilityChecker,
    private val clock: MonotonicClock = MonotonicClock { SystemClock.elapsedRealtime() },
    private val peerInstanceIdFactory: () -> PeerInstanceId = ::newNearbyPeerInstanceId,
    private val pairingPrompter: LanPairingPrompter = LanPairingPrompter.None,
) : PeerDiscoveryProvider {

    private var activeLease: NearbyDiscoveryLease? = null

    override val transport: TransportKind = TransportKind.NEARBY

    @Synchronized
    override fun start(request: DiscoveryRequest, listener: DiscoveryListener): DiscoveryStartResult {
        if (activeLease?.isClosed == false) {
            return DiscoveryStartResult.Failed(SessionFailure(SessionFailureCode.DISCOVERY_ALREADY_ACTIVE))
        }
        if (!isPartARequest(request)) {
            return DiscoveryStartResult.Failed(SessionFailure(SessionFailureCode.INVALID_REQUEST))
        }
        // Honest availability, checked before anything is started: missing or outdated Play
        // services is a typed refusal here, and the UI explains it from the same checker. There
        // is no lesser-transport fallback behind this check.
        val available = try {
            availabilityChecker.check()
        } catch (_: RuntimeException) {
            NearbyAvailability.Unavailable(NearbyUnavailableReason.UNKNOWN, -1)
        }
        if (available !is NearbyAvailability.Available) {
            return DiscoveryStartResult.Failed(SessionFailure(SessionFailureCode.NETWORK_UNAVAILABLE))
        }
        val safeRequest = try {
            defensiveCopy(request)
        } catch (_: RuntimeException) {
            return DiscoveryStartResult.Failed(SessionFailure(SessionFailureCode.INVALID_REQUEST))
        }
        val localPeerId = try {
            peerInstanceIdFactory()
        } catch (_: RuntimeException) {
            return DiscoveryStartResult.Failed(SessionFailure(SessionFailureCode.INVALID_REQUEST))
        }
        val lease = try {
            NearbyDiscoveryLease(
                connectionsTransport = connectionsTransport,
                request = safeRequest,
                listener = listener,
                clock = clock,
                peerInstanceId = localPeerId,
                onClosed = { closedLease -> clearLease(closedLease) },
                pairingPrompter = pairingPrompter,
            )
        } catch (_: RuntimeException) {
            return DiscoveryStartResult.Failed(SessionFailure(SessionFailureCode.INVALID_REQUEST))
        }
        activeLease = lease
        val failure = lease.start()
        if (failure != null) {
            clearLease(lease)
            return DiscoveryStartResult.Failed(SessionFailure(failure))
        }
        return DiscoveryStartResult.Started(lease)
    }

    @Synchronized
    private fun clearLease(lease: NearbyDiscoveryLease) {
        if (activeLease === lease) activeLease = null
    }

    private fun isPartARequest(request: DiscoveryRequest): Boolean {
        val capabilities = request.capabilities
        return request.displayName.isNotBlank() &&
            request.appVersion.isNotBlank() &&
            request.displayName.length <= MAX_DISPLAY_NAME_BYTES &&
            request.appVersion.length <= MAX_APP_VERSION_BYTES &&
            request.transport == TransportKind.NEARBY &&
            TransportKind.NEARBY in capabilities.supportedTransports &&
            SessionFeature.CONTROL_HANDSHAKE in capabilities.features &&
            SessionFeature.FILE_PAYLOAD !in capabilities.features &&
            SessionFeature.RESUME !in capabilities.features &&
            SessionFeature.SECURE_SESSION !in capabilities.features &&
            capabilities.encryption == EncryptionCapability.NONE
    }

    private fun defensiveCopy(request: DiscoveryRequest): DiscoveryRequest {
        val copiedCapabilities = request.capabilities.copy(
            supportedTransports = request.capabilities.supportedTransports.toSet(),
            features = request.capabilities.features.toSet(),
        )
        return request.copy(capabilities = copiedCapabilities)
    }

    private class NearbyDiscoveryLease(
        private val connectionsTransport: NearbyConnectionsTransport,
        request: DiscoveryRequest,
        private val listener: DiscoveryListener,
        private val clock: MonotonicClock,
        peerInstanceId: PeerInstanceId,
        private val onClosed: (NearbyDiscoveryLease) -> Unit,
        private val pairingPrompter: LanPairingPrompter,
    ) : DiscoveryLease {
        private val closed = AtomicBoolean(false)
        private val callbackDrops = AtomicLong(0L)
        private val acceptedBeacons = AtomicLong(0L)
        private val rejectedBeacons = AtomicLong(0L)
        private val controlPermits = Semaphore(MAX_CONTROL_SESSIONS, true)
        private val admissionScope = PairingAdmissionScope(
            monotonicMillis = { clock.nowMillis() },
        )
        private val activeOperations = Collections.newSetFromMap(ConcurrentHashMap<ControlAttempt, Boolean>())
        private val activeSessions = Collections.newSetFromMap(ConcurrentHashMap<NearbyControlSession, Boolean>())
        private val incomingPermits = ConcurrentHashMap<ChunkPipe, AtomicBoolean>()
        private val pendingOutbound = ConcurrentHashMap<String, ControlAttempt>()
        private val endpointsByPeer = ConcurrentHashMap<PeerInstanceId, String>()
        private val peersByEndpoint = ConcurrentHashMap<String, PeerInstanceId>()
        private val registry = PeerRegistry()
        private val registryLock = Any()
        private val signal = Object()
        private val localProfile = SessionPeerProfile(
            peerInstanceId = peerInstanceId,
            displayName = request.displayName,
            appVersion = request.appVersion,
            protocolRange = request.protocolRange,
            capabilities = request.capabilities,
        )

        @Volatile
        private var phase: DiscoveryPhase = DiscoveryPhase.STARTING

        @Volatile
        private var lastFailure: SessionFailureCode? = null

        @Volatile
        private var startedElapsedMillis: Long = 0L

        @Volatile
        private var watchdogThread: Thread? = null

        @Volatile
        private var callbackExecutor: ThreadPoolExecutor? = null

        @Volatile
        private var controlExecutor: ThreadPoolExecutor? = null

        override val localPeerInstanceId: PeerInstanceId = peerInstanceId

        val isClosed: Boolean get() = closed.get()

        /**
         * GMS-facing events. Every override here runs on a GMS callback thread (the main thread
         * with the production adapter) and must only enqueue — the lease executors do the work.
         */
        private val transportListener = object : NearbyTransportListener {
            override fun onEndpointFound(endpointId: String, endpointName: String) {
                handleEndpointFound(endpointId, endpointName)
            }

            override fun onEndpointLost(endpointId: String) {
                handleEndpointLost(endpointId)
            }

            override fun onIncomingPipe(endpointId: String, endpointName: String, pipe: ChunkPipe) {
                handleIncomingPipe(endpointId, endpointName, pipe)
            }

            override fun onOutgoingPipe(endpointId: String, pipe: ChunkPipe) {
                val attempt = pendingOutbound.remove(endpointId)
                if (attempt == null || !attempt.deliverPipe(pipe)) {
                    runCatching { pipe.close() }
                }
            }

            override fun onConnectionFailed(endpointId: String) {
                pendingOutbound.remove(endpointId)?.deliverFailure()
            }

            override fun onStartFailed() {
                if (!closed.get()) stop(SessionFailureCode.NETWORK_UNAVAILABLE)
            }
        }

        /** Called only by the provider after an explicit start request. */
        fun start(): SessionFailureCode? {
            startedElapsedMillis = nowElapsedMillis()
            callbackExecutor = nearbyBoundedExecutor(
                threadName = "morsec-nearby-callback",
                threads = 1,
                queueCapacity = MAX_CALLBACK_QUEUE,
            )
            controlExecutor = nearbyBoundedExecutor(
                threadName = "morsec-nearby-control",
                threads = MAX_CONTROL_SESSIONS,
                queueCapacity = MAX_PENDING_CONTROL_TASKS,
            )
            notifyDiscoveryChanged()
            phase = DiscoveryPhase.SCANNING
            connectionsTransport.startAdvertising(encodeNearbyAdvertisedName(localProfile), transportListener)
            connectionsTransport.startDiscovery(transportListener)
            watchdogThread = nearbyDaemonThread("morsec-nearby-lease", ::watchdogLoop).also { it.start() }
            notifyDiscoveryChanged()
            return null
        }

        override fun snapshot(): List<DiscoveredPeer> {
            val peers = synchronized(registryLock) {
                try {
                    registry.snapshot(nowElapsedMillis())
                } catch (_: IllegalArgumentException) {
                    emptyList()
                }
            }
            pruneEndpointRoutes(peers)
            return peers
        }

        override fun diagnostics(): DiscoveryDiagnostics = DiscoveryDiagnostics(
            phase = phase,
            peerCount = snapshot().size,
            beaconsAccepted = acceptedBeacons.get(),
            beaconsRejected = rejectedBeacons.get(),
            callbacksDropped = callbackDrops.get(),
            networkChanges = 0L,
            lastFailure = lastFailure,
        )

        override fun connectSelected(
            peerInstanceId: PeerInstanceId,
            listener: ControlConnectionListener,
        ): CancellableOperation {
            if (closed.get()) {
                postControlFailure(listener, SessionFailureCode.OPERATION_CANCELLED)
                return NoopOperation
            }
            val selected = try {
                synchronized(registryLock) {
                    registry.selected(peerInstanceId, nowElapsedMillis())
                }
            } catch (_: IllegalArgumentException) {
                null
            }
            if (selected == null ||
                selected.advertisement.transport != TransportKind.NEARBY ||
                endpointsByPeer[peerInstanceId] == null
            ) {
                postControlFailure(listener, SessionFailureCode.PEER_EXPIRED)
                return NoopOperation
            }
            if (!controlPermits.tryAcquire()) {
                postControlFailure(listener, SessionFailureCode.CONTROL_CAPACITY_REACHED)
                return NoopOperation
            }
            val attempt = ControlAttempt(listener)
            activeOperations += attempt
            if (closed.get()) {
                attempt.cancel()
                return attempt
            }
            val task = FutureTask<Unit>({
                runOutboundHandshake(attempt, selected)
                Unit
            })
            attempt.setFuture(task)
            try {
                requireNotNull(controlExecutor).execute(task)
            } catch (_: RejectedExecutionException) {
                attempt.fail(SessionFailureCode.OPERATION_QUEUE_FULL)
            } catch (_: RuntimeException) {
                attempt.fail(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
            }
            return attempt
        }

        override fun close() {
            stop(null)
        }

        private fun handleEndpointFound(endpointId: String, endpointName: String) {
            if (closed.get()) return
            val parsed = parseNearbyAdvertisedName(endpointName)
            if (parsed == null) {
                rejectedBeacons.incrementAndGet()
                return
            }
            try {
                val advertisement = PeerAdvertisement(
                    peerInstanceId = parsed.peerInstanceId,
                    displayName = parsed.displayName,
                    appVersion = parsed.appVersion,
                    transport = TransportKind.NEARBY,
                    endpoint = TransportEndpoint(
                        transportId = TransportKind.NEARBY.id,
                        opaqueValue = sanitizedNearbyEndpointValue(endpointId),
                    ),
                    protocolRange = parsed.protocolRange,
                    capabilities = SessionCapabilities.controlOnly(TransportKind.NEARBY),
                )
                synchronized(registryLock) {
                    registry.observe(advertisement, nowElapsedMillis())
                    endpointsByPeer[parsed.peerInstanceId] = endpointId
                    peersByEndpoint[endpointId] = parsed.peerInstanceId
                }
            } catch (_: RuntimeException) {
                rejectedBeacons.incrementAndGet()
                return
            }
            acceptedBeacons.incrementAndGet()
            notifyDiscoveryChanged()
        }

        private fun handleEndpointLost(endpointId: String) {
            val peer = peersByEndpoint.remove(endpointId) ?: return
            endpointsByPeer.remove(peer, endpointId)
            notifyDiscoveryChanged()
        }

        private fun handleIncomingPipe(endpointId: String, endpointName: String, pipe: ChunkPipe) {
            if (closed.get()) {
                runCatching { pipe.close() }
                return
            }
            if (!controlPermits.tryAcquire()) {
                recordFailure(SessionFailureCode.CONTROL_CAPACITY_REACHED)
                connectionsTransport.closeEndpoint(endpointId)
                runCatching { pipe.close() }
                return
            }
            incomingPermits[pipe] = AtomicBoolean(false)
            val task = FutureTask<Unit>({
                runIncomingHandshake(pipe, endpointId, endpointName)
                Unit
            })
            try {
                requireNotNull(controlExecutor).execute(task)
            } catch (_: RejectedExecutionException) {
                releaseIncomingPermit(pipe)
                connectionsTransport.closeEndpoint(endpointId)
                runCatching { pipe.close() }
                recordFailure(SessionFailureCode.OPERATION_QUEUE_FULL)
            } catch (_: RuntimeException) {
                releaseIncomingPermit(pipe)
                connectionsTransport.closeEndpoint(endpointId)
                runCatching { pipe.close() }
                recordFailure(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
            }
        }

        private fun runIncomingHandshake(pipe: ChunkPipe, endpointId: String, endpointName: String) {
            try {
                if (closed.get()) {
                    cleanupIncoming(pipe, endpointId)
                    return
                }
                val reader = PipeByteReader(pipe, clock)
                val message = readHandshake(reader)
                val hello = message as? SessionHello
                    ?: throw HandshakeProtocolException(SessionFailureCode.HANDSHAKE_INVALID)
                val discovered = synchronized(registryLock) {
                    registry.selected(hello.senderPeerInstanceId, nowElapsedMillis())
                } ?: throw HandshakeProtocolException(SessionFailureCode.PEER_IDENTITY_MISMATCH)
                val parsed = parseNearbyAdvertisedName(endpointName)
                if (parsed == null ||
                    parsed.peerInstanceId != hello.senderPeerInstanceId ||
                    parsed.appVersion != hello.profile.appVersion ||
                    parsed.protocolRange != hello.profile.protocolRange ||
                    TransportKind.NEARBY !in hello.profile.capabilities.supportedTransports ||
                    endpointsByPeer[hello.senderPeerInstanceId] != endpointId ||
                    discovered.advertisement.transport != TransportKind.NEARBY ||
                    closed.get()
                ) {
                    throw HandshakeProtocolException(SessionFailureCode.PEER_IDENTITY_MISMATCH)
                }
                when (val decision = SessionHandshakeNegotiator.accept(localProfile, hello)) {
                    is SessionHandshakeDecision.Rejected -> {
                        writeHandshake(pipe, decision.response)
                        throw HandshakeProtocolException(decision.failure.code)
                    }
                    is SessionHandshakeDecision.Accepted -> {
                        writeHandshake(pipe, decision.response)
                        deliverIncomingSession(pipe, decision.session)
                    }
                }
            } catch (failure: HandshakeProtocolException) {
                cleanupIncoming(pipe, endpointId)
                recordFailure(failure.failureCode)
            } catch (_: PipeIoTimeoutException) {
                cleanupIncoming(pipe, endpointId)
                recordFailure(SessionFailureCode.CONTROL_TIMEOUT)
            } catch (_: EOFException) {
                cleanupIncoming(pipe, endpointId)
                recordFailure(SessionFailureCode.CONTROL_CONNECT_FAILED)
            } catch (_: IOException) {
                cleanupIncoming(pipe, endpointId)
                recordFailure(SessionFailureCode.CONTROL_CONNECT_FAILED)
            } catch (_: RuntimeException) {
                cleanupIncoming(pipe, endpointId)
                recordFailure(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
            }
        }

        private fun runOutboundHandshake(attempt: ControlAttempt, selected: DiscoveredPeer) {
            if (closed.get()) {
                attempt.fail(SessionFailureCode.PEER_EXPIRED)
                return
            }
            val endpointId = endpointsByPeer[selected.peerInstanceId]
            if (endpointId == null) {
                attempt.fail(SessionFailureCode.PEER_EXPIRED)
                return
            }
            if (!attempt.attachEndpoint(endpointId)) return
            connectionsTransport.connect(endpointId)
            val pipe = attempt.awaitPipe(CONTROL_TIMEOUT_MILLIS.toLong())
            if (pipe == null) {
                // Timeout vs transport failure vs cancel is decided inside awaitPipe's outcome;
                // fail() is a no-op if the attempt was cancelled meanwhile.
                attempt.fail(
                    if (attempt.failureWasTimeout) SessionFailureCode.CONTROL_TIMEOUT
                    else SessionFailureCode.CONTROL_CONNECT_FAILED,
                )
                return
            }
            try {
                if (closed.get()) {
                    runCatching { pipe.close() }
                    attempt.fail(SessionFailureCode.PEER_EXPIRED)
                    return
                }
                val hello = SessionHello(
                    attemptId = SessionId(UUID.randomUUID().toString().replace("-", "")),
                    senderPeerInstanceId = localPeerInstanceId,
                    targetPeerInstanceId = selected.peerInstanceId,
                    profile = localProfile,
                )
                writeHandshake(pipe, hello)
                val reader = PipeByteReader(pipe, clock)
                when (val response = readHandshake(reader)) {
                    is SessionAccept -> {
                        if (response.profile.peerInstanceId != selected.peerInstanceId ||
                            response.profile.appVersion != selected.advertisement.appVersion ||
                            response.profile.protocolRange != selected.advertisement.protocolRange ||
                            TransportKind.NEARBY !in response.profile.capabilities.supportedTransports
                        ) {
                            attempt.fail(SessionFailureCode.PEER_IDENTITY_MISMATCH)
                            return
                        }
                        when (val decision = SessionHandshakeNegotiator.verifyAccepted(
                            local = localProfile,
                            expectedSelectedPeer = selected.peerInstanceId,
                            sentHello = hello,
                            accept = response,
                        )) {
                            is SessionHandshakeDecision.Rejected -> attempt.fail(decision.failure.code)
                            is SessionHandshakeDecision.Accepted -> {
                                val session = createControlSession(
                                    pipe,
                                    decision.session,
                                    SecurePeerRole.INITIATOR,
                                    attempt::releasePermit,
                                )
                                attempt.completeConnected(session)
                            }
                        }
                    }
                    is SessionReject -> {
                        if (response.attemptId != hello.attemptId ||
                            response.senderPeerInstanceId != selected.peerInstanceId ||
                            response.targetPeerInstanceId != localPeerInstanceId
                        ) {
                            attempt.fail(SessionFailureCode.PEER_IDENTITY_MISMATCH)
                        } else {
                            attempt.fail(SessionFailureCode.HANDSHAKE_REJECTED)
                        }
                    }
                    else -> attempt.fail(SessionFailureCode.HANDSHAKE_INVALID)
                }
            } catch (failure: HandshakeProtocolException) {
                attempt.fail(failure.failureCode)
            } catch (_: PipeIoTimeoutException) {
                attempt.fail(SessionFailureCode.CONTROL_TIMEOUT)
            } catch (_: EOFException) {
                attempt.fail(SessionFailureCode.CONTROL_CONNECT_FAILED)
            } catch (_: IOException) {
                attempt.fail(SessionFailureCode.CONTROL_CONNECT_FAILED)
            } catch (_: RuntimeException) {
                attempt.fail(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
            }
        }

        private fun deliverIncomingSession(pipe: ChunkPipe, negotiated: NegotiatedSession) {
            if (closed.get()) {
                cleanupIncoming(pipe, endpointsByPeer[negotiated.remoteProfile.peerInstanceId] ?: "")
                return
            }
            val session = createControlSession(pipe, negotiated, SecurePeerRole.RESPONDER) {
                releaseIncomingPermit(pipe)
            }
            if (!postCallback(
                    action = {
                        if (closed.get()) session.close()
                        else listener.onIncomingControlSession(ControlConnectionResult.Connected(session))
                    },
                    onFailure = { session.close() },
                )
            ) {
                session.close()
            }
        }

        /**
         * Module-visible rather than private for the same reason the LAN lease's factory is: a
         * nested session class cannot be constructed by its enclosing lease otherwise.
         */
        internal fun createControlSession(
            pipe: ChunkPipe,
            negotiated: NegotiatedSession,
            role: SecurePeerRole,
            releasePermit: () -> Unit,
        ): NearbyControlSession {
            lateinit var session: NearbyControlSession
            session = NearbyControlSession(
                initialPipe = pipe,
                negotiatedSession = negotiated,
                role = role,
            ) {
                activeSessions.remove(session)
                releasePermit()
            }
            activeSessions += session
            if (closed.get()) session.close()
            return session
        }

        private fun cleanupIncoming(pipe: ChunkPipe, endpointId: String) {
            releaseIncomingPermit(pipe)
            if (endpointId.isNotEmpty()) connectionsTransport.closeEndpoint(endpointId)
            runCatching { pipe.close() }
        }

        private fun writeHandshake(pipe: ChunkPipe, message: SessionHandshakeMessage) {
            val frame = SessionHandshakeCodec.encode(message)
            if (frame.size > MAX_HANDSHAKE_FRAME_BYTES) {
                throw IOException("handshake frame exceeds the pipe bound")
            }
            if (!pipe.sendChunk(frame, CONTROL_TIMEOUT_MILLIS.toLong())) {
                throw EOFException()
            }
        }

        private fun readHandshake(reader: PipeByteReader): SessionHandshakeMessage {
            val headerBytes = ByteArray(SessionHandshakeCodec.HEADER_SIZE_BYTES)
            reader.readFully(headerBytes, 0, headerBytes.size)
            val header = when (val decoded = SessionHandshakeCodec.decodeHeader(headerBytes)) {
                is SessionHandshakeHeaderResult.Valid -> decoded.header
                is SessionHandshakeHeaderResult.Invalid ->
                    throw HandshakeProtocolException(decoded.failure.code)
            }
            val frame = ByteArray(SessionHandshakeCodec.HEADER_SIZE_BYTES + header.payloadLength)
            headerBytes.copyInto(frame)
            reader.readFully(frame, SessionHandshakeCodec.HEADER_SIZE_BYTES, header.payloadLength)
            return when (val decoded = SessionHandshakeCodec.decode(frame)) {
                is SessionHandshakeDecodeResult.Success -> decoded.message
                is SessionHandshakeDecodeResult.Invalid ->
                    throw HandshakeProtocolException(decoded.failure.code)
            }
        }

        private fun pruneEndpointRoutes(peers: List<DiscoveredPeer>) {
            val retained = peers.mapTo(hashSetOf()) { it.peerInstanceId }
            endpointsByPeer.keys.toList().filterNot(retained::contains).forEach { peer ->
                val endpointId = endpointsByPeer.remove(peer)
                if (endpointId != null) peersByEndpoint.remove(endpointId, peer)
            }
        }

        private fun notifyDiscoveryChanged() {
            val currentPhase = phase
            val currentSnapshot = snapshot()
            val currentDiagnostics = try {
                DiscoveryDiagnostics(
                    phase = currentPhase,
                    peerCount = currentSnapshot.size,
                    beaconsAccepted = acceptedBeacons.get(),
                    beaconsRejected = rejectedBeacons.get(),
                    callbacksDropped = callbackDrops.get(),
                    networkChanges = 0L,
                    lastFailure = lastFailure,
                )
            } catch (_: IllegalArgumentException) {
                return
            }
            postCallback(
                action = { listener.onDiscoveryChanged(currentPhase, currentSnapshot, currentDiagnostics) },
                onFailure = {},
            )
        }

        private fun postControlFailure(listener: ControlConnectionListener, code: SessionFailureCode) {
            postCallback(
                action = { listener.onResult(ControlConnectionResult.Failed(SessionFailure(code))) },
                onFailure = {},
            )
        }

        private fun recordFailure(code: SessionFailureCode) {
            if (closed.get()) return
            lastFailure = code
            notifyDiscoveryChanged()
        }

        private fun postCallback(action: () -> Unit, onFailure: () -> Unit): Boolean {
            val executor = callbackExecutor ?: run {
                callbackDrops.incrementAndGet()
                onFailure()
                return false
            }
            return try {
                executor.execute {
                    try {
                        action()
                    } catch (_: RuntimeException) {
                        callbackDrops.incrementAndGet()
                        onFailure()
                    }
                }
                true
            } catch (_: RejectedExecutionException) {
                callbackDrops.incrementAndGet()
                onFailure()
                false
            } catch (_: RuntimeException) {
                callbackDrops.incrementAndGet()
                onFailure()
                false
            }
        }

        private fun releaseIncomingPermit(pipe: ChunkPipe) {
            val released = incomingPermits.remove(pipe) ?: return
            if (released.compareAndSet(false, true)) {
                controlPermits.release()
            }
        }

        private fun watchdogLoop() {
            while (!closed.get()) {
                waitForSignal(WATCHDOG_POLL_MILLIS)
                if (closed.get()) return
                val now = try {
                    nowElapsedMillis()
                } catch (_: RuntimeException) {
                    stop(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
                    return
                }
                if (now - startedElapsedMillis >= MAX_DISCOVERY_LEASE_MILLIS) {
                    stop(SessionFailureCode.DISCOVERY_LEASE_EXPIRED)
                    return
                }
                activeSessions.toList().forEach { it.expireSecureSessionIfNeeded(now) }
                if (closed.get()) return
            }
        }

        private fun nowElapsedMillis(): Long {
            val now = clock.nowMillis()
            require(now >= 0L) { "monotonic clock returned a negative value" }
            return now
        }

        private fun waitForSignal(timeoutMillis: Long) {
            try {
                synchronized(signal) {
                    if (!closed.get()) signal.wait(timeoutMillis)
                }
            } catch (_: InterruptedException) {
                if (!closed.get()) stop(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
            }
        }

        private fun signalWorkers() {
            synchronized(signal) { signal.notifyAll() }
        }

        private fun stop(failureCode: SessionFailureCode?) {
            if (!closed.compareAndSet(false, true)) return
            if (failureCode != null) lastFailure = failureCode
            phase = if (failureCode == null || failureCode == SessionFailureCode.DISCOVERY_LEASE_EXPIRED) {
                DiscoveryPhase.STOPPED
            } else {
                DiscoveryPhase.FAILED
            }
            synchronized(registryLock) {
                registry.clear()
            }
            endpointsByPeer.clear()
            peersByEndpoint.clear()
            pendingOutbound.clear()

            // Lease teardown owns the throttle's lifecycle, exactly as on LAN: closing the scope
            // releases every permit this lease handed out and drops every counter.
            admissionScope.close()

            notifyDiscoveryChanged()
            signalWorkers()

            activeOperations.toList().forEach { it.cancel() }
            incomingPermits.keys.toList().forEach { pipe ->
                releaseIncomingPermit(pipe)
                runCatching { pipe.close() }
            }
            activeSessions.toList().forEach { it.close() }
            connectionsTransport.stop()
            controlExecutor?.shutdownNow()
            callbackExecutor?.shutdownNow()
            watchdogThread?.interrupt()
            onClosed(this)
        }

        private inner class ControlAttempt(
            private val resultListener: ControlConnectionListener,
        ) : CancellableOperation {
            private val state = AtomicInteger(ATTEMPT_PENDING)
            private val permitReleased = AtomicBoolean(false)
            private val pipeLatch = CountDownLatch(1)

            @Volatile
            private var pipe: ChunkPipe? = null

            @Volatile
            private var endpoint: String? = null

            @Volatile
            private var future: FutureTask<Unit>? = null

            /** Set when the await ended by budget expiry rather than transport failure or cancel. */
            @Volatile
            var failureWasTimeout: Boolean = false
                private set

            fun setFuture(task: FutureTask<Unit>) {
                future = task
                if (state.get() == ATTEMPT_CANCELLED) task.cancel(true)
            }

            fun attachEndpoint(endpointId: String): Boolean {
                if (state.get() != ATTEMPT_PENDING || closed.get()) return false
                endpoint = endpointId
                pendingOutbound[endpointId] = this
                if (state.get() != ATTEMPT_PENDING || closed.get()) {
                    pendingOutbound.remove(endpointId, this)
                    return false
                }
                return true
            }

            fun deliverPipe(value: ChunkPipe): Boolean {
                if (state.get() != ATTEMPT_PENDING) return false
                pipe = value
                pipeLatch.countDown()
                return true
            }

            fun deliverFailure() {
                pipeLatch.countDown()
            }

            fun awaitPipe(timeoutMillis: Long): ChunkPipe? {
                val arrived = try {
                    pipeLatch.await(timeoutMillis, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    failureWasTimeout = false
                    return null
                }
                if (!arrived) failureWasTimeout = true
                return pipe
            }

            fun releasePermit() {
                if (permitReleased.compareAndSet(false, true)) controlPermits.release()
            }

            fun fail(code: SessionFailureCode) {
                if (!state.compareAndSet(ATTEMPT_PENDING, ATTEMPT_COMPLETED)) return
                activeOperations.remove(this)
                endpoint?.let { pendingOutbound.remove(it, this) }
                pipe?.let { runCatching { it.close() } }
                releasePermit()
                recordFailure(code)
                postControlFailure(resultListener, code)
            }

            fun completeConnected(session: NearbyControlSession) {
                if (!state.compareAndSet(ATTEMPT_PENDING, ATTEMPT_COMPLETED)) {
                    session.close()
                    return
                }
                activeOperations.remove(this)
                if (closed.get() || !postCallback(
                        action = {
                            if (closed.get()) session.close()
                            else resultListener.onResult(ControlConnectionResult.Connected(session))
                        },
                        onFailure = { session.close() },
                    )
                ) {
                    session.close()
                }
            }

            override fun cancel() {
                // No failure callback here, exactly as on LAN: the caller that cancels an
                // attempt already knows it cancelled; a late failure would be a lie about why
                // no session arrived.
                if (!state.compareAndSet(ATTEMPT_PENDING, ATTEMPT_CANCELLED)) return
                future?.cancel(true)
                endpoint?.let {
                    pendingOutbound.remove(it, this)
                    connectionsTransport.closeEndpoint(it)
                }
                pipe?.let { runCatching { it.close() } }
                pipeLatch.countDown()
                activeOperations.remove(this)
                releasePermit()
            }
        }

        private inner class NearbyControlSession(
            initialPipe: ChunkPipe,
            negotiatedSession: NegotiatedSession,
            private val role: SecurePeerRole,
            private val onClosed: () -> Unit,
        ) : PairableControlSession, PipeTransferSurrenderingSession {
            private val closedSession = AtomicBoolean(false)

            /**
             * True once the transfer engine owns the pump. Guarded by this session's lock
             * together with [close], mirroring the LAN session: whichever runs second sees the
             * other's outcome.
             */
            @Volatile
            private var transferSurrendered = false
            private val pairingStarted = AtomicBoolean(false)
            private val activePairing = AtomicReference<NearbySecureSessionOperation?>(null)

            @Volatile
            private var activePipe: ChunkPipe = initialPipe

            @Volatile
            private var secureControlChannel: SecurePipeControlChannel? = null

            @Volatile
            private var secureExpiresAtElapsedMillis: Long? = null

            @Volatile
            private var negotiatedValue: NegotiatedSession = negotiatedSession

            private val enteredCodePairing = EnteredCodePairingSlot(
                sessionId = negotiatedValue.attemptId,
                localRole = role,
                clock = clock,
                gate = pairingStarted,
                isSessionClosed = { closed.get() || closedSession.get() },
            )

            override val negotiated: NegotiatedSession
                get() = negotiatedValue

            override fun beginSecurePairing(listener: SecurePairingListener): SecureSessionOperation {
                if (closed.get() || closedSession.get()) {
                    postSecurePairingFailure(listener, SessionFailureCode.OPERATION_CANCELLED)
                    return NoopSecureSessionOperation
                }
                val adapter = LanPairingPrompterAdapter(pairingPrompter)
                val internalPrompter: EnteredCodePairingPrompter =
                    if (pairingPrompter === LanPairingPrompter.None) {
                        NoInteractionSurfacePrompter
                    } else {
                        adapter
                    }
                val bridge = enteredCodePairing.open(internalPrompter)
                    ?: run {
                        postSecurePairingFailure(listener, SessionFailureCode.SECURE_SESSION_ALREADY_STARTED)
                        return NoopSecureSessionOperation
                    }
                adapter.bind(bridge)
                val operation = NearbySecureSessionOperation(listener, bridge)
                activePairing.set(operation)
                if (closed.get() || closedSession.get()) {
                    operation.cancel()
                    return operation
                }
                operation.start()
                return operation
            }

            fun expireSecureSessionIfNeeded(nowElapsedMillis: Long) {
                val expiresAt = secureExpiresAtElapsedMillis ?: return
                if (nowElapsedMillis >= expiresAt) close()
            }

            /**
             * Installs the claimed control channel, or refuses. The parameter is the channel a
             * single-use authority handed out, exactly as on LAN: there is no way to call this
             * with materials a caller assembled itself.
             */
            @Synchronized
            private fun installSecureSession(
                owner: NearbySecureSessionOperation,
                claimed: AuthenticatedControlAuthority.AuthenticatedControlChannel,
                pump: app.morsecode.transport.lan.security.EngineBytePump,
            ): Boolean {
                if (closed.get() || closedSession.get() || activePairing.get() !== owner || owner.isCancelled()) {
                    return false
                }
                secureExpiresAtElapsedMillis = claimed.expiresAtElapsedMillis
                negotiatedValue = claimed.controlSession
                secureControlChannel = SecurePipeControlChannel(
                    pump = pump,
                    recordLayer = claimed.recordLayer,
                    role = role,
                    clock = clock,
                    expiresAtElapsedMillis = claimed.expiresAtElapsedMillis,
                    payloadKeys = claimed.payload,
                    onTerminal = { close() },
                )
                return true
            }

            override fun sendSecureControlRecord(
                type: SecureRecordType,
                payload: ByteArray,
            ): SecureControlSendResult {
                if (closed.get() || closedSession.get()) {
                    return SecureControlSendResult.Refused(SessionFailure(SessionFailureCode.OPERATION_CANCELLED))
                }
                val channel = secureControlChannel
                    ?: return SecureControlSendResult.Refused(SessionFailure(SessionFailureCode.SECURE_SESSION_REQUIRED))
                return channel.send(type, payload)
            }

            override fun receiveSecureControlRecord(): SecureControlReceiveResult {
                if (closed.get() || closedSession.get()) {
                    return SecureControlReceiveResult.Refused(SessionFailure(SessionFailureCode.OPERATION_CANCELLED))
                }
                val channel = secureControlChannel
                    ?: return SecureControlReceiveResult.Refused(SessionFailure(SessionFailureCode.SECURE_SESSION_REQUIRED))
                return channel.receive()
            }

            /**
             * Hands the installed secure channel to the pipe transfer engine, once. Synchronized
             * with [close] on this session, mirroring the LAN surrender's ownership rules.
             */
            @Synchronized
            override fun surrenderPipeTransferInputs(): SecurePipeControlChannel.SurrenderedPipeTransferInputs? {
                if (closedSession.get() || transferSurrendered) return null
                val channel = secureControlChannel ?: return null
                val inputs = channel.surrenderForTransfer(negotiatedValue) ?: return null
                transferSurrendered = true
                secureControlChannel = null
                secureExpiresAtElapsedMillis = null
                return inputs
            }

            private fun postSecurePairingFailure(
                listener: SecurePairingListener,
                code: SessionFailureCode,
            ) {
                postCallback(
                    action = { listener.onCompleted(SecurePairingResult.Failed(SessionFailure(code))) },
                    onFailure = {},
                )
            }

            @Synchronized
            override fun close() {
                if (!closedSession.compareAndSet(false, true)) return
                enteredCodePairing.closeOnce()
                activePairing.get()?.cancel()
                if (!transferSurrendered) {
                    secureControlChannel?.close()
                    runCatching { activePipe.close() }
                }
                secureControlChannel = null
                secureExpiresAtElapsedMillis = null
                onClosed()
            }

            override fun toString(): String = "NearbyControlSession([redacted])"

            private inner class NearbySecureSessionOperation(
                private val listener: SecurePairingListener,
                private val bridge: EnteredCodePairingInteraction,
            ) : SecureSessionOperation {
                private val cancelled = AtomicBoolean(false)
                private val completed = AtomicBoolean(false)

                @Volatile
                private var task: FutureTask<Unit>? = null

                @Volatile
                private var coordinator: PipeSecurePairingCoordinator? = null

                fun isCancelled(): Boolean = cancelled.get() || closedSession.get() || closed.get()

                fun start() {
                    val work = FutureTask<Unit>({
                        runPairing()
                        Unit
                    })
                    task = work
                    if (isCancelled()) {
                        work.cancel(true)
                        cancel()
                        return
                    }
                    try {
                        requireNotNull(controlExecutor).execute(work)
                    } catch (_: RejectedExecutionException) {
                        completeFailure(SessionFailureCode.OPERATION_QUEUE_FULL)
                    } catch (_: RuntimeException) {
                        completeFailure(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
                    }
                }

                /**
                 * Always stale, for the same reason as the LAN operation: a decision travels
                 * through the bridge's challenge, which only the prompt that issued it can answer.
                 */
                override fun decide(
                    handle: SecureApprovalHandle,
                    decision: SecureApprovalDecision,
                ): SecureApprovalResult = SecureApprovalResult.Stale

                override fun cancel() {
                    if (completed.get() || !cancelled.compareAndSet(false, true)) return
                    coordinator?.cancel()
                    task?.cancel(true)
                    this@NearbyControlSession.close()
                    finish(
                        SecurePairingResult.Failed(SessionFailure(SessionFailureCode.OPERATION_CANCELLED)),
                        closeSession = false,
                    )
                }

                private fun runPairing() {
                    try {
                        if (isCancelled()) {
                            completeFailure(SessionFailureCode.OPERATION_CANCELLED)
                            return
                        }
                        val pairingCoordinator = PipeSecurePairingCoordinator(
                            pipe = activePipe,
                            controlSession = negotiatedValue,
                            role = role,
                            clock = clock,
                            random = SecureRandom(),
                            interaction = bridge,
                            attemptLimiter = admissionScope,
                            peerIdentityKey = negotiatedValue.remoteProfile.peerInstanceId.value,
                            // An endpoint id is never an identity or a rate-limit key: Nearby
                            // admissions key on the peer instance id alone.
                            sourceKey = NEARBY_PAIRING_SOURCE_KEY,
                        )
                        coordinator = pairingCoordinator
                        if (isCancelled()) {
                            pairingCoordinator.cancel()
                            completeFailure(SessionFailureCode.OPERATION_CANCELLED)
                            return
                        }
                        val pairingResult = pairingCoordinator.run()
                        coordinator = null
                        when (pairingResult) {
                            is PipeSecurePairingRunResult.Failed -> finish(pairingResult.result)
                            is PipeSecurePairingRunResult.Authenticated -> {
                                val authority = pairingResult.authority
                                // Exactly one claim, as on LAN: a session that cannot install
                                // spends the authority rather than leaking keyed material.
                                val claimed = authority.claim()
                                if (claimed == null) {
                                    authority.close()
                                    pairingResult.session.pump.closeTransport()
                                    runCatching { activePipe.close() }
                                    completeFailure(SessionFailureCode.INTERNAL_TRANSPORT_FAILURE)
                                    return
                                }
                                if (isCancelled() || !installSecureSession(
                                        owner = this,
                                        claimed = claimed,
                                        pump = pairingResult.session.pump,
                                    )
                                ) {
                                    runCatching { claimed.payload?.close() }
                                    authority.close()
                                    pairingResult.session.pump.closeTransport()
                                    runCatching { activePipe.close() }
                                    completeFailure(SessionFailureCode.OPERATION_CANCELLED)
                                } else {
                                    finish(
                                        SecurePairingResult.Authenticated,
                                        closeSession = false,
                                    )
                                }
                            }
                        }
                    } catch (_: Exception) {
                        completeFailure(SessionFailureCode.SECURE_SESSION_HANDSHAKE_FAILED)
                    }
                }

                private fun completeFailure(code: SessionFailureCode) =
                    finish(SecurePairingResult.Failed(SessionFailure(code)))

                private fun finish(
                    result: SecurePairingResult,
                    closeSession: Boolean = result is SecurePairingResult.Failed,
                ) {
                    if (!completed.compareAndSet(false, true)) return
                    activePairing.compareAndSet(this, null)
                    if (closeSession) this@NearbyControlSession.close()
                    val delivered = postCallback(
                        action = { listener.onCompleted(result) },
                        onFailure = { this@NearbyControlSession.close() },
                    )
                    if (!delivered && result is SecurePairingResult.Authenticated) {
                        this@NearbyControlSession.close()
                    }
                }
            }
        }

        /**
         * The inert prompter: shows nothing, answers nothing. Identical in behaviour to the LAN
         * provider's no-surface default — a code nobody can read stays outstanding until the
         * bridge deadline, and there is no automatic approval anywhere in this path.
         */
        private object NoInteractionSurfacePrompter : EnteredCodePairingPrompter {
            override fun onGeneratedCode(challenge: EnteredCodeChallenge, code: EnteredPairingCode) = Unit

            override fun onEnteredCodeRequired(challenge: EnteredCodeChallenge, attemptOrdinal: Int) = Unit

            override fun onIntendedPeerApprovalRequired(
                challenge: EnteredCodeChallenge,
                context: IntendedPeerContext,
            ) = Unit

            override fun onPairingClosed() = Unit
        }

        private object NoopSecureSessionOperation : SecureSessionOperation {
            override fun cancel() = Unit
            override fun decide(handle: SecureApprovalHandle, decision: SecureApprovalDecision): SecureApprovalResult =
                SecureApprovalResult.Stale
        }

        private object NoopOperation : CancellableOperation {
            override fun cancel() = Unit
        }

        private class HandshakeProtocolException(val failureCode: SessionFailureCode) : IOException()

        private companion object {
            const val MAX_DISCOVERY_LEASE_MILLIS: Long = 5 * 60 * 1_000L
            const val MAX_CONTROL_SESSIONS: Int = 4
            const val MAX_PENDING_CONTROL_TASKS: Int = 4
            const val MAX_CALLBACK_QUEUE: Int = 32
            const val CONTROL_TIMEOUT_MILLIS: Int = 5_000
            const val WATCHDOG_POLL_MILLIS: Long = 1_000L
            const val ATTEMPT_PENDING: Int = 0
            const val ATTEMPT_COMPLETED: Int = 1
            const val ATTEMPT_CANCELLED: Int = 2

            /** Pairing admissions key on peer instance id only; the source bucket is constant. */
            const val NEARBY_PAIRING_SOURCE_KEY: String = "nearby"
        }
    }
}

/**
 * Byte-exact reader over a [ChunkPipe] for the plain handshake: accumulates chunk bytes (bounded
 * by the handshake frame cap) behind a small surplus buffer, so a chunk carrying more than the
 * current field is consumed field-by-field without loss. Bytes beyond the handshake frame itself
 * are the peer's protocol violation and are discarded with the chunk — the next legitimate bytes
 * arrive as new chunks through the TLS pump, never as a continuation of this plaintext.
 *
 * Deadlines are total per read operation, computed from the injected monotonic clock; expiry
 * escapes as [PipeIoTimeoutException], end-of-stream as [EOFException], and a dead pipe as
 * [IOException] — the same three shapes the socket reader produced for the LAN path.
 */
private class PipeByteReader(
    private val pipe: ChunkPipe,
    private val clock: MonotonicClock,
) {
    private var surplus: ByteArray = ByteArray(0)
    private var surplusOffset: Int = 0

    fun readFully(destination: ByteArray, offset: Int, length: Int, timeoutMillis: Long = CONTROL_READ_TIMEOUT_MILLIS) {
        val deadlineAt = saturatingAdd(clock.nowMillis(), timeoutMillis)
        var position = offset
        val end = offset + length
        while (position < end) {
            val buffered = surplus.size - surplusOffset
            if (buffered > 0) {
                val count = minOf(end - position, buffered)
                surplus.copyInto(destination, position, surplusOffset, surplusOffset + count)
                surplusOffset += count
                position += count
                if (surplusOffset == surplus.size) {
                    surplus = ByteArray(0)
                    surplusOffset = 0
                }
                continue
            }
            val remaining = deadlineAt - clock.nowMillis()
            if (remaining <= 0L) throw PipeIoTimeoutException()
            when (val read = pipe.pollChunk(remaining)) {
                is ChunkRead.Chunk -> {
                    if (read.bytes.isEmpty()) continue
                    surplus = read.bytes
                    surplusOffset = 0
                }
                ChunkRead.EndOfStream -> throw EOFException()
                ChunkRead.TimedOut -> throw PipeIoTimeoutException()
                ChunkRead.Invalid -> throw IOException("pipe transport refused")
            }
        }
    }

    private fun saturatingAdd(value: Long, duration: Long): Long =
        if (value > Long.MAX_VALUE - duration) Long.MAX_VALUE else value + duration

    private companion object {
        const val CONTROL_READ_TIMEOUT_MILLIS: Long = 5_000L
    }
}

/** Handshake frames are tiny (the codec caps them at 512 bytes); the pipe bound stays generous. */
private const val MAX_HANDSHAKE_FRAME_BYTES: Int = SessionHandshakeCodec.MAX_FRAME_SIZE_BYTES

/**
 * A Nearby control session that can hand its authenticated wire to the pipe transfer engine.
 *
 * Mirror of the LAN session's surrender seam: implemented only by this provider's own sessions.
 * The surrender is the single production activation path for Nearby payload transfer — pairing
 * installs a control-only channel, and exactly one surrender moves the pump, the control record
 * layer and the claimed payload layer into the engine. Substitutability is refused by type: a
 * LAN surrender cannot satisfy this interface and vice versa.
 */
internal interface PipeTransferSurrenderingSession {
    /** The surrendered wire inputs, or null when unpaired, closed, or already surrendered. */
    fun surrenderPipeTransferInputs(): SecurePipeControlChannel.SurrenderedPipeTransferInputs?
}
