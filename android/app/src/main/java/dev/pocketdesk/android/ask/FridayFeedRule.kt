package dev.pocketdesk.android.ask

import org.json.JSONObject

/**
 * Rules for the "FRIDAY did X" feed and phone-initiated file undo:
 * parsing computer replies, validating ids, masking secrets, capping
 * lines at 120 chars and entries at 10, and updating state after an undo.
 * Kept apart from Android so every rule is unit-tested on the JVM.
 */
object FridayFeedRule {
    const val MAX_ENTRIES = 10
    const val MAX_LINE_CHARS = 120
    const val MAX_ID_CHARS = 64

    data class Entry(
        val id: String,
        val what: String,
        val whenText: String,
        val ts: Long,
        val undoable: Boolean,
    )

    sealed interface FeedResult {
        data class Entries(val items: List<Entry>, val off: Boolean = false) : FeedResult
        data class Error(val reason: String, val detail: String? = null) : FeedResult
    }

    sealed interface UndoResult {
        data class Done(val id: String, val message: String?) : UndoResult
        data class Cant(val id: String?, val reason: String) : UndoResult
    }

    fun isValidId(id: String?): Boolean {
        if (id.isNullOrEmpty() || id.length > MAX_ID_CHARS) return false
        return id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
    }

    /** Clean one feed line (collapse whitespace/newlines, mask secrets, cap at [MAX_LINE_CHARS]). */
    fun cleanLine(raw: String?): String? {
        if (raw == null) return null
        val single = raw.replace('\r', ' ').replace('\n', ' ').trim()
        val collapsed = single.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
        return HardStopRule.cleanLine(collapsed, MAX_LINE_CHARS)
    }

    /** Parse the computer's `friday_feed_reply` JSON body, or null if unreadable. */
    fun parseFeed(json: String?): FeedResult? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val obj = JSONObject(json)
            val err = obj.optString("error", "").takeIf { it.isNotBlank() }
            if (err != null) {
                val detail = cleanLine(obj.optString("detail", "").takeIf { it.isNotBlank() })
                return@runCatching FeedResult.Error(err, detail)
            }
            val off = obj.optBoolean("off", false)
            if (!obj.has("entries")) {
                return@runCatching if (off) FeedResult.Entries(emptyList(), off = true) else null
            }
            val arr = obj.optJSONArray("entries") ?: return@runCatching null
            val out = ArrayList<Entry>(MAX_ENTRIES)
            for (i in 0 until arr.length()) {
                if (out.size >= MAX_ENTRIES) break
                val item = arr.optJSONObject(i) ?: continue
                val id = item.optString("id", "").takeIf(::isValidId) ?: continue
                val what = cleanLine(item.optString("what", "")) ?: continue
                val whenText = cleanLine(item.optString("when", "")).orEmpty()
                val ts = item.optLong("ts", 0L)
                val undoable = item.optBoolean("undoable", false)
                out.add(Entry(id = id, what = what, whenText = whenText, ts = ts, undoable = undoable))
            }
            FeedResult.Entries(out, off = off)
        }.getOrNull()
    }

    /** Parse the computer's `friday_undo_reply` JSON body, or null if unreadable. */
    fun parseUndoReply(json: String?): UndoResult? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val obj = JSONObject(json)
            val id = obj.optString("id", "").takeIf(::isValidId)
            val ok = obj.optBoolean("ok", false)
            if (ok) {
                val message = cleanLine(obj.optString("message", "").takeIf { it.isNotBlank() })
                if (id == null) return@runCatching null
                UndoResult.Done(id, message)
            } else {
                val err = cleanLine(obj.optString("error", "").takeIf { it.isNotBlank() }) ?: "cant"
                UndoResult.Cant(id, err)
            }
        }.getOrNull()
    }

    /** Whether [entry] can currently show an enabled Undo button (one in flight at a time). */
    fun canOfferUndo(entry: Entry, busyId: String?): Boolean =
        entry.undoable && busyId == null

    /** After [id] is undone, keep it in the feed as text only (no Undo button). */
    fun applyUndoSuccess(entries: List<Entry>, id: String): List<Entry> =
        entries.map { if (it.id == id) it.copy(undoable = false) else it }
}
