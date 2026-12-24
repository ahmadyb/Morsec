/*
 * The public pairing-prompt seam between the entered-code exchange and a screen.
 *
 * WHY THIS EXISTS
 *   The exchange speaks to an internal prompter bound to bridge challenges, and a challenge is
 *   deliberately unforgeable internal state. A screen, however, lives in the app module and can
 *   only be handed display-safe values plus an opaque handle it can answer through. This file is
 *   that translation: three prompt shapes carrying exactly what a person needs to see, one handle
 *   that can answer exactly one outstanding question, and an adapter that binds the two together.
 *
 * WHAT IT CANNOT DO
 *   A handle answers only its own challenge, only while that challenge is outstanding, and only in
 *   the way its question allows: a generated-code handle can acknowledge, a code-entry handle can
 *   supply symbols, an approval handle can approve or reject. There is no approve-anything path,
 *   no default answer, and no way to answer after the pairing closes -- the bridge settles every
 *   outstanding prompt as "no answer" on close, and an unanswered prompt simply expires.
 *
 * THREADING
 *   Callbacks arrive on the pairing thread and must return promptly: present the prompt and
 *   return. Answers may be given from any thread through the handle; they are funnelled into the
 *   bridge, which owns the synchronisation.
 */

package app.morsecode.transport.lan.security.pairing

import app.morsecode.core.transfer.session.SecureApprovalDecision
import app.morsecode.core.transfer.session.SecurePeerRole
import java.util.concurrent.atomic.AtomicReference

/** The three questions an entered-code pairing asks a human, in display-safe terms. */
public interface LanPairingPrompter {

    /** Initiator: show [LanGeneratedCodePrompt.displayText] until it expires. */
    public fun onGeneratedCode(prompt: LanGeneratedCodePrompt)

    /** Responder: collect what a human typed for this attempt. */
    public fun onCodeEntryRequired(prompt: LanCodeEntryPrompt)

    /** Both: confirm that the peer named in [LanPeerApprovalPrompt] is the intended one. */
    public fun onPeerApprovalRequired(prompt: LanPeerApprovalPrompt)

    /** Every prompt is withdrawn. Anything still on screen must be cleared now. */
    public fun onPairingClosed()

    public companion object {
        /**
         * The inert prompter: shows nothing and answers nothing.
         *
         * With this installed every prompt stays outstanding until its own deadline and the
         * pairing fails closed. It exists so a provider with no screen behaves exactly as it did
         * before screens existed, never as an automatic approval.
         */
        public val None: LanPairingPrompter = object : LanPairingPrompter {
            override fun onGeneratedCode(prompt: LanGeneratedCodePrompt) = Unit
            override fun onCodeEntryRequired(prompt: LanCodeEntryPrompt) = Unit
            override fun onPeerApprovalRequired(prompt: LanPeerApprovalPrompt) = Unit
            override fun onPairingClosed() = Unit
        }
    }
}

/**
 * The one answer key for one outstanding question.
 *
 * Opaque and single-purpose: holding one proves only that its holder was shown a prompt. Each
 * answer returns whether it was accepted; a settled, expired or superseded challenge refuses
 * every later answer, so a late tap on a dismissed screen cannot approve anything.
 */
public class LanPairingPromptHandle internal constructor(
    private val bridge: () -> EnteredCodePairingBridge?,
    private val challenge: EnteredCodeChallenge,
) {
    /** The generated code is on screen. Only meaningful for a generated-code prompt. */
    public fun acknowledgeDisplayed(): Boolean =
        bridge()?.acknowledgeGeneratedCode(challenge) ?: false

    /**
     * Supplies the symbols a human typed. Only meaningful for a code-entry prompt.
     * A malformed entry is refused without settling the prompt: the human may try again.
     */
    public fun submitCode(symbols: CharArray): Boolean =
        bridge()?.submitEnteredCode(challenge, symbols) ?: false

    /** Confirms the peer on screen is the intended one. Only meaningful for an approval prompt. */
    public fun approve(): Boolean =
        bridge()?.submitDecision(challenge, SecureApprovalDecision.APPROVE) ?: false

    /** Declines the peer on screen. Only meaningful for an approval prompt. */
    public fun reject(): Boolean =
        bridge()?.submitDecision(challenge, SecureApprovalDecision.REJECT) ?: false

    override fun toString(): String = "LanPairingPromptHandle([redacted])"
}

