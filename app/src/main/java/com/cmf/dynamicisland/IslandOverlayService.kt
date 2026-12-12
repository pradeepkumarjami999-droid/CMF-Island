package com.cmf.dynamicisland

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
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
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import kotlin.math.abs

class IslandOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var touchWrapper: FrameLayout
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
    private var alertTitle: String? = null
    private var alertBody: String? = null
    private var alertType: String? = null
    private var waveTick = 0

    private val handler = Handler(Looper.getMainLooper())

    private val clearAlertRunnable = Runnable {
        alertTitle = null
        alertBody = null
        alertType = null
        isExpanded = false
        renderIsland()
    }

    private val waveRunnable = object : Runnable {
        override fun run() {
            val isPlaying = activeController?.playbackState?.state == PlaybackState.STATE_PLAYING
            if (isVisible && isPlaying && alertTitle == null && !isExpanded) {
                val frames = arrayOf("ılılı", "lılıl", "ıliıl", "lııli")
                rightWaveform.text = frames[waveTick % frames.size]
                waveTick++
                handler.postDelayed(this, 360)
            }
        }
    }

    private val mediaCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            if (state?.state != PlaybackState.STATE_PLAYING) {
                isDismissedForCurrent = false
            }
            renderIsland()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            val newTitle = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            if (newTitle != null && newTitle != lastTrackTitle) {
                lastTrackTitle = newTitle
                isDismissedForCurrent = false
            }
            renderIsland()
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                             status == BatteryManager.BATTERY_STATUS_FULL
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1

            if (isCharging && !wasCharging && level >= 0) {
                triggerTransientAlert("CHARGING", "Charging", "$level%", 3800L)
            } else if (!isCharging && level in 1..20 && wasCharging) {
                triggerTransientAlert("LOW_BAT", "Low Battery", "$level% remaining", 3800L)
            }
            wasCharging = isCharging
        }
    }

    private val eventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val type = intent?.getStringExtra("type") ?: return
            val title = intent.getStringExtra("title") ?: return
            val text = intent.getStringExtra("text") ?: ""
            val duration = if (type == "CALL") 7000L else 4500L
            triggerTransientAlert(type, title, text, duration)
        }
    }

    private fun triggerTransientAlert(type: String, title: String, body: String, durationMs: Long) {
        alertType = type
        alertTitle = title
        alertBody = body
        isExpanded = true
        handler.removeCallbacks(clearAlertRunnable)
        handler.postDelayed(clearAlertRunnable, durationMs)
        renderIsland()
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        // Invisible wrapper extending slightly below status bar so touches bypass Android's top-edge block
        touchWrapper = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(12), 0, dp(12), dp(22))
            visibility = View.GONE
        }

        pillBackground = GradientDrawable().apply {
            setColor(Color.BLACK)
            cornerRadius = dp(32).toFloat()
            setStroke(dp(1), Color.parseColor("#2E2E2E"))
        }

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = pillBackground
            setPadding(dp(12), dp(7), dp(12), dp(7))
            minimumHeight = dp(34)
        }

        val sideWidth = dp(64)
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
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
            scaleType = ImageView.ScaleType.CENTER_CROP
        }

        leftBadgeText = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(4), 0, 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        leftBox.addView(leftIcon)
        leftBox.addView(leftBadgeText)

        val cameraGap = Space(this).apply {
            layoutParams = LinearLayout.LayoutParams(cameraHoleWidth, dp(22))
        }

        val rightBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(sideWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        rightWaveform = TextView(this).apply {
            text = "ılılı"
            textSize = 11f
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
            setPadding(dp(10), dp(22), dp(10), dp(8))
            minimumWidth = dp(260)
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
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                setMargins(0, 0, dp(10), 0)
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
        }

        val textStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        expandedTitle = TextView(this).apply {
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        expandedSubtitle = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#B0B0B0"))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }

        textStack.addView(expandedTitle)
        textStack.addView(expandedSubtitle)
        infoRow.addView(expandedArt)
        infoRow.addView(textStack)

        controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }

        controlsRow.addView(createControlBtn("⏮", dp(18)) {
            activeController?.transportControls?.skipToPrevious()
        })
        controlsRow.addView(createControlBtn("⏯", dp(18)) {
            val state = activeController?.playbackState?.state
            if (state == PlaybackState.STATE_PLAYING) {
                activeController?.transportControls?.pause()
            } else {
                activeController?.transportControls?.play()
            }
        })
        controlsRow.addView(createControlBtn("⏭", dp(18)) {
            activeController?.transportControls?.skipToNext()
        })

        expandedCard.addView(infoRow)
        expandedCard.addView(controlsRow)

        rootContainer.addView(compactRow)
        rootContainer.addView(expandedCard)
        touchWrapper.addView(rootContainer)

        var downRawX = 0f
        var isSwiping = false

        touchWrapper.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_OUTSIDE -> {
                    if (isExpanded && alertTitle == null) {
                        isExpanded = false
                        animateMorph()
                        renderIsland()
                    }
                    true
                }
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    isSwiping = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaX = event.rawX - downRawX
                    if (abs(deltaX) > touchSlop) {
                        isSwiping = true
                        rootContainer.translationX = deltaX
                        rootContainer.alpha = (1f - (abs(deltaX) / dp(140))).coerceIn(0.2f, 1f)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val deltaX = event.rawX - downRawX
                    if (isSwiping && abs(deltaX) > dp(45)) {
                        val direction = if (deltaX > 0) 1f else -1f
                        swipeDismiss(direction)
                    } else if (isSwiping) {
                        rootContainer.animate().translationX(0f).alpha(1f).setDuration(180).start()
                    } else {
                        rootContainer.translationX = 0f
                        if (alertTitle != null) {
                            handler.removeCallbacks(clearAlertRunnable)
                            clearAlertRunnable.run()
                        } else {
                            isExpanded = !isExpanded
                            animateMorph()
                            renderIsland()
                        }
                    }
                    isSwiping = false
                    true
                }
                else -> false
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(5)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        windowManager.addView(touchWrapper, params)
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

        val filter = IntentFilter("com.cmf.dynamicisland.LIVE_EVENT")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(eventReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(eventReceiver, filter)
        }

        setupMediaListener()
    }

    private fun swipeDismiss(direction: Float) {
        val density = resources.displayMetrics.density
        isVisible = false
        isExpanded = false
        handler.removeCallbacks(waveRunnable)

        if (alertTitle != null) {
            handler.removeCallbacks(clearAlertRunnable)
            alertTitle = null
            alertBody = null
            alertType = null
        } else {
            isDismissedForCurrent = true
        }

        rootContainer.animate()
            .translationX(direction * 220f * density)
            .alpha(0f)
            .setDuration(220)
            .setInterpolator(AccelerateInterpolator())
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    touchWrapper.visibility = View.GONE
                    rootContainer.translationX = 0f
                    rootContainer.alpha = 1f
                    rootContainer.animate().setListener(null)
                }
            })
            .start()
    }

    private fun animateMorph() {
        rootContainer.pivotX = rootContainer.width / 2f
        rootContainer.pivotY = 0f
        val sx = PropertyValuesHolder.ofFloat(View.SCALE_X, 0.9f, 1.0f)
        val sy = PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.9f, 1.0f)
        ObjectAnimator.ofPropertyValuesHolder(rootContainer, sx, sy).apply {
            duration = 260
            interpolator = OvershootInterpolator(1.2f)
            start()
        }
    }

    private fun createControlBtn(symbol: String, pad: Int, action: () -> Unit): TextView {
        return TextView(this).apply {
            text = symbol
            textSize = 20f
            setTextColor(Color.WHITE)
            setPadding(pad, pad / 3, pad, pad / 3)
            isClickable = true
            setOnClickListener { action() }
        }
    }

    private fun renderIsland() {
        val density = resources.displayMetrics.density
        val isPlaying = activeController?.playbackState?.state == PlaybackState.STATE_PLAYING

        if (alertTitle != null) {
            pillBackground.cornerRadius = 24f * density
            compactRow.visibility = View.GONE
            expandedCard.visibility = View.VISIBLE
            controlsRow.visibility = View.GONE
            expandedArt.visibility = View.GONE

            expandedTitle.text = when (alertType) {
                "WHATSAPP" -> "💬  $alertTitle"
                "CALL" -> "📞  $alertTitle"
                "CHARGING" -> "⚡  $alertTitle"
                "LOW_BAT" -> "🪫  $alertTitle"
                else -> "⏱  $alertTitle"
            }
            expandedTitle.setTextColor(
                when (alertType) {
                    "WHATSAPP" -> Color.parseColor("#25D366")
                    "CALL" -> Color.parseColor("#34C759")
                    "CHARGING" -> Color.parseColor("#30D158")
                    "LOW_BAT" -> Color.parseColor("#FF453A")
                    else -> Color.parseColor("#FF9F0A")
                }
            )
            expandedSubtitle.text = alertBody ?: ""
            expandedSubtitle.visibility = if (alertBody.isNullOrEmpty()) View.GONE else View.VISIBLE
            animateShow()
            return
        }

        if (isPlaying && !isDismissedForCurrent) {
            val meta = activeController?.metadata
            val songTitle = meta?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "Music"
            lastTrackTitle = songTitle
            val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "Playing"
            val art: Bitmap? = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)

            if (isExpanded) {
                pillBackground.cornerRadius = 26f * density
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
                pillBackground.cornerRadius = 32f * density
                expandedCard.visibility = View.GONE
                compactRow.visibility = View.VISIBLE
                leftBadgeText.text = songTitle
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
        if (isVisible) return
        isVisible = true
        rootContainer.translationX = 0f
        touchWrapper.visibility = View.VISIBLE
        rootContainer.pivotX = rootContainer.width / 2f
        rootContainer.pivotY = 0f

        val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, 0.55f, 1.0f)
        val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.55f, 1.0f)
        val alpha = PropertyValuesHolder.ofFloat(View.ALPHA, 0f, 1f)

        ObjectAnimator.ofPropertyValuesHolder(rootContainer, scaleX, scaleY, alpha).apply {
            duration = 360
            interpolator = OvershootInterpolator(1.2f)
            start()
        }
    }

    private fun animateHide() {
        if (!isVisible) return
        isVisible = false
        isExpanded = false
        handler.removeCallbacks(waveRunnable)

        val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, 1.0f, 0.55f)
        val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, 1.0f, 0.55f)
        val alpha = PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0f)

        ObjectAnimator.ofPropertyValuesHolder(rootContainer, scaleX, scaleY, alpha).apply {
            duration = 240
            interpolator = AccelerateInterpolator()
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!isVisible) touchWrapper.visibility = View.GONE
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
            renderIsland()
        }
    }

    private fun bindController(controllers: List<MediaController>?) {
        activeController?.unregisterCallback(mediaCallback)
        activeController = if (!controllers.isNullOrEmpty()) controllers[0] else null
        activeController?.registerCallback(mediaCallback, handler)
        isDismissedForCurrent = false
        renderIsland()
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
                val duration = if (type == "CALL") 7000L else 4500L
                triggerTransientAlert(type, title, text, duration)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        activeController?.unregisterCallback(mediaCallback)
        unregisterReceiver(batteryReceiver)
        unregisterReceiver(eventReceiver)
        windowManager.removeView(touchWrapper)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
