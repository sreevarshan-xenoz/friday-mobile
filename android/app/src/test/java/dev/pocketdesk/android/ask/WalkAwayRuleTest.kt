package dev.pocketdesk.android.ask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkAwayRuleTest {
    private val agentsText = { n: Int ->
        "$n ${if (n == 1) "agent" else "agents"} still running"
    }
    private val lockedText = { locked: Boolean ->
        if (locked) "screen locked" else "screen unlocked"
    }
    private val line = { computer: String, detail: String -> "You left $computer: $detail" }

    @Test
    fun `parses report with optional lock state and ignores off or errors`() {
        assertEquals(
            WalkAwayRule.Report(agentsRunning = 2, screenLocked = null),
            WalkAwayRule.parse("""{"agents_running":2}"""),
        )
        assertEquals(
            WalkAwayRule.Report(agentsRunning = 1, screenLocked = true),
            WalkAwayRule.parse("""{"agents_running":1,"screen_locked":true}"""),
        )
        assertEquals(
            WalkAwayRule.Report(agentsRunning = 0, screenLocked = false),
            WalkAwayRule.parse("""{"agents_running":0,"screen_locked":false}"""),
        )
        assertEquals(
            WalkAwayRule.Report(agentsRunning = 0, screenLocked = null),
            WalkAwayRule.parse("""{"agents_running":-3,"screen_locked":null}"""),
        )
        assertNull(WalkAwayRule.parse("""{"off":true}"""))
        assertNull(WalkAwayRule.parse("""{"error":"not_allowed"}"""))
        assertNull(WalkAwayRule.parse("""{}"""))
        assertNull(WalkAwayRule.parse("not json"))
    }

    @Test
    fun `shows once after 60 seconds down following a live link, and clears on return`() {
        val host = "192.0.2.10:1717"
        var s = WalkAwayRule.State()

        // Down at startup before ever being up: never shows.
        s = WalkAwayRule.step(s, host, linked = false, nowMs = 1_000L)
        s = WalkAwayRule.step(s, host, linked = false, nowMs = 120_000L)
        assertNull(s.card)

        // Link comes up and remembers a report.
        s = WalkAwayRule.step(s, host, linked = true, nowMs = 130_000L)
        s = WalkAwayRule.onReport(s, host, WalkAwayRule.Report(2, true))
        assertNull(s.card)

        // Link drops: not shown before 60 seconds.
        s = WalkAwayRule.step(s, host, linked = false, nowMs = 140_000L)
        assertNull(s.card)
        s = WalkAwayRule.step(s, host, linked = false, nowMs = 140_000L + WalkAwayRule.DOWN_MS - 1)
        assertNull(s.card)

        // At 60 seconds down: shown once.
        s = WalkAwayRule.step(s, host, linked = false, nowMs = 140_000L + WalkAwayRule.DOWN_MS)
        assertEquals(WalkAwayRule.Report(2, true), s.card)
        assertTrue(s.shownForLeave)

        // Dismissed: stays hidden for the rest of this leave.
        s = WalkAwayRule.dismiss(s)
        assertNull(s.card)
        s = WalkAwayRule.step(s, host, linked = false, nowMs = 250_000L)
        assertNull(s.card)

        // Link returns: clears and arms for the next leave.
        s = WalkAwayRule.step(s, host, linked = true, nowMs = 260_000L)
        assertNull(s.card)
        assertFalse(s.shownForLeave)
        assertFalse(s.dismissedForLeave)

        // Next leave with 1 agent running: shows again; disappears immediately when link returns.
        s = WalkAwayRule.onReport(s, host, WalkAwayRule.Report(1, null))
        s = WalkAwayRule.step(s, host, linked = false, nowMs = 300_000L)
        s = WalkAwayRule.step(s, host, linked = false, nowMs = 360_000L)
        assertEquals(WalkAwayRule.Report(1, null), s.card)
        s = WalkAwayRule.step(s, host, linked = true, nowMs = 370_000L)
        assertNull(s.card)
    }

    @Test
    fun `zero agents running shows no walk-away card`() {
        val host = "192.0.2.10:1717"
        var s = WalkAwayRule.step(WalkAwayRule.State(), host, linked = true, nowMs = 1_000L)
        s = WalkAwayRule.onReport(s, host, WalkAwayRule.Report(0, true))
        s = WalkAwayRule.step(s, host, linked = false, nowMs = 2_000L)
        s = WalkAwayRule.step(s, host, linked = false, nowMs = 70_000L)
        assertNull(s.card)
    }

    @Test
    fun `formats card text with singular, plural, and optional lock state`() {
        assertNull(
            WalkAwayRule.text("Desk", WalkAwayRule.Report(0, null), agentsText, lockedText, line),
        )
        assertEquals(
            "You left Desk: 1 agent still running",
            WalkAwayRule.text("Desk", WalkAwayRule.Report(1, null), agentsText, lockedText, line),
        )
        assertEquals(
            "You left Desk: 2 agents still running, screen locked",
            WalkAwayRule.text("Desk", WalkAwayRule.Report(2, true), agentsText, lockedText, line),
        )
        assertEquals(
            "You left Desk: 2 agents still running, screen unlocked",
            WalkAwayRule.text("Desk", WalkAwayRule.Report(2, false), agentsText, lockedText, line),
        )
    }
}
