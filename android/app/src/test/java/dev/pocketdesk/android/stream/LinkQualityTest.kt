package dev.pocketdesk.android.stream

import android.content.res.Resources
import dev.pocketdesk.android.R
import dev.pocketdesk.android.stream.LinkQuality.Level
import dev.pocketdesk.android.stream.LinkQuality.PathKind
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class LinkQualityTest {
    private val res by lazy { xmlResources() }

    @Test
    fun nothingMeasuredYetIsNotAVerdict() {
        assertEquals(Level.MEASURING, LinkQuality.of(rttMs = 0, rttSamples = 0, e2eMs = 0, recentDrops = 0))
    }

    @Test
    fun aQuickLinkIsGood() {
        assertEquals(Level.GOOD, LinkQuality.of(rttMs = 12, rttSamples = 3, e2eMs = 40, recentDrops = 0))
        // No video yet: the round trip alone decides.
        assertEquals(Level.GOOD, LinkQuality.of(rttMs = 30, rttSamples = 1, e2eMs = 0, recentDrops = 0))
    }

    @Test
    fun aSlowRoundTripOrDelayIsFairThenPoor() {
        assertEquals(Level.FAIR, LinkQuality.of(rttMs = 120, rttSamples = 8, e2eMs = 90, recentDrops = 0))
        assertEquals(Level.FAIR, LinkQuality.of(rttMs = 40, rttSamples = 8, e2eMs = 180, recentDrops = 0))
        assertEquals(Level.POOR, LinkQuality.of(rttMs = 260, rttSamples = 8, e2eMs = 90, recentDrops = 0))
        assertEquals(Level.POOR, LinkQuality.of(rttMs = 40, rttSamples = 8, e2eMs = 320, recentDrops = 0))
    }

    @Test
    fun framesLostLatelyLowerIt() {
        assertEquals(Level.FAIR, LinkQuality.of(rttMs = 12, rttSamples = 8, e2eMs = 40, recentDrops = 2))
        assertEquals(Level.POOR, LinkQuality.of(rttMs = 12, rttSamples = 8, e2eMs = 40, recentDrops = 10))
    }

    @Test
    fun dropsCountOnlyOverTheRecentWindow() {
        val window = LinkQuality.DropWindow(spanMs = 3_000)
        window.add(atMs = 0, total = 50)
        window.add(atMs = 1_000, total = 50)
        window.add(atMs = 2_000, total = 51)
        assertEquals(1L, window.recent())
        // The drop at 2 s is older than the window by 6 s.
        window.add(atMs = 6_000, total = 51)
        assertEquals(0L, window.recent())
        // A new session counts from zero: never a negative count.
        window.add(atMs = 7_000, total = 0)
        assertEquals(0L, window.recent())
    }

    @Test
    fun pathOfCombinesTransportAndBridgeLinkState() {
        assertEquals(PathKind.BLUETOOTH, LinkQuality.pathOf(StreamTransportKind.Bluetooth, "none"))
        assertEquals(PathKind.BLUETOOTH, LinkQuality.pathOf(StreamTransportKind.Bluetooth, "wan"))
        assertEquals(PathKind.HOME, LinkQuality.pathOf(StreamTransportKind.Lan, "lan"))
        assertEquals(PathKind.INTERNET_DIRECT, LinkQuality.pathOf(StreamTransportKind.Wan, "wan_direct"))
        assertEquals(PathKind.INTERNET_RELAYED, LinkQuality.pathOf(StreamTransportKind.Wan, "wan_relayed"))
        assertEquals(PathKind.INTERNET, LinkQuality.pathOf(StreamTransportKind.Wan, "wan"))
        assertEquals(PathKind.HOME, LinkQuality.pathOf(null, "lan"))
        assertEquals(PathKind.INTERNET_RELAYED, LinkQuality.pathOf(null, "wan_relayed"))
        assertEquals(PathKind.UNKNOWN, LinkQuality.pathOf(null, "none"))
    }

    @Test
    fun describeNamesPathAndReasonAcrossLevels() {
        assertEquals(
            "Home network, 4 ms",
            LinkQuality.describe(Level.GOOD, PathKind.HOME, rttMs = 4, recentDrops = 0, res = res),
        )
        assertEquals(
            "Over the internet, 35 ms",
            LinkQuality.describe(Level.GOOD, PathKind.INTERNET_DIRECT, rttMs = 35, recentDrops = 0, res = res),
        )
        assertEquals(
            "Over Bluetooth, 18 ms",
            LinkQuality.describe(Level.GOOD, PathKind.BLUETOOTH, rttMs = 18, recentDrops = 0, res = res),
        )
        assertEquals(
            "Over the internet via relay, 180 ms",
            LinkQuality.describe(Level.FAIR, PathKind.INTERNET_RELAYED, rttMs = 180, recentDrops = 0, res = res),
        )
        assertEquals(
            "Home network, measuring…",
            LinkQuality.describe(Level.MEASURING, PathKind.HOME, rttMs = 0, recentDrops = 0, res = res),
        )
        assertEquals(
            "Measuring…",
            LinkQuality.describe(Level.MEASURING, PathKind.UNKNOWN, rttMs = 0, recentDrops = 0, res = res),
        )
    }

    @Test
    fun describeExplainsDropsAndSlowLinks() {
        assertEquals(
            "Slow: weak signal, 6 frames lost",
            LinkQuality.describe(Level.POOR, PathKind.UNKNOWN, rttMs = 20, recentDrops = 6, res = res),
        )
        assertEquals(
            "Slow: Home network, 6 frames lost",
            LinkQuality.describe(Level.POOR, PathKind.HOME, rttMs = 20, recentDrops = 6, res = res),
        )
        assertEquals(
            "Home network, 1 frame lost",
            LinkQuality.describe(Level.FAIR, PathKind.HOME, rttMs = 20, recentDrops = 1, res = res),
        )
        assertEquals(
            "Home network, 120 ms, 6 frames lost",
            LinkQuality.describe(Level.FAIR, PathKind.HOME, rttMs = 120, recentDrops = 6, res = res),
        )
        assertEquals(
            "Slow: Over the internet via relay, 260 ms",
            LinkQuality.describe(Level.POOR, PathKind.INTERNET_RELAYED, rttMs = 260, recentDrops = 0, res = res),
        )
        assertEquals(
            "Slow: Home network, high delay",
            LinkQuality.describe(Level.POOR, PathKind.HOME, rttMs = 0, recentDrops = 0, res = res),
        )
        assertEquals(
            "Home network",
            LinkQuality.describe(Level.GOOD, PathKind.HOME, rttMs = 0, recentDrops = 0, res = res),
        )
    }

    @Test
    fun reconnectingLinkIsNeverRatedGoodAndKeepsReasonLine() {
        assertEquals(
            Level.NO_CONNECTION,
            LinkQuality.of(rttMs = 4, rttSamples = 8, e2eMs = 40, recentDrops = 0, reconnecting = true),
        )
        assertEquals(
            "Home network, 4 ms",
            LinkQuality.describe(Level.NO_CONNECTION, PathKind.HOME, rttMs = 4, recentDrops = 0, res = res),
        )
        assertEquals(
            "No connection",
            LinkQuality.describe(Level.NO_CONNECTION, PathKind.UNKNOWN, rttMs = 0, recentDrops = 0, res = res),
        )
    }

    @Suppress("DEPRECATION")
    private fun xmlResources(): Resources {
        val doc = DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(File("src/main/res/values/strings.xml"))
        val strings = HashMap<String, String>()
        val stringNodes = doc.getElementsByTagName("string")
        for (i in 0 until stringNodes.length) {
            val el = stringNodes.item(i) as Element
            strings[el.getAttribute("name")] = el.textContent
        }
        val plurals = HashMap<String, Map<String, String>>()
        val pluralNodes = doc.getElementsByTagName("plurals")
        for (i in 0 until pluralNodes.length) {
            val el = pluralNodes.item(i) as Element
            val items = el.getElementsByTagName("item")
            val forms = HashMap<String, String>()
            for (j in 0 until items.length) {
                val item = items.item(j) as Element
                forms[item.getAttribute("quantity")] = item.textContent
            }
            plurals[el.getAttribute("name")] = forms
        }
        val stringIds = R.string::class.java.fields.associate { it.getInt(null) to it.name }
        val pluralIds = R.plurals::class.java.fields.associate { it.getInt(null) to it.name }
        return object : Resources(null, null, null) {
            override fun getString(id: Int): String =
                strings.getValue(stringIds.getValue(id))

            override fun getString(id: Int, vararg formatArgs: Any?): String =
                String.format(Locale.US, getString(id), *formatArgs)

            override fun getQuantityString(id: Int, quantity: Int, vararg formatArgs: Any?): String {
                val forms = plurals.getValue(pluralIds.getValue(id))
                val template = forms[if (quantity == 1) "one" else "other"] ?: forms.getValue("other")
                return String.format(Locale.US, template, *formatArgs)
            }
        }
    }
}
