package com.cmf.dynamicisland

import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class NotificationListener : NotificationListenerService() {

    companion object {
        var latestCallContentIntent: PendingIntent? = null
    }

    private fun resolveEventType(pkg: String, title: String, text: String, isOngoing: Boolean): String? {
        val lowerPkg = pkg.lowercase()
        val combinedText = "$title $text".lowercase()

        return when {
            lowerPkg == "com.google.android.apps.maps" -> {
                if (isOngoing) "NAVIGATION" else null
            }
            lowerPkg.contains("swiggy") ||
            lowerPkg.contains("zomato") ||
            lowerPkg.contains("ubercab") ||
            lowerPkg.contains("olacabs") ||
            lowerPkg.contains("rapido") ||
            lowerPkg.contains("grofers") || // Blinkit
            lowerPkg.contains("zepto") -> {
                if (isOngoing) "DELIVERY" else null
            }
            lowerPkg == "com.android.systemui" &&
                (combinedText.contains("screen record") || combinedText.contains("recording screen")) -> {
                "RECORDING"
            }
            lowerPkg.contains("whatsapp") -> "WHATSAPP"
            lowerPkg.contains("telegram") -> "TELEGRAM"
            lowerPkg.contains("instagram") -> "INSTAGRAM"
            lowerPkg.contains("messaging") || lowerPkg.contains("mms") || lowerPkg.contains("sms") -> "SMS"
            lowerPkg.contains("dialer") || lowerPkg.contains("telecom") || lowerPkg.contains("incallui") -> "CALL"
            lowerPkg.contains("deskclock") || lowerPkg.contains("clock") -> {
                if (isOngoing) "TIMER" else null
            }
            else -> null
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        if (!IslandOverlayService.isRunning) {
            try {
                val serviceIntent = Intent(this, IslandOverlayService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(serviceIntent)
                } else {
                    startService(serviceIntent)
                }
            } catch (_: Exception) {}
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg == packageName) return

        val notification = sbn.notification ?: return
        // గ్రూప్ సమ్మరీ డూప్లికేట్ నోటిఫికేషన్‌లను వదిలేయడం
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = notification.extras ?: return

        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim() ?: ""
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim() ?: ""
        val shortText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""

        val title = rawTitle.ifEmpty { subText }
        if (title.isEmpty()) return

        val text = when {
            bigText.isNotEmpty() -> bigText
            shortText.isNotEmpty() -> shortText
            else -> subText
        }

        val isOngoing = (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val type = resolveEventType(pkg, title, text, isOngoing) ?: return

        if (type == "CALL") {
            latestCallContentIntent = notification.contentIntent
        }

        val progress = extras.getInt(Notification.EXTRA_PROGRESS, -1)
        val progressMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 100)
        val normalizedProgress = if (progress >= 0 && progressMax > 0) {
            ((progress * 100f) / progressMax).toInt().coerceIn(0, 100)
        } else {
            -1
        }

        val intent = Intent("com.cmf.dynamicisland.LIVE_EVENT").apply {
            setPackage(packageName)
            putExtra("type", type)
            putExtra("title", title)
            putExtra("text", text)
            putExtra("pkg", pkg)
            putExtra("progress", normalizedProgress)
        }
        sendBroadcast(intent)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg == packageName) return

        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""

        val type = resolveEventType(pkg, title, text, isOngoing = true) ?: return

        if (type == "CALL") {
            latestCallContentIntent = null
        }

        val intent = Intent("com.cmf.dynamicisland.REMOVE_EVENT").apply {
            setPackage(packageName)
            putExtra("type", type)
        }
        sendBroadcast(intent)
    }
}
