package com.cmf.dynamicisland

import android.animation.LayoutTransition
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
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView

class IslandOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var rootContainer: LinearLayout
    private lateinit var pillBackground: GradientDrawable

    // Compact Row (Left Icon + Camera Gap + Right Waveform/Badge)
    private lateinit var compactRow: LinearLayout
    private lateinit var leftIcon: ImageView
    private lateinit var leftBadgeText: TextView
    private lateinit var rightWaveform: TextView

    // Expanded Card (Apple Music / Alert Card)
    private lateinit var expandedCard: LinearLayout
    private lateinit var expandedArt: ImageView
    private lateinit var expandedTitle: TextView
    private lateinit var expandedSubtitle: TextView
    private lateinit var controlsRow: LinearLayout

    private var isExpanded = false
    private var isVisible = false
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
            if (isVisible && isPlaying && alertTitle == null) {
                val frames = arrayOf("ılılı", "lılıl", "ıliıl", "lııli")
                rightWaveform.text = frames[waveTick % frames.size]
                waveTick++
                handler.postDelayed(this, 320)
            }
        }
    }

    private val mediaCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            renderIsland()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            renderIsland()
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                             status == BatteryManager.BATTERY_STATUS_FULL
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1

            // Apple behavior: Show charging pill briefly when plugged in (or low battery <= 20%)
            if (isCharging && !wasCharging && level >= 0) {
                triggerTransientAlert("CHARGING", "Charging", "$level%", 3800)
            } else if (!isCharging && level in 1..20 && wasCharging) {
                triggerTransientAlert("LOW_BAT", "Low Battery", "$level% remaining", 3800)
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

        pillBackground = GradientDrawable().apply {
            setColor(Color.BLACK)
            cornerRadius = 100f
            setStroke(1, Color.parseColor("#262626"))
        }

        val transition = LayoutTransition().apply {
            enableTransitionType(LayoutTransition.CHANGING)
            setDuration(360)
            setInterpolator(LayoutTransition.CHANGING, OvershootInterpolator(1.08f))
            setInterpolator(LayoutTransition.APPEARING, OvershootInterpolator(1.15f))
            setInterpolator(LayoutTransition.DISAPPEARING, AccelerateInterpolator())
        }

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = pillBackground
            setPadding(28, 12, 28, 12)
            layoutTransition = transition
            visibility = View.GONE
            scaleX = 0.6f
            scaleY = 0.6f
            alpha = 0f
        }

        // 1. COMPACT PILL ROW (Left side of camera | Camera Space | Right side of camera)
        compactRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        leftIcon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(42, 42)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }

        leftBadgeText = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(10, 0, 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = 130
        }

        // Center gap for CMF Phone 1 punch-hole camera
        val cameraGap = Space(this).apply {
            layoutParams = LinearLayout.LayoutParams(68, 1)
        }

        rightWaveform = TextView(this).apply {
            text = "ılılı"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#FF6B6B"))
            gravity = Gravity.END
            setPadding(8, 0, 4, 0)
        }

        compactRow.addView(leftIcon)
        compactRow.addView(leftBadgeText)
        compactRow.addView(cameraGap)
        compactRow.addView(rightWaveform)

        // 2. EXPANDED CARD (Apple Dynamic Island Expanded View)
        expandedCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            setPadding(16, 28, 16, 14)
            minimumWidth = 640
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
            layoutParams = LinearLayout.LayoutParams(96, 96).apply {
                setMargins(0, 0, 24, 0)
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
        }

        val textStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        expandedTitle = TextView(this).apply {
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        expandedSubtitle = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#A0A0A0"))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 4, 0, 0)
        }

        textStack.addView(expandedTitle)
        textStack.addView(expandedSubtitle)
        infoRow.addView(expandedArt)
        infoRow.addView(textStack)

        controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 20, 0, 4)
        }

        val btnPrev = createControlBtn("⏮") { activeController?.transportControls?.skipToPrevious() }
        val btnPlay = createControlBtn("⏯") {
            val state = activeController?.playbackState?.state
            if (state == PlaybackState.STATE_PLAYING) activeController?.transportControls?.pause()
            else activeController?.transportControls?.play()
        }
        val btnNext = createControlBtn("⏭") { activeController?.transportControls?.skipToNext() }

        controlsRow.addView(btnPrev)
        controlsRow.addView(btnPlay)
        controlsRow.addView(btnNext)

        expandedCard.addView(infoRow)
        expandedCard.addView(controlsRow)

        rootContainer.addView(compactRow)
        rootContainer.addView(expandedCard)

        rootContainer.setOnClickListener {
            if (alertTitle != null) {
                handler.removeCallbacks(clearAlertRunnable)
                clearAlertRunnable.run()
            } else {
                isExpanded = !isExpanded
                renderIsland()
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 8
        }

        windowManager.addView(rootContainer, params)
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

        val filter = IntentFilter("com.cmf.dynamicisland.LIVE_EVENT")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(eventReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(eventReceiver, filter)
        }

        setupMediaListener()
    }

    private fun createControlBtn(symbol: String, action: () -> Unit): TextView {
        return TextView(this).apply {
            text = symbol
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding(44, 10, 44, 10)
            setOnClickListener { action() }
        }
    }

    private fun renderIsland() {
        val isPlaying = activeController?.playbackState?.state == PlaybackState.STATE_PLAYING

        if (alertTitle != null) {
            // Transient Alert (WhatsApp / Call / Charging / Timer)
            pillBackground.cornerRadius = 72f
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

        if (isPlaying) {
            val meta = activeController?.metadata
            val songTitle = meta?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "Music"
            val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "Playing"
            val art: Bitmap? = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)

            if (isExpanded) {
                // Expanded Apple Music Card
                pillBackground.cornerRadius = 76f
                compactRow.visibility = View.GONE
                expandedCard.visibility = View.VISIBLE
                controlsRow.visibility = View.VISIBLE
                expandedTitle.text = songTitle
                expandedTitle.setTextColor(Color.WHITE)
                expandedSubtitle.text = artist
                expandedSubtitle.visibility = View.VISIBLE
                if (art != null) {
                    expandedArt.setImageBitmap(art)
                    expandedArt.visibility = View.VISIBLE
                } else {
                    expandedArt.setImageResource(android.R.drawable.ic_media_play)
                    expandedArt.visibility = View.VISIBLE
                }
            } else {
                // Compact Apple Pill wrapping around camera
                pillBackground.cornerRadius = 100f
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
        rootContainer.visibility = View.VISIBLE
        rootContainer.pivotX = rootContainer.width / 2f
        rootContainer.pivotY = 0f

        val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, 0.55f, 1.0f)
        val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.55f, 1.0f)
        val alpha = PropertyValuesHolder.ofFloat(View.ALPHA, 0f, 1f)

        ObjectAnimator.ofPropertyValuesHolder(rootContainer, scaleX, scaleY, alpha).apply {
            duration = 380
            interpolator = OvershootInterpolator(1.22f)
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
            duration = 250
            interpolator = AccelerateInterpolator()
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!isVisible) rootContainer.visibility = View.GONE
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

            sessionManager.addOnActiveSessionsChangedListener({ list ->
                bindController(list)
            }, componentName)
        } catch (e: Exception) {
            renderIsland()
        }
    }

    private fun bindController(controllers: List<MediaController>?) {
        activeController?.unregisterCallback(mediaCallback)
        activeController = if (!controllers.isNullOrEmpty()) controllers[0] else null
        activeController?.registerCallback(mediaCallback, handler)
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

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        activeController?.unregisterCallback(mediaCallback)
        unregisterReceiver(batteryReceiver)
        unregisterReceiver(eventReceiver)
        windowManager.removeView(rootContainer)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
