package dev.pocketdesk.android.ask

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import dev.pocketdesk.android.R
import java.util.concurrent.atomic.AtomicInteger

/** FRIDAY's answer, left as a notification when the chat was closed before it came. */
object AskAnswerNotification {
    private const val CHANNEL = "channel_ask_friday"
    private val nextId = AtomicInteger(1)

    fun post(ctx: Context, answer: String, key: String? = null) {
        val manager = ensureChannel(ctx) ?: return
        val id = notificationId(key)
        val copy = PendingIntent.getBroadcast(
            ctx,
            id,
            Intent(ctx, AskCopyReceiver::class.java)
                .putExtra(AskCopyReceiver.EXTRA_ANSWER, answer)
                .putExtra(AskCopyReceiver.EXTRA_NOTIFICATION_ID, id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val hidden = newBuilder(ctx)
            .setSmallIcon(R.drawable.ic_stat_pocketdesk)
            .setContentTitle(ctx.getString(R.string.ask_friday_response_title))
            .build()
        manager.notify(
            id,
            newBuilder(ctx)
                .setSmallIcon(R.drawable.ic_stat_pocketdesk)
                .setContentTitle(ctx.getString(R.string.ask_friday_response_title))
                .setContentText(answer)
                .setStyle(Notification.BigTextStyle().bigText(answer))
                .addAction(Notification.Action.Builder(null, ctx.getString(R.string.ask_friday_copy), copy).build())
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(hidden)
                .setAutoCancel(true)
                .build(),
        )
    }

    /** Plain private-safe notice when a queued question expired or failed while the chat was closed. */
    fun postNotice(ctx: Context, title: String, message: String, key: String? = null) {
        val manager = ensureChannel(ctx) ?: return
        val id = notificationId(key)
        val hidden = newBuilder(ctx)
            .setSmallIcon(R.drawable.ic_stat_pocketdesk)
            .setContentTitle(title)
            .build()
        manager.notify(
            id,
            newBuilder(ctx)
                .setSmallIcon(R.drawable.ic_stat_pocketdesk)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(Notification.BigTextStyle().bigText(message))
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(hidden)
                .setAutoCancel(true)
                .build(),
        )
    }

    private fun notificationId(key: String?): Int =
        key?.hashCode() ?: ((System.currentTimeMillis() % 100000).toInt() * 31 + nextId.getAndIncrement())

    private fun ensureChannel(ctx: Context): NotificationManager? {
        val manager = ctx.getSystemService(NotificationManager::class.java) ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, ctx.getString(R.string.channel_ask_friday), NotificationManager.IMPORTANCE_HIGH)
                    .apply { description = ctx.getString(R.string.channel_ask_friday_desc) },
            )
        }
        return manager
    }

    private fun newBuilder(ctx: Context): Notification.Builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Notification.Builder(ctx, CHANNEL)
    } else {
        @Suppress("DEPRECATION")
        Notification.Builder(ctx)
    }
}
