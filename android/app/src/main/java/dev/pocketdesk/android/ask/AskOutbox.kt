package dev.pocketdesk.android.ask

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
import dev.pocketdesk.android.AskShare
import dev.pocketdesk.android.HostStore
import dev.pocketdesk.android.R
import dev.pocketdesk.android.bridge.RustCore
import dev.pocketdesk.android.service.NetworkWait
import dev.pocketdesk.android.ui.RedialSignals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local store-and-forward outbox for plain typed "Ask FRIDAY" questions.
 *
 * Uses SharedPreferences (`pocketdesk-ask-outbox`) so waiting questions survive
 * process restarts and nothing is stored past the 10-minute expiry. Sends
 * oldest first on reconnect, recording each id as sent before sending over the
 * wire. The id also goes in the ask: a computer that echoes it keeps the answer
 * until acknowledged and replays it, so a lost reply is retried instead of
 * dropped. A computer that never echoed an id keeps the old rule (never twice).
 */
object AskOutbox {
    private const val TAG = "AskOutbox"
    private const val PREFS = "pocketdesk-ask-outbox"
    private const val KEY_STATE = "state"
    private const val KEY_ID_HOSTS = "id_hosts"
    private const val RETRY_COOLDOWN_MS = 60_000L

    sealed interface Event {
        data class Answered(val entry: AskOutboxRule.Entry, val answer: String) : Event
        data class Expired(val entry: AskOutboxRule.Entry) : Event
        data class Failed(val entry: AskOutboxRule.Entry, val error: String?) : Event
    }

    interface ChatSink {
        val address: String
        val port: Int
        fun onOutboxEvent(event: Event)
    }

    sealed interface EnqueueResult {
        data class Queued(val entry: AskOutboxRule.Entry) : EnqueueResult
        data object Full : EnqueueResult
        data object Invalid : EnqueueResult
    }

