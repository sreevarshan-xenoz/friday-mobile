package dev.pocketdesk.android.ask

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.pocketdesk.android.HostStore
import dev.pocketdesk.android.Prefs
import dev.pocketdesk.android.R
import dev.pocketdesk.android.bridge.RustCore

/**
 * Questions the computer puts to this phone (BF3): each is offered in a
 * notification that opens [AskActivity], only from the computer the phone
 * works with, while the question waits. Its words show on the lock screen
 * only as "A question from the computer".
 */
object Asks {
    private const val TAG = "Asks"
    private const val CHANNEL = "pocketdesk-questions"
    private const val NOTIFICATION_TAG = "ask"
    private const val CHANNEL_OTHER = "pocketdesk-questions-other"
    private const val NOTIFICATION_TAG_OTHER = "ask-other"
    private const val NOTICED_PREFS = "pocketdesk-ask-noticed"
    private const val OTHER_NOTICE_MS = 60 * 60 * 1000L

    const val EXTRA_HOST = "host"
    const val EXTRA_PORT = "port"
    const val EXTRA_ID = "id"
    const val EXTRA_QUESTION = "question"
    const val EXTRA_EXPIRES = "expires_unix"
    const val EXTRA_APPROVE = "approve"
    const val EXTRA_STOP = "stop"

    /** Take the questions waiting; [own] is the computer the phone works with. */
    fun take(context: Context, own: HostStore.Host?) {
        val asks = RustCore.takeAsks()
        if (asks.isEmpty()) return
        val on = Prefs.questionsFromComputer(context)
        val now = System.currentTimeMillis() / 1000
        for (ask in asks) {
            val ownComputer = own != null && own.address == ask.host && own.controlPort == ask.port
            val decision = AskRule.decide(on, ownComputer, ask.expiresUnix, now)
            if (decision != AskRule.Decision.Offer) {
                Log.i(TAG, "a question from the computer was not offered: $decision")
                noticeOtherComputer(context, ask, own != null, on, ownComputer, now)
                continue
            }
            // Approve with my phone: only with its own switch on and a key
            // to sign with.
            if (ask.approve != null) {
                val parsed = ApproveRule.parse(ask.approve)
                val approve = ApproveRule.decide(
                    Prefs.approveRequests(context),
                    ApproveKey.exists(context),
                    parsed?.pin == true,
                    ask.expiresUnix,
                    now,
                )
                if (approve != ApproveRule.Decision.Offer || parsed == null) {
                    Log.i(TAG, "an approval request was not offered: $approve")
                    continue
                }
            }
            offer(context, ask, now)
            keep(context, ask, ApproveRule.parse(ask.approve), now)
            // For the device checks; never the question.
            Log.i(TAG, "a question from the computer was offered")
        }
    }

