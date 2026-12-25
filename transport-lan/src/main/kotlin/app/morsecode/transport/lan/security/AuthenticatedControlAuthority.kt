/*
 * The authenticated-control authority: one single-use token produced only by a completed exchange.
 *
 * WHY THIS TYPE EXISTS AT ALL
 *   Before this file, "authenticated" was an implicit property of the objects the coordinator
 *   returned: an `SSLSocket` and a `SecureRecordLayer`. That is true as far as it goes -- neither can
 *   exist without a completed handshake -- but nothing stopped a future caller inside the module from
 *   building a record layer from an unauthenticated exporter and treating it as equivalent. The
 *   authority makes the requirement a value: one object, issued once, claimable once, and absent
 *   unless every step of the chain actually produced its evidence.
 *
 * WHAT IT PROVES, IN ORDER
 *   1. TLS 1.3 completed, and the negotiated protocol is exactly `TLSv1.3`.
 *   2. The MST2 transcript digest is the one the exchange used.
 *   3. A MODP J-PAKE session reached CONFIRMED, which happens only after the partner's round-three
 *      tag validated. Both peers check their own; two CONFIRMED sessions are mutual confirmation.
 *   4. That session belongs to this exact attempt, in this exact role.
 *   5. The local decision was APPROVE, and the remote approval record says APPROVE and binds to this
 *      exact attempt, transcript, session identifiers, suite, profile and opposite role.
 *   6. The record layer exists and its session id matches.
 *   7. The attempt has not already been settled, and the session has not expired.
 *
 * WHAT IT CARRIES, AND WHAT IT STILL CANNOT DO
 *   It confers control. Since the payload slice it also *carries* the dormant payload key schedule,
 *   bound to the same session, role, transcript and deadline, and hands it to the claimed channel
 *   the way it hands over the record layer -- one owner at a time, once. Carrying material is not
 *   conferring a capability: nothing here returns a payload sink, a chunk writer or a file channel,
 *   the schedule cannot act without a record layer being claimed from it, and no production caller
 *   claims one in this slice.
 *
 *   The payload gate consults this authority at engine attach: the engine mints its opaque
 *   token from the claimed channel's materials (see the engine in the payload package) and the
 *   gate authorises only that presentation. This type deliberately does not name the
 *   transfer-facing APIs even in comments, so the static verifier can keep treating any
 *   occurrence of them in this file as a defect rather than a documentation style choice.
 *
 * ACCESSIBILITY
 *   The class is `internal` to `:transport-lan` -- the module that owns the channel, the record layer,
 *   the coordinator and the evidence -- and its constructor is `private`. The only way to obtain one
 *   is [issue], which takes concrete objects rather than booleans. A caller outside this module cannot
 *   name the type at all; a caller inside it cannot fabricate one without the objects a real exchange
 *   produces. `tools/verify/secure-authority-surface.mjs` checks both properties mechanically,
 *   because "it is internal" is a claim the compiler enforces only until someone adds a public
 *   factory.
 *
 * WHY THE CHANNEL IS A `Closeable` AND NOT AN `SSLSocket`
 *   The authority decides *whether* a caller may act, not *what* the caller acts through. Keeping the
 *   socket out of this type means the type has no transport-specific surface to leak, and it makes the
 *   type constructible in a unit test without opening a socket -- which matters, because the tests for
 *   a security boundary should not need a network to exercise a refusal.
 *
 * TEST-ONLY CONSTRUCTION
 *   There is none. Tests obtain an authority the same way production does: by assembling the concrete
 *   evidence a real exchange produces, or by driving one. There is no `@VisibleForTesting`
 *   constructor, no bypass flag and no relaxed overload.
 *
 * STATUS
 *   Experimental, project-defined and not independently cryptographically reviewed. The owner
 *   accepted that risk on 2026-10-19; see doc/security/owner-risk-waiver-2026-10-19.md.
 */

package app.morsecode.transport.lan.security

import app.morsecode.core.transfer.session.JpakeCurveProfile
import app.morsecode.core.transfer.session.NegotiatedSession
import app.morsecode.core.transfer.session.PakeApproval
import app.morsecode.core.transfer.session.PakeApprovalDecision
import app.morsecode.core.transfer.session.PakeAttempt
import app.morsecode.core.transfer.session.PairingAuthenticationCapability
import app.morsecode.core.transfer.session.SecureApprovalDecision
import app.morsecode.core.transfer.session.SecurePeerRole
import app.morsecode.core.transfer.session.SecureRecordLayer
import app.morsecode.core.transfer.session.SecureSessionLimits
import app.morsecode.transport.lan.payload.LanPayloadKeySchedule
import app.morsecode.transport.lan.security.jpake.ModpJpakeSession
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The single-use result of a fully authenticated pairing.
 *
 * [claim] hands out the control channel exactly once. After that the authority is spent: a second
 * call returns null. That is what makes "authenticated" a one-shot transition rather than a status
 * flag a caller can read twice and act on twice.
 */