/** Initiator prompt: the generated code to read out or show to the peer operator. */
public class LanGeneratedCodePrompt(
    public val handle: LanPairingPromptHandle,
    public val displayText: String,
    public val expiresAtElapsedMillis: Long,
) {
    override fun toString(): String = "LanGeneratedCodePrompt([redacted])"
}

/** Responder prompt: collect the code the initiator displayed. */
public class LanCodeEntryPrompt(
    public val handle: LanPairingPromptHandle,
    public val attemptOrdinal: Int,
    public val expiresAtElapsedMillis: Long,
) {
    override fun toString(): String = "LanCodeEntryPrompt(ordinal=$attemptOrdinal, [redacted])"
}

/** Approval prompt, carried in peer-instance terms a screen can resolve to display names. */
public class LanPeerApprovalPrompt(
    public val handle: LanPairingPromptHandle,
    public val localPeerInstanceId: String,
    public val remotePeerInstanceId: String,
    public val localRole: SecurePeerRole,
    public val attemptOrdinal: Int,
    public val expiresAtElapsedMillis: Long,
) {
    /** True when this device generated the code the peer is typing. */
    public val isInitiator: Boolean get() = localRole == SecurePeerRole.INITIATOR

    override fun toString(): String = "LanPeerApprovalPrompt(ordinal=$attemptOrdinal, ids=[redacted])"
}

/**
 * Binds a public [LanPairingPrompter] to the bridge of one pairing.
 *
 * The bridge is created inside the slot around this adapter, so the adapter starts unbound and
 * [bind] is called immediately after the slot opens, before the exchange can raise its first
 * prompt. A prompt that somehow fires unbound is answered with a handle that refuses everything,
 * which fails closed into expiry rather than into a wrong answer.
 */
internal class LanPairingPrompterAdapter(
    private val delegate: LanPairingPrompter,
) : EnteredCodePairingPrompter {

    private val boundBridge = AtomicReference<EnteredCodePairingBridge?>(null)

    fun bind(bridge: EnteredCodePairingBridge) {
        boundBridge.set(bridge)
    }

    private fun handleFor(challenge: EnteredCodeChallenge): LanPairingPromptHandle =
        LanPairingPromptHandle({ boundBridge.get() }, challenge)

    override fun onGeneratedCode(challenge: EnteredCodeChallenge, code: app.morsecode.core.transfer.session.EnteredPairingCode) {
        delegate.onGeneratedCode(
            LanGeneratedCodePrompt(
                handle = handleFor(challenge),
                displayText = code.displayText(),
                expiresAtElapsedMillis = challenge.expiresAtElapsedMillis,
            ),
        )
    }

    override fun onEnteredCodeRequired(challenge: EnteredCodeChallenge, attemptOrdinal: Int) {
        delegate.onCodeEntryRequired(
            LanCodeEntryPrompt(
                handle = handleFor(challenge),
                attemptOrdinal = attemptOrdinal,
                expiresAtElapsedMillis = challenge.expiresAtElapsedMillis,
            ),
        )
    }

    override fun onIntendedPeerApprovalRequired(challenge: EnteredCodeChallenge, context: IntendedPeerContext) {
        delegate.onPeerApprovalRequired(
            LanPeerApprovalPrompt(
                handle = handleFor(challenge),
                localPeerInstanceId = context.localPeerInstanceId,
                remotePeerInstanceId = context.remotePeerInstanceId,
                localRole = context.localRole,
                attemptOrdinal = context.attemptOrdinal,
                expiresAtElapsedMillis = challenge.expiresAtElapsedMillis,
            ),
        )
    }

    override fun onPairingClosed() {
        delegate.onPairingClosed()
    }
}
