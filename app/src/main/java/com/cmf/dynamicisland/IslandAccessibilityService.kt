package com.cmf.dynamicisland

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Build
import android.view.accessibility.AccessibilityEvent

class IslandAccessibilityService : AccessibilityService() {

    companion object {
        var instance: IslandAccessibilityService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // Restart IslandOverlayService so it immediately switches to TYPE_ACCESSIBILITY_OVERLAY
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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }
}
