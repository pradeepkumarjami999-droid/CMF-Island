package com.cmf.dynamicisland

import android.app.Notification
import android.content.Intent
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.regex.Pattern

class NotificationListener : NotificationListenerService() {

    private val clockTimeRegex = Pattern.compile("\\b(?:(\\d{1,2}):)?(\\d{1,2}):(\\d{2})\\b")

    private fun extractTimerRemainingMs(title: String, text: String, whenTime: Long): Long {
        val matcher = clockTimeRegex.matcher("$title $text")
        if (matcher.find()) {
            val hours = matcher.group(1)?.toLongOrNull() ?: 0L
            val mins = matcher.group(2)?.toLongOrNull() ?: 0L
            val secs = matcher.group(3)?.toLongOrNull() ?: 0L
            val totalMs = ((hours * 3600L) + (mins * 60L) + secs) * 1000L
            if (totalMs > 0L) return totalMs
        }
        val now = System.currentTimeMillis()
        if (whenTime > now) {
            return whenTime - now
        }
        return 0L
    }

    private fun isClockPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.contains("deskclock") || lower.contains("clock")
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
        try {
            activeNotifications?.forEach { sbn ->
                onNotificationPosted(sbn)
            }
        } catch (_: Exception) {}
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg == packageName || !isClockPackage(pkg)) return

        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = notification.extras ?: return

        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim() ?: ""
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim() ?: ""
        val shortText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""

        val title = rawTitle.ifEmpty { subText }.ifEmpty { shortText }.ifEmpty { "Timer" }
        val text = when {
            bigText.isNotEmpty() -> bigText
            shortText.isNotEmpty() && shortText != title -> shortText
            subText.isNotEmpty() && subText != title -> subText
            else -> ""
        }

        val combinedText = "$title $text".lowercase()
        val isOngoing = (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (notification.flags and Notification.FLAG_NO_CLEAR) != 0
        val hasChronometer = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        val hasTimerActions = notification.actions?.any {
            val a = it.title?.toString()?.lowercase() ?: ""
            a.contains("pause") || a.contains("resume") || a.contains("add 1") || a.contains("stop")
        } == true

        if (!isOngoing && !hasChronometer && !hasTimerActions &&
            !combinedText.contains("timer") && !combinedText.contains("stopwatch")
        ) {
            return
        }

        val timerRemainingMs = extractTimerRemainingMs(title, text, notification.`when`)
        val titleHasClock = clockTimeRegex.matcher(title).find()
        val textHasClock = clockTimeRegex.matcher(text).find()

        val displayTitle = when {
            !titleHasClock && title.isNotEmpty() -> title
            !textHasClock && text.isNotEmpty() -> text
            else -> "Timer"
        }
        val displayText = if (titleHasClock) title else text.ifEmpty { "Running" }

        val intent = Intent("com.cmf.dynamicisland.LIVE_EVENT").apply {
            setPackage(packageName)
            putExtra("type", "TIMER")
            putExtra("title", displayTitle)
            putExtra("text", displayText)
            putExtra("pkg", pkg)
            putExtra("whenTime", notification.`when`)
            putExtra("timerRemainingMs", timerRemainingMs)
        }
        sendBroadcast(intent)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (!isClockPackage(pkg)) return

        val intent = Intent("com.cmf.dynamicisland.REMOVE_EVENT").apply {
            setPackage(packageName)
            putExtra("type", "TIMER")
        }
        sendBroadcast(intent)
    }
}