internal class AuthenticatedControlAuthority private constructor(
    private val channel: Closeable,
    private val recordLayer: SecureRecordLayer,
    private val controlSession: NegotiatedSession,
    private val transcriptDigest: ByteArray,
    val expiryElapsedMillis: Long,
    payloadKeys: LanPayloadKeySchedule,
) {
    private val claimed = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    /**
     * The dormant payload capability, until [claim] transfers it.
     *
     * Null after the transfer: one owner at a time, and the claimed channel is the owner from then
     * on. Nothing in this slice asks for it back.
     */
    private var payloadKeysValue: LanPayloadKeySchedule? = payloadKeys

    /** The control session this authority was issued for. It still reports control-only security. */
    val authenticatedControlSession: NegotiatedSession get() = controlSession

    fun isClaimed(): Boolean = claimed.get()

    fun isClosed(): Boolean = closed.get()

    /**
     * Transfers the channel to the caller, once.
     *
     * Returns null when already claimed or closed. Closing this authority after a claim also closes
     * the channel that was handed out -- deliberate, so an abandoned authority cannot leave a live
     * encrypted session behind it.
     */
    fun claim(): AuthenticatedControlChannel? {
        if (closed.get()) return null
        if (!claimed.compareAndSet(false, true)) return null
        val payload = payloadKeysValue
        payloadKeysValue = null
        return AuthenticatedControlChannel.create(
            channel = channel,
            recordLayer = recordLayer,
            controlSession = controlSession,
            expiresAtElapsedMillis = expiryElapsedMillis,
            payload = payload,
        )
    }

    /** Releases the channel. Idempotent, and safe to call before or after a claim. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Destroyed only while this authority still owns it. After a claim the channel does.
        payloadKeysValue?.let { runCatching { it.close() } }
        payloadKeysValue = null
        try {
            recordLayer.close()
        } catch (_: Exception) {
            // Closing always stays redacted and idempotent.
        }
        try {
            channel.close()
        } catch (_: Exception) {
            // A channel that is already gone is the state we wanted.
        }
        transcriptDigest.fill(0)
    }

    override fun toString(): String =
        "AuthenticatedControlAuthority(claimed=${claimed.get()}, closed=${closed.get()}, ids=[redacted])"

    /**
     * What a caller receives after claiming: the authenticated control channel.
     *
     * Nested inside the authority, with a private constructor, so the only way to hold one is to have
     * claimed an [AuthenticatedControlAuthority]. The type is deliberately narrow: it carries what
     * the control-record exchange needs, and the payload capability it also carries is dormant --
     * holding the channel does not claim it, and claiming it is a separate, single-use step.
     *
     * Kotlin does not let an outer class reach a nested class's private constructor, so construction
     * goes through [create], which is confined to this module. That is the same reachability an
     * `internal` constructor would have, with the constructor itself left private -- which is what the
     * unit test asserts by reflection, and what a reader checking "can anyone mint this?" looks for.
     */
    internal class AuthenticatedControlChannel private constructor(
        val channel: Closeable,
        val recordLayer: SecureRecordLayer,
        val controlSession: NegotiatedSession,
        val expiresAtElapsedMillis: Long,
        /**
         * Payload material bound to this same session, role, transcript and deadline.
         *
         * Nullable only because the compiler requires it: `issue` refuses to build an authority
         * without payload material, so a claimed channel produced by a real chain always carries
         * one. It is a capability, not a permission -- holding it does not enable anything, and
         * claiming it is what would.
         */
        val payload: LanPayloadKeySchedule?,
    ) {
        override fun toString(): String = "AuthenticatedControlChannel(ids=[redacted])"

        internal companion object {
            fun create(
                channel: Closeable,
                recordLayer: SecureRecordLayer,
                controlSession: NegotiatedSession,
                expiresAtElapsedMillis: Long,
                payload: LanPayloadKeySchedule?,
            ): AuthenticatedControlChannel = AuthenticatedControlChannel(
                channel = channel,
                recordLayer = recordLayer,
                controlSession = controlSession,
                expiresAtElapsedMillis = expiresAtElapsedMillis,
                payload = payload,
            )
        }
    }

    companion object {
        /** The one protocol this authority accepts. Anything else is a refusal, not a downgrade. */
        private const val REQUIRED_TLS_PROTOCOL = "TLSv1.3"

        private const val TRANSCRIPT_DIGEST_BYTES = 32

        /**
         * Issues an authority, or null if any link in the chain is missing.
         *
         * Every evidence parameter is a concrete object produced by a completed step. There is no
         * boolean anywhere in this signature, which is the point: a caller cannot say "the PAKE
         * succeeded". It can only supply a session in the CONFIRMED phase, and that phase is reachable
         * only by validating the partner's round-three tag.
         *
         * Payload material is evidence too: it is refused unless it was derived for this same
         * session, the same role, the same transcript digest and the same pairing deadline.
         */
        fun issue(
            channel: Closeable,
            recordLayer: SecureRecordLayer,
            controlSession: NegotiatedSession,
            tlsProtocol: String,
            transcriptDigest: ByteArray,
            attempt: PakeAttempt,
            pakeSession: ModpJpakeSession,
            localDecision: SecureApprovalDecision?,
            remoteApproval: PakeApproval?,
            role: SecurePeerRole,
            pairStartedElapsedMillis: Long,
            nowElapsedMillis: Long,
            payloadKeys: LanPayloadKeySchedule,
        ): AuthenticatedControlAuthority? {
            if (tlsProtocol != REQUIRED_TLS_PROTOCOL) return null
            if (transcriptDigest.size != TRANSCRIPT_DIGEST_BYTES) return null
            if (pairStartedElapsedMillis < 0L || nowElapsedMillis < pairStartedElapsedMillis) return null
            // The lifetime bound is measured from the start of the pairing, not from this call: a
            // caller that reached the end of a very long exchange does not get a fresh full lifetime
            // for having done so.
            val expiry = saturatingAdd(pairStartedElapsedMillis, SecureSessionLimits.MAX_SESSION_LIFETIME_MILLIS)
            if (nowElapsedMillis >= expiry) return null
            // The payload material must describe this exact connection. A schedule derived for
            // another session, the other role, another transcript or a different pairing start
            // would key a layer that looks correct and belongs somewhere else.
            if (payloadKeys.sessionId != recordLayer.sessionId) return null
            if (payloadKeys.localRole != role) return null
            if (payloadKeys.expiryElapsedMillis != expiry) return null
            if (!payloadKeys.bindsTranscript(transcriptDigest)) return null
            if (payloadKeys.isClaimed() || payloadKeys.isClosed()) return null
            if (localDecision != SecureApprovalDecision.APPROVE) return null
            val approval = remoteApproval ?: return null
            if (approval.decision != PakeApprovalDecision.APPROVE) return null

            // The PAKE session must be the one this attempt produced, in the confirmed phase, for the
            // same role. A confirmed session belonging to another attempt proves nothing about this
            // one, and a confirmed session in the other role proves only that the peer is present.
            if (pakeSession.attempt !== attempt) return null
            if (pakeSession.role != role) return null
            if (!pakeSession.isConfirmed()) return null
            if (attempt.isSettled()) return null

            // The approval must name exactly this exchange. `bindsTo` compares the attempt id, its
            // ordinal, the code instance, the transcript digest, both session identifiers, the suite,
            // the profile and the peer role, so a record for a different attempt, a different session
            // or the sender's own role cannot satisfy it.
            val codeInstance = attempt.codeInstanceBytes()
            val approvalCodeInstance = approval.codeInstanceBytes()
            val approvalTranscript = approval.transcriptDigestBytes()
            val binds = try {
                approval.bindsTo(
                    expectedAttemptId = attempt.id,
                    expectedOrdinal = attempt.ordinal,
                    expectedCodeInstance = codeInstance,
                    expectedTranscriptDigest = transcriptDigest,
                    expectedSecureSessionId = recordLayer.sessionId,
                    expectedControlSessionId = controlSession.attemptId.value,
                    expectedSuite = PairingAuthenticationCapability.JPAKE_MODP3072_ENTERED_CODE_V1,
                    expectedProfile = JpakeCurveProfile.MODP_3072,
                    expectedPeerRole = role.opposite,
                )
            } finally {
                codeInstance.fill(0)
                approvalCodeInstance.fill(0)
                approvalTranscript.fill(0)
            }
            if (!binds) return null

            return AuthenticatedControlAuthority(
                channel = channel,
                recordLayer = recordLayer,
                controlSession = controlSession,
                transcriptDigest = transcriptDigest.copyOf(),
                expiryElapsedMillis = expiry,
                payloadKeys = payloadKeys,
            )
        }

        private fun saturatingAdd(value: Long, duration: Long): Long =
            if (value > Long.MAX_VALUE - duration) Long.MAX_VALUE else value + duration
    }
}
