package dev.pocketdesk.android.ask

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.mutableStateOf
import dev.pocketdesk.android.HostStore
import dev.pocketdesk.android.R
import dev.pocketdesk.android.bridge.RustCore
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Walk-away card state: polls the linked computer's agent count (and lock state
 * if known) in the background, and shows one quiet dismissable card on Home
 * once the link has been down for 60 seconds after being up.
 */
object WalkAway {
    data class CardState(
        val address: String,
        val report: WalkAwayRule.Report,
    )

    val card = mutableStateOf<CardState?>(null)

    private val lock = Any()
    private val polling = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor()

    private var state = WalkAwayRule.State()
    private var lastPollMs = 0L
    private var lastPollPeer: String? = null

    /** Called from the notification listener's tick with the computer the phone works with. */
    fun tick(ctx: Context, own: HostStore.Host?) {
        val linked = own != null && RustCore.controlPeer() == (own.address to own.controlPort)
        val hostKey = own?.let { "${it.address}:${it.controlPort}" }
        val nowMs = SystemClock.elapsedRealtime()
        var shouldPoll = false

        synchronized(lock) {
            state = WalkAwayRule.step(state, hostKey, linked, nowMs)
            card.value = if (own != null) state.card?.let { CardState(own.address, it) } else null
            if (linked && hostKey != null) {
                if (lastPollPeer != hostKey || nowMs - lastPollMs >= WalkAwayRule.POLL_MS) {
                    shouldPoll = !polling.getAndSet(true)
                    if (shouldPoll) {
                        lastPollMs = nowMs
                        lastPollPeer = hostKey
                    }
                }
            } else {
                lastPollPeer = null
            }
        }

        if (shouldPoll && own != null && hostKey != null) {
            worker.execute {
                try {
                    val raw = RustCore.sendWalkAway(own.address, own.controlPort).getOrNull()
                    if (raw != null) {
                        val report = WalkAwayRule.parse(raw)
                        synchronized(lock) {
                            state = WalkAwayRule.onReport(state, hostKey, report)
                        }
                    }
                } finally {
                    polling.set(false)
                }
            }
        }
    }

    /** Format the card line for [computer] and [report], or null when nothing should show. */
    fun text(ctx: Context, computer: String, report: WalkAwayRule.Report): String? =
        WalkAwayRule.text(
            computer = computer,
            report = report,
            agentsText = { n -> ctx.resources.getQuantityString(R.plurals.walk_away_agents, n, n) },
            lockedText = { locked ->
                ctx.getString(
                    if (locked) R.string.walk_away_screen_locked else R.string.walk_away_screen_unlocked,
                )
            },
            line = { host, detail -> ctx.getString(R.string.walk_away_text, host, detail) },
        )

    /** The app knows the link to [address] is back (stream or control link up): clear the card now. */
    fun linkBack(address: String?) {
        synchronized(lock) {
            val key = state.peerKey ?: return
            if (address != null && !key.startsWith("$address:")) return
            state = WalkAwayRule.step(state, key, true, SystemClock.elapsedRealtime())
            card.value = null
        }
    }

    /** Dismiss the walk-away card for this leave. */
    fun dismiss() {
        synchronized(lock) {
            state = WalkAwayRule.dismiss(state)
            card.value = null
        }
    }
}
