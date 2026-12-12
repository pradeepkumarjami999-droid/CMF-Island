package com.cmf.dynamicisland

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
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class IslandOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var islandContainer: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var controlsLayout: LinearLayout
    private var isExpanded = false
    private var activeController: MediaController? = null

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                             status == BatteryManager.BATTERY_STATUS_FULL
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1

            if (isCharging && activeController?.playbackState?.state != PlaybackState.STATE_PLAYING) {
                statusText.text = "⚡ Charging $level%"
                statusText.setTextColor(Color.parseColor("#4CAF50"))
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val pillBackground = GradientDrawable().apply {
            setColor(Color.BLACK)
            cornerRadius = 60f
        }

        islandContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = pillBackground
            setPadding(36, 16, 36, 16)
        }

        statusText = TextView(this).apply {
            text = "●  CMF Island"
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
        }

        controlsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = LinearLayout.GONE
            setPadding(0, 12, 0, 4)
        }

        val btnPrev = Button(this).apply {
            text = "⏮"
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.WHITE)
            setOnClickListener { activeController?.transportControls?.skipToPrevious() }
        }

        val btnPlayPause = Button(this).apply {
            text = "⏯"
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
            controlsLayout.visibility = if (isExpanded) LinearLayout.VISIBLE else LinearLayout.GONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 22
        }

        windowManager.addView(islandContainer, params)
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        setupMediaListener()
    }

    private fun setupMediaListener() {
        try {
            val sessionManager = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
            val componentName = ComponentName(this, NotificationListener::class.java)
            val controllers = sessionManager.getActiveSessions(componentName)
            updateMediaInfo(controllers)

            sessionManager.addOnActiveSessionsChangedListener({ list ->
                updateMediaInfo(list)
            }, componentName)
        } catch (e: Exception) {
            statusText.text = "●  Ready"
        }
    }

    private fun updateMediaInfo(controllers: List<MediaController>?) {
        if (!controllers.isNullOrEmpty()) {
            activeController = controllers[0]
            val title = activeController?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "Music Playing"
            val shortTitle = if (title.length > 18) title.substring(0, 18) + "..." else title
            statusText.text = "🎵  $shortTitle"
            statusText.setTextColor(Color.WHITE)
        }
    }

    private fun startForegroundNotification() {
        val channelId = "cmf_island_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "CMF Island Service", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("CMF Dynamic Island Running")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        startForeground(1, notification)
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(batteryReceiver)
        windowManager.removeView(islandContainer)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
