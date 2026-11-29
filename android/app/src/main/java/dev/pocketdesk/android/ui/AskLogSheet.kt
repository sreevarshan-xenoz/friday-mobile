package dev.pocketdesk.android.ui

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.pocketdesk.android.R
import dev.pocketdesk.android.ask.AskLog
import java.util.Date

/** What this phone answered (questions and approvals), newest first, kept only here. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AskLogSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var on by remember { mutableStateOf(AskLog.on(context)) }
    var entries by remember { mutableStateOf(AskLog.read(context)) }
    val time = DateFormat.getTimeFormat(context)
    val day = DateFormat.getMediumDateFormat(context)
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Text(stringResource(R.string.ask_log_title), style = MaterialTheme.typography.titleLarge)
            Text(
                stringResource(R.string.ask_log_summary),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.ask_log_keep), modifier = Modifier.weight(1f))
                Switch(checked = on, onCheckedChange = {
                    on = it
                    AskLog.setOn(context, it)
                    if (!it) entries = emptyList()
                })
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            if (entries.isEmpty()) {
                Text(
                    stringResource(R.string.ask_log_empty),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.weight(1f, fill = false)) {
                    items(entries) { e ->
                        Column {
                            Text(
                                e.what,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                                fontFamily = if (e.approval) FontFamily.Monospace else null,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    stringResource(if (e.yes) R.string.ask_yes else R.string.ask_no),
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (e.yes) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                                Text(
                                    "${e.computer} · ${day.format(Date(e.atMs))} ${time.format(Date(e.atMs))}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                TextButton(onClick = { AskLog.clear(context); entries = emptyList() }) {
                    Text(stringResource(R.string.ask_log_clear))
                }
            }
        }
    }
}
