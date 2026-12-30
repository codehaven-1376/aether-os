package com.aetheros.app.brain

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Notification listener scaffold (limitation #8): feeds
 * [NotificationBrain.store] only. It never replies, dismisses, or
 * acts — policy lives in [NotificationBrain], action only ever
 * follows an explicit user command through the router. Access is
 * granted by the user in system settings; without it this service
 * simply never binds and summaries say so honestly.
 */
class AetherNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        // Seed with currently active notifications.
        try {
            activeNotifications?.forEach { add(it) }
        } catch (e: Exception) {
            // Permission revoked mid-bind: stay empty, stay honest.
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn?.let { add(it) }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val title = sbn.notification?.extras
            ?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            .orEmpty()
        NotificationBrain.store.remove(sbn.packageName, title)
    }

    private fun add(sbn: StatusBarNotification) {
        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)
            ?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)
            ?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?.toString()
            ?: ""
        val label = try {
            val info = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (e: Exception) {
            sbn.packageName
        }
        NotificationBrain.store.add(
            NotificationItem(
                packageName = sbn.packageName,
                appLabel = label,
                title = title,
                text = text,
                postedAtMs = sbn.postTime,
            ),
        )
    }

    companion object {
        /** True when the user granted notification access to us. */
        fun isAccessGranted(context: android.content.Context): Boolean {
            val enabled = android.provider.Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ) ?: return false
            return enabled.split(':').any {
                it.contains(context.packageName)
            }
        }
    }
}
