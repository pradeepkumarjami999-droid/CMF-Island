package com.cmf.dynamicisland

import android.app.Notification
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class NotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg == packageName) return

        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: return
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""

        if (title.isEmpty()) return

        val type = when {
            pkg.contains("whatsapp") -> "WHATSAPP"
            pkg.contains("telegram") -> "TELEGRAM"
            pkg.contains("instagram") -> "INSTAGRAM"
            pkg.contains("messaging") || pkg.contains("mms") || pkg.contains("sms") -> "SMS"
            pkg.contains("dialer") || pkg.contains("telecom") || pkg.contains("incallui") -> "CALL"
            pkg.contains("deskclock") || pkg.contains("clock") -> "TIMER"
            else -> return
        }

        val intent = Intent("com.cmf.dynamicisland.LIVE_EVENT").apply {
            setPackage(packageName)
            putExtra("type", type)
            putExtra("title", title)
            putExtra("text", text)
            putExtra("pkg", pkg)
        }
        sendBroadcast(intent)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg == packageName) return

        val type = when {
            pkg.contains("dialer") || pkg.contains("telecom") || pkg.contains("incallui") -> "CALL"
            pkg.contains("whatsapp") -> "WHATSAPP"
            pkg.contains("telegram") -> "TELEGRAM"
            pkg.contains("instagram") -> "INSTAGRAM"
            pkg.contains("messaging") || pkg.contains("mms") || pkg.contains("sms") -> "SMS"
            pkg.contains("deskclock") || pkg.contains("clock") -> "TIMER"
            else -> return
        }

        val intent = Intent("com.cmf.dynamicisland.REMOVE_EVENT").apply {
            setPackage(packageName)
            putExtra("type", type)
        }
        sendBroadcast(intent)
    }
}
