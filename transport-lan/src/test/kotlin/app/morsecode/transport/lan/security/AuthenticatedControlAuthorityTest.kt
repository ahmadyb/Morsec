package app.morsecode.transport.lan.security

import app.morsecode.core.model.TransportKind
import app.morsecode.core.transfer.identity.SessionId
import app.morsecode.core.transfer.session.EncryptionCapability
import app.morsecode.core.transfer.session.JpakeBinding
import app.morsecode.core.transfer.session.JpakeCurveProfile
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.core.transfer.session.NegotiatedCapabilities
import app.morsecode.core.transfer.session.NegotiatedSession
import app.morsecode.core.transfer.session.PairingAuthenticationCapability
import app.morsecode.core.transfer.session.PakeApproval
import app.morsecode.core.transfer.session.PakeApprovalDecision
import app.morsecode.core.transfer.session.PakeAttempt
import app.morsecode.core.transfer.session.PakeAttemptLedger
import app.morsecode.core.transfer.session.PayloadTransferDecision
import app.morsecode.core.transfer.session.PayloadTransferGate
import app.morsecode.core.transfer.session.PeerInstanceId
import app.morsecode.core.transfer.session.ProtocolRange
import app.morsecode.core.transfer.session.SecureApprovalDecision
import app.morsecode.core.transfer.session.SecureEntropy
import app.morsecode.core.transfer.session.SecurePeerRole
import app.morsecode.core.transfer.session.SecureRecordAead
import app.morsecode.core.transfer.session.SecureRecordLayer
import app.morsecode.core.transfer.session.SecureSessionLimits
import app.morsecode.core.transfer.session.SessionCapabilities
import app.morsecode.core.transfer.session.SessionFeature
import app.morsecode.core.transfer.session.SessionPeerProfile
import app.morsecode.core.transfer.session.SessionSecurityState
import app.morsecode.transport.lan.payload.LanPayloadExporterLabels
import app.morsecode.transport.lan.payload.LanPayloadKeySchedule
import app.morsecode.transport.lan.payload.EnginePayloadAuthority
import app.morsecode.transport.lan.security.jpake.ModpJpakeSession
import java.io.Closeable
import java.lang.reflect.Constructor
import java.lang.reflect.Modifier
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The authority boundary for authenticated control.
 *
 * The fixture is one genuinely completed MODP exchange rather than a set of booleans, because the
 * whole point of the type is that it takes objects and not claims. That makes these tests slower than
 * the surrounding suites and considerably more meaningful than a constructor-argument test.
 */
internal class AuthenticatedControlAuthorityTest {

    @Test
    fun aCompletedExchangeIssuesAOneShotAuthority() {
        val fixture = fixture()
        val authority = requireNotNull(issue(fixture)) { "the honest fixture must issue" }
        val claimed = requireNotNull(authority.claim()) { "the first claim must succeed" }
        assertEquals(fixture.recordLayer, claimed.recordLayer)
        assertNull("an authority is claimed exactly once", authority.claim())
        assertTrue(authority.isClaimed())
        authority.close()
        assertTrue(authority.isClosed())
        assertTrue(authority.toString().contains("[redacted]"))
    }

    @Test
    fun aClosedAuthorityCannotBeClaimed() {
        val fixture = fixture()
        val authority = requireNotNull(issue(fixture))
        authority.close()
        assertNull(authority.claim())
    }

    @Test
    fun anythingOtherThanTls13IsRefused() {
        val fixture = fixture()
        for (protocol in listOf("TLSv1.2", "TLSv1.1", "", "TLSv1.3-draft")) {
            assertNull(
                "a $protocol channel must not authenticate",
                issue(fixture, tlsProtocol = protocol),
            )
        }
    }

    @Test
    fun aTranscriptDigestOfTheWrongWidthIsRefused() {
        val fixture = fixture()
        assertNull(issue(fixture, transcriptDigest = ByteArray(31)))
        assertNull(issue(fixture, transcriptDigest = ByteArray(33)))
    }

