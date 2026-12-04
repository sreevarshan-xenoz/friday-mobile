package dev.pocketdesk.android.ask

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import dev.pocketdesk.android.AskShare
import dev.pocketdesk.android.HostStore
import dev.pocketdesk.android.R
import dev.pocketdesk.android.bridge.RustCore
import dev.pocketdesk.android.service.NetworkWait
import dev.pocketdesk.android.ui.AskChatScreen
import dev.pocketdesk.android.ui.ChatMessage
import dev.pocketdesk.android.ui.ResumeWatchEffect
import dev.pocketdesk.android.ui.theme.PocketdeskTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Ask FRIDAY as a chat: opened from the Quick Settings tile (nothing shared)
 * or from the share sheet's "Ask FRIDAY" (the shared text is held above the
 * box until the first question). Each question goes to FRIDAY on the computer
 * as an ask; if the computer is unreachable, plain typed questions wait in
 * [AskOutbox] for up to 10 minutes and send on reconnect.
 */
class AskFridayActivity : ComponentActivity(), AskOutbox.ChatSink {
    private val messages = mutableStateListOf<ChatMessage>()
    private var thinking by mutableStateOf(false)
    private var nextId = 0L
    private val history = mutableListOf<AskChatRule.Turn>()
    private var lastRequest: Pair<String?, String?>? = null // context, question
    override var address = ""
        private set
    override var port = 0
        private set
    private var shared: String? = null
    private var sharedSent = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        RustCore.start(this)
        address = intent.getStringExtra(EXTRA_ADDRESS).orEmpty()
        port = intent.getIntExtra(EXTRA_PORT, 0)
        shared = AskShareRule.clean(intent.getStringExtra(EXTRA_TEXT))
        if (address.isEmpty() || port == 0) return finish()
        AskOutbox.registerSink(this)
        for (waiting in AskOutbox.waitingFor(this, address, port)) {
            if (waiting.question == null && waiting.text != AskChatRule.NO_CONTEXT) {
                add(ChatMessage.Kind.Shared, waiting.text)
            }
            messages.add(
                ChatMessage(
                    id = nextId++,
                    kind = ChatMessage.Kind.Me,
                    text = waiting.question ?: getString(R.string.ask_chat_default_question),
                    outboxId = waiting.id,
                ),
            )
        }
        val computer = HostStore.shownName(this, address)
        setContent {
            val waitingCount = messages.count { it.outboxId != null }
            ResumeWatchEffect(address, active = waitingCount > 0)
            LaunchedEffect(waitingCount) {
                if (waitingCount <= 0) return@LaunchedEffect
                while (true) {
                    val soonest = withContext(Dispatchers.IO) {
                        AskOutbox.waitingFor(this@AskFridayActivity, address, port).minOfOrNull { it.expiresAtMs }
                    } ?: break
                    val waitMs = (soonest - System.currentTimeMillis()).coerceAtLeast(50L)
                    delay(waitMs)
                    withContext(Dispatchers.IO) {
                        AskOutbox.pruneExpired(this@AskFridayActivity)
                    }
                }
            }
            PocketdeskTheme {
                AskChatScreen(
                    computer = computer,
                    messages = messages,
                    thinking = thinking,
                    shared = if (sharedSent) null else shared,
                    onSend = ::send,
                    onCopy = ::copy,
                    onRetry = ::retry,
                    onClose = ::finish,
                    onCancel = ::cancelWaiting,
                )
            }
        }
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_SEND, false) && shared != null) {
            send("")
        }
    }

    override fun onDestroy() {
        AskOutbox.unregisterSink(this)
        super.onDestroy()
    }

    private fun add(kind: ChatMessage.Kind, text: String, retryable: Boolean = true): Long {
        val id = nextId++
        messages.add(ChatMessage(id, kind, text, retryable = retryable))
        return id
    }

    private fun send(typed: String) {
        val question = AskChatRule.question(typed)
        val context = AskChatRule.context(shared, history)
        val asked = question ?: getString(R.string.ask_chat_default_question)
        val display = question ?: AskShareRule.preview(shared.orEmpty()).ifEmpty { asked }

        val shouldQueueFirst = AskOutbox.hasWaitingFor(this, address, port) ||
            (RustCore.controlPeer() != (address to port) && !NetworkWait.reachable(this, address))
        if (shouldQueueFirst) {
            when (val queued = AskOutbox.enqueue(this, address, port, context, question, display)) {
                is AskOutbox.EnqueueResult.Queued -> {
                    if (!sharedSent && shared != null) {
                        add(ChatMessage.Kind.Shared, shared.orEmpty())
                    }
                    sharedSent = true
                    messages.add(ChatMessage(nextId++, ChatMessage.Kind.Me, asked, outboxId = queued.entry.id))
                    AskOutbox.flushAsync(this, force = true)
                }
                AskOutbox.EnqueueResult.Full -> {
                    add(ChatMessage.Kind.Error, getString(R.string.ask_outbox_full), retryable = false)
                }
                AskOutbox.EnqueueResult.Invalid -> {
                    add(ChatMessage.Kind.Error, getString(R.string.share_nothing), retryable = false)
                }
            }
            return
        }

        if (!sharedSent && shared != null) {
            add(ChatMessage.Kind.Shared, shared.orEmpty())
        }
        val meId = add(ChatMessage.Kind.Me, asked)
        sharedSent = true
        run(context, question, meId)
    }

    private fun retry() {
        val (context, question) = lastRequest ?: return
        if (messages.lastOrNull()?.kind == ChatMessage.Kind.Error) messages.removeAt(messages.lastIndex)
        val meId = messages.lastOrNull { it.kind == ChatMessage.Kind.Me }?.id
        run(context, question, meId)
    }

    private fun run(context: String?, question: String?, meMsgId: Long?) {
        lastRequest = context to question
        thinking = true
        val asked = question ?: getString(R.string.ask_chat_default_question)
        val app = applicationContext
        Thread {
            if (RustCore.controlPeer() == null) {
                RustCore.connectToPeer(address, port, HostStore.wanIdentity(app, address))
            }
            val result = RustCore.sendAsk(address, port, context.orEmpty(), question)
            runOnUiThread {
                thinking = false
                val answer = result.getOrNull()
                if (answer != null) {
                    history.add(AskChatRule.Turn(asked, answer))
                    if (isFinishing || isDestroyed) AskAnswerNotification.post(app, answer)
                    else add(ChatMessage.Kind.Friday, answer)
                    return@runOnUiThread
                }
                val rawError = result.exceptionOrNull()?.message
                if (AskOutboxRule.isUnreachableError(rawError)) {
                    val display = question ?: AskShareRule.preview(context.orEmpty()).ifEmpty { asked }
                    when (val queued = AskOutbox.enqueue(app, address, port, context.orEmpty(), question, display)) {
                        is AskOutbox.EnqueueResult.Queued -> attachOutboxId(meMsgId, queued.entry.id)
                        AskOutbox.EnqueueResult.Full -> {
                            removeMeMessage(meMsgId)
                            if (!isFinishing && !isDestroyed) {
                                add(ChatMessage.Kind.Error, getString(R.string.ask_outbox_full), retryable = false)
                            }
                        }
                        AskOutbox.EnqueueResult.Invalid -> {
                            if (!isFinishing && !isDestroyed) {
                                add(
                                    ChatMessage.Kind.Error,
                                    AskShare.words(this, HostStore.shownName(this, address), rawError),
                                )
                            }
                        }
                    }
                } else if (!isFinishing && !isDestroyed) {
                    add(
                        ChatMessage.Kind.Error,
                        AskShare.words(this, HostStore.shownName(this, address), rawError),
                    )
                }
            }
        }.start()
    }

    private fun attachOutboxId(meMsgId: Long?, outboxId: String) {
        val index = if (meMsgId != null) {
            messages.indexOfFirst { it.id == meMsgId }
        } else {
            messages.indexOfLast { it.kind == ChatMessage.Kind.Me }
        }
        if (index >= 0) {
            messages[index] = messages[index].copy(outboxId = outboxId)
        }
    }

    private fun removeMeMessage(meMsgId: Long?) {
        val index = if (meMsgId != null) messages.indexOfFirst { it.id == meMsgId } else -1
        if (index >= 0) removeMessageAt(index)
    }

    private fun cancelWaiting(outboxId: String) {
        AskOutbox.cancel(this, outboxId)
        val index = messages.indexOfFirst { it.outboxId == outboxId }
        if (index >= 0) removeMessageAt(index)
    }

    private fun removeMessageAt(index: Int) {
        messages.removeAt(index)
        if (index > 0 &&
            messages[index - 1].kind == ChatMessage.Kind.Shared &&
            messages.none { it.kind == ChatMessage.Kind.Me || it.kind == ChatMessage.Kind.Friday }
        ) {
            messages.removeAt(index - 1)
            sharedSent = false
        }
    }

    override fun onOutboxEvent(event: AskOutbox.Event) {
        val inFront = !isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        when (event) {
            is AskOutbox.Event.Answered -> {
                clearOutboxId(event.entry.id)
                val asked = event.entry.question ?: getString(R.string.ask_chat_default_question)
                history.add(AskChatRule.Turn(asked, event.answer))
                add(ChatMessage.Kind.Friday, event.answer)
                if (!inFront) AskAnswerNotification.post(applicationContext, event.answer, event.entry.id)
            }
            is AskOutbox.Event.Expired -> {
                clearOutboxId(event.entry.id)
                val notice = getString(R.string.ask_not_sent_too_old)
                add(ChatMessage.Kind.Error, notice, retryable = false)
                if (!inFront) {
                    AskAnswerNotification.postNotice(
                        applicationContext,
                        getString(R.string.ask_friday_label),
                        notice,
                        event.entry.id,
                    )
                }
            }
            is AskOutbox.Event.Failed -> {
                clearOutboxId(event.entry.id)
                val message = AskShare.words(this, HostStore.shownName(this, address), event.error)
                add(ChatMessage.Kind.Error, message, retryable = false)
                if (!inFront) {
                    AskAnswerNotification.postNotice(
                        applicationContext,
                        getString(R.string.ask_friday_label),
                        message,
                        event.entry.id,
                    )
                }
            }
        }
    }

    private fun clearOutboxId(outboxId: String) {
        val index = messages.indexOfFirst { it.outboxId == outboxId }
        if (index >= 0) {
            messages[index] = messages[index].copy(outboxId = null)
        }
    }

    private fun copy(text: String) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
            ?.setPrimaryClip(ClipData.newPlainText("FRIDAY", text))
        Toast.makeText(applicationContext, R.string.ask_friday_copied, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_PORT = "port"
        const val EXTRA_TEXT = "text"
        const val EXTRA_SEND = "send"
    }
}
