package com.cmf.dynamicisland

import android.app.Notification
import android.content.Intent
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.regex.Pattern

class NotificationListener : NotificationListenerService() {

    private val otpRegex = Pattern.compile("(?i)(?:otp|code|verification|pin|passcode|password)[^0-9]{0,18}(\\d{4,6})\\b|\\b(\\d{4,6})\\b[^a-zA-Z0-9]{0,18}(?:is your|otp|verification|code)")
    private val clockTimeRegex = Pattern.compile("\\b(?:(\\d{1,2}):)?(\\d{1,2}):(\\d{2})\\b")

    private fun extractOtp(title: String, text: String): String? {
        val full = "$title $text"
        val matcher = otpRegex.matcher(full)
        if (matcher.find()) {
            return matcher.group(1) ?: matcher.group(2)
        }
        return null
    }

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

    private fun resolveEventType(
        pkg: String,
        title: String,
        text: String,
        isOngoing: Boolean,
        hasChronometer: Boolean,
        hasTimerActions: Boolean
    ): String? {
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
            lowerPkg.contains("grofers") ||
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
            isClockPackage(lowerPkg) -> {
                if (isOngoing || hasChronometer || hasTimerActions ||
                    combinedText.contains("timer") || combinedText.contains("stopwatch")
                ) {
                    "TIMER"
                } else {
                    null
                }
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
        try {
            activeNotifications?.forEach { sbn ->
                onNotificationPosted(sbn)
            }
        } catch (_: Exception) {}
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg == packageName) return

        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = notification.extras ?: return

        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim() ?: ""
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim() ?: ""
        val shortText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""

        val isClock = isClockPackage(pkg)
        val title = rawTitle.ifEmpty { subText }.ifEmpty { shortText }.ifEmpty {
            if (isClock) "Timer" else ""
        }
        if (title.isEmpty()) return

        val text = when {
            bigText.isNotEmpty() -> bigText
            shortText.isNotEmpty() && shortText != title -> shortText
            subText.isNotEmpty() && subText != title -> subText
            else -> ""
        }

        val isOngoing = (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (notification.flags and Notification.FLAG_NO_CLEAR) != 0
        val hasChronometer = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        val hasTimerActions = notification.actions?.any {
            val a = it.title?.toString()?.lowercase() ?: ""
            a.contains("pause") || a.contains("resume") || a.contains("add 1") || a.contains("stop")
        } == true

        var type = resolveEventType(pkg, title, text, isOngoing, hasChronometer, hasTimerActions) ?: return

        var otpCode: String? = null
        if (type == "SMS" || type == "WHATSAPP") {
            otpCode = extractOtp(title, text)
            if (!otpCode.isNullOrEmpty()) {
                type = "OTP"
            }
        }

        val progress = extras.getInt(Notification.EXTRA_PROGRESS, -1)
        val progressMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 100)
        val normalizedProgress = if (progress >= 0 && progressMax > 0) {
            ((progress * 100f) / progressMax).toInt().coerceIn(0, 100)
        } else {
            -1
        }

        var timerRemainingMs = 0L
        var displayTitle = title
        var displayText = text

        if (type == "OTP") {
            displayTitle = "OTP: $otpCode"
        } else if (type == "TIMER") {
            timerRemainingMs = extractTimerRemainingMs(title, text, notification.`when`)
            val titleHasClock = clockTimeRegex.matcher(title).find()
            val textHasClock = clockTimeRegex.matcher(text).find()
            displayTitle = when {
                !titleHasClock && title.isNotEmpty() -> title
                !textHasClock && text.isNotEmpty() -> text
                else -> "Timer"
            }
            displayText = if (titleHasClock) title else text.ifEmpty { "Running" }
        }

        val intent = Intent("com.cmf.dynamicisland.LIVE_EVENT").apply {
            setPackage(packageName)
            putExtra("type", type)
            putExtra("title", displayTitle)
            putExtra("text", displayText)
            putExtra("pkg", pkg)
            putExtra("progress", normalizedProgress)
            putExtra("otpCode", otpCode ?: "")
            putExtra("whenTime", notification.`when`)
            putExtra("timerRemainingMs", timerRemainingMs)
            putExtra("usesChronometer", hasChronometer)
            putExtra("chronometerCountDown", extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false))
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

        val type = resolveEventType(
            pkg, title, text,
            isOngoing = true,
            hasChronometer = true,
            hasTimerActions = true
        ) ?: return

        val intent = Intent("com.cmf.dynamicisland.REMOVE_EVENT").apply {
            setPackage(packageName)
            putExtra("type", type)
        }
        sendBroadcast(intent)
    }
}
