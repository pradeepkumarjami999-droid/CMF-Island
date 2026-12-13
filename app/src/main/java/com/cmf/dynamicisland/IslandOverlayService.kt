package com.cmf.dynamicisland

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageStatsManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.telecom.TelecomManager
import android.text.TextUtils
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Space
import android.widget.TextView
import kotlin.math.abs

class IslandOverlayService : Service() {

    companion object {
        @Volatile
        var isRunning = false
        private var activeHostRef: FrameLayout? = null
        private var activeWmRef: WindowManager? = null

        fun removeAnyExistingOverlay() {
            val oldHost = activeHostRef
            val oldWm = activeWmRef
            if (oldHost != null && oldWm != null) {
                try {
                    oldWm.removeViewImmediate(oldHost)
                } catch (_: Exception) {
                    try { oldWm.removeView(oldHost) } catch (_: Exception) {}
                }
            }
            activeHostRef = null
            activeWmRef = null
        }
    }

    data class IslandItem(
        val id: String,
        val type: String,
        val title: String,
        val subtitle: String,
        val sourcePkg: String,
        val art: Bitmap? = null,
        val expiresAt: Long = 0L,
        val progress: Int = -1
    )

    private var windowManager: WindowManager? = null
    private var windowHost: FrameLayout? = null
    private var isWindowAttached = false

    private lateinit var rootContainer: LinearLayout
    private lateinit var pillBackground: GradientDrawable
    private lateinit var windowParams: WindowManager.LayoutParams

    private lateinit var compactRow: LinearLayout
    private lateinit var leftIcon: ImageView
    private lateinit var leftBadgeText: TextView
    private lateinit var rightBadgeText: TextView
    private lateinit var waveformContainer: LinearLayout
    private lateinit var callControlsContainer: LinearLayout
    private lateinit var btnCompactDecline: TextView
    private lateinit var btnCompactAnswer: TextView

    private val waveBars = mutableListOf<View>()
    private var waveAnimator: ValueAnimator? = null

    private lateinit var expandedStackContainer: LinearLayout

    private var isExpanded = false
    private var isVisible = false
    private var activeIndex = 0
    private var dismissedSongTitle: String? = null
    private var lastCheckedFg = ""
    private var lastPlayingTimestamp: Long = 0L

    private val items = mutableListOf<IslandItem>()
    private var activeController: MediaController? = null
    private var wasCharging = false
    private var isTorchOn = false
    private var maxTorchStrength = 1
    private var currentTorchStrength = 1
    private var rearCameraId: String? = null
    private lateinit var cameraManager: CameraManager

    private val handler = Handler(Looper.getMainLooper())

    private val expiryChecker = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val removed = items.removeAll { it.expiresAt in 1..now }

            refreshMediaControllerIfNeeded()
            syncSystemItems()

            val currentFg = getForegroundAppFallback().lowercase()
            val fgChanged = currentFg.isNotEmpty() && currentFg != lastCheckedFg
            if (fgChanged) {
                lastCheckedFg = currentFg
            }

