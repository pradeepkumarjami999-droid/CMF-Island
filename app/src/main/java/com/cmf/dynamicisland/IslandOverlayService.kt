package com.cmf.dynamicisland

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
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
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
        val type: String, // "MUSIC", "TIMER", "NOTE"
        val title: String,
        val subtitle: String,
        val sourcePkg: String,
        val art: Bitmap? = null,
        val timerBaseElapsed: Long = 0L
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
    private val waveBars = mutableListOf<View>()
    private var waveAnimator: ValueAnimator? = null

    private lateinit var expandedStackContainer: LinearLayout

    private var isExpanded = false
    private var isVisible = false
    private var isSwipingOrAnimating = false
    private var activeIndex = 0
    private var dismissedSongTitle: String? = null
    private var lastPlayingTimestamp: Long = 0L
    private var currentGlowColor: Int = Color.argb(115, 255, 255, 255)
    private var currentWaveColor: Int = Color.parseColor("#4ADE80")

    private val items = mutableListOf<IslandItem>()
    private var activeController: MediaController? = null

    private val handler = Handler(Looper.getMainLooper())

    private val periodicUpdater = object : Runnable {
        override fun run() {
            if (!isSwipingOrAnimating) {
                refreshMediaControllerIfNeeded()
                syncMusicItem()

                if (getVisibleItems().isEmpty()) {
                    isExpanded = false
                }
                renderIsland(animateBounds = false)
            }
            handler.postDelayed(this, 500L)
        }
    }

    private val mediaCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            val st = state?.state
            if (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING || st == PlaybackState.STATE_CONNECTING) {
                lastPlayingTimestamp = System.currentTimeMillis()
            }
            if (!isSwipingOrAnimating) {
                syncMusicItem()
                renderIsland(animateBounds = false)
            }
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            val newTitle = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            if (newTitle != null && newTitle != dismissedSongTitle) {
                dismissedSongTitle = null
                lastPlayingTimestamp = System.currentTimeMillis()
            }
            if (!isSwipingOrAnimating) {
                syncMusicItem()
                renderIsland(animateBounds = false)
            }
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "com.cmf.dynamicisland.PIN_NOTE" -> {
                    val note = intent.getStringExtra("note") ?: return
                    upsertItem(IslandItem("NOTE_PIN", "NOTE", "Pinned Note", note, ""))
                }
                "com.cmf.dynamicisland.LIVE_EVENT" -> {
                    val type = intent.getStringExtra("type") ?: return
                    if (type != "TIMER") return

                    val title = intent.getStringExtra("title") ?: "Timer"
                    val text = intent.getStringExtra("text") ?: ""
                    val pkg = intent.getStringExtra("pkg") ?: ""
                    val whenTime = intent.getLongExtra("whenTime", 0L)
                    val timerRemainingMs = intent.getLongExtra("timerRemainingMs", 0L)
                    val now = System.currentTimeMillis()

                    val timerBase = when {
                        timerRemainingMs > 0L -> SystemClock.elapsedRealtime() + timerRemainingMs
                        whenTime > now -> SystemClock.elapsedRealtime() + (whenTime - now)
                        else -> 0L
                    }

                    upsertItem(
                        IslandItem(
                            id = "MSG_TIMER",
                            type = "TIMER",
                            title = title,
                            subtitle = text,
                            sourcePkg = pkg,
                            timerBaseElapsed = timerBase
                        )
                    )
                }
                "com.cmf.dynamicisland.REMOVE_EVENT" -> {
                    val type = intent.getStringExtra("type") ?: return
                    if (type == "TIMER") {
                        val removed = items.removeAll { it.type == "TIMER" }
                        if (removed && !isSwipingOrAnimating) {
                            if (getVisibleItems().isEmpty()) isExpanded = false
                            renderIsland(animateBounds = true)
                        }
                    }
                }
                "com.cmf.dynamicisland.FOREGROUND_CHANGED" -> {
                    if (!isSwipingOrAnimating) {
                        renderIsland(animateBounds = false)
                    }
                }
                "com.cmf.dynamicisland.UPDATE_STYLE" -> {
                    applyGlassStyle()
                }
            }
        }
    }

    private fun extractDominantColor(bitmap: Bitmap?): Int? {
        if (bitmap == null || bitmap.width <= 0 || bitmap.height <= 0) return null
        return try {
            val scaled = Bitmap.createScaledBitmap(bitmap, 12, 12, true)
            var rSum = 0L
            var gSum = 0L
            var bSum = 0L
            var count = 0
            for (x in 2 until 10) {
                for (y in 2 until 10) {
                    val px = scaled.getPixel(x, y)
                    val r = Color.red(px)
                    val g = Color.green(px)
                    val b = Color.blue(px)
                    if (r + g + b in 90..680) {
                        rSum += r
                        gSum += g
                        bSum += b
                        count++
                    }
                }
            }
            if (count > 0) {
                val r = (rSum / count).toInt().coerceIn(80, 255)
                val g = (gSum / count).toInt().coerceIn(80, 255)
                val b = (bSum / count).toInt().coerceIn(80, 255)
                Color.rgb(r, g, b)
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun formatTimeMs(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L)) / 1000L
        val hrs = totalSec / 3600L
        val min = (totalSec % 3600L) / 60L
        val sec = totalSec % 60L
        return if (hrs > 0L) {
            String.format("%d:%02d:%02d", hrs, min, sec)
        } else {
            String.format("%02d:%02d", min, sec)
        }
    }

    private fun upsertItem(newItem: IslandItem) {
        items.removeAll { it.id == newItem.id }
        items.add(0, newItem)
        activeIndex = 0
        if (!isSwipingOrAnimating) {
            renderIsland(animateBounds = true)
        }
    }

    private fun syncMusicItem() {
        items.removeAll { it.id == "MUSIC" }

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

    private fun applyGlassStyle(overrideBorderColor: Int? = null) {
        val density = resources.displayMetrics.density
        val prefs = getSharedPreferences("island_prefs", Context.MODE_PRIVATE)
        val alpha = prefs.getInt("bg_alpha", 175).coerceIn(75, 245)

        val topSheen = Color.argb((alpha * 0.88f).toInt(), 28, 30, 36)
        val midGlass = Color.argb(alpha, 12, 13, 16)
        val bottomDepth = Color.argb((alpha * 0.96f).toInt(), 6, 7, 9)

        pillBackground.orientation = GradientDrawable.Orientation.TOP_BOTTOM
        pillBackground.colors = intArrayOf(topSheen, midGlass, bottomDepth)
        val strokeColor = overrideBorderColor ?: Color.argb(115, 255, 255, 255)
        pillBackground.setStroke(
            (1.3f * density).toInt().coerceAtLeast(1),
            strokeColor
        )
    }

    override fun onCreate() {
        super.onCreate()
        removeAnyExistingOverlay()
        isRunning = true
        startForegroundNotification()

        IslandAccessibilityService.onScreenTouchedOutside = {
            handler.post {
                if (isExpanded && !isSwipingOrAnimating) {
                    isExpanded = false
                    renderIsland(animateBounds = true)
                }
            }
        }

        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val host = FrameLayout(this).apply {
            visibility = View.GONE
            clipChildren = false
            clipToPadding = false
            setPadding(dp(72), 0, dp(72), dp(14))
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

        val leftSideWidth = dp(106)
        val rightSideWidth = dp(76)
        val cameraHoleWidth = dp(28)

        compactRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val leftBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(leftSideWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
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
            ellipsize = TextUtils.TruncateAt.MARQUEE
            marqueeRepeatLimit = -1
            isSelected = true
        }

        leftBox.addView(leftIcon)
        leftBox.addView(leftBadgeText)

        val cameraGap = Space(this).apply {
            layoutParams = LinearLayout.LayoutParams(cameraHoleWidth, dp(24))
        }

        val rightBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(rightSideWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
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
                    setColor(currentWaveColor)
                }
            }
            waveBars.add(bar)
            waveformContainer.addView(bar)
        }

        rightBox.addView(rightBadgeText)
        rightBox.addView(waveformContainer)

        compactRow.addView(leftBox)
        compactRow.addView(cameraGap)
        compactRow.addView(rightBox)

        expandedStackContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            setPadding(dp(12), dp(12), dp(12), dp(10))
            minimumWidth = dp(330)
        }

        rootContainer.addView(compactRow)
        rootContainer.addView(expandedStackContainer)
        host.addView(rootContainer)

        // వెన్నలా స్మూత్ ఫింగర్-ట్రాకింగ్ + VelocityTracker స్వైప్
        val touchSlop = (ViewConfiguration.get(this).scaledTouchSlop * 0.75f).toInt()
        var downRawX = 0f
        var downRawY = 0f
        var isDragging = false
        var longPressTriggered = false
        var velocityTracker: VelocityTracker? = null

        val longPressRunnable = Runnable {
            if (!isDragging) {
                longPressTriggered = true
                rootContainer.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                rootContainer.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                isExpanded = !isExpanded
                renderIsland(animateBounds = true)
            }
        }

        rootContainer.setOnTouchListener { v, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                if (isExpanded && !isSwipingOrAnimating) {
                    isExpanded = false
                    renderIsland(animateBounds = true)
                }
                return@setOnTouchListener true
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    isDragging = false
                    longPressTriggered = false
                    isSwipingOrAnimating = true

                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain()
                    velocityTracker?.addMovement(event)

                    v.pivotX = v.width / 2f
                    v.pivotY = v.height / 2f
                    v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(70).start()
                    handler.postDelayed(longPressRunnable, 360L)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!isDragging && abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                        isDragging = true
                        handler.removeCallbacks(longPressRunnable)
                        v.animate().scaleX(1f).scaleY(1f).setDuration(50).start()
                    }
                    if (isDragging) {
                        v.translationX = dx
                        val fadeRatio = (1f - (abs(dx) / dp(210).toFloat())).coerceIn(0.25f, 1f)
                        v.alpha = fadeRatio
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    velocityTracker?.addMovement(event)
                    velocityTracker?.computeCurrentVelocity(1000)
                    val vx = velocityTracker?.xVelocity ?: 0f
                    velocityTracker?.recycle()
                    velocityTracker = null

                    v.animate().scaleX(1f).scaleY(1f).setDuration(80).start()

                    if (isDragging) {
                        val dx = event.rawX - downRawX
                        val distThreshold = dp(34).toFloat()
                        val velThreshold = 350f
                        val visibleList = getVisibleItems()
                        val isSwipeSuccess = event.actionMasked == MotionEvent.ACTION_UP &&
                            visibleList.isNotEmpty() &&
                            (abs(dx) >= distThreshold || (abs(vx) >= velThreshold && abs(dx) > dp(14)))

                        if (isSwipeSuccess) {
                            val dir = if (dx != 0f) (if (dx > 0f) 1f else -1f) else (if (vx > 0f) 1f else -1f)
                            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)

                            if (visibleList.size > 1) {
                                v.animate()
                                    .translationX(dir * dp(160).toFloat())
                                    .alpha(0f)
                                    .setDuration(120)
                                    .setInterpolator(AccelerateInterpolator(1.2f))
                                    .setListener(object : AnimatorListenerAdapter() {
                                        override fun onAnimationEnd(animation: Animator) {
                                            v.animate().setListener(null)
                                            activeIndex = if (dir < 0f) {
                                                (activeIndex + 1) % visibleList.size
                                            } else {
                                                (activeIndex - 1 + visibleList.size) % visibleList.size
                                            }
                                            v.translationX = -dir * dp(110).toFloat()
                                            v.alpha = 0f
                                            renderIsland(animateBounds = false)
                                            v.animate()
                                                .translationX(0f)
                                                .alpha(1f)
                                                .setDuration(200)
                                                .setInterpolator(DecelerateInterpolator(1.4f))
                                                .setListener(object : AnimatorListenerAdapter() {
                                                    override fun onAnimationEnd(anim: Animator) {
                                                        v.animate().setListener(null)
                                                        isSwipingOrAnimating = false
                                                    }
                                                })
                                                .start()
                                        }
                                    })
                                    .start()
                            } else {
                                val targetItem = visibleList[0]
                                v.animate()
                                    .translationX(dir * dp(260).toFloat())
                                    .alpha(0f)
                                    .setDuration(150)
                                    .setInterpolator(AccelerateInterpolator(1.2f))
                                    .setListener(object : AnimatorListenerAdapter() {
                                        override fun onAnimationEnd(animation: Animator) {
                                            v.animate().setListener(null)
                                            // మధ్యలోకి రాకుండా నేరుగా హైడ్ చేసి ఆ తర్వాతే రీసెట్ చేయడం
                                            windowHost?.visibility = View.GONE
                                            isVisible = false
                                            isExpanded = false
                                            v.translationX = 0f
                                            v.alpha = 1f
                                            v.scaleX = 1f
                                            v.scaleY = 1f
                                            items.removeAll { it.id == targetItem.id }
                                            if (targetItem.id == "MUSIC") {
                                                dismissedSongTitle = targetItem.title
                                            }
                                            isSwipingOrAnimating = false
                                        }
                                    })
                                    .start()
                            }
                        } else {
                            v.animate()
                                .translationX(0f)
                                .alpha(1f)
                                .setDuration(180)
                                .setInterpolator(DecelerateInterpolator(1.4f))
                                .setListener(object : AnimatorListenerAdapter() {
                                    override fun onAnimationEnd(animation: Animator) {
                                        v.animate().setListener(null)
                                        isSwipingOrAnimating = false
                                    }
                                })
                                .start()
                        }
                    } else {
                        isSwipingOrAnimating = false
                        if (!longPressTriggered && event.actionMasked == MotionEvent.ACTION_UP) {
                            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            val visibleList = getVisibleItems()
                            if (isExpanded) {
                                isExpanded = false
                                renderIsland(animateBounds = true)
                            } else if (visibleList.isNotEmpty()) {
                                val current = visibleList[activeIndex.coerceIn(0, visibleList.size - 1)]
                                openItemApp(current)
                            }
                        }
                    }
                    isDragging = false
                    true
                }

                else -> true
            }
        }

        attachWindowSafely()

        try {
            val stateFilter = IntentFilter().apply {
                addAction("com.cmf.dynamicisland.LIVE_EVENT")
                addAction("com.cmf.dynamicisland.REMOVE_EVENT")
                addAction("com.cmf.dynamicisland.FOREGROUND_CHANGED")
                addAction("com.cmf.dynamicisland.UPDATE_STYLE")
                addAction("com.cmf.dynamicisland.PIN_NOTE")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(stateReceiver, stateFilter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(stateReceiver, stateFilter)
            }
        } catch (_: Exception) {}

        handler.post(periodicUpdater)
        setupMediaListener()
    }

    private fun startWaveformAnimation() {
        waveBars.forEach { bar ->
            (bar.background as? GradientDrawable)?.setColor(currentWaveColor)
        }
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
        if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            return emptyList()
        }

        val fg = getForegroundAppFallback().lowercase()
        if (fg.isEmpty()) return items

        return items.filter { item ->
            when (item.type) {
                "NOTE", "TIMER" -> true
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
                else -> false
            }
        }
    }

    private fun removeItem(item: IslandItem) {
        items.removeAll { it.id == item.id }
        if (item.id == "MUSIC") {
            dismissedSongTitle = item.title
        }
        if (getVisibleItems().isEmpty()) {
            isExpanded = false
        }
        renderIsland(animateBounds = true)
    }

    private fun openItemApp(item: IslandItem) {
        if (item.type == "NOTE") {
            isExpanded = !isExpanded
            renderIsland(animateBounds = true)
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

        if (item.type == "MUSIC") {
            try {
                val sessionIntent = activeController?.sessionActivity
                if (sessionIntent != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && optionsBundle != null) {
                        sessionIntent.send(this, 0, null, null, null, null, optionsBundle)
                    } else {
                        sessionIntent.send()
                    }
                    isExpanded = false
                    return
                }
            } catch (_: Exception) {}
        }

        val candidatePackages = when (item.type) {
            "TIMER" -> listOfNotNull(
                item.sourcePkg.ifEmpty { null },
                "com.google.android.deskclock",
                "com.android.deskclock"
            )
            "MUSIC" -> listOfNotNull(
                activeController?.packageName,
                item.sourcePkg.ifEmpty { null },
                "app.revanced.android.apps.youtube.music",
                "app.rvx.android.apps.youtube.music",
                "com.google.android.apps.youtube.music",
                "com.google.android.youtube"
            )
            else -> emptyList()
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
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && optionsBundle != null) {
                    pi.send(this, 0, null, null, null, null, optionsBundle)
                } else {
                    pi.send()
                }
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
        if (isSwipingOrAnimating) return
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

        if (current.type == "MUSIC" && current.art != null) {
            val dom = extractDominantColor(current.art)
            if (dom != null) {
                currentWaveColor = dom
                currentGlowColor = Color.argb(180, Color.red(dom), Color.green(dom), Color.blue(dom))
            } else {
                currentWaveColor = Color.parseColor("#4ADE80")
                currentGlowColor = Color.argb(115, 255, 255, 255)
            }
        } else {
            currentWaveColor = Color.parseColor("#4ADE80")
            currentGlowColor = Color.argb(115, 255, 255, 255)
        }
        applyGlassStyle(currentGlowColor)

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
                                "TIMER" -> android.R.drawable.ic_lock_idle_alarm
                                else -> android.R.drawable.ic_menu_edit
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
                            "TIMER", "NOTE" -> Color.parseColor("#FACC15")
                            else -> Color.WHITE
                        }
                    )
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }

                val expandedSubText = if (item.type == "TIMER" && item.timerBaseElapsed > SystemClock.elapsedRealtime()) {
                    formatTimeMs(item.timerBaseElapsed - SystemClock.elapsedRealtime())
                } else {
                    item.subtitle
                }

                val subTv = TextView(this).apply {
                    text = expandedSubText
                    textSize = if (item.type == "NOTE" || item.type == "TIMER") 13.5f else 12.5f
                    setTextColor(if (item.type == "NOTE") Color.WHITE else Color.parseColor("#D4D4D8"))
                    maxLines = if (item.type == "NOTE") 12 else 3
                    ellipsize = TextUtils.TruncateAt.END
                }

                textCol.addView(titleTv)
                textCol.addView(subTv)

                val closeBtn = TextView(this).apply {
                    text = "✕"
                    textSize = 16f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#D4D4D8"))
                    setPadding(dp(12), dp(6), dp(6), dp(6))
                    setOnClickListener { removeItem(item) }
                }

                topLine.addView(iconView)
                topLine.addView(textCol)
                topLine.addView(closeBtn)
                row.addView(topLine)

                if (item.type == "MUSIC") {
                    val durationMs = activeController?.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                    val posMs = activeController?.playbackState?.position ?: 0L

                    if (durationMs > 0L) {
                        val timeRow = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            setPadding(0, dp(8), 0, 0)
                        }
                        val posTv = TextView(this).apply {
                            text = formatTimeMs(posMs)
                            textSize = 11f
                            setTextColor(Color.parseColor("#A1A1AA"))
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        val durTv = TextView(this).apply {
                            text = formatTimeMs(durationMs)
                            textSize = 11f
                            setTextColor(Color.parseColor("#A1A1AA"))
                            gravity = Gravity.END
                        }
                        timeRow.addView(posTv)
                        timeRow.addView(durTv)
                        row.addView(timeRow)

                        val musicSeek = SeekBar(this).apply {
                            max = (durationMs / 1000L).toInt().coerceAtLeast(1)
                            progress = (posMs / 1000L).toInt().coerceIn(0, max)
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            )
                            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                                    if (fromUser) {
                                        activeController?.transportControls?.seekTo(value * 1000L)
                                    }
                                }
                                override fun onStartTrackingTouch(sb: SeekBar?) {}
                                override fun onStopTrackingTouch(sb: SeekBar?) {}
                            })
                        }
                        row.addView(musicSeek)
                    }

                    val ctrls = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER
                        setPadding(0, dp(4), 0, 0)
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
                        "TIMER" -> android.R.drawable.ic_lock_idle_alarm
                        else -> android.R.drawable.ic_menu_edit
                    }
                )
            }

            leftBadgeText.text = if (current.type == "NOTE") current.subtitle else current.title

            if (current.type == "MUSIC" && visibleList.size == 1) {
                rightBadgeText.visibility = View.GONE
                waveformContainer.visibility = View.VISIBLE
                startWaveformAnimation()
            } else {
                stopWaveformAnimation()
                waveformContainer.visibility = View.GONE
                rightBadgeText.visibility = View.VISIBLE
                rightBadgeText.text = if (visibleList.size > 1) {
                    "+${visibleList.size - 1}"
                } else if (current.type == "TIMER" && current.timerBaseElapsed > SystemClock.elapsedRealtime()) {
                    val rem = current.timerBaseElapsed - SystemClock.elapsedRealtime()
                    formatTimeMs(rem)
                } else {
                    when (current.type) {
                        "TIMER" -> current.subtitle.ifEmpty { "TIME" }
                        "NOTE" -> "PIN"
                        else -> ""
                    }
                }
            }

            rightBadgeText.setTextColor(
                when (current.type) {
                    "TIMER", "NOTE" -> Color.parseColor("#FACC15")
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
        if (isSwipingOrAnimating) return
        host.visibility = View.VISIBLE

        if (isVisible) return
        isVisible = true
        rootContainer.animate().cancel()
        rootContainer.translationX = 0f
        rootContainer.translationY = 0f
        rootContainer.alpha = 1f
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
        if (!isSwipingOrAnimating) {
            syncMusicItem()
            renderIsland(animateBounds = false)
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        attachWindowSafely()
        syncMusicItem()
        renderIsland(animateBounds = false)
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
        stopWaveformAnimation()
        handler.removeCallbacksAndMessages(null)
        try { activeController?.unregisterCallback(mediaCallback) } catch (_: Exception) {}
        try { unregisterReceiver(stateReceiver) } catch (_: Exception) {}
        removeAnyExistingOverlay()
        isWindowAttached = false
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
