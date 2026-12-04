package dev.pocketdesk.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.pocketdesk.android.HostStore
import dev.pocketdesk.android.bridge.RustCore
import dev.pocketdesk.android.discovery.LanDiscovery
import dev.pocketdesk.android.status.TickWake
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/** When the session's control connection needs dialing, kept apart from Android so it is tested. */
object ControlLink {
    /** How often the session checks its control connection. */
    const val CHECK_MS = 4_000L

    private const val MAX_WAIT_MS = 60_000L

    /**
     * Whether the session must connect: nothing is connected, or the live
     * connection is to another computer.
     */
    fun needsConnect(live: Pair<String, Int>?, address: String, port: Int): Boolean =
        live != (address to port)

    /**
     * How long to wait before the next check after [failures] failed dials
     * in a row: a computer that is asleep or away is not dialed every few
     * seconds for as long as the session screen is open.
     */
    fun nextWaitMs(failures: Int): Long =
        (CHECK_MS shl failures.coerceAtMost(10)).coerceAtMost(MAX_WAIT_MS)
}

/**
 * Keeps the session's control connection to its computer up (R2). It carries
 * what the desktop pushes to the phone (file offers, the HUD, wake details)
 * and the phone's queries. Without it, a dropped network left the session
 * reconnecting its stream while every query went over a throwaway connection
 * and no push arrived until the session ended. It runs while the app is
 * started (picture-in-picture included), not in the background. A new
 * [streamUps] (the session's stream came up again) starts it over: it checks
 * at once, its backoff forgotten. On a network change, screen unlock, or
 * computer resume it also wakes and redials at once instead of waiting for
 * the backoff timer.
 */
@Composable
fun ControlLinkEffect(address: String, controlPort: Int, streamUps: Int = 0) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    LaunchedEffect(address, controlPort, lifecycleOwner, streamUps) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val wake = TickWake()
            val resetFailures = AtomicInteger(0)
            val watcher = launch {
                var seenSeq = RedialSignals.currentSeq()
                RedialSignals.events.collect { event ->
                    if (event.seq <= seenSeq) return@collect
                    seenSeq = event.seq
                    if (event.address != null && event.address != address) return@collect
                    resetFailures.incrementAndGet()
                    wake.poke()
                }
            }
            try {
                withContext(Dispatchers.IO) {
                    var failures = 0
                    var lastReset = resetFailures.get()
                    while (isActive) {
                        val currentReset = resetFailures.get()
                        if (currentReset != lastReset) {
                            lastReset = currentReset
                            failures = 0
                        }
                        if (ControlLink.needsConnect(RustCore.controlPeer(), address, controlPort)) {
                            RustCore.connectToPeer(address, controlPort, HostStore.wanIdentity(context, address))
                            val up = !ControlLink.needsConnect(RustCore.controlPeer(), address, controlPort)
                            if (up) {
                                failures = 0
                                // The control link just came up (e.g. computer resumed): wake any waiting session dial.
                                RedialSignals.notifyComputerResumed(address)
                            } else {
                                failures++
                            }
                        } else {
                            failures = 0
                        }
                        wake.await(ControlLink.nextWaitMs(failures))
                    }
                }
            } finally {
                watcher.cancel()
            }
        }
    }
}

/**
 * While a session is [active]ly down/reconnecting, browses LAN mDNS for the
 * computer at [address] (or its paired desktop id) so a computer resuming from
 * sleep triggers an immediate redial via [RedialSignals.notifyComputerResumed].
 */
@Composable
fun ResumeWatchEffect(address: String, active: Boolean) {
    if (!active) return
    val context = LocalContext.current
    val app = context.applicationContext
    val discovery = androidx.compose.runtime.remember(address) { LanDiscovery(app) }
    DisposableEffect(discovery) {
        discovery.start()
        onDispose { discovery.close() }
    }
    LaunchedEffect(discovery, address) {
        val pairedId = HostStore.pairedDesktopId(app, address)
        var wasSeen = false
        discovery.computers.collect { list ->
            val match = list.any { c ->
                c.address == address ||
                    address in c.candidates ||
                    (pairedId != null && c.id == pairedId)
            }
            if (match && !wasSeen) {
                RedialSignals.notifyComputerResumed(address)
            }
            wasSeen = match
        }
    }
}
