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

    data class IslandItem(
        val id: String,
        val type: String, // WHATSAPP, TELEGRAM, INSTAGRAM, SMS, CALL, MUSIC, TORCH, SYSTEM
        val title: String,
        val subtitle: String,
        val sourcePkg: String,
        val art: Bitmap? = null,
        val expiresAt: Long = 0L
    )

    private lateinit var windowManager: WindowManager
    private lateinit var windowHost: FrameLayout
    private lateinit var rootContainer: LinearLayout
    private lateinit var pillBackground: GradientDrawable

    private lateinit var compactRow: LinearLayout
    private lateinit var leftIcon: ImageView
    private lateinit var leftBadgeText: TextView
    private lateinit var rightBadgeText: TextView

    private lateinit var expandedStackContainer: LinearLayout

    private var isExpanded = false
    private var isVisible = false
    private var activeIndex = 0
    private var dismissedSongTitle: String? = null

    private val items = mutableListOf<IslandItem>()
    private var activeController: MediaController? = null
    private var wasCharging = false
    private var isTorchOn = false
    private var rearCameraId: String? = null
    private lateinit var cameraManager: CameraManager

    private val handler = Handler(Looper.getMainLooper())

    private val expiryChecker = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val removed = items.removeAll { it.expiresAt in 1..now }
            if (removed) {
                if (items.isEmpty()) isExpanded = false
                renderIsland(animateBounds = true)
            }
            handler.postDelayed(this, 1000L)
        }
    }

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == rearCameraId) {
                isTorchOn = enabled
                syncSystemItems()
                renderIsland(animateBounds = true)
            }
        }
    }

    private val mediaCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            if (state?.state != PlaybackState.STATE_PLAYING) {
                dismissedSongTitle = null
            }
            syncSystemItems()
            renderIsland(animateBounds = false)
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            val newTitle = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            if (newTitle != null && newTitle != dismissedSongTitle) {
                dismissedSongTitle = null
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
                upsertItem(IslandItem("BAT", "SYSTEM", "Charging", "$level%", "", expiresAt = System.currentTimeMillis() + 3500L))
            } else if (!isCharging && level in 1..20 && wasCharging) {
                upsertItem(IslandItem("BAT", "SYSTEM", "Low Battery", "$level% remaining", "", expiresAt = System.currentTimeMillis() + 3500L))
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
                        upsertItem(IslandItem("BT", "SYSTEM", "Bluetooth", "Earphones Connected", "", expiresAt = System.currentTimeMillis() + 4000L))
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
                    val pkg = when (type) {
                        "WHATSAPP" -> "com.whatsapp"
                        "TELEGRAM" -> "org.telegram"
                        "INSTAGRAM" -> "com.instagram"
                        "SMS" -> "messaging"
                        else -> ""
                    }
                    val persistent = type in setOf("WHATSAPP", "TELEGRAM", "INSTAGRAM", "SMS", "CALL")
                    val expiry = if (persistent) 0L else System.currentTimeMillis() + 5000L
                    upsertItem(IslandItem("MSG_$type", type, title, text, pkg, expiresAt = expiry))
                }
                "com.cmf.dynamicisland.FOREGROUND_CHANGED" -> {
                    // Auto-remove message alert if user opened that exact app
                    val fg = IslandAccessibilityService.currentForegroundPackage
                    if (fg.isNotEmpty()) {
                        items.removeAll { it.sourcePkg.isNotEmpty() && fg.contains(it.sourcePkg) }
                    }
                    renderIsland(animateBounds = false)
                }
                "com.cmf.dynamicisland.UPDATE_STYLE" -> {
                    applyBackgroundTransparency()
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
            items.add(0, IslandItem("TORCH", "TORCH", "Torch ON", "Tap to turn off", ""))
        }

        val isPlaying = activeController?.playbackState?.state == PlaybackState.STATE_PLAYING
        if (isPlaying) {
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

    private fun applyBackgroundTransparency() {
        val prefs = getSharedPreferences("island_prefs", Context.MODE_PRIVATE)
        val alpha = prefs.getInt("bg_alpha", 255).coerceIn(55, 255)
        pillBackground.setColor(Color.argb(alpha, 0, 0, 0))
        pillBackground.setStroke((1 * resources.displayMetrics.density).toInt(), Color.argb((alpha * 0.45f).toInt(), 90, 90, 90))
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()

        val accService = IslandAccessibilityService.instance
        windowManager = (accService?.getSystemService(WINDOW_SERVICE) ?: getSystemService(WINDOW_SERVICE)) as WindowManager

        // Collapse expanded island when user taps anywhere else on screen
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
            cameraManager.registerTorchCallback(torchCallback, handler)
        } catch (_: Exception) {}

        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        windowHost = FrameLayout(this).apply {
            visibility = View.GONE
        }

        pillBackground = GradientDrawable().apply {
            cornerRadius = dp(36).toFloat()
        }
        applyBackgroundTransparency()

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

        // Clean status label without red waveform lines
        rightBadgeText = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#B0B0B0"))
            gravity = Gravity.END
            maxLines = 1
        }

        rightBox.addView(rightBadgeText)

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
                        v.translationX = deltaX * 0.45f
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).translationX(0f).setDuration(160).start()
                    val deltaX = event.rawX - downRawX
                    val visibleList = getVisibleItems()
                    if (isSwiping && abs(deltaX) > dp(40)) {
                        // Swipe switches between WhatsApp, Songs, Torch inside the island!
                        if (visibleList.size > 1) {
                            activeIndex = if (deltaX < 0) {
                                (activeIndex + 1) % visibleList.size
                            } else {
                                (activeIndex - 1 + visibleList.size) % visibleList.size
                            }
                            renderIsland(animateBounds = true)
                        } else if (visibleList.size == 1) {
                            // Single item swipe dismisses it
                            removeItem(visibleList[0])
                        }
                    } else if (!isSwiping) {
                        isExpanded = !isExpanded
                        renderIsland(animateBounds = true)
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

        val stateFilter = IntentFilter().apply {
            addAction("com.cmf.dynamicisland.LIVE_EVENT")
            addAction("com.cmf.dynamicisland.FOREGROUND_CHANGED")
            addAction("com.cmf.dynamicisland.UPDATE_STYLE")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stateReceiver, stateFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(stateReceiver, stateFilter)
        }

        handler.post(expiryChecker)
        setupMediaListener()
    }

    private fun getVisibleItems(): List<IslandItem> {
        val fg = IslandAccessibilityService.currentForegroundPackage
        // Hide an item while its own app is open in foreground; show automatically when minimized!
        return items.filter { item ->
            item.sourcePkg.isEmpty() || fg.isEmpty() || !fg.contains(item.sourcePkg)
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

    private fun openItemApp(item: IslandItem) {
        isExpanded = false
        renderIsland(animateBounds = false)
        if (item.id == "TORCH") {
            try { rearCameraId?.let { cameraManager.setTorchMode(it, false) } } catch (_: Exception) {}
            return
        }
        val pkgToOpen = when (item.type) {
            "WHATSAPP" -> "com.whatsapp"
            "TELEGRAM" -> "org.telegram.messenger"
            "INSTAGRAM" -> "com.instagram.android"
            else -> item.sourcePkg
        }
        if (pkgToOpen.isNotEmpty()) {
            val launch = packageManager.getLaunchIntentForPackage(pkgToOpen)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
            }
        }
    }

    private fun applyAppleSpringTransition(expanding: Boolean) {
        val bounds = ChangeBounds().apply {
            duration = if (expanding) 380L else 280L
            interpolator = if (expanding) OvershootInterpolator(1.15f) else DecelerateInterpolator(1.4f)
        }
        val fade = Fade().apply { duration = 160L }
        val transition = TransitionSet().apply {
            ordering = TransitionSet.ORDERING_TOGETHER
            addTransition(bounds)
            addTransition(fade)
        }
        TransitionManager.beginDelayedTransition(windowHost, transition)
    }

    private fun renderIsland(animateBounds: Boolean) {
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val visibleList = getVisibleItems()

        if (visibleList.isEmpty()) {
            animateHide()
            return
        }

        if (activeIndex >= visibleList.size) activeIndex = 0
        val current = visibleList[activeIndex]

        if (animateBounds && isVisible) {
            applyAppleSpringTransition(isExpanded)
        }

        if (isExpanded) {
            pillBackground.cornerRadius = 28f * density
            compactRow.visibility = View.GONE
            expandedStackContainer.visibility = View.VISIBLE
            expandedStackContainer.removeAllViews()

            // Show ALL active items (WhatsApp, Songs, Torch) inside expanded Island
            visibleList.forEachIndexed { idx, item ->
                if (idx > 0) {
                    val divider = View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
                        ).apply { setMargins(0, dp(8), 0, dp(8)) }
                        setBackgroundColor(Color.parseColor("#2A2A2A"))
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
                            "WHATSAPP" -> Color.parseColor("#25D366")
                            "TELEGRAM" -> Color.parseColor("#2AABEE")
                            "INSTAGRAM" -> Color.parseColor("#E1306C")
                            "TORCH" -> Color.parseColor("#FACC15")
                            else -> Color.WHITE
                        }
                    )
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }

                val subTv = TextView(this).apply {
                    text = item.subtitle
                    textSize = 12.5f
                    setTextColor(Color.parseColor("#B8B8B8"))
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }

                textCol.addView(titleTv)
                textCol.addView(subTv)

                // Dismiss "✕" button for each item ("vaddu anukunte povaali")
                val closeBtn = TextView(this).apply {
                    text = "✕"
                    textSize = 16f
                    setTextColor(Color.parseColor("#999999"))
                    setPadding(dp(12), dp(6), dp(6), dp(6))
                    setOnClickListener { removeItem(item) }
                }

                topLine.addView(iconView)
                topLine.addView(textCol)
                topLine.addView(closeBtn)
                row.addView(topLine)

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
                        else -> android.R.drawable.sym_action_chat
                    }
                )
            }

            leftBadgeText.text = current.title
            // Clean right badge without red lines; shows "+1" if multiple items are stacked inside
            rightBadgeText.text = if (visibleList.size > 1) {
                "+${visibleList.size - 1}"
            } else {
                when (current.type) {
                    "WHATSAPP" -> "WA"
                    "TELEGRAM" -> "TG"
                    "INSTAGRAM" -> "IG"
                    "TORCH" -> "OFF"
                    "MUSIC" -> "PLAY"
                    else -> ""
                }
            }
            rightBadgeText.setTextColor(
                when (current.type) {
                    "WHATSAPP" -> Color.parseColor("#25D366")
                    "TELEGRAM" -> Color.parseColor("#2AABEE")
                    "INSTAGRAM" -> Color.parseColor("#E1306C")
                    "TORCH" -> Color.parseColor("#FACC15")
                    else -> Color.parseColor("#A1A1AA")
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
        syncSystemItems()
        renderIsland(animateBounds = false)
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        try { cameraManager.unregisterTorchCallback(torchCallback) } catch (_: Exception) {}
        activeController?.unregisterCallback(mediaCallback)
        unregisterReceiver(batteryReceiver)
        unregisterReceiver(bluetoothReceiver)
        unregisterReceiver(stateReceiver)
        windowManager.removeView(windowHost)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
