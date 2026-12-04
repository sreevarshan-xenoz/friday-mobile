package dev.pocketdesk.android.ask

import org.json.JSONObject

/**
 * The "While you were away" summary: when the phone reaches the computer after
 * 15 minutes or more apart, the computer says how much waits, as counts only.
 * Kept apart from Android so the threshold, the counts and the words are tested.
 */
object AwaySummaryRule {
    /** Apart this long (15 minutes) before a summary is asked for. */
    const val AWAY_MS = 15 * 60_000L

    enum class Kind { ANSWERS, ALERTS, ASKS, APPROVALS, ACTIONS }

    data class Counts(
        val answersReady: Int,
        val alertsMissed: Int,
        val asksWaiting: Int,
        val approvalsMissed: Int,
        val actionsDone: Int = 0,
    ) {
        fun of(kind: Kind): Int = when (kind) {
            Kind.ANSWERS -> answersReady
            Kind.ALERTS -> alertsMissed
            Kind.ASKS -> asksWaiting
            Kind.APPROVALS -> approvalsMissed
            Kind.ACTIONS -> actionsDone
        }

        fun isEmpty(): Boolean = Kind.entries.all { of(it) == 0 }
    }

    /**
     * Whether to ask: the phone was last together with the computer at
     * [lastTogetherMs] (0 for never, so nothing to be away from) and the gap
     * to [nowMs] is at least [AWAY_MS]. A clock set back is no gap.
     */
    fun shouldAsk(lastTogetherMs: Long, nowMs: Long): Boolean =
        lastTogetherMs > 0 && nowMs - lastTogetherMs >= AWAY_MS

    /** The computer's reply body as counts; a missing or negative count is 0, a body with no counts is null. */
    fun parse(json: String): Counts? = runCatching {
        val obj = JSONObject(json)
        val keys = listOf("answers_ready", "alerts_missed", "asks_waiting", "approvals_missed", "actions_done")
        if (keys.none { obj.has(it) }) return null
        fun n(key: String) = obj.optInt(key, 0).coerceAtLeast(0)
        Counts(n(keys[0]), n(keys[1]), n(keys[2]), n(keys[3]), n(keys[4]))
    }.getOrNull()

    /** Whether tapping the arrive card should open the "What FRIDAY did" sheet. */
    fun opensFeed(counts: Counts): Boolean = counts.actionsDone > 0

    /**
     * The one line, "[lead] a, b": the non-zero counts in a fixed order, each
     * worded by [piece] (which owns singular and plural), joined by commas.
     * Null when every count is zero: nothing is shown then.
     */
    fun text(counts: Counts, piece: (Kind, Int) -> String, lead: (String) -> String): String? {
        val pieces = Kind.entries.filter { counts.of(it) > 0 }.map { piece(it, counts.of(it)) }
        return if (pieces.isEmpty()) null else lead(pieces.joinToString(", "))
    }
}
