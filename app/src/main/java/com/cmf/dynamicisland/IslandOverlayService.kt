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
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class IslandOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var islandContainer: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var controlsLayout: LinearLayout
    private var isExpanded = false
    private var isVisible = false
    private var activeController: MediaController? = null
    private var isChargingNow = false
    private var batteryLevel = -1
    private val handler = Handler(Looper.getMainLooper())

    private val mediaCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            updateVisibilityAndContent()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            updateVisibilityAndContent()
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            isChargingNow = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                            status == BatteryManager.BATTERY_STATUS_FULL
            batteryLevel = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            updateVisibilityAndContent()
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val pillBackground = GradientDrawable().apply {
            setColor(Color.BLACK)
            cornerRadius = 110f
        }

        val transition = LayoutTransition().apply {
            enableTransitionType(LayoutTransition.CHANGING)
            setDuration(340)
            setInterpolator(LayoutTransition.CHANGING, OvershootInterpolator(1.1f))
            setInterpolator(LayoutTransition.APPEARING, OvershootInterpolator(1.2f))
            setInterpolator(LayoutTransition.DISAPPEARING, AccelerateInterpolator())
        }

        islandContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = pillBackground
            setPadding(68, 30, 68, 28)
            minimumWidth = 520
            layoutTransition = transition
            visibility = View.GONE
            scaleX = 0.6f
            scaleY = 0.6f
            alpha = 0f
        }

        statusText = TextView(this).apply {
            text = ""
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 0)
        }

        controlsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, 18, 0, 8)
        }

        val btnPrev = Button(this).apply {
            text = "⏮"
            textSize = 18f
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.WHITE)
            setOnClickListener { activeController?.transportControls?.skipToPrevious() }
        }

        val btnPlayPause = Button(this).apply {
            text = "⏯"
            textSize = 18f
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.WHITE)
            setOnClickListener {
                val state = activeController?.playbackState?.state
                if (state == PlaybackState.STATE_PLAYING) {
                    activeController?.transportControls?.pause()
                } else {
                    activeController?.transportControls?.play()
                }
            }
        }

        val btnNext = Button(this).apply {
            text = "⏭"
            textSize = 18f
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.WHITE)
            setOnClickListener { activeController?.transportControls?.skipToNext() }
        }

        controlsLayout.addView(btnPrev)
        controlsLayout.addView(btnPlayPause)
        controlsLayout.addView(btnNext)

        islandContainer.addView(statusText)
        islandContainer.addView(controlsLayout)

        islandContainer.setOnClickListener {
            isExpanded = !isExpanded
            controlsLayout.visibility = if (isExpanded) View.VISIBLE else View.GONE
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
            y = -12
        }

        windowManager.addView(islandContainer, params)
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        setupMediaListener()
    }

    private fun animateShow() {
        if (isVisible) return
        isVisible = true
        islandContainer.visibility = View.VISIBLE
        islandContainer.pivotX = islandContainer.width / 2f
        islandContainer.pivotY = 0f

        val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, 0.55f, 1.0f)
        val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.55f, 1.0f)
        val alpha = PropertyValuesHolder.ofFloat(View.ALPHA, 0f, 1f)

        ObjectAnimator.ofPropertyValuesHolder(islandContainer, scaleX, scaleY, alpha).apply {
            duration = 380
            interpolator = OvershootInterpolator(1.25f)
            start()
        }
    }

    private fun animateHide() {
        if (!isVisible) return
        isVisible = false
        isExpanded = false
        controlsLayout.visibility = View.GONE

        val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, 1.0f, 0.55f)
        val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, 1.0f, 0.55f)
        val alpha = PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0f)

        ObjectAnimator.ofPropertyValuesHolder(islandContainer, scaleX, scaleY, alpha).apply {
            duration = 250
            interpolator = AccelerateInterpolator()
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!isVisible) islandContainer.visibility = View.GONE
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
            updateVisibilityAndContent()
        }
    }

    private fun bindController(controllers: List<MediaController>?) {
        activeController?.unregisterCallback(mediaCallback)
        activeController = if (!controllers.isNullOrEmpty()) controllers[0] else null
        activeController?.registerCallback(mediaCallback, handler)
        updateVisibilityAndContent()
    }

    private fun updateVisibilityAndContent() {
        val isPlaying = activeController?.playbackState?.state == PlaybackState.STATE_PLAYING

        if (isPlaying) {
            val title = activeController?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "Music Playing"
            val shortTitle = if (title.length > 20) title.substring(0, 20) + "..." else title
            statusText.text = "🎵   $shortTitle"
            statusText.setTextColor(Color.WHITE)
            animateShow()
        } else if (isChargingNow) {
            statusText.text = "⚡   Charging $batteryLevel%"
            statusText.setTextColor(Color.parseColor("#4CAF50"))
            isExpanded = false
            controlsLayout.visibility = View.GONE
            animateShow()
        } else {
            animateHide()
        }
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
        activeController?.unregisterCallback(mediaCallback)
        unregisterReceiver(batteryReceiver)
        windowManager.removeView(islandContainer)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