    /**
     * P-3: a question from a paired computer that is not the phone's own is
     * not offered (the phone works with one computer), but the person is told
     * so, quietly and once per computer, rather than it vanishing. Never its words.
     */
    private fun noticeOtherComputer(
        context: Context,
        ask: RustCore.AskQuestion,
        hasOwn: Boolean,
        on: Boolean,
        ownComputer: Boolean,
        nowUnix: Long,
    ) {
        val host = ask.host
        val marks = context.getSharedPreferences(NOTICED_PREFS, Context.MODE_PRIVATE)
        val nowMs = System.currentTimeMillis()
        val last = marks.getLong(host, -1L).takeIf { it >= 0 }
        if (!AskRule.otherComputerNotice(on, ownComputer, hasOwn, ask.expiresUnix, nowUnix, last, nowMs)) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_OTHER) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_OTHER, context.getString(R.string.channel_questions_other), NotificationManager.IMPORTANCE_LOW),
            )
        }
        val other = HostStore.shownName(context, host)
        val notification = Notification.Builder(context, CHANNEL_OTHER)
            .setSmallIcon(R.drawable.ic_stat_pocketdesk)
            .setContentTitle(context.getString(R.string.ask_other_computer, other))
            .setContentText(context.getString(R.string.ask_other_computer_why))
            .setStyle(Notification.BigTextStyle().bigText(context.getString(R.string.ask_other_computer_why)))
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, dev.pocketdesk.android.MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .setAutoCancel(true)
            .setTimeoutAfter(OTHER_NOTICE_MS)
            .build()
        // One per computer: a computer asking again replaces its notice.
        runCatching { manager.notify(NOTIFICATION_TAG_OTHER, host.hashCode(), notification) }
            .onSuccess { marks.edit().putLong(host, nowMs).apply() }
    }

    /** Take the question [id]'s notification away: it was answered. */
    fun cancel(context: Context, id: String) {
        waiting.remove(id)
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_TAG, id.hashCode())
    }

    /** A question that was offered and still waits, as a watch may list it. */
    class Waiting(
        val host: String,
        val port: Int,
        val id: String,
        /** A request that needs the fingerprint: a watch can only say No to it. */
        val approval: Boolean,
        /** What it is for, in words made here from the request's fields, never its free text. */
        val text: String,
        val expiresUnix: Long,
    )

    private val waiting = java.util.concurrent.ConcurrentHashMap<String, Waiting>()

    private fun keep(context: Context, ask: RustCore.AskQuestion, approval: ApproveRule.Approval?, now: Long) {
        // A pin makes a key; it is the phone's own to answer.
        if (approval?.pin == true) return
        val stop = if (approval == null) HardStopRule.parse(ask.stop) else null
        val text = when {
            approval == null && stop != null ->
                HardStopRule.logSummary(context.getString(HardStopRule.labelRes(stop.kind)), stop, ask.question)
            approval == null -> ask.question
            approval.unlock -> context.getString(R.string.approve_unlock, approval.user)
            else -> context.getString(R.string.approve_admin, approval.service, approval.user) +
                approval.command.takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty()
        }
        waiting.entries.removeIf { it.value.expiresUnix <= now }
        waiting[ask.id] = Waiting(ask.host, ask.port, ask.id, approval != null, text, ask.expiresUnix)
    }

    /** The questions still waiting, soonest to run out first; the ones whose time ran out are dropped. */
    fun waiting(nowUnix: Long = System.currentTimeMillis() / 1000): List<Waiting> {
        waiting.entries.removeIf { it.value.expiresUnix <= nowUnix }
        return waiting.values.sortedBy { it.expiresUnix }
    }

    /**
     * Say No to the waiting question [id] for a watch: the same unsigned
     * answer a tap on No sends. Fails for one that is not waiting.
     */
    fun deny(context: Context, id: String): Result<Unit> {
        val ask = waiting().firstOrNull { it.id == id }
            ?: return Result.failure(IllegalStateException("not waiting"))
        val body = AskRule.body(ask.id, yes = false) ?: return Result.failure(IllegalStateException("bad id"))
        val sent = RustCore.sendPhonePacket(ask.host, ask.port, AskRule.ANSWER, body)
        if (sent.isSuccess) {
            cancel(context, ask.id)
            Log.i(TAG, "answered no, from the watch")
        }
        return sent
    }

    private fun offer(context: Context, ask: RustCore.AskQuestion, now: Long) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.channel_questions), NotificationManager.IMPORTANCE_HIGH),
            )
        }
        val computer = HostStore.shownName(context, ask.host)
        val open = Intent(context, AskActivity::class.java)
            .putExtra(EXTRA_HOST, ask.host)
            .putExtra(EXTRA_PORT, ask.port)
            .putExtra(EXTRA_ID, ask.id)
            .putExtra(EXTRA_QUESTION, ask.question)
            .putExtra(EXTRA_EXPIRES, ask.expiresUnix)
            // A plain question carries no approval: leave the key out, since a
            // key holding null still counts as present.
            .apply { ask.approve?.let { putExtra(EXTRA_APPROVE, it) } }
            .apply { ask.stop?.let { putExtra(EXTRA_STOP, it) } }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending = PendingIntent.getActivity(
            context,
            ask.id.hashCode(),
            open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = context.getString(R.string.ask_from_computer, computer)
        val stop = if (ask.approve == null) HardStopRule.parse(ask.stop) else null
        val expandedText = if (stop != null) {
            HardStopRule.notificationText(context.getString(HardStopRule.labelRes(stop.kind)), stop, ask.question)
        } else {
            ask.question
        }
        val hidden = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_pocketdesk)
            .setContentTitle(title)
            .build()
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_pocketdesk)
            .setContentTitle(title)
            .setContentText(ask.question)
            .setStyle(Notification.BigTextStyle().bigText(expandedText))
            .setContentIntent(pending)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(hidden)
            .setTimeoutAfter(((ask.expiresUnix - now) * 1000).coerceAtLeast(1_000))
            .build()
        runCatching { manager.notify(NOTIFICATION_TAG, ask.id.hashCode(), notification) }
            .onFailure { Log.w(TAG, "a question was not offered: ${it.message}") }
        if (!manager.areNotificationsEnabled()) Log.w(TAG, "a question was not offered: notifications are off")
    }
}
