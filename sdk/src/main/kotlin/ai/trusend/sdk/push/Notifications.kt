package ai.trusend.sdk.push

import ai.trusend.sdk.R
import ai.trusend.sdk.TruSendActivity
import ai.trusend.sdk.home.Route
import ai.trusend.sdk.sync.Destination
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/** The notifications of the SDK: one per conversation, a new reply takes the place of the previous one. Any thread. */
internal object Notifications {
    private const val CHANNEL = "ai.trusend.sdk"

    /** By this process. For a moment after `notify` the system does not list a notification yet. */
    private val shown = HashSet<String>()

    private fun tag(chatId: Long?) = "$CHANNEL:${chatId ?: "test"}"

    /**
     * @param channel its name in the settings of the phone.
     * @return `false`: the person has not allowed notifications for this app.
     */
    @SuppressLint("MissingPermission")
    fun show(context: Context, push: PushPayload.Shown, channel: String, @DrawableRes icon: Int?): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        // Every time: an existing channel only gets the name in the current language.
        manager.createNotificationChannel(NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_HIGH).setName(channel).build())
        val message = push as? PushPayload.Message
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(icon ?: R.drawable.trusend_notification)
            .setContentTitle(push.title).setContentText(push.body).setStyle(NotificationCompat.BigTextStyle().bigText(push.body))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE).setNumber(message?.unread ?: 0)
            // Before Android 8, where there are no channels.
            .setPriority(NotificationCompat.PRIORITY_HIGH).setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true).setContentIntent(tap(context, message?.chatId))
            .build()
        val tag = tag(message?.chatId)
        synchronized(shown) { shown += tag }
        manager.notify(tag, 0, notification)
        return true
    }

    /** The conversation over the app's first screen, so that Back leads into the app; without a conversation, the app. */
    private fun tap(context: Context, chatId: Long?): PendingIntent? {
        // The same intent as the launcher's: an app that is already open comes to the front as it was left.
        val app = context.packageManager.getLaunchIntentForPackage(context.packageName)?.component
            ?.let { Intent.makeMainActivity(it).addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED) }
        // The action tells the intents of two conversations apart: the system does not look at the extras.
        val chat = chatId?.let { TruSendActivity.intent(context, Route.Chat(Destination.Chat(it))).setAction(tag(it)) }
        val screens = listOfNotNull(app, chat).toTypedArray()
        screens.firstOrNull()?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return null
        return PendingIntent.getActivities(context, 0, screens, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** @param chatId `null`: all of them. The app's own notifications stay. */
    fun hide(context: Context, chatId: Long?) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (chatId != null) return manager.cancel(tag(chatId), 0)
        val listed = manager.activeNotifications.mapNotNull { it.tag }.filter { it.startsWith("$CHANNEL:") }
        val tags = synchronized(shown) { (listed + shown).also { shown.clear() } }
        for (tag in tags) manager.cancel(tag, 0)
    }
}
