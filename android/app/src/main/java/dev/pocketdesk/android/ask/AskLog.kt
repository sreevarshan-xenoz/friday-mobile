package dev.pocketdesk.android.ask

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * The questions and approvals this phone answered, newest first, kept only
 * on the phone (its own preferences, never sent anywhere) so its owner can
 * look back at what said Yes to what. Off and cleared from Settings.
 */
object AskLog {
    const val MAX = 50
    const val WHAT_CHARS = 300
    private const val FILE = "ask_log"
    private const val KEY = "entries"
    private const val ON = "on"

    data class Entry(
        val atMs: Long,
        val computer: String,
        val what: String,
        val yes: Boolean,
        val approval: Boolean,
    )

    /** [entry] added in front of [list], its text cut, at most [MAX] kept. */
    fun added(list: List<Entry>, entry: Entry): List<Entry> {
        val what = entry.what.trim().let { if (it.length <= WHAT_CHARS) it else it.take(WHAT_CHARS - 1) + "…" }
        return (listOf(entry.copy(what = what)) + list).take(MAX)
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun on(ctx: Context): Boolean = prefs(ctx).getBoolean(ON, true)

    fun setOn(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(ON, on).apply()
        if (!on) clear(ctx)
    }

    fun read(ctx: Context): List<Entry> = runCatching {
        val array = JSONArray(prefs(ctx).getString(KEY, "[]"))
        (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            Entry(o.getLong("at"), o.getString("computer"), o.getString("what"), o.getBoolean("yes"), o.getBoolean("approval"))
        }
    }.getOrDefault(emptyList())

    fun record(ctx: Context, entry: Entry) {
        if (!on(ctx)) return
        val array = JSONArray()
        for (e in added(read(ctx), entry)) {
            array.put(
                JSONObject().put("at", e.atMs).put("computer", e.computer).put("what", e.what)
                    .put("yes", e.yes).put("approval", e.approval),
            )
        }
        prefs(ctx).edit().putString(KEY, array.toString()).apply()
    }

    fun clear(ctx: Context) {
        prefs(ctx).edit().remove(KEY).apply()
    }
}
