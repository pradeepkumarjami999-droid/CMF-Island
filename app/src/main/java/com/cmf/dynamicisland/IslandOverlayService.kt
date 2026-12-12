package com.cmf.dynamicisland

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import android.text.TextUtils
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import kotlin.math.abs

class IslandOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var windowHost: FrameLayout
    private lateinit var rootContainer: LinearLayout
    private lateinit var pillBackground: GradientDrawable

    private lateinit var compactRow: LinearLayout
    private lateinit var leftIcon: ImageView
    private lateinit var leftBadgeText: TextView
    private lateinit var rightWaveform: TextView

    private lateinit var expandedCard: LinearLayout
    private lateinit var expandedArt: ImageView
    private lateinit var expandedTitle: TextView
    private lateinit var expandedSubtitle: TextView
    private lateinit var controlsRow: LinearLayout

    private var isExpanded = false
    private var isVisible = false
    private var isDismissedForCurrent = false
    private var lastTrackTitle: String? = null

    private var activeController: MediaController? = null
    private var wasCharging = false
    private var isTorchOn = false
    private var rearCameraId: String? = null
    private lateinit var cameraManager: CameraManager

    private var alertTitle: String? = null
    private var alertBody: String? = null
    private var alertType: String? = null
    private var waveTick = 0

    private val handler = Handler(Looper.getMainLooper())

    private val persistentTypes = setOf("WHATSAPP", "TELEGRAM", "INSTAGRAM", "SMS", "CALL")

    private val clearAlertRunnable = Runnable {
        alertTitle = null
        alertBody = null
        alertType = null
        isExpanded = false
        renderIsland(animateBounds = true)
    }

    private val waveRunnable = object : Runnable {
        override fun run() {
            val isPlaying = activeController?.playbackState?.state == PlaybackState.STATE_PLAYING
            if (isVisible && isPlaying && alertTitle == null && !isTorchOn && !isExpanded) {
                val frames = arrayOf("ılılı", "lılıl", "ıliıl", "lııli")
                rightWaveform.text = frames[waveTick % frames.size]
                waveTick++
                handler.postDelayed(this, 360)
            }
        }
    }

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == rearCameraId) {
                isTorchOn = enabled
                if (enabled) {
                    isExpanded = false
                }
                renderIsland(animateBounds = true)
            }
        }
    }

    private val mediaCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            if (state?.state != PlaybackState.STATE_PLAYING) {
                isDismissedForCurrent = false
            }
            renderIsland(animateBounds = false)
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            val newTitle = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            if (newTitle != null && newTitle != lastTrackTitle) {
                lastTrackTitle = newTitle
                isDismissedForCurrent = false
            }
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
                triggerAlert("CHARGING", "Charging", "$level%", 3500L)
            } else if (!isCharging && level in 1..20 && wasCharging) {
                triggerAlert("LOW_BAT", "Low Battery", "$level% remaining", 3500L)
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
                    triggerAlert("BLUETOOTH", "Connected", name, 4000L)
                }
                BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_CONNECTION_STATE, -1)
                    if (state == BluetoothAdapter.STATE_CONNECTED) {
                        triggerAlert("BLUETOOTH", "Bluetooth", "Earphones Connected", 4000L)
                    }
                }
            }
        }
    }

    private val eventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val type = intent?.getStringExtra("type") ?: return
            val title = intent.getStringExtra("title") ?: return
            val text = intent.getStringExtra("text") ?: ""
            val duration = if (type in persistentTypes) 0L else 5000L
            triggerAlert(type, title, text, duration)
        }
    }

    private fun triggerAlert(type: String, title: String, body: String, durationMs: Long) {
        alertType = type
        alertTitle = title
        alertBody = body
        isExpanded = true
        handler.removeCallbacks(clearAlertRunnable)
        if (durationMs > 0L) {
            handler.postDelayed(clearAlertRunnable, durationMs)
        }
        renderIsland(animateBounds = true)
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()

        val accService = IslandAccessibilityService.instance
        windowManager = (accService?.getSystemService(WINDOW_SERVICE) ?: getSystemService(WINDOW_SERVICE)) as WindowManager

        cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
        try {
            rearCameraId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            cameraManager.registerTorchCallback(torchCallback, handler)
        } catch (_: Exception) {}

        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        windowHost = FrameLayout(this).apply {
            visibility = View.GONE
        }

        pillBackground = GradientDrawable().apply {
            setColor(Color.BLACK)
            cornerRadius = dp(36).toFloat()
            setStroke(dp(1), Color.parseColor("#333333"))
        }

        // Fuller, bolder Apple-style pill height (42dp) and generous padding
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = pillBackground
            setPadding(dp(15), dp(10), dp(15), dp(10))
            minimumHeight = dp(42)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
        }

        // Wider 82dp side columns so song titles & sender names look bold and readable
        val sideWidth = dp(82)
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

        rightWaveform = TextView(this).apply {
            text = "ılılı"
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#FF6B6B"))
            gravity = Gravity.END
        }

        rightBox.addView(rightWaveform)

        compactRow.addView(leftBox)
        compactRow.addView(cameraGap)
        compactRow.addView(rightBox)

        expandedCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            setPadding(dp(14), dp(14), dp(14), dp(12))
            minimumWidth = dp(325)
        }

        val infoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        expandedArt = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(50)).apply {
                setMargins(0, 0, dp(12), 0)
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
        }

        val textStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        expandedTitle = TextView(this).apply {
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        expandedSubtitle = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#B8B8B8"))
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        }

        textStack.addView(expandedTitle)
        textStack.addView(expandedSubtitle)
        infoRow.addView(expandedArt)
        infoRow.addView(textStack)

        controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }

        controlsRow.addView(createControlBtn("⏮", dp(22)) {
            activeController?.transportControls?.skipToPrevious()
        })
        controlsRow.addView(createControlBtn("⏯", dp(22)) {
            val state = activeController?.playbackState?.state
            if (state == PlaybackState.STATE_PLAYING) {
                activeController?.transportControls?.pause()
            } else {
                activeController?.transportControls?.play()
            }
        })
        controlsRow.addView(createControlBtn("⏭", dp(22)) {
            activeController?.transportControls?.skipToNext()
        })

        expandedCard.addView(infoRow)
        expandedCard.addView(controlsRow)

        rootContainer.addView(compactRow)
        rootContainer.addView(expandedCard)
        windowHost.addView(rootContainer)

        var downRawX = 0f
        var isSwiping = false

        rootContainer.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_OUTSIDE -> {
                    if (isExpanded) {
                        isExpanded = false
                        renderIsland(animateBounds = true)
                    }
                    true
                }
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    isSwiping = false
                    v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(90).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaX = event.rawX - downRawX
                    if (abs(deltaX) > touchSlop) {
                        isSwiping = true
                        v.scaleX = 1f
                        v.scaleY = 1f
                        v.translationX = deltaX
                        v.alpha = (1f - (abs(deltaX) / dp(140))).coerceIn(0.2f, 1f)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    val deltaX = event.rawX - downRawX
                    if (isSwiping && abs(deltaX) > dp(45)) {
                        val direction = if (deltaX > 0) 1f else -1f
                        swipeDismiss(direction)
                    } else if (isSwiping) {
                        v.animate().translationX(0f).alpha(1f).setDuration(180).start()
                    } else {
                        v.translationX = 0f
                        if (isTorchOn && alertTitle == null) {
                            try {
                                rearCameraId?.let { cameraManager.setTorchMode(it, false) }
                            } catch (_: Exception) {}
                        } else {
                            isExpanded = !isExpanded
                            renderIsland(animateBounds = true)
                        }
                    }
                    isSwiping = false
                    true
                }
                else -> false
            }
        }

        val overlayType = if (accService != null) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }

        val params = WindowManager.LayoutParams(
            dp(355),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(36)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        windowManager.addView(windowHost, params)
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

        val btFilter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
        }
        registerReceiver(bluetoothReceiver, btFilter)

        val filter = IntentFilter("com.cmf.dynamicisland.LIVE_EVENT")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(eventReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(eventReceiver, filter)
        }

        setupMediaListener()
    }

    private fun applyAppleSpringTransition(expanding: Boolean) {
        val bounds = ChangeBounds().apply {
            duration = if (expanding) 380L else 300L
            interpolator = if (expanding) OvershootInterpolator(1.15f) else DecelerateInterpolator(1.4f)
        }
        val fade = Fade().apply {
            duration = 180L
        }
        val transition = TransitionSet().apply {
            ordering = TransitionSet.ORDERING_TOGETHER
            addTransition(bounds)
            addTransition(fade)
        }
        TransitionManager.beginDelayedTransition(windowHost, transition)
    }

    private fun swipeDismiss(direction: Float) {
        val density = resources.displayMetrics.density
        isVisible = false
        isExpanded = false
        handler.removeCallbacks(waveRunnable)

        val hadAlert = alertTitle != null
        if (hadAlert) {
            handler.removeCallbacks(clearAlertRunnable)
            alertTitle = null
            alertBody = null
            alertType = null
        } else if (isTorchOn) {
            try {
                rearCameraId?.let { cameraManager.setTorchMode(it, false) }
            } catch (_: Exception) {}
        } else {
            isDismissedForCurrent = true
        }

        rootContainer.animate().cancel()
        rootContainer.animate()
            .translationX(direction * 220f * density)
            .alpha(0f)
            .setDuration(220)
            .setInterpolator(AccelerateInterpolator())
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!isVisible) {
                        windowHost.visibility = View.GONE
                    }
                    rootContainer.translationX = 0f
                    rootContainer.alpha = 1f
                    rootContainer.animate().setListener(null)
                    if (hadAlert) {
                        renderIsland(animateBounds = false)
                    }
                }
            })
            .start()
    }

    private fun createControlBtn(symbol: String, pad: Int, action: () -> Unit): TextView {
        return TextView(this).apply {
            text = symbol
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding(pad, pad / 3, pad, pad / 3)
            isClickable = true
            setOnClickListener { action() }
        }
    }

    private fun renderIsland(animateBounds: Boolean) {
        val density = resources.displayMetrics.density
        val isPlaying = activeController?.playbackState?.state == PlaybackState.STATE_PLAYING

        if (animateBounds && isVisible) {
            applyAppleSpringTransition(isExpanded)
        }

        // 1. Notifications / Calls / Battery / Bluetooth / Timer
        if (alertTitle != null) {
            if (isExpanded) {
                pillBackground.cornerRadius = 28f * density
                compactRow.visibility = View.GONE
                expandedCard.visibility = View.VISIBLE
                controlsRow.visibility = View.GONE
                expandedArt.visibility = View.GONE

                expandedTitle.text = when (alertType) {
                    "WHATSAPP" -> "💬  $alertTitle"
                    "TELEGRAM" -> "✈️  $alertTitle"
                    "INSTAGRAM" -> "📸  $alertTitle"
                    "SMS" -> "✉️  $alertTitle"
                    "CALL" -> "📞  $alertTitle"
                    "CHARGING" -> "⚡  $alertTitle"
                    "LOW_BAT" -> "🪫  $alertTitle"
                    "BLUETOOTH" -> "🎧  $alertTitle"
                    "TIMER" -> "⏱  $alertTitle"
                    else -> "🔔  $alertTitle"
                }
                expandedTitle.setTextColor(
                    when (alertType) {
                        "WHATSAPP" -> Color.parseColor("#25D366")
                        "TELEGRAM" -> Color.parseColor("#2AABEE")
                        "INSTAGRAM" -> Color.parseColor("#E1306C")
                        "SMS" -> Color.parseColor("#38BDF8")
                        "CALL" -> Color.parseColor("#34C759")
                        "CHARGING" -> Color.parseColor("#30D158")
                        "LOW_BAT" -> Color.parseColor("#FF453A")
                        "BLUETOOTH" -> Color.parseColor("#60A5FA")
                        else -> Color.parseColor("#FF9F0A")
                    }
                )
                expandedSubtitle.text = alertBody ?: ""
                expandedSubtitle.visibility = if (alertBody.isNullOrEmpty()) View.GONE else View.VISIBLE
            } else {
                pillBackground.cornerRadius = 36f * density
                expandedCard.visibility = View.GONE
                compactRow.visibility = View.VISIBLE
                handler.removeCallbacks(waveRunnable)

                leftIcon.setImageResource(
                    if (alertType == "CALL") android.R.drawable.sym_action_call
                    else android.R.drawable.sym_action_chat
                )
                leftBadgeText.text = alertTitle ?: ""
                rightWaveform.text = when (alertType) {
                    "CALL" -> "CALL"
                    "TIMER" -> "TIMER"
                    else -> "NEW"
                }
                rightWaveform.setTextColor(
                    when (alertType) {
                        "WHATSAPP" -> Color.parseColor("#25D366")
                        "TELEGRAM" -> Color.parseColor("#2AABEE")
                        "INSTAGRAM" -> Color.parseColor("#E1306C")
                        "SMS" -> Color.parseColor("#38BDF8")
                        "CALL" -> Color.parseColor("#34C759")
                        else -> Color.parseColor("#FF9F0A")
                    }
                )
            }
            animateShow()
            return
        }

        // 2. Active Flashlight Indicator (Tap to turn off)
        if (isTorchOn) {
            pillBackground.cornerRadius = 36f * density
            expandedCard.visibility = View.GONE
            compactRow.visibility = View.VISIBLE
            handler.removeCallbacks(waveRunnable)

            leftIcon.setImageResource(android.R.drawable.ic_menu_view)
            leftBadgeText.text = "Torch"
            rightWaveform.text = "OFF"
            rightWaveform.setTextColor(Color.parseColor("#FACC15"))
            animateShow()
            return
        }

        // 3. Music Playback
        if (isPlaying && !isDismissedForCurrent) {
            val meta = activeController?.metadata
            val songTitle = meta?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "Music"
            lastTrackTitle = songTitle
            val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "Playing"
            val art: Bitmap? = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)

            if (isExpanded) {
                pillBackground.cornerRadius = 30f * density
                compactRow.visibility = View.GONE
                expandedCard.visibility = View.VISIBLE
                controlsRow.visibility = View.VISIBLE
                expandedTitle.text = songTitle
                expandedTitle.setTextColor(Color.WHITE)
                expandedSubtitle.text = artist
                expandedSubtitle.visibility = View.VISIBLE
                if (art != null) {
                    expandedArt.setImageBitmap(art)
                } else {
                    expandedArt.setImageResource(android.R.drawable.ic_media_play)
                }
                expandedArt.visibility = View.VISIBLE
            } else {
                pillBackground.cornerRadius = 36f * density
                expandedCard.visibility = View.GONE
                compactRow.visibility = View.VISIBLE
                leftBadgeText.text = songTitle
                rightWaveform.setTextColor(Color.parseColor("#FF6B6B"))
                if (art != null) {
                    leftIcon.setImageBitmap(art)
                } else {
                    leftIcon.setImageResource(android.R.drawable.ic_media_play)
                }
                handler.removeCallbacks(waveRunnable)
                handler.post(waveRunnable)
            }
            animateShow()
        } else {
            animateHide()
        }
    }

    private fun animateShow() {
        rootContainer.animate().cancel()
        rootContainer.translationX = 0f
        rootContainer.alpha = 1f
        windowHost.visibility = View.VISIBLE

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
        if (!isVisible) return
        isVisible = false
        isExpanded = false
        handler.removeCallbacks(waveRunnable)

        val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, 1.0f, 0.5f)
        val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, 1.0f, 0.5f)
        val alpha = PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0f)

        ObjectAnimator.ofPropertyValuesHolder(rootContainer, scaleX, scaleY, alpha).apply {
            duration = 240
            interpolator = AccelerateInterpolator()
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!isVisible) windowHost.visibility = View.GONE
                }
            })
            start()
        }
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
        activeController = if (!controllers.isNullOrEmpty()) controllers[0] else null
        activeController?.registerCallback(mediaCallback, handler)
        isDismissedForCurrent = false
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
        if (intent?.action == "com.cmf.dynamicisland.ACTION_SHOW_ALERT") {
            val type = intent.getStringExtra("type") ?: "MSG"
            val title = intent.getStringExtra("title") ?: ""
            val text = intent.getStringExtra("text") ?: ""
            if (title.isNotEmpty()) {
                val duration = if (type in persistentTypes) 0L else 5000L
                triggerAlert(type, title, text, duration)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        try { cameraManager.unregisterTorchCallback(torchCallback) } catch (_: Exception) {}
        activeController?.unregisterCallback(mediaCallback)
        unregisterReceiver(batteryReceiver)
        unregisterReceiver(bluetoothReceiver)
        unregisterReceiver(eventReceiver)
        windowManager.removeView(windowHost)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
