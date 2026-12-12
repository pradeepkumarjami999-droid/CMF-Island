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

        val isWhatsApp = pkg.contains("whatsapp")
        val isCall = sbn.notification.category == Notification.CATEGORY_CALL || pkg.contains("dialer") || pkg.contains("telecom")
        val isTimer = sbn.notification.category == Notification.CATEGORY_ALARM || pkg.contains("deskclock")
        val isMessage = sbn.notification.category == Notification.CATEGORY_MESSAGE

        if (isWhatsApp || isCall || isTimer || isMessage) {
            val type = when {
                isCall -> "CALL"
                isWhatsApp -> "WHATSAPP"
                isTimer -> "TIMER"
                else -> "MSG"
            }
            val intent = Intent("com.cmf.dynamicisland.LIVE_EVENT").apply {
                setPackage(packageName)
                putExtra("type", type)
                putExtra("title", title)
                putExtra("text", text)
            }
            sendBroadcast(intent)
        }
    }
}
