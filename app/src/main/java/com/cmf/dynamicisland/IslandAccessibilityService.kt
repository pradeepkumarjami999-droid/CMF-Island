package com.cmf.dynamicisland

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

class IslandAccessibilityService : AccessibilityService() {

    companion object {
        var instance: IslandAccessibilityService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Required override; overlay is managed by IslandOverlayService
    }

    override fun onInterrupt() {
        // Required override
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }
}
