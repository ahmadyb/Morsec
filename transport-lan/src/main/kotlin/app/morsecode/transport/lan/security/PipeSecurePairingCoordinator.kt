/*
 * Milestone 10 — the live Nearby Part B pairing: TLS over the pipe, MPS2, MST2, then the same
 * entered-code path, then the same authority. This is [SecureLanPairingCoordinator]'s sibling for
 * the Nearby transport: admission first, TLS second (over the engine pump, not a socket), the
 * pairing offers inside that TLS, and everything after the offers delegated to the same
 * [PakeSessionCoordinator] over a [PipePairingChannel].
 *
 * What is deliberately identical to the LAN coordinator: the limiter discipline (one outcome, one
 * policy, charged before any cryptographic work), the offer fields and their validation against
 * the already-negotiated control session, the required-suite selection, the transcript build, the
 * lifetime and cancellation re-checks before authority leaves this frame, and the sensitive-data
 * hygiene in the finally block. The one offer difference is the transport the peer profiles were
 * negotiated over: LAN offers bind `TransportKind.LAN`; this coordinator binds
 * `TransportKind.NEARBY`, and a LAN offer presented here (or the reverse) fails validation against
 * the negotiated profiles rather than being quietly accepted.
 *
 * What is pipe-shaped instead of socket-shaped: the handshake is driven by the pump under the
 * same total deadline; the hello exchange reads and writes plaintext through the pump under its
 * own total deadline; cancellation closes the pipe, which is what unblocks a poll; and failure
 * closes the pump's transport instead of a socket. No timer is armed anywhere: every blocking
 * call in this path already takes a budget.
 *
 * STATUS
 *   Experimental, project-defined, not independently cryptographically reviewed. See
 *   doc/security/owner-risk-waiver-2026-10-19.md.
 */

package app.morsecode.transport.lan.security

import app.morsecode.core.model.TransportKind
import app.morsecode.core.transfer.identity.SessionId
import app.morsecode.core.transfer.session.EncryptionCapability
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.core.transfer.session.NegotiatedSession
import app.morsecode.core.transfer.session.PAIRING_V2_HEADER_BYTES
import app.morsecode.core.transfer.session.PairingAuthenticationCapability
import app.morsecode.core.transfer.session.PairingAuthenticationPolicy
import app.morsecode.core.transfer.session.PairingHelloV2Result
import app.morsecode.core.transfer.session.PairingOfferV2
import app.morsecode.core.transfer.session.PairingSelectionResult
import app.morsecode.core.transfer.session.PairingV2HeaderResult
import app.morsecode.core.transfer.session.PairingWireV2Reject
import app.morsecode.core.transfer.session.SecureEntropy
import app.morsecode.core.transfer.session.SecurePairingHelloV2Codec
import app.morsecode.core.transfer.session.SecurePairingResult
import app.morsecode.core.transfer.session.SecurePairingTranscriptV2
import app.morsecode.core.transfer.session.SecurePeerRole
import app.morsecode.core.transfer.session.SecureSessionLimits
import app.morsecode.core.transfer.session.SessionFailure
import app.morsecode.core.transfer.session.SessionFailureCode
import app.morsecode.transport.lan.security.pairing.EnteredCodePairingInteraction
import app.morsecode.transport.lan.security.pairing.PairingExchangeBudgets
import app.morsecode.transport.lan.security.pairing.PakeRefusalClass
import app.morsecode.transport.lan.security.pairing.PakeSessionCoordinator
import app.morsecode.transport.lan.security.pairing.PakeSessionOutcome
import app.morsecode.transport.lan.security.pairing.PipePairingChannel
import app.morsecode.transport.lan.security.pairing.RecordBudgets
import app.morsecode.transport.nearby.pipe.ChunkPipe
import java.io.EOFException
import java.security.SecureRandom

/**
 * The pipe pairing's outcome. [Authenticated] carries the established engine session (whose pump
 * is the live transport) and the authority — the same two facts the LAN result carries, over the
 * pipe instead of a socket. There is deliberately no way to obtain the authority from this type
 * except by completing the run.
 */
