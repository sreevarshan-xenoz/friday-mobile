package dev.pocketdesk.android.ask

import dev.pocketdesk.android.R
import org.json.JSONArray
import org.json.JSONObject

/**
 * Rules for a hard-stop approval card carried optionally in an `ask` payload
 * (`stop: { kind, details }`), kept apart from Android so parsing, masking,
 * capping, and render formatting are unit-tested on the JVM.
 */
object HardStopRule {
    const val MAX_LINES = 8
    const val MAX_LINE_CHARS = 160

    enum class Kind(val wire: String) {
        Spend("spend"),
        Send("send"),
        Delete("delete"),
        Install("install"),
        ;

        companion object {
            fun parse(raw: String?): Kind? = when (raw?.trim()?.lowercase()) {
                "spend", "spending", "money", "pay", "payment" -> Spend
                "send", "sending", "message", "email" -> Send
                "delete", "deleting", "overwrite", "overwriting", "remove" -> Delete
                "install", "installing", "sudo", "admin" -> Install
                else -> null
            }
        }
    }

    data class Stop(
        val kind: Kind,
        val details: List<String>,
    )

    data class AskPayload(
        val host: String,
        val port: Int,
        val id: String,
        val question: String,
        val expiresUnix: Long,
        val approve: String? = null,
        val stop: String? = null,
    )

    private val ANSI_CSI = Regex("\u001B\\[[0-?]*[ -/]*[@-~]")
    private val PEM_KEY = Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----")
    private val URL_CREDS = Regex("(://[^/\\s?#:@]+):([^/\\s?#@]+)@")
    private val CLI_FLAG_SECRET = Regex(
        "(?<=^|[\\s\"'(\\[])(--(?:password|passwd|passphrase|secret|token|api[-_]?key|access[-_]?token|auth[-_]?token|refresh[-_]?token|client[-_]?secret|private[-_]?key|session[-_]?key))(=|\\s+)(\"[^\"]*\"|'[^']*'|[^\\s\"']+)",
        RegexOption.IGNORE_CASE,
    )
    private val AUTH_SCHEME = Regex(
        "(?<=^|[\\s\"'(\\[])(Bearer|Basic)(\\s+)(\"[^\"]*\"|'[^']*'|[^\\s\"',;)]+)",
        RegexOption.IGNORE_CASE,
    )
    private val KEY_ASSIGNMENT = Regex(
        "(?<=^|[\\s\"'(+\\[,])([\"']?)(?:(?:[A-Za-z0-9_-]*[-_])?(?:password|passwd|passphrase|secret|token|api[-_]?key|private[-_]?key|session[-_]?key)|pwd|auth)\\1(?:(=)|(:\\s+))(\"[^\"]*\"|'[^']*'|[^\\s\"',;)]+)",
        RegexOption.IGNORE_CASE,
    )
    private val KNOWN_TOKENS = listOf(
        Regex("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"),
        Regex("\\bgh[pousr]_[A-Za-z0-9_]{20,}\\b"),
        Regex("\\bgithub_pat_[A-Za-z0-9_]{20,}\\b"),
        Regex("\\bglpat-[A-Za-z0-9_-]{16,}\\b"),
        Regex("\\bxox[abpr]-[A-Za-z0-9-]{10,}\\b"),
        Regex("\\bAIza[0-9A-Za-z_-]{35}\\b"),
        Regex("\\bsk(?:_live|_test)?-[A-Za-z0-9_-]{16,}\\b"),
        Regex("\\bsk_(?:live|test)_[A-Za-z0-9_-]{16,}\\b"),
        Regex("\\beyJ[A-Za-z0-9_-]{10,}\\.eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\b"),
    )

    /** Parse the JSON array returned by `nativeTakeAsks()`, keeping any optional `stop` JSON. */
    fun parsePayloads(json: String): List<AskPayload> =
        runCatching {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { i ->
                val a = array.optJSONObject(i) ?: return@mapNotNull null
                val host = a.optString("host", "").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val port = a.optInt("port", -1).takeIf { it >= 0 } ?: return@mapNotNull null
                val id = a.optString("id", "").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val question = a.optString("question", "").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                if (!a.has("expires_unix")) return@mapNotNull null
                AskPayload(
                    host = host,
                    port = port,
                    id = id,
                    question = question,
                    expiresUnix = a.getLong("expires_unix"),
                    approve = a.optJSONObject("approve")?.toString(),
                    stop = a.optJSONObject("stop")?.toString(),
                )
            }
        }.getOrDefault(emptyList())

