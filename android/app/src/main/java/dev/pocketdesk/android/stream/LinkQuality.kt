package dev.pocketdesk.android.stream

import android.content.res.Resources
import dev.pocketdesk.android.R

/**
 * The session's connection in one word (U4), shown as a coloured dot when
 * "Show connection details" is off: from the round trip, the end-to-end delay
 * and frames lost in the last few seconds. Not the frame rate: a still desktop
 * sends few frames on a perfect link.
 */
object LinkQuality {
    enum class Level { MEASURING, GOOD, FAIR, POOR, NO_CONNECTION }

    enum class PathKind {
        HOME,
        INTERNET_DIRECT,
        INTERNET_RELAYED,
        INTERNET,
        BLUETOOTH,
        UNKNOWN,
    }

    private const val GOOD_RTT_MS = 80
    private const val FAIR_RTT_MS = 200
    private const val GOOD_E2E_MS = 120
    private const val FAIR_E2E_MS = 250
    private const val FAIR_DROPS = 2
    private const val POOR_DROPS = 10

    /** [e2eMs] is 0 until the first frame arrives, and is then left out. */
    fun of(
        rttMs: Long,
        rttSamples: Int,
        e2eMs: Long,
        recentDrops: Long,
        reconnecting: Boolean = false,
    ): Level {
        if (reconnecting) return Level.NO_CONNECTION
        if (rttSamples == 0 && e2eMs == 0L) return Level.MEASURING
        val byRtt = when {
            rttSamples == 0 -> Level.GOOD
            rttMs <= GOOD_RTT_MS -> Level.GOOD
            rttMs <= FAIR_RTT_MS -> Level.FAIR
            else -> Level.POOR
        }
        val byDelay = when {
            e2eMs == 0L || e2eMs <= GOOD_E2E_MS -> Level.GOOD
            e2eMs <= FAIR_E2E_MS -> Level.FAIR
            else -> Level.POOR
        }
        val byDrops = when {
            recentDrops >= POOR_DROPS -> Level.POOR
            recentDrops >= FAIR_DROPS -> Level.FAIR
            else -> Level.GOOD
        }
        return maxOf(byRtt, byDelay, byDrops)
    }

    /** Maps the active stream's transport family and bridge telemetry (`link_state`) to a [PathKind]. */
    fun pathOf(transport: StreamTransportKind?, linkState: String): PathKind = when (transport) {
        StreamTransportKind.Bluetooth -> PathKind.BLUETOOTH
        StreamTransportKind.Lan -> PathKind.HOME
        StreamTransportKind.Wan -> wanPath(linkState)
        null -> when (linkState) {
            "lan" -> PathKind.HOME
            "wan_direct" -> PathKind.INTERNET_DIRECT
            "wan_relayed" -> PathKind.INTERNET_RELAYED
            "wan" -> PathKind.INTERNET
            else -> PathKind.UNKNOWN
        }
    }

    private fun wanPath(linkState: String): PathKind = when (linkState) {
        "wan_direct" -> PathKind.INTERNET_DIRECT
        "wan_relayed" -> PathKind.INTERNET_RELAYED
        else -> PathKind.INTERNET
    }

    /**
     * Plain one-line explanation of the session link: its path and why it is
     * rated [level] (e.g. "Home network, 4 ms", "Over the internet via relay,
     * 180 ms", "Slow: weak signal, 6 frames lost").
     */
    fun describe(
        level: Level,
        path: PathKind,
        rttMs: Long,
        recentDrops: Long,
        res: Resources,
    ): String {
        val pathLabel = pathLabel(path, res)
        return when (level) {
            Level.MEASURING -> if (pathLabel != null) {
                res.getString(R.string.link_line_with_reason, pathLabel, res.getString(R.string.link_reason_measuring))
            } else {
                res.getString(R.string.link_measuring_line)
            }
            Level.GOOD -> pathOrRtt(pathLabel, rttMs, R.string.link_good, res)
            Level.NO_CONNECTION -> pathOrRtt(pathLabel, rttMs, R.string.link_no_connection, res)
            Level.FAIR -> problemBody(pathLabel, rttMs, recentDrops, capitalizeWeakSignal = true, res)
            Level.POOR -> res.getString(
                R.string.link_line_slow,
                problemBody(pathLabel, rttMs, recentDrops, capitalizeWeakSignal = false, res),
            )
        }
    }

    private fun pathOrRtt(pathLabel: String?, rttMs: Long, fallbackRes: Int, res: Resources): String {
        val rttText = if (rttMs > 0) res.getString(R.string.link_reason_ms, rttMs) else null
        return when {
            pathLabel != null && rttText != null ->
                res.getString(R.string.link_line_with_reason, pathLabel, rttText)
            pathLabel != null -> pathLabel
            rttText != null -> rttText
            else -> res.getString(fallbackRes)
        }
    }

    private fun problemBody(
        pathLabel: String?,
        rttMs: Long,
        recentDrops: Long,
        capitalizeWeakSignal: Boolean,
        res: Resources,
    ): String {
        val reason = problemReason(rttMs, recentDrops, res)
        return when {
            pathLabel != null -> res.getString(R.string.link_line_with_reason, pathLabel, reason)
            recentDrops > 0 -> {
                val weak = res.getString(R.string.link_reason_weak_signal)
                    .let { if (capitalizeWeakSignal) it.replaceFirstChar { ch -> ch.uppercase() } else it }
                res.getString(R.string.link_line_with_reason, weak, reason)
            }
            else -> reason
        }
    }

    private fun pathLabel(path: PathKind, res: Resources): String? = when (path) {
        PathKind.HOME -> res.getString(R.string.link_path_home)
        PathKind.INTERNET_DIRECT, PathKind.INTERNET -> res.getString(R.string.link_path_internet)
        PathKind.INTERNET_RELAYED -> res.getString(R.string.link_path_relay)
        PathKind.BLUETOOTH -> res.getString(R.string.link_path_bluetooth)
        PathKind.UNKNOWN -> null
    }

    private fun problemReason(rttMs: Long, recentDrops: Long, res: Resources): String {
        val dropsText = if (recentDrops > 0) {
            val qty = recentDrops.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            res.getQuantityString(R.plurals.link_frames_lost, qty, recentDrops)
        } else {
            null
        }
        val rttText = if (rttMs > 0) res.getString(R.string.link_reason_ms, rttMs) else null
        return when {
            dropsText != null && rttMs > GOOD_RTT_MS ->
                res.getString(R.string.link_line_with_reason, rttText!!, dropsText)
            dropsText != null -> dropsText
            rttText != null -> rttText
            else -> res.getString(R.string.link_reason_high_delay)
        }
    }

    /**
     * Frames lost over the last [spanMs], from the session's running count.
     * The count starts again at zero in a new session, so one going backwards
     * clears what came before.
     */
    class DropWindow(private val spanMs: Long) {
        private val samples = ArrayDeque<Pair<Long, Long>>()

        fun add(atMs: Long, total: Long) {
            if (samples.isNotEmpty() && total < samples.last().second) samples.clear()
            samples.addLast(atMs to total)
            while (samples.size > 1 && samples.first().first < atMs - spanMs) samples.removeFirst()
        }

        fun recent(): Long =
            if (samples.isEmpty()) 0 else samples.last().second - samples.first().second
    }
}