internal sealed interface PipeSecurePairingRunResult {
    class Authenticated(
        val session: EstablishedEngineTlsSession,
        val authority: AuthenticatedControlAuthority,
    ) : PipeSecurePairingRunResult

    class Failed(val result: SecurePairingResult.Failed) : PipeSecurePairingRunResult
}

/** Executes only after a caller explicitly upgrades an existing selected-peer Part A session. */
internal class PipeSecurePairingCoordinator(
    private val pipe: ChunkPipe,
    private val controlSession: NegotiatedSession,
    private val role: SecurePeerRole,
    private val clock: MonotonicClock,
    private val random: SecureRandom,
    /** The human interaction, identical in contract to the LAN coordinator's. */
    private val interaction: EnteredCodePairingInteraction,
    /** The discovery lease's admission scope, when this pairing runs under a lease. */
    private val attemptLimiter: PairingAdmissionScope? = null,
    private val peerIdentityKey: String = controlSession.remoteProfile.peerInstanceId.value,
    private val sourceKey: String = UNKNOWN_SOURCE,
    private val cryptoFactory: PairingCryptoFactory = ConscryptPairingCryptoFactory(random),
    private val exchangeBudgets: PairingExchangeBudgets = PairingExchangeBudgets.DEFAULT,
    private val recordBudgets: RecordBudgets = RecordBudgets.DEFAULT,
) {
    @Volatile
    private var engineSession: EstablishedEngineTlsSession? = null

    @Volatile
    private var keptSession: Boolean = false
    private var lastObservedNowElapsedMillis: Long = -1L

    fun run(): PipeSecurePairingRunResult {
        val pairStartedAt = safeNow() ?: run {
            runCatching { pipe.close() }
            return failed(SessionFailureCode.SECURE_SESSION_HANDSHAKE_FAILED)
        }
        val limiter = attemptLimiter
        var handle: AdmissionHandle? = null
        if (limiter != null) {
            when (val admission = limiter.tryStart(peerIdentityKey, sourceKey)) {
                is AdmissionDecision.Granted -> handle = admission.handle
                is AdmissionDecision.Refused -> {
                    if (admission.reason == PairingAdmission.RefusalReason.IDENTITY_START_BUDGET_EXHAUSTED ||
                        admission.reason == PairingAdmission.RefusalReason.PAIR_START_BUDGET_EXHAUSTED
                    ) {
                        limiter.invalidateIdentity(peerIdentityKey)
                    }
                    runCatching { pipe.close() }
                    return failed(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED)
                }
            }
        }
        var authenticated = false
        var localOffer: PairingOfferV2? = null
        var remoteOffer: PairingOfferV2? = null
        var transcriptBytes: ByteArray? = null
        var transcriptDigest: ByteArray? = null
        try {
            if (interaction.isCancelled()) return failed(SessionFailureCode.OPERATION_CANCELLED)
            // The pump bounds the whole handshake by the total deadline itself; there is no
            // socket timeout to set and no timer to arm, because every pipe poll already carries
            // the remaining budget.
            val established = PipeSecureSessionEngine(random, cryptoFactory).establish(
                pipe,
                initiator = role == SecurePeerRole.INITIATOR,
                clock = clock,
            )
            engineSession = established
            if (interaction.isCancelled()) return failed(SessionFailureCode.OPERATION_CANCELLED)

            val secureId = if (role == SecurePeerRole.INITIATOR) randomSessionId() else null
            val localNonce = randomBytes(SecureSessionLimits.NONCE_BYTES)
            val localFingerprint = established.localFingerprintBytes()
            val helloDeadline = saturatingAdd(
                safeNow() ?: return failed(SessionFailureCode.SECURE_SESSION_HANDSHAKE_FAILED),
                SecureSessionLimits.PAIRING_HELLO_DEADLINE_MILLIS,
            )
            try {
                if (role == SecurePeerRole.INITIATOR) {
                    val id = requireNotNull(secureId)
                    localOffer = createOffer(id, localNonce, localFingerprint, established)
                    writeOffer(requireNotNull(localOffer), helloDeadline)
                    remoteOffer = readOffer(helloDeadline)
                } else {
                    remoteOffer = readOffer(helloDeadline)
                    validateRemoteOffer(requireNotNull(remoteOffer), null, established.peerFingerprintBytes())
                    localOffer = createOffer(
                        secureSessionId = requireNotNull(remoteOffer).secureSessionId,
                        nonce = localNonce,
                        certificateFingerprint = localFingerprint,
                        established = established,
                    )
                    writeOffer(requireNotNull(localOffer), helloDeadline)
                }
            } finally {
                localNonce.fill(0)
                localFingerprint.fill(0)
            }

            val remote = requireNotNull(remoteOffer)
            val local = requireNotNull(localOffer)
            if (role == SecurePeerRole.INITIATOR) {
                validateRemoteOffer(remote, secureId, established.peerFingerprintBytes())
            }
            val localPresentedFingerprint = local.certificateFingerprintBytes()
            val actualLocalFingerprint = established.localFingerprintBytes()
            val localFingerprintMatches = try {
                localPresentedFingerprint.contentEquals(actualLocalFingerprint)
            } finally {
                localPresentedFingerprint.fill(0)
                actualLocalFingerprint.fill(0)
            }
            if (!localFingerprintMatches) return failed(SessionFailureCode.SECURE_SESSION_TRANSCRIPT_INVALID)

            val initiatorOffer = if (role == SecurePeerRole.INITIATOR) local else remote
            val responderOffer = if (role == SecurePeerRole.RESPONDER) local else remote
            val selection = when (
                val result = PairingAuthenticationPolicy.selectRequired(initiatorOffer, responderOffer)
            ) {
                is PairingSelectionResult.Selected -> result.selection
                is PairingSelectionResult.Rejected ->
                    return failed(SessionFailureCode.SECURE_SESSION_TRANSCRIPT_INVALID)
            }
            val built = SecurePairingTranscriptV2.build(initiatorOffer, responderOffer, selection)
                ?: return failed(SessionFailureCode.SECURE_SESSION_TRANSCRIPT_INVALID)
            transcriptBytes = built.first
            val canonicalDigest = built.second.copyOf()
            transcriptDigest = canonicalDigest

            val outcome = PakeSessionCoordinator(
                channel = PipePairingChannel(established, clock, role),
                controlSession = controlSession,
                role = role,
                clock = clock,
                entropy = SecureEntropy { destination -> random.nextBytes(destination) },
                random = random,
                interaction = interaction,
                initiatorOffer = initiatorOffer,
                responderOffer = responderOffer,
                transcriptDigest = canonicalDigest,
                recordBudgets = recordBudgets,
                exchangeBudgets = exchangeBudgets,
            ).run()
            if (outcome is PakeSessionOutcome.Refused) {
                return failedWith(outcome.reason, outcome.classification)
            }
            val authenticatedOutcome = outcome as PakeSessionOutcome.Authenticated
            val now = safeNow()
            val expiresAt = saturatingAdd(pairStartedAt, SecureSessionLimits.MAX_SESSION_LIFETIME_MILLIS)
            if (now == null || now >= expiresAt) {
                authenticatedOutcome.authority.close()
                return failed(SessionFailureCode.SECURE_SESSION_LIMIT_REACHED)
            }
            if (interaction.isCancelled()) {
                authenticatedOutcome.authority.close()
                return failed(SessionFailureCode.OPERATION_CANCELLED)
            }
            keptSession = true
            authenticated = true
            return PipeSecurePairingRunResult.Authenticated(
                session = established,
                authority = authenticatedOutcome.authority,
            )
        } catch (_: LegacySecurityFormatException) {
            return failed(SessionFailureCode.PROTOCOL_VERSION_UNSUPPORTED)
        } catch (_: PipeIoTimeoutException) {
            return failed(SessionFailureCode.SECURE_SESSION_HANDSHAKE_FAILED)
        } catch (_: PipeTransportException) {
            return failed(SessionFailureCode.SECURE_SESSION_HANDSHAKE_FAILED)
        } catch (_: SecureSessionCryptoException) {
            return failed(SessionFailureCode.SECURE_SESSION_HANDSHAKE_FAILED)
        } catch (_: EOFException) {
            return failed(SessionFailureCode.SECURE_SESSION_HANDSHAKE_FAILED)
        } catch (_: Exception) {
            return failed(SessionFailureCode.SECURE_SESSION_HANDSHAKE_FAILED)
        } finally {
            val granted = handle
            if (granted != null) {
                granted.complete(
                    if (authenticated) PairingAttemptOutcome.AUTHENTICATED else attemptOutcome,
                )
            }
            localOffer?.clearSensitive()
            remoteOffer?.clearSensitive()
            transcriptBytes?.fill(0)
            transcriptDigest?.fill(0)
            val completedSession = engineSession
            completedSession?.clearFingerprints()
            if (!keptSession) {
                runCatching { completedSession?.pump?.closeTransport() }
                runCatching { pipe.close() }
            }
            engineSession = null
        }
    }

    fun cancel() {
        // Closing the pipe is what unblocks a poll in the pump or the exchange; the bridge also
        // resolves its own pending prompt, so the exchange returns rather than sitting in an
        // await for the rest of its budget. Mirrors the LAN coordinator's socket close.
        runCatching { engineSession?.pump?.closeTransport() }
        runCatching { pipe.close() }
    }

    private fun createOffer(
        secureSessionId: SessionId,
        nonce: ByteArray,
        certificateFingerprint: ByteArray,
        established: EstablishedEngineTlsSession,
    ): PairingOfferV2 {
        val localProfile = controlSession.localProfile
        return try {
            PairingOfferV2(
                secureSessionId = secureSessionId,
                controlSessionId = controlSession.attemptId,
                role = role,
                localPeerInstanceId = localProfile.peerInstanceId,
                remotePeerInstanceId = controlSession.remoteProfile.peerInstanceId,
                protocolMinimumVersion = localProfile.protocolRange.minimum,
                protocolMaximumVersion = localProfile.protocolRange.maximum,
                nonce = nonce,
                certificateFingerprint = certificateFingerprint,
                transport = TransportKind.NEARBY,
                securitySuiteWireId = SECURITY_SUITE_PART_B,
                tlsProtocol = established.protocol,
                tlsCipherSuite = established.cipherSuite,
                maxRecordPlaintextBytes = SecureSessionLimits.MAX_RECORD_PLAINTEXT_BYTES.toLong(),
                maxRecordsPerDirection = SecureSessionLimits.MAX_RECORDS_PER_DIRECTION,
                maxBytesPerDirection = SecureSessionLimits.MAX_BYTES_PER_DIRECTION,
                sessionLifetimeMillis = SecureSessionLimits.MAX_SESSION_LIFETIME_MILLIS,
                offeredFeaturesMask = FEATURES_CONTROL_AND_SECURE,
                offeredMaxChunkSizeBytes = 0L,
                offeredResumeSupported = false,
                offeredEncryption = EncryptionCapability.TLS_1_3,
                offeredAuthentication = PairingAuthenticationCapability.JPAKE_MODP3072_ENTERED_CODE_V1,
                appVersion = localProfile.appVersion,
                extensions = emptyList(),
            )
        } finally {
            nonce.fill(0)
            certificateFingerprint.fill(0)
        }
    }

    private fun validateRemoteOffer(
        offer: PairingOfferV2,
        expectedSecureSessionId: SessionId?,
        peerCertificateFingerprint: ByteArray,
    ) {
        val expectedLocal = controlSession.localProfile.peerInstanceId
        val expectedRemote = controlSession.remoteProfile.peerInstanceId
        val presentedFingerprint = offer.certificateFingerprintBytes()
        try {
            if (offer.role != role.opposite ||
                offer.controlSessionId != controlSession.attemptId ||
                offer.localPeerInstanceId != expectedRemote ||
                offer.remotePeerInstanceId != expectedLocal ||
                offer.appVersion != controlSession.remoteProfile.appVersion ||
                offer.protocolMinimumVersion != controlSession.remoteProfile.protocolRange.minimum ||
                offer.protocolMaximumVersion != controlSession.remoteProfile.protocolRange.maximum ||
                (expectedSecureSessionId != null && offer.secureSessionId != expectedSecureSessionId) ||
                !presentedFingerprint.contentEquals(peerCertificateFingerprint)
            ) throw SecureSessionCryptoException()
        } finally {
            presentedFingerprint.fill(0)
            peerCertificateFingerprint.fill(0)
        }
    }

    private fun writeOffer(offer: PairingOfferV2, deadlineElapsedMillis: Long) {
        val frame = cryptoFactory.encodePairingHello(offer)
        try {
            val remaining = deadlineElapsedMillis - (safeNow() ?: throw PipeIoTimeoutException())
            if (remaining <= 0L) throw PipeIoTimeoutException()
            val session = requireNotNull(engineSession)
            if (!session.pump.writePlaintext(frame, 0, frame.size, remaining)) {
                throw PipeTransportException()
            }
        } finally {
            frame.fill(0)
        }
    }

    private fun readOffer(deadlineElapsedMillis: Long): PairingOfferV2 {
        val headerBytes = ByteArray(PAIRING_V2_HEADER_BYTES)
        var frame: ByteArray? = null
        try {
            readExact(headerBytes, 0, headerBytes.size, deadlineElapsedMillis)
            val length = when (val result = SecurePairingHelloV2Codec.decodeHeader(headerBytes)) {
                is PairingV2HeaderResult.Valid -> result.payloadLength
                is PairingV2HeaderResult.Rejected -> throw SecureSessionCryptoException()
            }
            frame = ByteArray(length)
            readExact(requireNotNull(frame), 0, length, deadlineElapsedMillis)
            return when (val result = SecurePairingHelloV2Codec.decode(requireNotNull(frame))) {
                is PairingHelloV2Result.Success -> result.offer
                is PairingHelloV2Result.Rejected ->
                    if (result.reason == PairingWireV2Reject.LEGACY_MPS1_UNSUPPORTED) {
                        throw LegacySecurityFormatException()
                    } else {
                        throw SecureSessionCryptoException()
                    }
            }
        } finally {
            headerBytes.fill(0)
            frame?.fill(0)
        }
    }

    /**
     * Reads exactly [length] plaintext bytes under the hello deadline. Expiry escapes as
     * [PipeIoTimeoutException] and end-of-stream as [EOFException], mirroring the socket read's
     * SocketTimeoutException/EOFException pair, so the failure mapping above stays identical.
     */
    private fun readExact(
        destination: ByteArray,
        offset: Int,
        length: Int,
        deadlineElapsedMillis: Long,
    ) {
        var position = offset
        val end = offset + length
        val session = requireNotNull(engineSession)
        while (position < end) {
            val now = safeNow() ?: throw PipeIoTimeoutException()
            val remaining = deadlineElapsedMillis - now
            if (remaining <= 0L) throw PipeIoTimeoutException()
            val read = session.pump.readPlaintext(destination, position, end - position, remaining)
            if (read < 0) throw EOFException()
            if (read > 0) position += read
        }
    }

    private fun randomSessionId(): SessionId {
        val bytes = randomBytes(16)
        val alphabet = "0123456789abcdef"
        val chars = CharArray(32)
        for (index in bytes.indices) {
            val value = bytes[index].toInt() and 0xFF
            chars[index * 2] = alphabet[value ushr 4]
            chars[index * 2 + 1] = alphabet[value and 0x0F]
        }
        bytes.fill(0)
        return SessionId(String(chars))
    }

    private fun randomBytes(length: Int): ByteArray {
        val bytes = ByteArray(length)
        return try {
            random.nextBytes(bytes)
            bytes
        } catch (failure: Throwable) {
            bytes.fill(0)
            throw failure
        }
    }

    private fun safeNow(): Long? {
        val now = try {
            clock.nowMillis()
        } catch (_: RuntimeException) {
            return null
        }
        if (now < 0L || (lastObservedNowElapsedMillis >= 0L && now < lastObservedNowElapsedMillis)) {
            return null
        }
        lastObservedNowElapsedMillis = now
        return now
    }

    /** Written only from the thread running [run]; read in the same thread's finally. */
    private var attemptOutcome: PairingAttemptOutcome = PairingAttemptOutcome.AUTHENTICATION_MISMATCH

    private fun failed(code: SessionFailureCode): PipeSecurePairingRunResult.Failed =
        failedWith(code, pairingOutcomeFor(code))

    private fun failedWith(
        code: SessionFailureCode,
        outcome: PairingAttemptOutcome,
    ): PipeSecurePairingRunResult.Failed {
        attemptOutcome = outcome
        return PipeSecurePairingRunResult.Failed(SecurePairingResult.Failed(SessionFailure(code)))
    }

    private fun failedWith(
        code: SessionFailureCode,
        classification: PakeRefusalClass,
    ): PipeSecurePairingRunResult.Failed = failedWith(code, attemptOutcomeFor(classification))

    private fun attemptOutcomeFor(classification: PakeRefusalClass): PairingAttemptOutcome =
        when (classification) {
            PakeRefusalClass.ATTEMPTS_EXHAUSTED -> PairingAttemptOutcome.ATTEMPT_EXHAUSTED
            PakeRefusalClass.AUTHENTICATION_FAILURE -> PairingAttemptOutcome.AUTHENTICATION_MISMATCH
            PakeRefusalClass.KEY_CONFIRMATION_FAILURE -> PairingAttemptOutcome.KEY_CONFIRMATION_FAILURE
            PakeRefusalClass.TRANSCRIPT_MISMATCH -> PairingAttemptOutcome.TRANSCRIPT_MISMATCH
            PakeRefusalClass.USER_REJECTION -> PairingAttemptOutcome.USER_REJECTION
            PakeRefusalClass.PEER_REJECTION -> PairingAttemptOutcome.PEER_REJECTION
            PakeRefusalClass.LOCAL_CANCELLATION -> PairingAttemptOutcome.LOCAL_CANCELLATION
            PakeRefusalClass.LOCAL_EXPIRY -> PairingAttemptOutcome.APPROVAL_EXPIRED
            PakeRefusalClass.PEER_UNRESPONSIVE -> PairingAttemptOutcome.HANDSHAKE_TIMEOUT
            PakeRefusalClass.PEER_DISCONNECTED -> PairingAttemptOutcome.PEER_DISCONNECT
            PakeRefusalClass.LOCAL_FAILURE -> PairingAttemptOutcome.LOCAL_FAILURE
        }

    private fun saturatingAdd(value: Long, duration: Long): Long =
        if (value > Long.MAX_VALUE - duration) Long.MAX_VALUE else value + duration

    private companion object {
        const val UNKNOWN_SOURCE: String = "unknown-source"
    }
}

/**
 * Security suite this milestone implements. Must match the LAN coordinator's identically named
 * constant (they are file-private there): both transports offer suite 1, and the transcript binds
 * the value, so a drift here would make Nearby offers refuse against LAN ones at validation.
 */
private const val SECURITY_SUITE_PART_B: Int = 1

/** Control plus secure-session features. No payload feature bit is offered. */
private const val FEATURES_CONTROL_AND_SECURE: Int = (1 shl 0) or (1 shl 3)
