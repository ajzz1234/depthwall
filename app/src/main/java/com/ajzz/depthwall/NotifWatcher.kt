package com.ajzz.depthwall

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/** Shared count of notifications waiting on the lock screen. Only the number is kept, never the content. */
object NotifState {
    @Volatile
    var count = 0
}

/**
 * Counts the notifications that would pile up on the lock screen, so the wallpaper can move the
 * clock up to make room. Needs "Notification access" to be allowed for this app in system settings.
 */
class NotifWatcher : NotificationListenerService() {

    override fun onListenerConnected() {
        refresh()
    }

    override fun onListenerDisconnected() {
        NotifState.count = 0
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        refresh()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        refresh()
    }

    private fun refresh() {
        val list = try {
            activeNotifications
        } catch (e: Exception) {
            null
        }
        NotifState.count = list?.count { n ->
            val f = n.notification.flags
            !n.isOngoing &&
                (f and Notification.FLAG_GROUP_SUMMARY) == 0 &&
                n.packageName != packageName
        } ?: 0
    }
}