    private val stateLock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ask-outbox").apply { isDaemon = true }
    }
    private val watchingRedial = AtomicBoolean(false)
    private val watchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var maybeHasItems = true

    @Volatile
    private var lastUnreachableMs = 0L

    @Volatile
    private var activeInFlightId: String? = null

    @Volatile
    private var activeSink: ChatSink? = null

    /** Start observing [RedialSignals] once per process to flush on reconnect/unlock/resume. */
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        if (!watchingRedial.compareAndSet(false, true)) return
        tick(app)
        watchScope.launch {
            var seenSeq = RedialSignals.currentSeq()
            RedialSignals.events.collect { event ->
                if (event.seq <= seenSeq) return@collect
                seenSeq = event.seq
                if (!maybeHasItems) return@collect
                flushAsync(app, force = true)
            }
        }
    }

    fun registerSink(sink: ChatSink) {
        activeSink = sink
    }

    fun unregisterSink(sink: ChatSink) {
        if (activeSink === sink) activeSink = null
    }

    /** Enqueue a plain typed question when the computer is unreachable. */
    fun enqueue(
        ctx: Context,
        address: String,
        port: Int,
        text: String,
        question: String?,
        displayText: String,
    ): EnqueueResult {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        val pairedId = HostStore.pairedDesktopId(app, address)
        val entry = AskOutboxRule.createEntry(
            id = UUID.randomUUID().toString(),
            address = address,
            port = port,
            pairedId = pairedId,
            text = text,
            question = question,
            displayText = displayText,
            nowMs = now,
        ) ?: return EnqueueResult.Invalid

        val expired: List<AskOutboxRule.Entry>
        val accepted: Boolean
        synchronized(stateLock) {
            val state = readLocked(app)
            when (val res = AskOutboxRule.enqueue(state, entry, now)) {
                is AskOutboxRule.EnqueueResult.Queued -> {
                    writeLocked(app, res.state, commit = true)
                    expired = res.expired
                    accepted = true
                }
                is AskOutboxRule.EnqueueResult.Full -> {
                    writeLocked(app, res.state, commit = true)
                    expired = res.expired
                    accepted = false
                }
                is AskOutboxRule.EnqueueResult.Duplicate -> {
                    writeLocked(app, res.state, commit = true)
                    expired = res.expired
                    accepted = false
                }
            }
        }
        if (expired.isNotEmpty()) {
            Log.i(TAG, "dropped ${expired.size} expired queued question(s)")
            deliverExpired(app, expired)
        }
        return if (accepted) {
            Log.i(TAG, "queued typed question ${entry.id}")
            EnqueueResult.Queued(entry)
        } else {
            EnqueueResult.Full
        }
    }

    /** Cancel a waiting question by [id]. Returns whether it was removed. */
    fun cancel(ctx: Context, id: String): Boolean {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        val removed: AskOutboxRule.Entry?
        val expired: List<AskOutboxRule.Entry>
        synchronized(stateLock) {
            val res = AskOutboxRule.cancel(readLocked(app), id, now)
            writeLocked(app, res.state, commit = true)
            removed = res.removed
            expired = res.expired
        }
        if (expired.isNotEmpty()) {
            Log.i(TAG, "dropped ${expired.size} expired queued question(s)")
            deliverExpired(app, expired)
        }
        if (removed != null) Log.i(TAG, "cancelled queued question ${removed.id}")
        return removed != null
    }

    /** Waiting questions for [address]:[port], oldest first; prunes expired entries first. */
    fun waitingFor(ctx: Context, address: String, port: Int): List<AskOutboxRule.Entry> {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        val list: List<AskOutboxRule.Entry>
        val expired: List<AskOutboxRule.Entry>
        synchronized(stateLock) {
            val res = AskOutboxRule.prune(readLocked(app), now)
            if (res.expired.isNotEmpty()) writeLocked(app, res.state, commit = true)
            expired = res.expired
            list = res.state.queue.filter { it.address == address && it.port == port }
        }
        if (expired.isNotEmpty()) {
            Log.i(TAG, "dropped ${expired.size} expired queued question(s)")
            deliverExpired(app, expired)
        }
        return list
    }

    fun hasWaitingFor(ctx: Context, address: String, port: Int): Boolean =
        waitingFor(ctx, address, port).isNotEmpty()

    /** Prune expired entries without dialing; used by UI expiry timers and ticks. */
    fun pruneExpired(ctx: Context) {
        if (!maybeHasItems) return
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        val expired: List<AskOutboxRule.Entry>
        val orphans: List<AskOutboxRule.Entry>
        synchronized(stateLock) {
            val active = activeInFlightId?.let { setOf(it) }.orEmpty()
            val res = AskOutboxRule.dropOrphanedSent(readLocked(app), active, now)
            if (res.expired.isNotEmpty() || res.droppedOrphans.isNotEmpty()) {
                writeLocked(app, res.state, commit = true)
            }
            expired = res.expired
            orphans = res.droppedOrphans
        }
        if (expired.isNotEmpty()) {
            Log.i(TAG, "dropped ${expired.size} expired queued question(s)")
            deliverExpired(app, expired)
        }
        if (orphans.isNotEmpty()) {
            Log.i(TAG, "dropped ${orphans.size} interrupted in-flight question(s)")
            orphans.forEach { deliverFailure(app, it, null) }
        }
    }

    /** Periodic background tick: always expires stale items, and flushes when linked or past cooldown. */
    fun tick(ctx: Context) {
        if (!maybeHasItems) return
        flushAsync(ctx, force = false)
    }

    /** Fast non-blocking trigger when another component (e.g. PhoneLink) proves the link is up. */
    fun flushIfWaiting(ctx: Context) {
        if (!maybeHasItems) return
        flushAsync(ctx, force = true)
    }

    fun flushAsync(ctx: Context, force: Boolean = true) {
        val app = ctx.applicationContext
        worker.execute {
            runCatching { flush(app, force) }
                .onFailure { Log.w(TAG, "flush failed: ${it.javaClass.simpleName}") }
        }
    }

    private fun flush(app: Context, force: Boolean) {
        if (force) lastUnreachableMs = 0L
        pruneExpired(app)
        if (!maybeHasItems) return
        if (!force &&
            RustCore.controlPeer() == null &&
            SystemClock.elapsedRealtime() - lastUnreachableMs < RETRY_COOLDOWN_MS
        ) {
            return
        }

        while (true) {
            val now = System.currentTimeMillis()
            val next: AskOutboxRule.Entry?
            val expired: List<AskOutboxRule.Entry>
            synchronized(stateLock) {
                val res = AskOutboxRule.nextToSend(readLocked(app), now)
                if (res.expired.isNotEmpty()) writeLocked(app, res.state, commit = true)
                expired = res.expired
                next = res.next
            }
            if (expired.isNotEmpty()) {
                Log.i(TAG, "dropped ${expired.size} expired queued question(s)")
                deliverExpired(app, expired)
            }
            if (next == null) break

            val validHost = AskOutboxRule.isHostValid(
                entry = next,
                savedHosts = HostStore.hosts(app),
                pairedIdFor = { HostStore.pairedDesktopId(app, it) },
                unpairedBy = RustCore::unpairedBy,
            )
            if (!validHost) {
                synchronized(stateLock) {
                    val fin = AskOutboxRule.finishSent(
                        readLocked(app),
                        next.id,
                        AskOutboxRule.SendOutcome.EXPLICIT_FAILURE,
                        System.currentTimeMillis(),
                    )
                    writeLocked(app, fin.state, commit = true)
                }
                Log.i(TAG, "dropped queued question ${next.id}: host removed or unpaired")
                deliverFailure(app, next, PhoneUnpairedMessage)
                continue
            }

            if (RustCore.controlPeer() != (next.address to next.port)) {
                if (!NetworkWait.reachable(app, next.address)) {
                    lastUnreachableMs = SystemClock.elapsedRealtime()
                    break
                }
                if (RustCore.controlPeer() == null) {
                    RustCore.connectToPeer(next.address, next.port, HostStore.wanIdentity(app, next.address))
                    if (RustCore.controlPeer() != (next.address to next.port)) {
                        lastUnreachableMs = SystemClock.elapsedRealtime()
                        break
                    }
                }
            }

            var ready = false
            var expiredNow: List<AskOutboxRule.Entry> = emptyList()
            synchronized(stateLock) {
                val sendTime = System.currentTimeMillis()
                val pruned = AskOutboxRule.prune(readLocked(app), sendTime)
                expiredNow = pruned.expired
                val stillWaiting = pruned.state.queue.any { it.id == next.id }
                val alreadySent = pruned.state.sent.any { it.id == next.id }
                if (stillWaiting && !alreadySent) {
                    val marked = AskOutboxRule.markSent(pruned.state, next.id, sendTime)
                    writeLocked(app, marked, commit = true)
                    activeInFlightId = next.id
                    ready = true
                } else if (pruned.expired.isNotEmpty()) {
                    writeLocked(app, pruned.state, commit = true)
                }
            }
            if (expiredNow.isNotEmpty()) {
                Log.i(TAG, "dropped ${expiredNow.size} expired queued question(s)")
                deliverExpired(app, expiredNow)
            }
            if (!ready) continue

            val result = try {
                RustCore.sendAsk(next.address, next.port, next.text, next.question, next.id)
            } catch (t: Throwable) {
                Result.failure(t)
            }

            val outcome = AskOutboxRule.classifyError(result.exceptionOrNull()?.message)
            val hostKey = "${next.address}:${next.port}"
            if (outcome == AskOutboxRule.SendOutcome.ANSWERED && RustCore.askKnowsIds(next.address, next.port)) {
                rememberIdHost(app, hostKey)
            }
            val idAware = idHostKnown(app, hostKey)
            val finish: AskOutboxRule.FinishResult
            synchronized(stateLock) {
                activeInFlightId = null
                finish = AskOutboxRule.finishSent(
                    readLocked(app),
                    next.id,
                    outcome,
                    System.currentTimeMillis(),
                    idAware,
                )
                writeLocked(app, finish.state, commit = true)
            }
            if (finish.expired.isNotEmpty()) {
                Log.i(TAG, "dropped ${finish.expired.size} expired queued question(s)")
                deliverExpired(app, finish.expired)
            }
            val stillOwned = finish.removedEntry != null
            when (outcome) {
                AskOutboxRule.SendOutcome.ANSWERED -> {
                    Log.i(TAG, "sent queued question ${next.id}")
                    if (stillOwned) deliverAnswer(app, next, result.getOrThrow())
                    // Stored (shown or in a notification): the computer can forget it.
                    RustCore.sendAskAck(next.address, next.port, next.id)
                }
                AskOutboxRule.SendOutcome.UNREACHABLE -> {
                    lastUnreachableMs = SystemClock.elapsedRealtime()
                    break
                }
                AskOutboxRule.SendOutcome.AMBIGUOUS_FAILURE -> if (idAware) {
                    Log.i(TAG, "queued question ${next.id}: no reply, will retry")
                    lastUnreachableMs = SystemClock.elapsedRealtime()
                    break
                } else {
                    Log.i(TAG, "queued question ${next.id} failed: $outcome")
                    if (stillOwned) deliverFailure(app, next, result.exceptionOrNull()?.message)
                }
                AskOutboxRule.SendOutcome.EXPLICIT_FAILURE -> {
                    Log.i(TAG, "queued question ${next.id} failed: $outcome")
                    if (stillOwned) deliverFailure(app, next, result.exceptionOrNull()?.message)
                }
            }
        }
    }

    private fun deliverAnswer(app: Context, entry: AskOutboxRule.Entry, answer: String) {
        val sink = activeSink
        if (sink != null && sink.address == entry.address && sink.port == entry.port) {
            main.post {
                if (activeSink === sink) {
                    sink.onOutboxEvent(Event.Answered(entry, answer))
                } else {
                    AskAnswerNotification.post(app, answer, entry.id)
                }
            }
        } else {
            AskAnswerNotification.post(app, answer, entry.id)
        }
    }

    private fun deliverExpired(app: Context, entries: List<AskOutboxRule.Entry>) {
        for (entry in entries) {
            val sink = activeSink
            if (sink != null && sink.address == entry.address && sink.port == entry.port) {
                main.post {
                    if (activeSink === sink) {
                        sink.onOutboxEvent(Event.Expired(entry))
                    } else {
                        AskAnswerNotification.postNotice(
                            app,
                            app.getString(R.string.ask_friday_label),
                            app.getString(R.string.ask_not_sent_too_old),
                            entry.id,
                        )
                    }
                }
            } else {
                AskAnswerNotification.postNotice(
                    app,
                    app.getString(R.string.ask_friday_label),
                    app.getString(R.string.ask_not_sent_too_old),
                    entry.id,
                )
            }
        }
    }

    private fun deliverFailure(app: Context, entry: AskOutboxRule.Entry, error: String?) {
        val sink = activeSink
        if (sink != null && sink.address == entry.address && sink.port == entry.port) {
            main.post {
                if (activeSink === sink) {
                    sink.onOutboxEvent(Event.Failed(entry, error))
                } else {
                    val computer = HostStore.shownName(app, entry.address)
                    AskAnswerNotification.postNotice(
                        app,
                        app.getString(R.string.ask_friday_label),
                        AskShare.words(app, computer, error),
                        entry.id,
                    )
                }
            }
        } else {
            val computer = HostStore.shownName(app, entry.address)
            AskAnswerNotification.postNotice(
                app,
                app.getString(R.string.ask_friday_label),
                AskShare.words(app, computer, error),
                entry.id,
            )
        }
    }

    private fun idHostKnown(ctx: Context, hostKey: String): Boolean =
        prefs(ctx).getStringSet(KEY_ID_HOSTS, emptySet())?.contains(hostKey) == true

    private fun rememberIdHost(ctx: Context, hostKey: String) {
        if (idHostKnown(ctx, hostKey)) return
        val all = prefs(ctx).getStringSet(KEY_ID_HOSTS, emptySet()).orEmpty() + hostKey
        prefs(ctx).edit { putStringSet(KEY_ID_HOSTS, all) }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun readLocked(ctx: Context): AskOutboxRule.State {
        val raw = prefs(ctx).getString(KEY_STATE, null)
        val decoded = AskOutboxRule.decode(raw)
        maybeHasItems = decoded.queue.isNotEmpty() || decoded.sent.isNotEmpty()
        return decoded
    }

    private fun writeLocked(ctx: Context, state: AskOutboxRule.State, commit: Boolean) {
        val empty = state.queue.isEmpty() && state.sent.isEmpty()
        maybeHasItems = !empty
        prefs(ctx).edit(commit = commit) {
            if (empty) remove(KEY_STATE) else putString(KEY_STATE, AskOutboxRule.encode(state))
        }
    }

    private const val PhoneUnpairedMessage = "That computer unpaired this phone: pair again, or remove it"
}
