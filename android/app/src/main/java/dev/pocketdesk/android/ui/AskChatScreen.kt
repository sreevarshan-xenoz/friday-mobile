package dev.pocketdesk.android.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketdesk.android.R
import dev.pocketdesk.android.ask.AskChatRule
import dev.pocketdesk.android.ui.theme.Michroma

/** One line of the Ask FRIDAY chat. */
data class ChatMessage(
    val id: Long,
    val kind: Kind,
    val text: String,
    val outboxId: String? = null,
    val retryable: Boolean = true,
) {
    enum class Kind { Me, Friday, Shared, Error }
}

private val BubbleMax = 320.dp
private val MeShape = RoundedCornerShape(20.dp, 20.dp, 4.dp, 20.dp)
private val FridayShape = RoundedCornerShape(4.dp, 20.dp, 20.dp, 20.dp)

/**
 * The Ask FRIDAY chat: the question, FRIDAY's answer from the computer, and
 * follow-ups under it, in the app's palette. Opened from the Quick Settings
 * tile and the share sheet.
 */
@Composable
fun AskChatScreen(
    computer: String,
    messages: List<ChatMessage>,
    thinking: Boolean,
    shared: String?,
    onSend: (String) -> Unit,
    onCopy: (String) -> Unit,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    onCancel: (String) -> Unit = {},
) {
    var input by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val focus = remember { FocusRequester() }
    val firstAsk = messages.none { it.kind == ChatMessage.Kind.Me }
    val canSend = !thinking && AskChatRule.canSend(input, shared, firstAsk)
    val send = {
        if (canSend) {
            onSend(input)
            input = ""
        }
    }
    LaunchedEffect(messages.size, thinking) {
        val last = messages.size + (if (thinking) 1 else 0) - 1
        if (last >= 0) list.animateScrollToItem(last)
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            androidx.compose.material3.IconButton(onClick = onClose) {
                LlIcon(LlIcons.ArrowBack, stringResource(R.string.ask_chat_close))
            }
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text(
                    "FRIDAY",
                    fontFamily = Michroma,
                    fontSize = 16.sp,
                    letterSpacing = 2.sp,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    stringResource(R.string.ask_chat_on, computer),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (messages.isEmpty() && !thinking) {
                Text(
                    stringResource(R.string.ask_chat_empty, computer),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.align(Alignment.Center).padding(horizontal = 40.dp),
                )
            }
            LazyColumn(
                state = list,
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(messages, key = { it.id }) { m ->
                    when (m.kind) {
                        ChatMessage.Kind.Me -> MeBubble(m.text, m.outboxId, onCancel)
                        ChatMessage.Kind.Shared -> SharedCard(m.text)
                        ChatMessage.Kind.Friday -> FridayBubble(m.text, onCopy = { onCopy(m.text) })
                        ChatMessage.Kind.Error -> ErrorBubble(m.text, if (m.retryable) onRetry else null)
                    }
                }
                if (thinking) item(key = "thinking") { ThinkingBubble(stringResource(R.string.ask_friday_asking, computer)) }
            }
        }

        if (firstAsk && !shared.isNullOrBlank() && messages.none { it.kind == ChatMessage.Kind.Shared }) {
            SharedCard(shared, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 10.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f).focusRequester(focus),
                placeholder = { Text(stringResource(R.string.ask_friday_question_hint)) },
                shape = RoundedCornerShape(26.dp),
                maxLines = 5,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
            )
            Box(
                Modifier
                    .padding(bottom = 4.dp)
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(
                        if (canSend) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceContainerHighest,
                    )
                    .clickable(enabled = canSend, onClick = { send() }),
                contentAlignment = Alignment.Center,
            ) {
                LlIcon(
                    LlIcons.Send,
                    stringResource(R.string.ask_friday_action),
                    size = 22.dp,
                    tint = if (canSend) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun MeBubble(text: String, outboxId: String?, onCancel: (String) -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        Text(
            text,
            color = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier
                .widthIn(max = BubbleMax)
                .clip(MeShape)
                .background(MaterialTheme.colorScheme.primary)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        )
        if (outboxId != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(top = 2.dp),
            ) {
                Text(
                    stringResource(R.string.ask_waiting_to_send),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = { onCancel(outboxId) }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        }
    }
}

@Composable
private fun SharedCard(text: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Column(
            Modifier
                .widthIn(max = BubbleMax)
                .clip(RoundedCornerShape(16.dp))
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(16.dp))
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Text(
                stringResource(R.string.ask_chat_sharing),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun FridayBubble(text: String, onCopy: () -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
        SelectionContainer {
            Text(
                text,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .widthIn(max = BubbleMax)
                    .clip(FridayShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }
        TextButton(onClick = onCopy) {
            LlIcon(LlIcons.Copy, null, size = 16.dp)
            Text(
                stringResource(R.string.ask_friday_copy),
                modifier = Modifier.padding(start = 6.dp),
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun ErrorBubble(text: String, onRetry: (() -> Unit)?) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
        Text(
            text,
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier
                .widthIn(max = BubbleMax)
                .clip(FridayShape)
                .background(MaterialTheme.colorScheme.errorContainer)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        )
        if (onRetry != null) {
            TextButton(onClick = onRetry) { Text(stringResource(R.string.ask_chat_retry)) }
        }
    }
}

/** Three dots that pulse one after another while the computer answers. */
@Composable
private fun ThinkingBubble(said: String) {
    val transition = rememberInfiniteTransition(label = "thinking")
    Row(
        Modifier
            .clip(FridayShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .semantics(mergeDescendants = true) {
                contentDescription = said
                liveRegion = LiveRegionMode.Polite
            }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (i in 0 until 3) {
            val alpha by transition.animateFloat(
                initialValue = 0.25f,
                targetValue = 0.25f,
                animationSpec = infiniteRepeatable(
                    keyframes {
                        durationMillis = 1200
                        0.25f at (i * 200)
                        1f at (i * 200 + 300)
                        0.25f at (i * 200 + 600)
                    },
                    RepeatMode.Restart,
                ),
                label = "dot$i",
            )
            Box(
                Modifier
                    .size(8.dp)
                    .alpha(alpha)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
            )
        }
    }
}
