package dev.pocketdesk.android.ask

import org.json.JSONObject

/**
 * The walk-away card: while linked, the phone remembers the computer's latest
 * agent count (and screen lock state if known). Once the link has been down
 * for 60 seconds after being up, it shows one quiet dismissable card per leave,
 * and clears it as soon as the link returns.
 * Kept apart from Android so every rule is unit-tested on the JVM.
 */
object WalkAwayRule {
    /** How long the link must stay down after being up before showing the card. */
    const val DOWN_MS = 60_000L

    /** How often to refresh the remembered report while linked. */
    const val POLL_MS = 20_000L

    data class Report(
        val agentsRunning: Int,
        val screenLocked: Boolean? = null,
    )

    data class State(
        val peerKey: String? = null,
        val wasUp: Boolean = false,
        val lastReport: Report? = null,
        val downSinceMs: Long? = null,
        val shownForLeave: Boolean = false,
        val dismissedForLeave: Boolean = false,
        val card: Report? = null,
    )

    /** Parse the computer's `walk_away_reply` JSON body, or null when off, error, or unreadable. */
    fun parse(json: String?): Report? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val obj = JSONObject(json)
            if (obj.optBoolean("off", false) || obj.has("error")) return@runCatching null
            if (!obj.has("agents_running")) return@runCatching null
            val agents = obj.optInt("agents_running", 0).coerceAtLeast(0)
            val locked = if (obj.has("screen_locked") && !obj.isNull("screen_locked")) {
                obj.optBoolean("screen_locked")
            } else {
                null
            }
            Report(agentsRunning = agents, screenLocked = locked)
        }.getOrNull()
    }

    /** Whether a report has anything worth showing when walking away. */
    fun isActionable(report: Report?): Boolean = report != null && report.agentsRunning > 0

    /** Record a fresh report from [hostKey] while linked (null clears it, e.g. feature off). */
    fun onReport(state: State, hostKey: String, report: Report?): State {
        if (state.peerKey != null && state.peerKey != hostKey) return state
        return state.copy(lastReport = report)
    }

    /** Advance state at [nowMs] given the target [hostKey] and whether its link is [linked]. */
    fun step(state: State, hostKey: String?, linked: Boolean, nowMs: Long): State {
        if (hostKey == null) return State()
        if (state.peerKey != null && state.peerKey != hostKey) {
            return step(State(peerKey = hostKey), hostKey, linked, nowMs)
        }
        if (linked) {
            return state.copy(
                peerKey = hostKey,
                wasUp = true,
                downSinceMs = null,
                shownForLeave = false,
                dismissedForLeave = false,
                card = null,
            )
        }
        if (!state.wasUp) {
            return state.copy(peerKey = hostKey, downSinceMs = null, card = null)
        }
        val downSince = state.downSinceMs?.takeIf { it <= nowMs } ?: nowMs
        if (nowMs - downSince < DOWN_MS || state.shownForLeave || state.dismissedForLeave) {
            return state.copy(peerKey = hostKey, downSinceMs = downSince)
        }
        val show = if (isActionable(state.lastReport)) state.lastReport else null
        return state.copy(
            peerKey = hostKey,
            downSinceMs = downSince,
            shownForLeave = true,
            card = show,
        )
    }

    /** Dismiss the visible walk-away card for this leave. */
    fun dismiss(state: State): State =
        state.copy(dismissedForLeave = true, shownForLeave = true, card = null)

    /** Format the walk-away card text, or null when nothing should be shown. */
    fun text(
        computer: String,
        report: Report,
        agentsText: (Int) -> String,
        lockedText: (Boolean) -> String,
        line: (String, String) -> String,
    ): String? {
        if (!isActionable(report)) return null
        val agents = agentsText(report.agentsRunning)
        val detail = if (report.screenLocked != null) {
            "$agents, ${lockedText(report.screenLocked)}"
        } else {
            agents
        }
        return line(computer, detail)
    }
}
