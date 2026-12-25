package app.morsecode.ui.connect

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.morsecode.R
import app.morsecode.transfer.LanTransferGateway
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject
import app.morsecode.core.design.component.MorseBodyText
import app.morsecode.core.design.component.MorseButton
import app.morsecode.core.design.component.MorseButtonVariant
import app.morsecode.core.design.component.MorseDialog
import app.morsecode.core.design.theme.MorseTextStyles
import app.morsecode.core.design.theme.MorseTheme
import app.morsecode.transfer.PairingPromptState

/**
 * Draws the one pairing question a human is being asked, wherever the app currently is.
 *
 * Hosted at the app root (not inside Connect) because pairing does not pause when the user
 * navigates: an incoming connection asks its questions over whatever screen is showing.
 * Each dialog answers only through its own prompt handle, only while that exact prompt is
 * outstanding -- a settled handle refuses, so a late tap cannot approve a pairing that has
 * already expired. Closing a dialog withdraws the prompt without answering; the exchange
 * sees expiry, never approval.
 */
/**
 * The pairing questions' own host view model, deliberately not [ConnectViewModel]: this host
 * sits at the app root from launch, and Connect's view model is what starts discovery --
 * discovery must stay a gesture the user makes on the Connect screen, never a launch-time
 * behaviour smuggled in by a dialog host. This holder only reads the gateway's prompt flow.
 */
@HiltViewModel
public class PairingPromptViewModel @Inject constructor(
    private val gateway: LanTransferGateway,
) : ViewModel() {

    /** The pairing question awaiting a human, if any. */
    public val prompts: StateFlow<PairingPromptState.Prompt?> = gateway.prompts

    /** The advertised name for a peer instance id from the latest discovery snapshot. */
    public fun peerNameFor(peerInstanceId: String): String? = gateway.peerNameFor(peerInstanceId)

    /** Withdraws the visible pairing prompt without answering it. */
    public fun dismissPrompt() = gateway.dismissPrompt()
}

@Composable
public fun PairingPromptHost(
    viewModel: PairingPromptViewModel = hiltViewModel(),
) {
    val prompt by viewModel.prompts.collectAsStateWithLifecycle()
    when (val current = prompt) {
        null -> Unit
        is PairingPromptState.Prompt.ShowCode -> ShowCodeDialog(
            displayText = current.prompt.displayText,
            onAcknowledge = { current.prompt.handle.acknowledgeDisplayed() },
            onDismiss = viewModel::dismissPrompt,
        )
        is PairingPromptState.Prompt.EnterCode -> EnterCodeDialog(
            attemptOrdinal = current.prompt.attemptOrdinal,
            onSubmit = { symbols -> current.prompt.handle.submitCode(symbols) },
            onDismiss = viewModel::dismissPrompt,
        )
        is PairingPromptState.Prompt.ApprovePeer -> ApprovePeerDialog(
            peerName = viewModel.peerNameFor(current.prompt.remotePeerInstanceId)
                ?: stringResource(R.string.pairing_peer_fallback),
            onApprove = { current.prompt.handle.approve() },
            onReject = { current.prompt.handle.reject() },
            onDismiss = viewModel::dismissPrompt,
        )
    }
}

@Composable
private fun ShowCodeDialog(
    displayText: String,
    onAcknowledge: () -> Boolean,
    onDismiss: () -> Unit,
) {
    MorseDialog(onDismiss = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.pairing_show_code_title),
                style = MorseTextStyles.listTitle,
                color = MorseTheme.colors.textPrimary,
            )
            Text(
                text = displayText,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
                style = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 34.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 4.sp,
                ),
                color = MorseTheme.colors.textPrimary,
            )
            MorseBodyText(text = stringResource(R.string.pairing_show_code_body))
            MorseButton(
                text = stringResource(R.string.pairing_code_ack),
                onClick = { onAcknowledge() },
                fillWidth = true,
            )
            MorseButton(
                text = stringResource(R.string.pairing_closing_cancels),
                onClick = onDismiss,
                variant = MorseButtonVariant.WASH,
                fillWidth = true,
            )
        }
    }
}

@Composable
private fun EnterCodeDialog(
    attemptOrdinal: Int,
    onSubmit: (CharArray) -> Boolean,
    onDismiss: () -> Unit,
) {
    var entered by remember(attemptOrdinal) { mutableStateOf("") }
    var rejected by remember(attemptOrdinal) { mutableStateOf(false) }
    MorseDialog(onDismiss = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.pairing_enter_code_title),
                style = MorseTextStyles.listTitle,
                color = MorseTheme.colors.textPrimary,
            )
            MorseBodyText(text = stringResource(R.string.pairing_enter_code_body))
            OutlinedTextField(
                value = entered,
                onValueChange = { raw ->
                    // The bridge normalises case, spacing and lookalike symbols; the field
                    // only keeps the character classes a code can contain.
                    entered = raw.filter { it.isLetterOrDigit() || it == '-' }.take(20)
                    rejected = false
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                textStyle = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 22.sp,
                    letterSpacing = 2.sp,
                ),
                isError = rejected,
                supportingText = {
                    Text(
                        text = when {
                            rejected -> stringResource(R.string.pairing_code_rejected)
                            attemptOrdinal > 0 -> stringResource(R.string.pairing_attempt, attemptOrdinal + 1)
                            else -> stringResource(R.string.pairing_enter_code_body)
                        },
                    )
                },
            )
            MorseButton(
                text = stringResource(R.string.pairing_enter_code_submit),
                onClick = {
                    rejected = !onSubmit(entered.toCharArray())
                },
                enabled = entered.any { it.isLetterOrDigit() },
                fillWidth = true,
            )
            MorseButton(
                text = stringResource(R.string.pairing_closing_cancels),
                onClick = onDismiss,
                variant = MorseButtonVariant.WASH,
                fillWidth = true,
            )
        }
    }
}

@Composable
private fun ApprovePeerDialog(
    peerName: String,
    onApprove: () -> Boolean,
    onReject: () -> Boolean,
    onDismiss: () -> Unit,
) {
    MorseDialog(onDismiss = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.pairing_approve_title),
                style = MorseTextStyles.listTitle,
                color = MorseTheme.colors.textPrimary,
            )
            MorseBodyText(text = stringResource(R.string.pairing_approve_body, peerName))
            MorseButton(
                text = stringResource(R.string.pairing_approve),
                onClick = { onApprove() },
                fillWidth = true,
            )
            MorseButton(
                text = stringResource(R.string.pairing_reject),
                onClick = { onReject() },
                variant = MorseButtonVariant.WASH,
                fillWidth = true,
            )
            MorseButton(
                text = stringResource(R.string.pairing_closing_cancels),
                onClick = onDismiss,
                variant = MorseButtonVariant.GHOST,
                fillWidth = true,
            )
        }
    }
}