            if (getVisibleItems().isEmpty()) {
                isExpanded = false
            }
            renderIsland(animateBounds = removed)
            handler.postDelayed(this, 500L)
        }
    }

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == rearCameraId) {
                isTorchOn = enabled
                if (!enabled) currentTorchStrength = 1
                syncSystemItems()
                renderIsland(animateBounds = true)
            }
        }
    }

    private val mediaCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            val st = state?.state
            if (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING || st == PlaybackState.STATE_CONNECTING) {
                lastPlayingTimestamp = System.currentTimeMillis()
            }
            syncSystemItems()
            renderIsland(animateBounds = false)
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            val newTitle = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            if (newTitle != null && newTitle != dismissedSongTitle) {
                dismissedSongTitle = null
                lastPlayingTimestamp = System.currentTimeMillis()
            }
            syncSystemItems()
            renderIsland(animateBounds = false)
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                             status == BatteryManager.BATTERY_STATUS_FULL
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1

            if (isCharging && !wasCharging && level >= 0) {
                upsertItem(IslandItem("BAT", "SYSTEM", "Charging", "$level%", "", expiresAt = System.currentTimeMillis() + 4000L))
            } else if (!isCharging && level in 1..20 && wasCharging) {
                upsertItem(IslandItem("BAT", "SYSTEM", "Low Battery", "$level% remaining", "", expiresAt = System.currentTimeMillis() + 4000L))
            }
            wasCharging = isCharging
        }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    val name = try { device?.name } catch (_: SecurityException) { null } ?: "Audio Device"
                    upsertItem(IslandItem("BT", "SYSTEM", "Connected", name, "", expiresAt = System.currentTimeMillis() + 4000L))
                }
                BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_CONNECTION_STATE, -1)
                    if (state == BluetoothAdapter.STATE_CONNECTED) {
                        upsertItem(IslandItem("BT", "SYSTEM", "Bluetooth", "Connected", "", expiresAt = System.currentTimeMillis() + 4000L))
                    }
                }
            }
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "com.cmf.dynamicisland.LIVE_EVENT" -> {
                    val type = intent.getStringExtra("type") ?: return
                    val title = intent.getStringExtra("title") ?: return
                    val text = intent.getStringExtra("text") ?: ""
                    val progress = intent.getIntExtra("progress", -1)
                    val pkg = intent.getStringExtra("pkg") ?: when (type) {
                        "WHATSAPP" -> "com.whatsapp"
                        "TELEGRAM" -> "org.telegram"
                        "INSTAGRAM" -> "com.instagram"
                        "NAVIGATION" -> "com.google.android.apps.maps"
                        "SMS" -> "messaging"
                        else -> ""
                    }
                    val persistentTypes = setOf(
                        "WHATSAPP", "TELEGRAM", "INSTAGRAM", "SMS", "CALL",
                        "NAVIGATION", "DELIVERY", "TIMER", "RECORDING"
                    )
                    val expiry = if (type in persistentTypes) 0L else System.currentTimeMillis() + 5000L
                    upsertItem(IslandItem("MSG_$type", type, title, text, pkg, expiresAt = expiry, progress = progress))
                }
                "com.cmf.dynamicisland.REMOVE_EVENT" -> {
                    val type = intent.getStringExtra("type") ?: return
                    val removed = items.removeAll { it.type == type }
                    if (removed) {
                        if (getVisibleItems().isEmpty()) isExpanded = false
                        renderIsland(animateBounds = true)
                    }
                }
                "com.cmf.dynamicisland.FOREGROUND_CHANGED" -> {
                    val fg = getForegroundAppFallback().lowercase()
                    val nonAutoDismissTypes = setOf("MUSIC", "NAVIGATION", "DELIVERY", "TIMER", "RECORDING", "CALL")
                    if (fg.isNotEmpty()) {
                        items.removeAll {
                            it.sourcePkg.isNotEmpty() &&
                            it.type !in nonAutoDismissTypes &&
                            fg.contains(it.sourcePkg.lowercase())
                        }
                    }
                    if (getVisibleItems().isEmpty()) {
                        isExpanded = false
                    }
                    renderIsland(animateBounds = false)
                }
                "com.cmf.dynamicisland.UPDATE_STYLE" -> {
                    applyGlassStyle()
                }
            }
        }
    }

    private fun upsertItem(newItem: IslandItem) {
        items.removeAll { it.id == newItem.id }
        items.add(0, newItem)
        activeIndex = 0
        renderIsland(animateBounds = true)
    }

    private fun syncSystemItems() {
        items.removeAll { it.id == "TORCH" || it.id == "MUSIC" }

        if (isTorchOn) {
            val sub = if (maxTorchStrength > 1) "Hold to adjust brightness" else "Tap to turn off"
            items.add(0, IslandItem("TORCH", "TORCH", "Torch ON", sub, ""))
        }

        val state = activeController?.playbackState?.state
        val now = System.currentTimeMillis()
        val isActiveState = state == PlaybackState.STATE_PLAYING ||
            state == PlaybackState.STATE_BUFFERING ||
            state == PlaybackState.STATE_CONNECTING ||
            state == PlaybackState.STATE_FAST_FORWARDING ||
            state == PlaybackState.STATE_REWINDING ||
            state == PlaybackState.STATE_SKIPPING_TO_NEXT ||
            state == PlaybackState.STATE_SKIPPING_TO_PREVIOUS

        if (isActiveState) {
            lastPlayingTimestamp = now
        }

        val isTransitioning = !isActiveState && (now - lastPlayingTimestamp in 1..10_000L)

        if (isActiveState || isTransitioning) {
            val meta = activeController?.metadata
            val songTitle = meta?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "Music"
            if (songTitle != dismissedSongTitle) {
                val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "Playing"
                val art: Bitmap? = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                    ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                val mediaPkg = activeController?.packageName ?: ""
                items.add(IslandItem("MUSIC", "MUSIC", songTitle, artist, mediaPkg, art))
            }
        }
    }

    private fun applyGlassStyle() {
        val density = resources.displayMetrics.density
        val prefs = getSharedPreferences("island_prefs", Context.MODE_PRIVATE)
        val alpha = prefs.getInt("bg_alpha", 175).coerceIn(75, 245)

        val topSheen = Color.argb((alpha * 0.88f).toInt(), 28, 30, 36)
        val midGlass = Color.argb(alpha, 12, 13, 16)
        val bottomDepth = Color.argb((alpha * 0.96f).toInt(), 6, 7, 9)

        pillBackground.orientation = GradientDrawable.Orientation.TOP_BOTTOM
        pillBackground.colors = intArrayOf(topSheen, midGlass, bottomDepth)
        pillBackground.setStroke(
            (1.2f * density).toInt().coerceAtLeast(1),
            Color.argb(115, 255, 255, 255)
        )
    }

    private fun createCircleCallButton(symbol: String, bgColor: String, sizePx: Int): TextView {
        return TextView(this).apply {
            text = symbol
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                setMargins((4 * resources.displayMetrics.density).toInt(), 0, 0, 0)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(bgColor))
            }
            isClickable = true
        }
    }

    private fun answerActiveCall() {
        val optionsBundle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
                .toBundle()
        } else {
            null
        }

        try {
            val ansPi = NotificationListener.latestCallAnswerIntent
            if (ansPi != null) {
                sendPendingIntentWithBypass(ansPi, optionsBundle)
                NotificationListener.isIncomingCall = false
                renderIsland(animateBounds = true)
                return
            }
        } catch (_: Exception) {}

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
            ) {
                val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                @Suppress("DEPRECATION")
                tm.acceptRingingCall()
                NotificationListener.isIncomingCall = false
                renderIsland(animateBounds = true)
            }
        } catch (_: Exception) {}
    }

    private fun declineOrEndActiveCall() {
        val optionsBundle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
                .toBundle()
        } else {
            null
        }

        try {
            val decPi = NotificationListener.latestCallDeclineIntent
            if (decPi != null) {
                sendPendingIntentWithBypass(decPi, optionsBundle)
                items.removeAll { it.type == "CALL" }
                NotificationListener.isIncomingCall = false
                renderIsland(animateBounds = true)
                return
            }
        } catch (_: Exception) {}

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
            ) {
                val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                @Suppress("DEPRECATION")
                tm.endCall()
                items.removeAll { it.type == "CALL" }
                NotificationListener.isIncomingCall = false
                renderIsland(animateBounds = true)
            }
        } catch (_: Exception) {}
    }

    override fun onCreate() {
        super.onCreate()
        removeAnyExistingOverlay()
        isRunning = true
        startForegroundNotification()

        IslandAccessibilityService.onScreenTouchedOutside = {
            handler.post {
                if (isExpanded) {
                    isExpanded = false
                    renderIsland(animateBounds = true)
                }
            }
        }

        cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
        try {
            rearCameraId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            rearCameraId?.let { id ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    maxTorchStrength = cameraManager.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1
                }
            }
            cameraManager.registerTorchCallback(torchCallback, handler)
        } catch (_: Exception) {}

        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val host = FrameLayout(this).apply {
            visibility = View.GONE
            clipChildren = false
            clipToPadding = false
            setPadding(dp(24), 0, dp(24), dp(12))
        }
        windowHost = host

        pillBackground = GradientDrawable().apply {
            cornerRadius = dp(36).toFloat()
        }
        applyGlassStyle()

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = pillBackground
            elevation = dp(10).toFloat()
            setPadding(dp(15), dp(10), dp(15), dp(10))
            minimumHeight = dp(42)
            isClickable = true
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
        }

        val sideWidth = dp(86)
        val cameraHoleWidth = dp(28)

        compactRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val leftBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(sideWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        leftIcon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
            scaleType = ImageView.ScaleType.CENTER_CROP
        }

        leftBadgeText = TextView(this).apply {
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 0f, 1f, Color.argb(160, 0, 0, 0))
            setPadding(dp(6), 0, 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        leftBox.addView(leftIcon)
        leftBox.addView(leftBadgeText)

        val cameraGap = Space(this).apply {
            layoutParams = LinearLayout.LayoutParams(cameraHoleWidth, dp(24))
        }

        val rightBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(sideWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        rightBadgeText = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E4E4E7"))
            setShadowLayer(4f, 0f, 1f, Color.argb(160, 0, 0, 0))
            gravity = Gravity.END
            maxLines = 1
        }

        waveformContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        waveBars.clear()
        for (i in 0 until 4) {
            val bar = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(3), dp(14)).apply {
                    setMargins(dp(2), 0, 0, 0)
                }
                background = GradientDrawable().apply {
                    cornerRadius = dp(2).toFloat()
                    setColor(Color.parseColor("#4ADE80"))
                }
            }
            waveBars.add(bar)
            waveformContainer.addView(bar)
        }

        callControlsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        btnCompactDecline = createCircleCallButton("✕", "#EF4444", dp(26)).apply {
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                declineOrEndActiveCall()
            }
        }
        btnCompactAnswer = createCircleCallButton("✓", "#22C55E", dp(26)).apply {
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                answerActiveCall()
            }
        }
        callControlsContainer.addView(btnCompactDecline)
        callControlsContainer.addView(btnCompactAnswer)

        rightBox.addView(rightBadgeText)
        rightBox.addView(waveformContainer)
        rightBox.addView(callControlsContainer)

        compactRow.addView(leftBox)
        compactRow.addView(cameraGap)
        compactRow.addView(rightBox)

        expandedStackContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            setPadding(dp(12), dp(12), dp(12), dp(10))
            minimumWidth = dp(325)
        }

        rootContainer.addView(compactRow)
        rootContainer.addView(expandedStackContainer)
        host.addView(rootContainer)

        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                rootContainer.animate().cancel()
                rootContainer.pivotX = rootContainer.width / 2f
                rootContainer.pivotY = rootContainer.height / 2f
                rootContainer.animate().scaleX(0.95f).scaleY(0.95f).setDuration(80).start()
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                rootContainer.animate().scaleX(1f).scaleY(1f).setDuration(100).start()
                rootContainer.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                val visibleList = getVisibleItems()
                if (isExpanded) {
                    isExpanded = false
                    renderIsland(animateBounds = true)
                } else if (visibleList.isNotEmpty()) {
                    val current = visibleList[activeIndex.coerceIn(0, visibleList.size - 1)]
                    openItemApp(current)
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                rootContainer.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                rootContainer.scaleX = 1f
                rootContainer.scaleY = 1f
                isExpanded = !isExpanded
                renderIsland(animateBounds = true)
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                val diffX = e2.x - (e1?.x ?: e2.x)
                val diffY = e2.y - (e1?.y ?: e2.y)
                if (abs(diffX) > abs(diffY) * 1.5f && abs(diffX) > dp(60) && abs(velocityX) > 250f) {
                    val dir = if (diffX > 0) 1f else -1f
                    val visibleList = getVisibleItems()
                    if (visibleList.size > 1) {
                        rootContainer.animate()
                            .translationX(dir * dp(120).toFloat())
                            .alpha(0f)
                            .setDuration(140)
                            .setListener(object : AnimatorListenerAdapter() {
                                override fun onAnimationEnd(animation: Animator) {
                                    rootContainer.animate().setListener(null)
                                    activeIndex = if (diffX < 0) {
                                        (activeIndex + 1) % visibleList.size
                                    } else {
                                        (activeIndex - 1 + visibleList.size) % visibleList.size
                                    }
                                    rootContainer.translationX = -dir * dp(100).toFloat()
                                    renderIsland(animateBounds = false)
                                    rootContainer.animate()
                                        .translationX(0f)
                                        .alpha(1f)
                                        .scaleX(1f)
                                        .scaleY(1f)
                                        .setDuration(240)
                                        .setInterpolator(OvershootInterpolator(1.1f))
                                        .start()
                                }
                            })
                            .start()
                    } else if (visibleList.size == 1) {
                        val targetItem = visibleList[0]
                        rootContainer.animate()
                            .translationX(dir * dp(260).toFloat())
                            .alpha(0f)
                            .setDuration(200)
                            .setListener(object : AnimatorListenerAdapter() {
                                override fun onAnimationEnd(animation: Animator) {
                                    rootContainer.animate().setListener(null)
                                    rootContainer.translationX = 0f
                                    rootContainer.alpha = 1f
                                    rootContainer.scaleX = 1f
                                    rootContainer.scaleY = 1f
                                    removeItem(targetItem)
                                }
                            })
                            .start()
                    }
                    return true
                }
                return false
            }
        })

        rootContainer.setOnTouchListener { v, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                if (isExpanded) {
                    isExpanded = false
                    renderIsland(animateBounds = true)
                }
                return@setOnTouchListener true
            }
            val handled = gestureDetector.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }
            handled || true
        }

        attachWindowSafely()

        try {
            registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val btFilter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
            }
            registerReceiver(bluetoothReceiver, btFilter)

            val stateFilter = IntentFilter().apply {
                addAction("com.cmf.dynamicisland.LIVE_EVENT")
                addAction("com.cmf.dynamicisland.REMOVE_EVENT")
                addAction("com.cmf.dynamicisland.FOREGROUND_CHANGED")
                addAction("com.cmf.dynamicisland.UPDATE_STYLE")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(stateReceiver, stateFilter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(stateReceiver, stateFilter)
            }
        } catch (_: Exception) {}

        handler.post(expiryChecker)
        setupMediaListener()
    }

    private fun startWaveformAnimation() {
        if (waveAnimator?.isRunning == true) return
        waveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 600L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { anim ->
                val f = anim.animatedFraction
                waveBars.forEachIndexed { idx, bar ->
                    val phase = ((f + idx * 0.25f) % 1f)
                    bar.scaleY = 0.35f + (0.65f * abs(phase * 2f - 1f))
                }
            }
            start()
        }
    }

    private fun stopWaveformAnimation() {
        waveAnimator?.cancel()
        waveAnimator = null
    }

    private fun attachWindowSafely() {
        if (isWindowAttached) return
        val host = windowHost ?: return
        removeAnyExistingOverlay()

        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val accService = IslandAccessibilityService.instance
        val canDrawOverlay = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

        val overlayType = when {
            accService != null -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            canDrawOverlay -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> return
        }

        val wm = (accService?.getSystemService(WINDOW_SERVICE) ?: getSystemService(WINDOW_SERVICE)) as WindowManager
        windowManager = wm

        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        val finalFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            baseFlags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
        } else {
            baseFlags
        }

        windowParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            finalFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(36)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                blurBehindRadius = dp(24)
            }
        }

        try {
            wm.addView(host, windowParams)
            isWindowAttached = true
            activeHostRef = host
            activeWmRef = wm
        } catch (_: Exception) {
            isWindowAttached = false
        }
    }

    private fun getForegroundAppFallback(): String {
        val fg = IslandAccessibilityService.resolveForegroundPackage()
        if (fg.isNotEmpty()) return fg
        return try {
            val usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val now = System.currentTimeMillis()
            val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 3_600_000L, now)
            stats?.maxByOrNull { it.lastTimeUsed }?.packageName ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun getVisibleItems(): List<IslandItem> {
        val fg = getForegroundAppFallback().lowercase()
        if (fg.isEmpty()) return items

        return items.filter { item ->
            when (item.type) {
                "CALL" -> true
                "MUSIC" -> {
                    val activeMediaPkg = activeController?.packageName?.lowercase() ?: ""
                    val isMusicAppOpen = fg.contains("youtube") ||
                        fg.contains("revanced") ||
                        fg.contains("rvx") ||
                        fg.contains("spotify") ||
                        fg.contains("jiosaavn") ||
                        fg.contains("wynk") ||
                        fg.contains("gaana") ||
                        fg.contains("amazon.mp3") ||
                        (activeMediaPkg.isNotEmpty() && (fg.contains(activeMediaPkg) || activeMediaPkg.contains(fg))) ||
                        (item.sourcePkg.isNotEmpty() && fg.contains(item.sourcePkg.lowercase()))
                    !isMusicAppOpen
                }
                "WHATSAPP" -> !fg.contains("whatsapp")
                "TELEGRAM" -> !fg.contains("telegram")
                "INSTAGRAM" -> !fg.contains("instagram")
                "SMS" -> !fg.contains("messaging") && !fg.contains("mms") && !fg.contains("sms")
                else -> {
                    val src = item.sourcePkg.lowercase()
                    src.isEmpty() || (!fg.contains(src) && !src.contains(fg))
                }
            }
        }
    }

    private fun removeItem(item: IslandItem) {
        items.removeAll { it.id == item.id }
        if (item.id == "MUSIC") {
            dismissedSongTitle = item.title
        } else if (item.id == "TORCH") {
            try { rearCameraId?.let { cameraManager.setTorchMode(it, false) } } catch (_: Exception) {}
        }
        if (getVisibleItems().isEmpty()) {
            isExpanded = false
        }
        renderIsland(animateBounds = true)
    }

    private fun sendPendingIntentWithBypass(pi: PendingIntent, optionsBundle: android.os.Bundle?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && optionsBundle != null) {
            pi.send(this, 0, null, null, null, null, optionsBundle)
        } else {
            pi.send()
        }
    }

    private fun openItemApp(item: IslandItem) {
        if (item.id == "TORCH") {
            isExpanded = false
            renderIsland(animateBounds = false)
            try { rearCameraId?.let { cameraManager.setTorchMode(it, false) } } catch (_: Exception) {}
            return
        }

        val optionsBundle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
                .toBundle()
        } else {
            null
        }

        if (item.type == "CALL") {
            try {
                val callPi = NotificationListener.latestCallContentIntent
                if (callPi != null) {
                    sendPendingIntentWithBypass(callPi, optionsBundle)
                    isExpanded = false
                    return
                }
            } catch (_: Exception) {}

            try {
                val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                @Suppress("DEPRECATION")
                tm.showInCallScreen(false)
                isExpanded = false
                return
            } catch (_: Exception) {}
        }

        if (item.type == "MUSIC") {
            try {
                val sessionIntent = activeController?.sessionActivity
                if (sessionIntent != null) {
                    sendPendingIntentWithBypass(sessionIntent, optionsBundle)
                    isExpanded = false
                    return
                }
            } catch (_: Exception) {}
        }

        val candidatePackages = when (item.type) {
            "WHATSAPP" -> listOf("com.whatsapp", "com.whatsapp.w4b")
            "TELEGRAM" -> listOf("org.telegram.messenger", "org.thunderdog.challegram")
            "INSTAGRAM" -> listOf("com.instagram.android")
            "NAVIGATION" -> listOf("com.google.android.apps.maps")
            "MUSIC" -> listOfNotNull(
                activeController?.packageName,
                item.sourcePkg.ifEmpty { null },
                "app.revanced.android.apps.youtube.music",
                "app.rvx.android.apps.youtube.music",
                "com.google.android.apps.youtube.music",
                "com.google.android.youtube"
            )
            else -> listOfNotNull(item.sourcePkg.ifEmpty { null })
        }

        for (pkg in candidatePackages) {
            if (pkg.isBlank()) continue
            val launch = packageManager.getLaunchIntentForPackage(pkg) ?: continue
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            try {
                val pi = PendingIntent.getActivity(
                    this,
                    pkg.hashCode(),
                    launch,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                sendPendingIntentWithBypass(pi, optionsBundle)
                isExpanded = false
                return
            } catch (_: Exception) {
                try {
                    IslandAccessibilityService.instance?.startActivity(launch) ?: startActivity(launch)
                    isExpanded = false
                    return
                } catch (_: Exception) {}
            }
        }
    }

    private fun applyAppleSpringTransition(expanding: Boolean) {
        val host = windowHost ?: return
        val bounds = ChangeBounds().apply {
            duration = if (expanding) 380L else 340L
            interpolator = if (expanding) OvershootInterpolator(1.2f) else OvershootInterpolator(1.35f)
        }
        val fade = Fade().apply { duration = 150L }
        val transition = TransitionSet().apply {
            ordering = TransitionSet.ORDERING_TOGETHER
            addTransition(bounds)
            addTransition(fade)
        }
        TransitionManager.beginDelayedTransition(host, transition)

        if (!expanding) {
            rootContainer.pivotX = rootContainer.width / 2f
            rootContainer.pivotY = 0f
            val sx = PropertyValuesHolder.ofFloat(View.SCALE_X, 1.06f, 0.96f, 1.0f)
            val sy = PropertyValuesHolder.ofFloat(View.SCALE_Y, 1.06f, 0.95f, 1.0f)
            ObjectAnimator.ofPropertyValuesHolder(rootContainer, sx, sy).apply {
                duration = 340L
                interpolator = OvershootInterpolator(1.4f)
                start()
            }
        }
    }

    private fun renderIsland(animateBounds: Boolean) {
        if (!isWindowAttached) {
            attachWindowSafely()
            if (!isWindowAttached) return
        }
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val visibleList = getVisibleItems()

        if (visibleList.isEmpty()) {
            stopWaveformAnimation()
            animateHide()
            return
        }

        if (activeIndex >= visibleList.size) activeIndex = 0
        val current = visibleList[activeIndex]

        if (animateBounds && isVisible) {
            applyAppleSpringTransition(isExpanded)
        }

        if (isExpanded) {
            stopWaveformAnimation()
            pillBackground.cornerRadius = 28f * density
            compactRow.visibility = View.GONE
            expandedStackContainer.visibility = View.VISIBLE
            expandedStackContainer.removeAllViews()

            visibleList.forEachIndexed { idx, item ->
                if (idx > 0) {
                    val divider = View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
                        ).apply { setMargins(0, dp(8), 0, dp(8)) }
                        setBackgroundColor(Color.argb(60, 255, 255, 255))
                    }
                    expandedStackContainer.addView(divider)
                }

                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }

                val topLine = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setOnClickListener { openItemApp(item) }
                }

                val iconView = ImageView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                        setMargins(0, 0, dp(10), 0)
                    }
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    if (item.art != null) {
                        setImageBitmap(item.art)
                    } else {
                        setImageResource(
                            when (item.type) {
                                "MUSIC" -> android.R.drawable.ic_media_play
                                "CALL" -> android.R.drawable.sym_action_call
                                "TORCH" -> android.R.drawable.ic_menu_view
                                "NAVIGATION" -> android.R.drawable.ic_dialog_map
                                "TIMER" -> android.R.drawable.ic_lock_idle_alarm
                                "RECORDING" -> android.R.drawable.presence_video_busy
                                else -> android.R.drawable.sym_action_chat
                            }
                        )
                    }
                }

                val textCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val titleTv = TextView(this).apply {
                    text = item.title
                    textSize = 14.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(
                        when (item.type) {
                            "WHATSAPP", "DELIVERY", "CALL" -> Color.parseColor("#4ADE80")
                            "TELEGRAM", "NAVIGATION" -> Color.parseColor("#38BDF8")
                            "INSTAGRAM" -> Color.parseColor("#F472B6")
                            "TORCH", "TIMER" -> Color.parseColor("#FACC15")
                            "RECORDING" -> Color.parseColor("#EF4444")
                            else -> Color.WHITE
                        }
                    )
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }

                val subTv = TextView(this).apply {
                    text = item.subtitle
                    textSize = 12.5f
                    setTextColor(Color.parseColor("#D4D4D8"))
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }

                textCol.addView(titleTv)
                textCol.addView(subTv)

                topLine.addView(iconView)
                topLine.addView(textCol)

                if (item.type == "CALL") {
                    val decBtn = createCircleCallButton("✕", "#EF4444", dp(34)).apply {
                        setOnClickListener { declineOrEndActiveCall() }
                    }
                    topLine.addView(decBtn)

                    if (NotificationListener.isIncomingCall) {
                        val ansBtn = createCircleCallButton("✓", "#22C55E", dp(34)).apply {
                            setOnClickListener { answerActiveCall() }
                        }
                        topLine.addView(ansBtn)
                    }
                } else {
                    val closeBtn = TextView(this).apply {
                        text = "✕"
                        textSize = 16f
                        setTextColor(Color.parseColor("#D4D4D8"))
                        setPadding(dp(12), dp(6), dp(6), dp(6))
                        setOnClickListener { removeItem(item) }
                    }
                    topLine.addView(closeBtn)
                }

                row.addView(topLine)

                if (item.progress in 0..100) {
                    val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 100
                        progress = item.progress
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, dp(6)
                        ).apply { setMargins(0, dp(8), 0, dp(2)) }
                    }
                    row.addView(progressBar)
                }

                if (item.type == "TORCH" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && maxTorchStrength > 1) {
                    val seekBar = SeekBar(this).apply {
                        max = maxTorchStrength - 1
                        progress = (currentTorchStrength - 1).coerceIn(0, maxTorchStrength - 1)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, dp(8), 0, 0) }
                        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                            override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                                if (fromUser) {
                                    currentTorchStrength = value + 1
                                    try {
                                        rearCameraId?.let { id ->
                                            cameraManager.turnOnTorchWithStrengthLevel(id, currentTorchStrength)
                                        }
                                    } catch (_: Exception) {}
                                }
                            }
                            override fun onStartTrackingTouch(sb: SeekBar?) {}
                            override fun onStopTrackingTouch(sb: SeekBar?) {}
                        })
                    }
                    row.addView(seekBar)
                }

                if (item.type == "MUSIC") {
                    val ctrls = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER
                        setPadding(0, dp(6), 0, 0)
                    }
                    ctrls.addView(createControlBtn("⏮", dp(20)) { activeController?.transportControls?.skipToPrevious() })
                    ctrls.addView(createControlBtn("⏯", dp(20)) {
                        val st = activeController?.playbackState?.state
                        if (st == PlaybackState.STATE_PLAYING) activeController?.transportControls?.pause()
                        else activeController?.transportControls?.play()
                    })
                    ctrls.addView(createControlBtn("⏭", dp(20)) { activeController?.transportControls?.skipToNext() })
                    row.addView(ctrls)
                }

                expandedStackContainer.addView(row)
            }
        } else {
            pillBackground.cornerRadius = 36f * density
            expandedStackContainer.visibility = View.GONE
            compactRow.visibility = View.VISIBLE

            if (current.art != null) {
                leftIcon.setImageBitmap(current.art)
            } else {
                leftIcon.setImageResource(
                    when (current.type) {
                        "MUSIC" -> android.R.drawable.ic_media_play
                        "CALL" -> android.R.drawable.sym_action_call
                        "TORCH" -> android.R.drawable.ic_menu_view
                        "NAVIGATION" -> android.R.drawable.ic_dialog_map
                        "TIMER" -> android.R.drawable.ic_lock_idle_alarm
                        "RECORDING" -> android.R.drawable.presence_video_busy
                        else -> android.R.drawable.sym_action_chat
                    }
                )
            }

            leftBadgeText.text = current.title

            if (current.type == "CALL") {
                stopWaveformAnimation()
                waveformContainer.visibility = View.GONE
                rightBadgeText.visibility = View.GONE
                callControlsContainer.visibility = View.VISIBLE
                btnCompactDecline.visibility = View.VISIBLE
                btnCompactAnswer.visibility = if (NotificationListener.isIncomingCall) View.VISIBLE else View.GONE
            } else if (current.type == "MUSIC" && visibleList.size == 1) {
                callControlsContainer.visibility = View.GONE
                rightBadgeText.visibility = View.GONE
                waveformContainer.visibility = View.VISIBLE
                startWaveformAnimation()
            } else {
                stopWaveformAnimation()
                callControlsContainer.visibility = View.GONE
                waveformContainer.visibility = View.GONE
                rightBadgeText.visibility = View.VISIBLE
                rightBadgeText.text = if (visibleList.size > 1) {
                    "+${visibleList.size - 1}"
                } else if (current.id == "BAT") {
                    current.subtitle
                } else {
                    when (current.type) {
                        "WHATSAPP" -> "WA"
                        "TELEGRAM" -> "TG"
                        "INSTAGRAM" -> "IG"
                        "TORCH" -> "OFF"
                        "NAVIGATION" -> "NAV"
                        "TIMER" -> "TIME"
                        "RECORDING" -> "REC"
                        else -> ""
                    }
                }
            }

            rightBadgeText.setTextColor(
                when {
                    current.id == "BAT" -> Color.parseColor("#4ADE80")
                    current.type == "WHATSAPP" || current.type == "DELIVERY" -> Color.parseColor("#4ADE80")
                    current.type == "TELEGRAM" || current.type == "NAVIGATION" -> Color.parseColor("#38BDF8")
                    current.type == "INSTAGRAM" -> Color.parseColor("#F472B6")
                    current.type == "TORCH" || current.type == "TIMER" -> Color.parseColor("#FACC15")
                    current.type == "RECORDING" -> Color.parseColor("#EF4444")
                    else -> Color.parseColor("#E4E4E7")
                }
            )
        }

        animateShow()
    }

    private fun createControlBtn(symbol: String, pad: Int, action: () -> Unit): TextView {
        return TextView(this).apply {
            text = symbol
            textSize = 20f
            setTextColor(Color.WHITE)
            setPadding(pad, pad / 4, pad, pad / 4)
            isClickable = true
            setOnClickListener { action() }
        }
    }

    private fun animateShow() {
        val host = windowHost ?: return
        rootContainer.animate().cancel()
        rootContainer.translationX = 0f
        rootContainer.translationY = 0f
        rootContainer.alpha = 1f
        host.visibility = View.VISIBLE

        if (isVisible) return
        isVisible = true
        rootContainer.pivotX = rootContainer.width / 2f
        rootContainer.pivotY = 0f

        val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, 0.5f, 1.0f)
        val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.5f, 1.0f)
        val alpha = PropertyValuesHolder.ofFloat(View.ALPHA, 0f, 1f)

        ObjectAnimator.ofPropertyValuesHolder(rootContainer, scaleX, scaleY, alpha).apply {
            duration = 380
            interpolator = OvershootInterpolator(1.25f)
            start()
        }
    }

    private fun animateHide() {
        val host = windowHost ?: return
        if (!isVisible) return
        isVisible = false
        isExpanded = false

        val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, 1.0f, 0.5f)
        val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, 1.0f, 0.5f)
        val alpha = PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0f)

        ObjectAnimator.ofPropertyValuesHolder(rootContainer, scaleX, scaleY, alpha).apply {
            duration = 240
            interpolator = DecelerateInterpolator()
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!isVisible) host.visibility = View.GONE
                }
            })
            start()
        }
    }

    private fun refreshMediaControllerIfNeeded() {
        try {
            val sessionManager = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
            val componentName = ComponentName(this, NotificationListener::class.java)
            val list = sessionManager.getActiveSessions(componentName)
            if (list.isEmpty()) return

            val playing = list.firstOrNull {
                val st = it.playbackState?.state
                st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
            } ?: list.firstOrNull()

            if (playing != null && playing.sessionToken != activeController?.sessionToken) {
                bindController(list)
            }
        } catch (_: Exception) {}
    }

    private fun setupMediaListener() {
        try {
            val sessionManager = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
            val componentName = ComponentName(this, NotificationListener::class.java)
            bindController(sessionManager.getActiveSessions(componentName))
            sessionManager.addOnActiveSessionsChangedListener({ list -> bindController(list) }, componentName)
        } catch (_: Exception) {
            renderIsland(animateBounds = false)
        }
    }

    private fun bindController(controllers: List<MediaController>?) {
        activeController?.unregisterCallback(mediaCallback)
        activeController = controllers?.firstOrNull {
            val st = it.playbackState?.state
            st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
        } ?: controllers?.firstOrNull()
        activeController?.registerCallback(mediaCallback, handler)
        syncSystemItems()
        renderIsland(animateBounds = false)
    }

    private fun startForegroundNotification() {
        val channelId = "cmf_island_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "System Capsule", NotificationManager.IMPORTANCE_MIN)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("System Capsule")
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .build()
        startForeground(1, notification)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        attachWindowSafely()
        syncSystemItems()
        renderIsland(animateBounds = false)
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
        stopWaveformAnimation()
        handler.removeCallbacksAndMessages(null)
        try { cameraManager.unregisterTorchCallback(torchCallback) } catch (_: Exception) {}
        try { activeController?.unregisterCallback(mediaCallback) } catch (_: Exception) {}
        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(bluetoothReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(stateReceiver) } catch (_: Exception) {}
        removeAnyExistingOverlay()
        isWindowAttached = false
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
