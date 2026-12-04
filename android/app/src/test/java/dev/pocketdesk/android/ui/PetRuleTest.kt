package dev.pocketdesk.android.ui

import dev.pocketdesk.android.HostStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PetRuleTest {
    @Test
    fun `parses valid pet look and hides when off or private`() {
        val look = PetRule.parse(
            """{"kind":"cookie","mood":"happy","line":"drifting.","bond":42,"energy":80,"stones":3}""",
        )
        assertEquals(PetRule.PetLook("cookie", "happy", "drifting.", 42, 80), look)
        assertNull(PetRule.parse("""{"hidden":true}"""))
        assertNull(PetRule.parse("""{"off":true}"""))
        assertNull(PetRule.parse("""{"kind":"","mood":"calm"}"""))
        assertNull(PetRule.parse("not json"))
    }

    @Test
    fun `clamps bond and energy and allows missing line`() {
        val look = PetRule.parse("""{"kind":"ferro","mood":"calm","bond":150,"energy":-3}""")
        assertEquals(PetRule.PetLook("ferro", "calm", "", 100, 0), look)
    }

    @Test
    fun `maps built-in kinds to emoji and custom kinds to a letter`() {
        assertEquals("☁️", PetRule.mark("cookie"))
        assertEquals("🦊", PetRule.mark("ferro"))
        assertEquals("B", PetRule.mark("blob"))
        assertEquals("Cookie", PetRule.displayName("cookie"))
    }

    @Test
    fun `shouldShow requires a saved host and a visible look`() {
        val look = PetRule.PetLook("bolt", "curious", "ready!", 20, 70)
        assertTrue(PetRule.shouldShow(hasHost = true, look = look))
        assertFalse(PetRule.shouldShow(hasHost = false, look = look))
        assertFalse(PetRule.shouldShow(hasHost = true, look = null))
    }

    @Test
    fun `targetHost prefers the currently linked peer`() {
        val a = HostStore.Host("192.0.2.1", 1716, 1717)
        val b = HostStore.Host("192.0.2.2", 1716, 1717)
        assertEquals(b, PetRule.targetHost(listOf(a, b), "192.0.2.2" to 1717))
        assertEquals(a, PetRule.targetHost(listOf(a, b), "192.0.2.9" to 1717))
        assertNull(PetRule.targetHost(emptyList(), null))
    }
}
