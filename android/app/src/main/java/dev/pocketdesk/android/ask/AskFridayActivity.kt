package dev.pocketdesk.android.ask

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.pocketdesk.android.AskShare
import dev.pocketdesk.android.HostStore
import dev.pocketdesk.android.R
import dev.pocketdesk.android.bridge.RustCore
import dev.pocketdesk.android.ui.AskChatScreen
import dev.pocketdesk.android.ui.ChatMessage
import dev.pocketdesk.android.ui.theme.PocketdeskTheme

/**
 * Ask FRIDAY as a chat: opened from the Quick Settings tile (nothing shared)
 * or from the share sheet's "Ask FRIDAY" (the shared text is held above the
 * box until the first question). Each question goes to FRIDAY on the computer
 * as an ask; the answer and the follow-ups stay in the thread while this
 * screen is open. An answer that comes after it was closed is left as a
 * notification.
 */
class AskFridayActivity : ComponentActivity() {
    private val messages = mutableStateListOf<ChatMessage>()
    private var thinking by mutableStateOf(false)
    private var nextId = 0L
    private val history = mutableListOf<AskChatRule.Turn>()
    private var lastRequest: Pair<String?, String?>? = null // context, question
    private var address = ""
    private var port = 0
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
        val computer = HostStore.shownName(this, address)
        setContent {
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
                )
            }
        }
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_SEND, false) && shared != null) {
            send("")
        }
    }

    private fun add(kind: ChatMessage.Kind, text: String) {
        messages.add(ChatMessage(nextId++, kind, text))
    }

    private fun send(typed: String) {
        val question = AskChatRule.question(typed)
        if (!sharedSent && shared != null) {
            add(ChatMessage.Kind.Shared, shared.orEmpty())
        }
        add(ChatMessage.Kind.Me, question ?: getString(R.string.ask_chat_default_question))
        val context = AskChatRule.context(shared, history)
        sharedSent = true
        run(context, question)
    }

    private fun retry() {
        val (context, question) = lastRequest ?: return
        if (messages.lastOrNull()?.kind == ChatMessage.Kind.Error) messages.removeAt(messages.lastIndex)
        run(context, question)
    }

    private fun run(context: String?, question: String?) {
        lastRequest = context to question
        thinking = true
        val asked = question ?: getString(R.string.ask_chat_default_question)
        Thread {
            val result = RustCore.sendAsk(address, port, context.orEmpty(), question)
            runOnUiThread {
                thinking = false
                val answer = result.getOrNull()
                if (answer != null) {
                    history.add(AskChatRule.Turn(asked, answer))
                    if (isFinishing || isDestroyed) AskAnswerNotification.post(applicationContext, answer)
                    else add(ChatMessage.Kind.Friday, answer)
                } else if (!isFinishing && !isDestroyed) {
                    add(
                        ChatMessage.Kind.Error,
                        AskShare.words(this, HostStore.shownName(this, address), result.exceptionOrNull()?.message),
                    )
                }
            }
        }.start()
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
