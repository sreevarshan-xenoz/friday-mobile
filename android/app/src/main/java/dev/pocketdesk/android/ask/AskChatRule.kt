package dev.pocketdesk.android.ask

/**
 * What the Ask FRIDAY chat sends. The protocol carries a text (context) and
 * a question, one ask at a time, so a follow-up carries the exchange before
 * it as its context. Kept apart from Android so it is tested.
 */
object AskChatRule {
    /** The most characters of the last answer a follow-up takes along. */
    const val CONTEXT_ANSWER_CHARS = 1500

    /** What the computer is told when there is nothing to quote. */
    const val NO_CONTEXT = "No extra context."

    /** One question and what came back. */
    data class Turn(val question: String, val answer: String)

    /**
     * The context text of an ask: the shared text on the first question, the
     * exchange before it on a follow-up, else [NO_CONTEXT].
     */
    fun context(shared: String?, previous: Turn?): String = when {
        previous != null -> {
            val answer = previous.answer.trim().let {
                if (it.length <= CONTEXT_ANSWER_CHARS) it else it.take(CONTEXT_ANSWER_CHARS).trimEnd() + "…"
            }
            "Earlier in this chat you were asked: ${previous.question.trim()}\nYou answered: $answer"
        }
        !shared.isNullOrBlank() -> shared
        else -> NO_CONTEXT
    }

    /** The question sent: what was typed, or nothing when sharing text with no words. */
    fun question(typed: String): String? = typed.trim().takeIf { it.isNotEmpty() }

    /** Whether the send button works: words typed, or a text shared to ask about. */
    fun canSend(typed: String, shared: String?, firstAsk: Boolean): Boolean =
        typed.isNotBlank() || (firstAsk && !shared.isNullOrBlank())
}