    @Test
    fun bothApprovalsMustBeApprove() {
        val fixture = fixture()
        assertNull("no local decision is not approval", issue(fixture, localDecision = null))
        assertNull(
            "a local rejection must not issue authority",
            issue(fixture, localDecision = SecureApprovalDecision.REJECT),
        )
        assertNull("no remote approval is not approval", issue(fixture, remoteApproval = null))
        assertNull(
            "a remote rejection must not issue authority",
            issue(fixture, remoteApproval = fixture.peerApproval(decision = PakeApprovalDecision.REJECT)),
        )
    }

    @Test
    fun theRemoteApprovalMustNameThisExactExchange() {
        val fixture = fixture()
        assertNull(
            "an approval for another attempt must be refused",
            issue(fixture, remoteApproval = fixture.peerApproval(attempt = fixture.otherAttempt())),
        )
        assertNull(
            "an approval from another session must be refused",
            issue(
                fixture,
                remoteApproval = fixture.peerApproval(
                    secureSessionId = SessionId("ffffffffffffffffffffffffffffffff"),
                ),
            ),
        )
        assertNull(
            "an approval over another transcript must be refused",
            issue(fixture, remoteApproval = fixture.peerApproval(transcript = ByteArray(32) { 0x7F })),
        )
        assertNull(
            "a reflected approval names our own role, not the peer's",
            issue(fixture, remoteApproval = fixture.peerApproval(role = SecurePeerRole.INITIATOR)),
        )
        assertNull(
            "an approval for another control session must be refused",
            issue(fixture, remoteApproval = fixture.peerApproval(controlSessionId = "ctl-other")),
        )
    }

    @Test
    fun thePakeMustBeConfirmedForThisAttemptAndRole() {
        val fixture = fixture()
        assertNull(
            "a session belonging to another attempt proves nothing about this one",
            issue(fixture, pakeSession = fixture.unrelatedSession()),
        )
        assertNull(
            "the local role must match the session's role",
            issue(fixture, role = SecurePeerRole.RESPONDER),
        )
        assertNull(
            "a settled attempt cannot issue a second authority",
            run {
                val isolated = isolatedFixture()
                isolated.attempt.succeed()
                issue(isolated, attempt = isolated.attempt)
            },
        )
    }

    @Test
    fun anExpiredSessionIssuesNothing() {
        val fixture = fixture()
        assertNull(
            "a pairing older than the session lifetime must not issue authority",
            issue(fixture, nowElapsedMillis = NOW + SecureSessionLimits.MAX_SESSION_LIFETIME_MILLIS),
        )
        assertNull(
            "a clock that went backwards is a refusal, not a fresh lifetime",
            issue(fixture, nowElapsedMillis = NOW - 1),
        )
        assertNotNull(issue(fixture, nowElapsedMillis = NOW + 1_000L))
    }

    @Test
    fun theAuthorityHasNoPublicConstructor() {
        assertPrivateOrCompilerBridge(
            AuthenticatedControlAuthority::class.java.declaredConstructors,
            "the authority",
        )
        assertPrivateOrCompilerBridge(
            AuthenticatedControlAuthority.AuthenticatedControlChannel::class.java.declaredConstructors,
            "the claimed channel",
        )
    }

    /**
     * Pins construction to the private constructor and the compiler's access bridge.
     *
     * Kotlin reaches a `private` constructor from a companion object across class files through a
     * generated bridge, because class files without nestmates cannot `invokespecial` into another
     * class. That bridge is synthetic, carries a compiler marker parameter, and cannot be named from
     * Kotlin source -- so the only source-level way to hold either type stays [AuthenticatedControlAuthority.issue].
     * Anything else -- a public constructor, or a synthetic one without the marker -- would be a
     * caller-shaped mint and fails here.
     */
    private fun assertPrivateOrCompilerBridge(constructors: Array<Constructor<*>>, what: String) {
        assertTrue("$what must declare a constructor", constructors.isNotEmpty())
        val exposed = constructors.filterNot { Modifier.isPrivate(it.modifiers) }
        val described = exposed.joinToString { ctor ->
            "synthetic=${ctor.isSynthetic} " +
                "params=${ctor.parameterTypes.joinToString(",") { it.simpleName }}"
        }
        assertTrue("$what exposes a non-synthetic constructor: $described", exposed.all { it.isSynthetic })
        assertTrue(
            "$what exposes a synthetic constructor without the compiler marker: $described",
            exposed.all { ctor -> ctor.parameterTypes.any { it.simpleName.endsWith("ConstructorMarker") } },
        )
    }

