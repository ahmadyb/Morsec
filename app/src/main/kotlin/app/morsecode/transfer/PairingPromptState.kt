package app.morsecode.transfer

import app.morsecode.transport.lan.security.pairing.LanCodeEntryPrompt
import app.morsecode.transport.lan.security.pairing.LanGeneratedCodePrompt
import app.morsecode.transport.lan.security.pairing.LanPairingPrompter
import app.morsecode.transport.lan.security.pairing.LanPeerApprovalPrompt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The pairing prompts as UI state.
 *
 * This is the screen-side end of the transport's prompter seam: the pairing thread publishes one
 * prompt at a time here and returns immediately, the UI renders it, and the human's answer goes
 * back through the prompt's handle. Nothing here answers on the human's behalf -- closing the
 * pairing clears the prompt, and a handle whose challenge has settled refuses every answer, so
 * a screen dismissed a moment too late cannot approve anything.
 */
@Singleton
public class PairingPromptState @Inject constructor() : LanPairingPrompter {

    /** The one question currently waiting for a human, or null between questions. */
    public sealed interface Prompt {
        /** Show this code to the peer operator, then acknowledge it is on screen. */
        public data class ShowCode(public val prompt: LanGeneratedCodePrompt) : Prompt

        /** Ask the human to type the code the initiator displayed. */
        public data class EnterCode(public val prompt: LanCodeEntryPrompt) : Prompt

        /** Ask whether the named peer is the intended one. */
        public data class ApprovePeer(public val prompt: LanPeerApprovalPrompt) : Prompt
    }

    private val current = MutableStateFlow<Prompt?>(null)

    /** The outstanding prompt, readable from any thread. */
    public val prompts: StateFlow<Prompt?> = current.asStateFlow()

    override fun onGeneratedCode(prompt: LanGeneratedCodePrompt) {
        current.value = Prompt.ShowCode(prompt)
    }

    override fun onCodeEntryRequired(prompt: LanCodeEntryPrompt) {
        current.value = Prompt.EnterCode(prompt)
    }

    override fun onPeerApprovalRequired(prompt: LanPeerApprovalPrompt) {
        current.value = Prompt.ApprovePeer(prompt)
    }

    override fun onPairingClosed() {
        current.value = null
    }

    /** Clears the visible prompt without answering it; the exchange sees expiry, not approval. */
    public fun dismiss() {
        current.value = null
    }
}
