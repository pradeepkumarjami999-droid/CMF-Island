package com.cmf.dynamicisland

import android.app.Notification
import android.content.Intent
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class NotificationListener : NotificationListenerService() {

    private var lastKey: String? = null
    private var lastTime: Long = 0L

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg == packageName) return

        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: return
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""
        if (title.isEmpty() || title == "WhatsApp") return

        val now = System.currentTimeMillis()
        val key = "$pkg|$title|$text"
        if (key == lastKey && (now - lastTime) < 2000L) return
        lastKey = key
        lastTime = now

        val isWhatsApp = pkg.contains("whatsapp")
        val isCall = notification.category == Notification.CATEGORY_CALL || pkg.contains("dialer") || pkg.contains("telecom")
        val isTimer = notification.category == Notification.CATEGORY_ALARM || pkg.contains("deskclock")
        val isMessage = notification.category == Notification.CATEGORY_MESSAGE

        if (isWhatsApp || isCall || isTimer || isMessage) {
            val type = when {
                isCall -> "CALL"
                isWhatsApp -> "WHATSAPP"
                isTimer -> "TIMER"
                else -> "MSG"
            }

            val serviceIntent = Intent(this, IslandOverlayService::class.java).apply {
                action = "com.cmf.dynamicisland.ACTION_SHOW_ALERT"
                putExtra("type", type)
                putExtra("title", title)
                putExtra("text", text)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(serviceIntent)
                } else {
                    startService(serviceIntent)
                }
            } catch (_: Exception) {}

            val broadcastIntent = Intent("com.cmf.dynamicisland.LIVE_EVENT").apply {
                setPackage(packageName)
                putExtra("type", type)
                putExtra("title", title)
                putExtra("text", text)
            }
            sendBroadcast(broadcastIntent)
        }
    }
}