    @Test
    fun theAuthorityConfersNoPayloadPermission() {
        val fixture = fixture()
        val authority = requireNotNull(issue(fixture))
        assertNotNull(authority.claim())
        // Authenticated control alone does not move the payload gate: the negotiated session,
        // presented without its authority token, is refused exactly as before.
        assertTrue(
            PayloadTransferGate.evaluate(fixture.controlSession) is PayloadTransferDecision.Refused,
        )
        assertTrue(
            "the control session keeps its unauthenticated marker",
            fixture.controlSession.security == SessionSecurityState.ControlOnlyUnauthenticated,
        )
        assertFalse(
            SessionFeature.FILE_PAYLOAD in fixture.controlSession.capabilities.features,
        )
    }

    @Test
    fun theGateAuthorizesOnlyWithAHonestLiveAuthorityToken() {
        val fixture = fixture()
        val authority = requireNotNull(issue(fixture))
        // The engine mints its token exactly like this at attach: from the claimed channel's
        // own attempt, expiry and liveness. Presented with the session it was issued for, the
        // gate authorizes.
        fun token() = EnginePayloadAuthority(
            attemptId = fixture.controlSession.attemptId,
            expiresAtElapsedMillis = authority.expiryElapsedMillis,
            live = { !authority.isClosed() },
        )
        val now = NOW
        assertTrue(
            PayloadTransferGate.evaluate(fixture.controlSession, token(), now) is
                PayloadTransferDecision.Authorized,
        )
        // Expiry is the authority's own: at the boundary the same token refuses.
        assertTrue(
            PayloadTransferGate.evaluate(
                fixture.controlSession, token(), authority.expiryElapsedMillis,
            ) is PayloadTransferDecision.Refused,
        )
        // And once the authority closes, its token stops being live evidence.
        authority.close()
        assertTrue(
            PayloadTransferGate.evaluate(fixture.controlSession, token(), now) is
                PayloadTransferDecision.Refused,
        )
    }

    // --- the dormant payload capability ---------------------------------------------------

    @Test
    fun aClaimedChannelCarriesThePayloadScheduleExactlyOnce() {
        val fixture = fixture()
        val schedule = payloadSchedule(fixture)
        val authority = requireNotNull(issue(fixture, payloadKeys = schedule))
        val claimed = requireNotNull(authority.claim())
        assertEquals(schedule, claimed.payload)
        assertNull("the channel is handed out once", authority.claim())

        // The capability itself is single use, independently of the channel.
        val layer = requireNotNull(claimed.payload?.claimRecordLayer()) { "the first claim must produce a layer" }
        assertNull("a payload capability is claimed exactly once", claimed.payload?.claimRecordLayer())
        layer.close()
        authority.close()
    }

    @Test
    fun closingTheAuthorityBeforeAClaimDestroysThePayloadCapability() {
        val fixture = fixture()
        val schedule = payloadSchedule(fixture)
        val authority = requireNotNull(issue(fixture, payloadKeys = schedule))
        authority.close()
        assertTrue("the parent's close reaches the schedule", schedule.isClosed())
        assertNull("a destroyed schedule produces no layer", schedule.claimRecordLayer())
    }

