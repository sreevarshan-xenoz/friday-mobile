package dev.pocketdesk.android.ui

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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import android.annotation.SuppressLint
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.pocketdesk.android.R
import dev.pocketdesk.android.ask.FridayFeedRule
import dev.pocketdesk.android.bridge.RustCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Latest things FRIDAY did on its own on [computer], with an Undo button for
 * file writes that still have a kept copy (never hard stops).
 */
@OptIn(ExperimentalMaterial3Api::class)
// The strings are read once, in a request's own coroutine, never kept across a rotation.
@SuppressLint("LocalContextGetResourceValueCall")
@Composable
fun FridayFeedSheet(address: String, controlPort: Int, computer: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<FridayFeedRule.Entry>?>(null) }
    var off by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var asks by remember { mutableIntStateOf(0) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(address, controlPort, asks) {
        failure = null
        val res = withContext(Dispatchers.IO) { RustCore.sendFridayFeed(address, controlPort) }
        val raw = res.getOrNull()
        val parsed = raw?.let(FridayFeedRule::parseFeed)
        when {
            parsed is FridayFeedRule.FeedResult.Entries -> {
                entries = parsed.items
                off = parsed.off
            }
            parsed is FridayFeedRule.FeedResult.Error -> {
                failure = when (parsed.reason) {
                    "not_allowed" -> context.getString(R.string.ask_not_allowed, computer)
                    "not_installed" -> context.getString(R.string.stop_friday_not_installed, computer)
                    "timed_out" -> context.getString(R.string.friday_feed_timed_out, computer)
                    else -> context.plainErrorText(parsed.detail ?: parsed.reason)
                }
            }
            res.isFailure -> {
                val msg = res.exceptionOrNull()?.message
                failure = if (msg == "timed_out") {
                    context.getString(R.string.friday_feed_timed_out, computer)
                } else {
                    context.plainErrorText(msg)
                }
            }
            else -> failure = context.plainErrorText(null)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.friday_feed_title, computer),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    enabled = busyId == null,
                    onClick = { asks++ },
                ) { Text(stringResource(R.string.retry)) }
            }
            statusText?.let { note ->
                Text(
                    note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            HorizontalDivider()
            val shown = entries
            when {
                failure != null -> Text(failure.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                shown == null -> Text(stringResource(R.string.friday_feed_loading, computer))
                off -> Text(stringResource(R.string.friday_feed_off, computer))
                shown.isEmpty() -> Text(
                    stringResource(R.string.friday_feed_empty),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
                else -> {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f, fill = false),
                    ) {
                        items(shown, key = { it.id }) { entry ->
                            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(entry.what, style = MaterialTheme.typography.bodyMedium)
                                        if (entry.whenText.isNotEmpty()) {
                                            Text(
                                                entry.whenText,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    if (entry.undoable) {
                                        OutlinedButton(
                                            enabled = FridayFeedRule.canOfferUndo(entry, busyId),
                                            onClick = {
                                                busyId = entry.id
                                                statusText = null
                                                scope.launch {
                                                    val res = withContext(Dispatchers.IO) {
                                                        RustCore.sendFridayUndo(address, controlPort, entry.id)
                                                    }
                                                    busyId = null
                                                    val reply = res.getOrNull()?.let(FridayFeedRule::parseUndoReply)
                                                    when (reply) {
                                                        is FridayFeedRule.UndoResult.Done -> {
                                                            entries = entries?.let { FridayFeedRule.applyUndoSuccess(it, entry.id) }
                                                            statusText = reply.message ?: context.getString(R.string.friday_feed_undone)
                                                            asks++
                                                        }
                                                        is FridayFeedRule.UndoResult.Cant -> {
                                                            val why = when (reply.reason) {
                                                                "not_allowed" -> context.getString(R.string.ask_not_allowed, computer)
                                                                "not_installed" -> context.getString(R.string.stop_friday_not_installed, computer)
                                                                else -> context.plainErrorText(reply.reason)
                                                            }
                                                            statusText = context.getString(R.string.friday_feed_cant_undo, why)
                                                            asks++
                                                        }
                                                        null -> {
                                                            val why = context.plainErrorText(res.exceptionOrNull()?.message)
                                                            statusText = context.getString(R.string.friday_feed_cant_undo, why)
                                                        }
                                                    }
                                                }
                                            },
                                        ) {
                                            Text(
                                                stringResource(
                                                    if (busyId == entry.id) R.string.friday_feed_undoing else R.string.friday_feed_undo,
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
