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

    /** The most characters of a shared text a follow-up takes along again: with the exchange it stays under the protocol's 4,000 (MAX_TEXT). */
    const val CONTEXT_SHARED_CHARS = 2000

    /**
     * The context text of an ask: the shared text (kept for every question
     * about it) and, on a follow-up, the exchange before it; else [NO_CONTEXT].
     */
    fun context(shared: String?, previous: Turn?): String {
        val quoted = shared?.takeIf { it.isNotBlank() }
        if (previous == null) return quoted ?: NO_CONTEXT
        val answer = cut(previous.answer.trim(), CONTEXT_ANSWER_CHARS)
        val exchange = "Earlier in this chat you were asked: ${previous.question.trim()}\nYou answered: $answer"
        return if (quoted == null) exchange else "Shared text:\n${cut(quoted, CONTEXT_SHARED_CHARS)}\n\n$exchange"
    }

    private fun cut(text: String, max: Int): String =
        if (text.length <= max) text else text.take(max).trimEnd() + "…"

    /** The question sent: what was typed, or nothing when sharing text with no words. */
    fun question(typed: String): String? = typed.trim().takeIf { it.isNotEmpty() }

    /** Whether the send button works: words typed, or a text shared to ask about. */
    fun canSend(typed: String, shared: String?, firstAsk: Boolean): Boolean =
        typed.isNotBlank() || (firstAsk && !shared.isNullOrBlank())
}