    @Test
    fun closingTheScheduleAfterAClaimClosesThePayloadLayer() {
        val fixture = fixture()
        val schedule = payloadSchedule(fixture)
        val authority = requireNotNull(issue(fixture, payloadKeys = schedule))
        val claimed = requireNotNull(authority.claim())
        val layer = requireNotNull(claimed.payload?.claimRecordLayer())
        assertTrue(layer.isOpen())
        schedule.close()
        assertFalse("closing the schedule closes the layer it issued", layer.isOpen())
    }

    @Test
    fun payloadMaterialForAnotherSessionRoleOrTranscriptIsRefused() {
        val fixture = fixture()
        val elsewhere = SessionId("fedcba9876543210fedcba9876543210")
        assertNull(
            "payload material keyed to another session must not authenticate this one",
            issue(fixture, payloadKeys = payloadSchedule(fixture, sessionId = elsewhere)),
        )
        assertNull(
            "payload material for the other role must not authenticate this one",
            issue(fixture, payloadKeys = payloadSchedule(fixture, role = SecurePeerRole.RESPONDER)),
        )
        assertNull(
            "payload material over another transcript must not authenticate this one",
            issue(
                fixture,
                payloadKeys = payloadSchedule(
                    fixture,
                    transcriptDigest = ByteArray(SecureSessionLimits.TRANSCRIPT_HASH_BYTES) { 0x5A },
                ),
            ),
        )
        assertNull(
            "payload material from another pairing start must not authenticate this one",
            issue(fixture, payloadKeys = payloadSchedule(fixture, pairStartedElapsedMillis = NOW + 1L)),
        )
        assertNull(
            "a spent payload capability cannot be handed out again",
            issue(fixture, payloadKeys = payloadSchedule(fixture).also { it.close() }),
        )
    }

    @Test
    fun thePayloadScheduleNeverPrintsOrComparesItsMaterial() {
        val fixture = fixture()
        val schedule = payloadSchedule(fixture)
        val text = schedule.toString()
        assertTrue("the schedule must be redacted: $text", text.contains("[redacted]"))
        assertFalse("no key hex may appear: $text", text.contains(LanPayloadExporterLabels.C2S_KEY))
        val layer = requireNotNull(schedule.claimRecordLayer())
        assertTrue(layer.toString().contains("[redacted]"))
        layer.close()
        schedule.close()
    }

    // --- fixture ------------------------------------------------------------------------

    private fun issue(
        fixture: Fixture,
        tlsProtocol: String = TLS_13,
        transcriptDigest: ByteArray = fixture.transcriptDigest,
        attempt: PakeAttempt = fixture.attempt,
        pakeSession: ModpJpakeSession = fixture.pakeSession,
        localDecision: SecureApprovalDecision? = SecureApprovalDecision.APPROVE,
        remoteApproval: PakeApproval? = fixture.peerApproval(),
        role: SecurePeerRole = SecurePeerRole.INITIATOR,
        pairStartedElapsedMillis: Long = NOW,
        nowElapsedMillis: Long = NOW,
        payloadKeys: LanPayloadKeySchedule = payloadSchedule(
            fixture,
            sessionId = fixture.recordLayer.sessionId,
            role = SecurePeerRole.INITIATOR,
            transcriptDigest = fixture.transcriptDigest,
            pairStartedElapsedMillis = NOW,
        ),
    ): AuthenticatedControlAuthority? = AuthenticatedControlAuthority.issue(
        channel = fixture.channel,
        recordLayer = fixture.recordLayer,
        controlSession = fixture.controlSession,
        tlsProtocol = tlsProtocol,
        transcriptDigest = transcriptDigest,
        payloadKeys = payloadKeys,
        attempt = attempt,
        pakeSession = pakeSession,
        localDecision = localDecision,
        remoteApproval = remoteApproval,
        role = role,
        pairStartedElapsedMillis = pairStartedElapsedMillis,
        nowElapsedMillis = nowElapsedMillis,
    )

    private fun fixture(): Fixture = buildFixture()

