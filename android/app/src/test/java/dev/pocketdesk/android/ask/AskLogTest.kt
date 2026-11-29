package dev.pocketdesk.android.ask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AskLogTest {
    private fun entry(n: Int, what: String = "q$n") = AskLog.Entry(n.toLong(), "pc", what, yes = n % 2 == 0, approval = false)

    @Test
    fun theNewestComesFirstAndTheListIsCapped() {
        var list = emptyList<AskLog.Entry>()
        for (n in 1..60) list = AskLog.added(list, entry(n))
        assertEquals(AskLog.MAX, list.size)
        assertEquals("q60", list.first().what)
        assertEquals("q11", list.last().what)
    }

    @Test
    fun aLongCommandIsCut() {
        val list = AskLog.added(emptyList(), entry(1, "  " + "x".repeat(1000) + "  "))
        assertEquals(AskLog.WHAT_CHARS, list.first().what.length)
        assertTrue(list.first().what.endsWith("…"))
    }
}
