package com.forgeai.app.overlay

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.forgeai.app.music.ForgeMusicService

/**
 * Optional Notification Listener solely for the "what did I miss?" voice command.
 * Keeps summaries strictly in memory on-device.
 */
class ForgeNotificationListener : NotificationListenerService() {

    companion object {
        @Volatile
        var instance: ForgeNotificationListener? = null
            private set
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (sbn != null && sbn.packageName != packageName) {
            ForgeMusicService.instance?.onDriverNotificationDetected()
        }
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    fun readRecentSummary(limit: Int = 5): String {
        val active: Array<StatusBarNotification> = activeNotifications ?: return "No unread notifications."
        val items = active
            .filter { !it.isOngoing && it.packageName != packageName }
            .take(limit)
            .mapNotNull { sbn ->
                val extras = sbn.notification.extras
                val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
                val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
                when {
                    title.isNotEmpty() && text.isNotEmpty() -> "$title: $text"
                    title.isNotEmpty() -> title
                    text.isNotEmpty() -> text
                    else -> null
                }
            }
        return if (items.isEmpty()) {
            "No unread notifications."
        } else {
            items.joinToString("\n")
        }
    }
}