    /**
     * Payload material bound to the fixture's session, role, transcript and pairing start.
     *
     * Built through the same factory the coordinator uses. The keys are fixed literal bytes because
     * nothing here is testing key agreement -- the API 23 suite does that against a real exporter.
     */
    private fun payloadSchedule(
        fixture: Fixture,
        sessionId: SessionId = fixture.recordLayer.sessionId,
        role: SecurePeerRole = SecurePeerRole.INITIATOR,
        transcriptDigest: ByteArray = fixture.transcriptDigest,
        pairStartedElapsedMillis: Long = NOW,
    ): LanPayloadKeySchedule = LanPayloadKeySchedule.create(
        sessionId = sessionId,
        localRole = role,
        transcriptDigest = transcriptDigest,
        initiatorToResponderAead = JcaAesGcmAead(ByteArray(32) { 0x11 }),
        initiatorToResponderIv = ByteArray(SecureSessionLimits.NONCE_BYTES_FOR_AES_GCM) { 0x21 },
        responderToInitiatorAead = JcaAesGcmAead(ByteArray(32) { 0x12 }),
        responderToInitiatorIv = ByteArray(SecureSessionLimits.NONCE_BYTES_FOR_AES_GCM) { 0x22 },
        pairStartedElapsedMillis = pairStartedElapsedMillis,
        clock = TestClock(),
    )

    /** A fixture nobody shares, for the one test that settles the attempt. */
    private fun isolatedFixture(): Fixture = buildFixture()

    private fun buildFixture(): Fixture {
        val ids = JpakeBinding.participantIds(ByteArray(32) { 0x11 })
        val attempt = requireNotNull(
            PakeAttemptLedger(ByteArray(16) { 0x11 }).beginAttempt(SecureEntropy { it.fill(0x11.toByte()) }),
        )
        val initiator = ModpJpakeSession(
            role = SecurePeerRole.INITIATOR,
            attempt = attempt,
            participantIds = ids,
            secureSessionId = SECURE_ID,
            controlSessionId = CONTROL_ID,
            code = CODE.toCharArray(),
        )
        val responder = ModpJpakeSession(
            role = SecurePeerRole.RESPONDER,
            attempt = attempt,
            participantIds = ids,
            secureSessionId = SECURE_ID,
            controlSessionId = CONTROL_ID,
            code = CODE.toCharArray(),
        )
        val i1 = initiator.createRoundOne()
        val r1 = responder.createRoundOne()
        initiator.acceptRoundOne(r1)
        responder.acceptRoundOne(i1)
        val i2 = initiator.createRoundTwo()
        val r2 = responder.createRoundTwo()
        initiator.acceptRoundTwo(r2)
        responder.acceptRoundTwo(i2)
        val i3 = initiator.createConfirmation()
        val r3 = responder.createConfirmation()
        initiator.acceptConfirmation(r3)
        responder.acceptConfirmation(i3)
        responder.close()
        check(initiator.isConfirmed()) { "the fixture exchange must confirm" }

        val recordLayer = SecureRecordLayer(
            sessionId = SECURE_ID,
            localRole = SecurePeerRole.INITIATOR,
            sendAead = JcaAesGcmAead(ByteArray(32) { 1 }),
            receiveAead = JcaAesGcmAead(ByteArray(32) { 2 }),
            sendNonceBase = ByteArray(SecureSessionLimits.NONCE_BYTES_FOR_AES_GCM) { 3 },
            receiveNonceBase = ByteArray(SecureSessionLimits.NONCE_BYTES_FOR_AES_GCM) { 4 },
            clock = TestClock(),
        )
        return Fixture(
            attempt = attempt,
            pakeSession = initiator,
            recordLayer = recordLayer,
            controlSession = controlSession(),
            transcriptDigest = ByteArray(SecureSessionLimits.TRANSCRIPT_HASH_BYTES) { (it + 5).toByte() },
            channel = Closeable { },
        )
    }

