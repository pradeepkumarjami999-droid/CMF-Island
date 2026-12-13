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
        var latestCallAnswerIntent: PendingIntent? = null
        var latestCallDeclineIntent: PendingIntent? = null
        var isIncomingCall: Boolean = false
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
            var foundAnswer: PendingIntent? = null
            var foundDecline: PendingIntent? = null

            notification.actions?.forEach { action ->
                val actTitle = action.title?.toString()?.lowercase() ?: ""
                when {
                    actTitle.contains("answer") || actTitle.contains("accept") || actTitle.contains("pick") -> {
                        foundAnswer = action.actionIntent
                    }
                    actTitle.contains("decline") || actTitle.contains("reject") ||
                    actTitle.contains("hang") || actTitle.contains("end") || actTitle.contains("dismiss") -> {
                        foundDecline = action.actionIntent
                    }
                }
            }

            // కొన్నిసార్లు బటన్ పేర్లు తెలుగులో ఉన్నా index 0 = Decline, index 1 = Answer గా ఉంటాయి
            val acts = notification.actions
            if (acts != null && acts.size >= 2 && foundAnswer == null && foundDecline == null) {
                foundDecline = acts[0].actionIntent
                foundAnswer = acts[1].actionIntent
            } else if (acts != null && acts.size == 1 && foundDecline == null && foundAnswer == null) {
                foundDecline = acts[0].actionIntent
            }

            latestCallAnswerIntent = foundAnswer
            latestCallDeclineIntent = foundDecline
            isIncomingCall = foundAnswer != null ||
                text.lowercase().contains("incoming") ||
                text.lowercase().contains("calling")

            // డిఫాల్ట్ ఆండ్రాయిడ్ కాల్ బానర్ స్క్రీన్‌పై రాకుండా వెంటనే హైడ్ చేయడం
            try {
                cancelNotification(sbn.key)
            } catch (_: Exception) {}
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    snoozeNotification(sbn.key, 60_000L)
                } catch (_: Exception) {}
            }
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
            putExtra("isIncoming", isIncomingCall)
        }
        sendBroadcast(intent)
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification?,
        rankingMap: RankingMap?,
        reason: Int
    ) {
        val pkg = sbn?.packageName ?: return
        if (pkg == packageName) return

        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""

        val type = resolveEventType(pkg, title, text, isOngoing = true) ?: return

        if (type == "CALL") {
            // మనం బానర్ దాచడానికి cancel/snooze చేసినప్పుడు ఐలాండ్ ఆగిపోకుండా రక్షణ
            if (reason == REASON_SNOOZED || reason == REASON_CANCEL) {
                return
            }
            latestCallContentIntent = null
            latestCallAnswerIntent = null
            latestCallDeclineIntent = null
            isIncomingCall = false
        }

        val intent = Intent("com.cmf.dynamicisland.REMOVE_EVENT").apply {
            setPackage(packageName)
            putExtra("type", type)
        }
        sendBroadcast(intent)
    }
}
