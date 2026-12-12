package com.cmf.dynamicisland

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Build
import android.view.accessibility.AccessibilityEvent

class IslandAccessibilityService : AccessibilityService() {

    companion object {
        var instance: IslandAccessibilityService? = null
        var currentForegroundPackage: String = ""
        var onScreenTouchedOutside: (() -> Unit)? = null

        fun resolveForegroundPackage(): String {
            val activePkg = try {
                instance?.rootInActiveWindow?.packageName?.toString()
            } catch (_: Exception) {
                null
            }
            if (!activePkg.isNullOrEmpty() &&
                activePkg != "com.cmf.dynamicisland" &&
                !activePkg.contains("systemui")) {
                currentForegroundPackage = activePkg
            }
            return currentForegroundPackage
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val serviceIntent = Intent(this, IslandOverlayService::class.java)
        try {
            stopService(serviceIntent)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
        } catch (_: Exception) {}
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val prevPkg = currentForegroundPackage
        val eventPkg = event.packageName?.toString()
        if (!eventPkg.isNullOrEmpty() &&
            eventPkg != packageName &&
            !eventPkg.contains("systemui") &&
            !eventPkg.contains("inputmethod")) {
            currentForegroundPackage = eventPkg
        } else {
            resolveForegroundPackage()
        }

        if (currentForegroundPackage != prevPkg) {
            sendBroadcast(Intent("com.cmf.dynamicisland.FOREGROUND_CHANGED").setPackage(packageName))
        }

        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            if (eventPkg != packageName) {
                onScreenTouchedOutside?.invoke()
            }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }
}
