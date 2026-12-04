package dev.pocketdesk.android.ask

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.mutableStateOf
import dev.pocketdesk.android.HostStore
import dev.pocketdesk.android.MainActivity
import dev.pocketdesk.android.Prefs
import dev.pocketdesk.android.R
import dev.pocketdesk.android.bridge.RustCore

/**
 * The "While you were away" summary: reaching the computer after 15 minutes or
 * more apart, the phone asks what waits there ([AwaySummaryRule]) and shows one
 * quiet card on Home and one low-priority notification, private on the lock
 * screen. Nothing when every count is zero.
 */
object AwaySummary {
    private const val CHANNEL = "pocketdesk-away"
    private const val NOTIFICATION_ID = 0x41_57

    /** Looked at no more often than this while linked, so the clock is not written every tick. */
    private const val TOUCH_MS = 60_000L

    /** The counts the Home card shows, or null for no card. */
    val card = mutableStateOf<AwaySummaryRule.Counts?>(null)

    /** Which peer (`address`, `controlPort`) the visible card came from. */
    val cardPeer = mutableStateOf<Pair<String, Int>?>(null)

    /** Called from the notification listener's tick with the computer the phone works with. */
    fun tick(ctx: Context, own: HostStore.Host?) {
        if (own == null || RustCore.controlPeer() != (own.address to own.controlPort)) return
        val app = ctx.applicationContext
        val key = "${own.address}:${own.controlPort}"
        val now = System.currentTimeMillis()
        val last = Prefs.awayLastTogether(app, key)
        if (last > 0 && now - last < TOUCH_MS) return
        Prefs.setAwayLastTogether(app, key, now)
        if (!Prefs.awaySummary(app) || !AwaySummaryRule.shouldAsk(last, now)) return
        val counts = RustCore.sendAwaySummary(own.address, own.controlPort, last / 1000)
            .getOrNull()?.let(AwaySummaryRule::parse) ?: return
        val text = text(app, counts) ?: return
        card.value = counts
        cardPeer.value = own.address to own.controlPort
        notify(app, text)
    }

    /** The one line for [counts], or null when there is nothing to say. */
    fun text(ctx: Context, counts: AwaySummaryRule.Counts): String? {
        val res = ctx.resources
        return AwaySummaryRule.text(
            counts,
            piece = { kind, n ->
                val plural = when (kind) {
                    AwaySummaryRule.Kind.ANSWERS -> R.plurals.away_answers
                    AwaySummaryRule.Kind.ALERTS -> R.plurals.away_alerts
                    AwaySummaryRule.Kind.ASKS -> R.plurals.away_asks
                    AwaySummaryRule.Kind.APPROVALS -> R.plurals.away_approvals
                    AwaySummaryRule.Kind.ACTIONS -> R.plurals.away_actions
                }
                res.getQuantityString(plural, n, n)
            },
            lead = { ctx.getString(R.string.away_text, it) },
        )
    }

    private fun notify(app: Context, text: String) {
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, app.getString(R.string.channel_away), NotificationManager.IMPORTANCE_LOW)
                    .apply { description = app.getString(R.string.channel_away_desc) },
            )
        }
        val open = PendingIntent.getActivity(
            app,
            NOTIFICATION_ID,
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = app.getString(R.string.away_card_title)
        val hidden = Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_pocketdesk)
            .setContentTitle(title)
            .build()
        runCatching {
            manager.notify(
                NOTIFICATION_ID,
                Notification.Builder(app, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_pocketdesk)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setContentIntent(open)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setPublicVersion(hidden)
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }

    /** The card was dismissed. */
    fun dismiss(ctx: Context) {
        card.value = null
        cardPeer.value = null
        runCatching { ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
    }
}
