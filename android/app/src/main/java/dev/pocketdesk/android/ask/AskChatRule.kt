package dev.pocketdesk.android.ask

/**
 * What the Ask FRIDAY chat sends. The protocol carries a text (context) and
 * a question, one ask at a time, so a follow-up carries the exchange before
 * it as its context. Kept apart from Android so it is tested.
 */
object AskChatRule {
    /** The context the protocol carries at most (core's friday_ask MAX_TEXT), less a margin. */
    const val CONTEXT_BUDGET = 3800

    /** The most characters of one answer or question the chat history takes along. */
    const val TURN_ANSWER_CHARS = 700
    const val TURN_QUESTION_CHARS = 300

    /** The most characters of a shared text a follow-up takes along again. */
    const val CONTEXT_SHARED_CHARS = 1500

    /** What the computer is told when there is nothing to quote; it then sends the question alone (core's friday_ask NO_CONTEXT). */
    const val NO_CONTEXT = "No extra context."

    /** One question and what came back. */
    data class Turn(val question: String, val answer: String)

    /**
     * The context text of an ask: the shared text (kept for every question
     * about it) and as many of the latest exchanges as fit in
     * [CONTEXT_BUDGET], oldest of them first; else [NO_CONTEXT]. Each ask is
     * a new conversation on the computer, so this is the chat's memory.
     */
    fun context(shared: String?, history: List<Turn>): String {
        val quoted = shared?.takeIf { it.isNotBlank() }
        if (history.isEmpty()) return quoted ?: NO_CONTEXT
        val head = quoted?.let { "Shared text:\n${cut(it, CONTEXT_SHARED_CHARS)}\n\n" }.orEmpty()
        val title = "Earlier in this chat:\n"
        var left = CONTEXT_BUDGET - head.length - title.length
        val kept = ArrayDeque<String>()
        for (turn in history.asReversed()) {
            val line = "Q: ${cut(turn.question.trim(), TURN_QUESTION_CHARS)}\nA: ${cut(turn.answer.trim(), TURN_ANSWER_CHARS)}"
            if (line.length + 2 > left) break
            kept.addFirst(line)
            left -= line.length + 2
        }
        return head + title + kept.joinToString("\n\n")
    }

    private fun cut(text: String, max: Int): String =
        if (text.length <= max) text else text.take(max).trimEnd() + "…"

    /** The question sent: what was typed, or nothing when sharing text with no words. */
    fun question(typed: String): String? = typed.trim().takeIf { it.isNotEmpty() }

    /** Whether the send button works: words typed, or a text shared to ask about. */
    fun canSend(typed: String, shared: String?, firstAsk: Boolean): Boolean =
        typed.isNotBlank() || (firstAsk && !shared.isNullOrBlank())
}