    /**
     * Parse the optional `stop` object JSON (`{ "kind": "...", "details": [...] }`),
     * masking secrets and capping lines and line lengths. Returns null when absent
     * or unrecognized so older or plain questions stay unaffected.
     */
    fun parse(json: String?): Stop? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val obj = JSONObject(json)
            val kind = Kind.parse(obj.optString("kind", "")) ?: return@runCatching null
            val rawDetails = if (obj.has("details") && !obj.isNull("details")) {
                val arr = obj.optJSONArray("details") ?: return@runCatching null
                (0 until arr.length()).mapNotNull { idx ->
                    val item = arr.opt(idx)
                    item as? String
                }
            } else {
                emptyList()
            }
            val cleaned = cleanLines(rawDetails)
            Stop(kind = kind, details = cleaned)
        }.getOrNull()
    }

    private fun cleanLines(rawLines: List<String>): List<String> {
        val out = ArrayList<String>(MAX_LINES)
        for (item in rawLines) {
            for (rawLine in item.split('\n')) {
                val clean = cleanLine(rawLine.removeSuffix("\r")) ?: continue
                out.add(clean)
                if (out.size >= MAX_LINES) return out
            }
        }
        return out
    }

    fun cleanLine(line: String, maxChars: Int = MAX_LINE_CHARS): String? {
        val noAnsi = ANSI_CSI.replace(line, "")
        val stripped = buildString(noAnsi.length) {
            for (c in noAnsi) {
                when {
                    c == '\t' -> append(' ')
                    c.isISOControl() || isBidiControl(c) -> {}
                    else -> append(c)
                }
            }
        }.trimEnd()
        if (stripped.isBlank()) return null
        val masked = maskSecrets(stripped)
        return truncateCodePoints(masked, maxChars)
    }

    private fun isBidiControl(c: Char): Boolean =
        c == '\u061C' || c in '\u200E'..'\u200F' || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069'

    private fun truncateCodePoints(text: String, maxChars: Int): String {
        if (text.codePointCount(0, text.length) <= maxChars) return text
        val end = text.offsetByCodePoints(0, maxChars - 1)
        return text.substring(0, end).trimEnd() + "…"
    }

    /** Mask credentials, tokens, flags, and private-key headers with `***`. */
    fun maskSecrets(text: String): String {
        // What the computer already masked stays as it is: masking its marker
        // again would cut it in two ("Bearer *** masked]").
        if (ALREADY_MASKED in text) {
            return text.split(ALREADY_MASKED).joinToString(ALREADY_MASKED) { maskSecretsInner(it) }
        }
        return maskSecretsInner(text)
    }

    private const val ALREADY_MASKED = "[secret masked]"

    private fun maskSecretsInner(text: String): String {
        var masked = PEM_KEY.replace(text, "***")
        masked = URL_CREDS.replace(masked) { m -> "${m.groupValues[1]}:***@" }
        masked = CLI_FLAG_SECRET.replace(masked) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}${maskQuoted(m.groupValues[3])}"
        }
        masked = AUTH_SCHEME.replace(masked) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}${maskQuoted(m.groupValues[3])}"
        }
        masked = KEY_ASSIGNMENT.replace(masked) { m ->
            val whole = m.value
            val valGroup = m.groupValues[4]
            val prefixLen = whole.length - valGroup.length
            whole.substring(0, prefixLen) + maskQuoted(valGroup)
        }
        for (pattern in KNOWN_TOKENS) {
            masked = pattern.replace(masked, "***")
        }
        return masked
    }

    private fun maskQuoted(value: String): String = when {
        value.length >= 2 && value.startsWith("\"") && value.endsWith("\"") -> "\"***\""
        value.length >= 2 && value.startsWith("'") && value.endsWith("'") -> "'***'"
        else -> "***"
    }

    fun labelRes(kind: Kind): Int = when (kind) {
        Kind.Spend -> R.string.hard_stop_spend
        Kind.Send -> R.string.hard_stop_send
        Kind.Delete -> R.string.hard_stop_delete
        Kind.Install -> R.string.hard_stop_install
    }

    fun renderDetails(stop: Stop): String = stop.details.joinToString("\n")

    fun renderText(kindLabel: String, stop: Stop, emptyDetails: String = ""): String {
        val body = renderDetails(stop).ifEmpty { emptyDetails }
        return if (body.isEmpty()) kindLabel else "$kindLabel\n$body"
    }

    fun notificationText(kindLabel: String, stop: Stop, question: String): String {
        val details = renderDetails(stop)
        return if (details.isEmpty()) {
            "$kindLabel\n$question"
        } else {
            "$question\n$kindLabel\n$details"
        }
    }

    fun logSummary(kindLabel: String, stop: Stop, question: String): String {
        val first = stop.details.firstOrNull()
        return if (first != null) "$kindLabel: $first" else "$kindLabel: $question"
    }
}
