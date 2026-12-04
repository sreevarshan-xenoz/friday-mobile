package dev.pocketdesk.android.ask

/**
 * Extracts, trims and caps shared text or links for the "Ask FRIDAY" share
 * target. Text and links only: streams, images and files are refused.
 * Kept apart from Android so it is tested on the JVM.
 */
object AskShareRule {
    /** Matches [Intent.ACTION_SEND]. */
    const val ACTION_SEND = "android.intent.action.SEND"

    /** Longest shared text kept so it fits inside [AskChatRule.CONTEXT_BUDGET]. */
    const val MAX_CHARS = AskChatRule.CONTEXT_BUDGET

    /** Longest one-line preview shown in the confirmation prompt. */
    const val PREVIEW_CHARS = 120

    sealed interface Extracted {
        data class Text(val text: String) : Extracted
        data object Unsupported : Extracted
        data object Empty : Extracted
    }

    /**
     * Validate and extract text from an incoming share intent.
     *
     * Accepts only [ACTION_SEND] with no attached stream and a `text/plain`
     * (or omitted) MIME type. Prefers [text], falling back to [subject] when
     * [text] is absent or blank.
     */
    fun extract(
        action: String?,
        mimeType: String?,
        hasStream: Boolean,
        text: CharSequence?,
        subject: CharSequence? = null,
        maxChars: Int = MAX_CHARS,
    ): Extracted {
        if (action != ACTION_SEND || hasStream || !isPlainTextMime(mimeType)) {
            return Extracted.Unsupported
        }
        val chosen = clean(text, maxChars) ?: clean(subject, maxChars) ?: return Extracted.Empty
        return Extracted.Text(chosen)
    }

    /** Trim and cap [raw] to [maxChars]; returns null if nothing remains. */
    fun clean(raw: CharSequence?, maxChars: Int = MAX_CHARS): String? {
        if (raw == null || maxChars <= 0) return null
        val normalized = raw.toString()
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        val kept = buildString(normalized.length) {
            for (c in normalized) {
                if ((!c.isISOControl() || c == '\n' || c == '\t') && !isBidiMark(c)) {
                    append(c)
                }
            }
        }
        val trimmed = kept.trim()
        if (trimmed.isEmpty()) return null
        return cap(trimmed, maxChars)
    }

    /** Single-line preview of [text] for the confirmation prompt. */
    fun preview(text: String, maxChars: Int = PREVIEW_CHARS): String =
        cap(text.replace(WHITESPACE, " ").trim(), maxChars)

    private fun cap(text: String, maxChars: Int): String = when {
        maxChars <= 0 -> ""
        text.length <= maxChars -> text
        maxChars == 1 -> text.take(1)
        else -> text.take(maxChars - 1).trimEnd() + "…"
    }

    private fun isPlainTextMime(mimeType: String?): Boolean {
        if (mimeType == null) return true
        return mimeType.trim().substringBefore(';').trim().equals("text/plain", ignoreCase = true)
    }

    private fun isBidiMark(c: Char): Boolean =
        c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069' || c == '\u2028' || c == '\u2029'

    private val WHITESPACE = Regex("""\s+""")
}
