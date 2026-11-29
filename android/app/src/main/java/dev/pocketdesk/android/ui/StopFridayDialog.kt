package dev.pocketdesk.android.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.pocketdesk.android.HostStore
import dev.pocketdesk.android.R
import dev.pocketdesk.android.bridge.RustCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * FRIDAY's panic switch on a computer, from the phone: asked first, then the
 * computer runs `friday panic on` (agents, standing tasks, voice, screen
 * recall, clips and captions stop until turned back on there) and says how
 * it went.
 */
@Composable
fun StopFridayDialog(host: HostStore.Host, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val computer = HostStore.shownName(context, host.address)
    var sending by remember { mutableStateOf(false) }
    // How it went: FRIDAY's own words, or a reason, put into words below.
    var outcome by remember { mutableStateOf<StopOutcome?>(null) }
    val said = when (val o = outcome) {
        null -> null
        is StopOutcome.Said -> o.text
        StopOutcome.NotAllowed -> stringResource(R.string.ask_not_allowed, computer)
        StopOutcome.NotInstalled -> stringResource(R.string.stop_friday_not_installed, computer)
        StopOutcome.TimedOut -> stringResource(R.string.stop_friday_timed_out, computer)
        is StopOutcome.Failed -> stringResource(R.string.share_failed, o.plain)
    }
    AlertDialog(
        onDismissRequest = { if (!sending) onDismiss() },
        title = { Text(stringResource(R.string.stop_friday_title, computer)) },
        text = {
            when {
                sending -> CircularProgressIndicator()
                said != null -> Text(said)
                else -> Text(stringResource(R.string.stop_friday_body))
            }
        },
        confirmButton = {
            if (said == null) {
                TextButton(
                    enabled = !sending,
                    onClick = {
                        sending = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) { RustCore.sendPanic(host.address, host.controlPort) }
                            sending = false
                            val reason = result.exceptionOrNull()?.message
                            outcome = result.getOrNull()?.let { StopOutcome.Said(it) } ?: when (reason?.trim()) {
                                "not_allowed" -> StopOutcome.NotAllowed
                                "not_installed" -> StopOutcome.NotInstalled
                                "timed_out" -> StopOutcome.TimedOut
                                else -> StopOutcome.Failed(context.plainErrorText(reason))
                            }
                        }
                    },
                ) { Text(stringResource(R.string.stop_friday_confirm), color = MaterialTheme.colorScheme.error) }
            } else {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.ask_friday_close)) }
            }
        },
        dismissButton = {
            if (said == null) TextButton(enabled = !sending, onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

private sealed interface StopOutcome {
    data class Said(val text: String) : StopOutcome
    data object NotAllowed : StopOutcome
    data object NotInstalled : StopOutcome
    data object TimedOut : StopOutcome
    data class Failed(val plain: String) : StopOutcome
}