    private fun controlSession(): NegotiatedSession = NegotiatedSession(
        attemptId = SessionId(CONTROL_ID),
        localProfile = profile("00000000000000000000000000000001", "Local"),
        remoteProfile = profile("00000000000000000000000000000002", "Remote"),
        protocolVersion = 1,
        capabilities = NegotiatedCapabilities(
            features = setOf(SessionFeature.CONTROL_HANDSHAKE),
            maxChunkSizeBytes = 4_096,
            resumeSupported = false,
            encryption = EncryptionCapability.NONE,
        ),
    )

    private fun profile(id: String, name: String): SessionPeerProfile = SessionPeerProfile(
        peerInstanceId = PeerInstanceId(id),
        displayName = name,
        appVersion = "1.0.0",
        protocolRange = ProtocolRange.CURRENT,
        capabilities = SessionCapabilities.controlOnly(TransportKind.LAN),
    )

    private class Fixture(
        val attempt: PakeAttempt,
        val pakeSession: ModpJpakeSession,
        val recordLayer: SecureRecordLayer,
        val controlSession: NegotiatedSession,
        val transcriptDigest: ByteArray,
        val channel: Closeable,
    ) {
        fun peerApproval(
            decision: PakeApprovalDecision = PakeApprovalDecision.APPROVE,
            attempt: PakeAttempt = this.attempt,
            secureSessionId: SessionId = recordLayer.sessionId,
            transcript: ByteArray = transcriptDigest,
            role: SecurePeerRole = SecurePeerRole.RESPONDER,
            controlSessionId: String = controlSession.attemptId.value,
        ): PakeApproval = PakeApproval(
            decision = decision,
            suite = PairingAuthenticationCapability.JPAKE_MODP3072_ENTERED_CODE_V1,
            profile = JpakeCurveProfile.MODP_3072,
            role = role,
            secureSessionId = secureSessionId,
            controlSessionId = controlSessionId,
            attemptId = attempt.id,
            attemptOrdinal = attempt.ordinal,
            codeInstanceId = attempt.codeInstanceBytes(),
            transcriptDigest = transcript,
        )

        /** A second, independent attempt: its own ledger, its own identifiers, never confirmed. */
        fun otherAttempt(): PakeAttempt = PakeAttemptLedger(ByteArray(16) { 0x66 })
            .beginAttempt(SecureEntropy { it.fill(0x66.toByte()) })
            .let { requireNotNull(it) }

        fun unrelatedSession(): ModpJpakeSession =
            ModpJpakeSession(
                role = SecurePeerRole.INITIATOR,
                attempt = otherAttempt(),
                participantIds = JpakeBinding.participantIds(ByteArray(32) { 0x33 }),
                secureSessionId = recordLayer.sessionId,
                controlSessionId = controlSession.attemptId.value,
                code = CODE.toCharArray(),
            )
    }

    private class TestClock : MonotonicClock {
        override fun nowMillis(): Long = NOW
    }

    private class JcaAesGcmAead(key: ByteArray) : SecureRecordAead {
        private val delegate = Cipher.getInstance("AES/GCM/NoPadding")
        private val spec = SecretKeySpec(key, "AES")

        override fun encrypt(nonce: ByteArray, associatedData: ByteArray, plaintext: ByteArray): ByteArray {
            delegate.init(Cipher.ENCRYPT_MODE, spec, GCMParameterSpec(128, nonce))
            delegate.updateAAD(associatedData)
            return delegate.doFinal(plaintext)
        }

        override fun decrypt(nonce: ByteArray, associatedData: ByteArray, ciphertext: ByteArray): ByteArray? {
            return try {
                delegate.init(Cipher.DECRYPT_MODE, spec, GCMParameterSpec(128, nonce))
                delegate.updateAAD(associatedData)
                delegate.doFinal(ciphertext)
            } catch (_: Exception) {
                null
            }
        }

        override fun close() = Unit
    }

    private companion object {
        const val TLS_13 = "TLSv1.3"
        const val CONTROL_ID = "ctl-session"
        const val CODE = "7KQF2XPD"
        const val NOW = 1_000L
        val SECURE_ID = SessionId("0123456789abcdef0123456789abcdef")
    }
}
