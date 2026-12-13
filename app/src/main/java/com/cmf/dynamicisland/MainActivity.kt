package com.cmf.dynamicisland

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val permsToRequest = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            permsToRequest.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED
        ) {
            permsToRequest.add(Manifest.permission.ANSWER_PHONE_CALLS)
        }
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            permsToRequest.add(Manifest.permission.READ_PHONE_STATE)
        }
        if (permsToRequest.isNotEmpty()) {
            requestPermissions(permsToRequest.toTypedArray(), 101)
        }

        val scroll = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(60, 80, 60, 80)
        }

        val title = TextView(this).apply {
            text = "System Capsule Settings"
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 50)
        }

        val btnOverlay = Button(this).apply {
            text = "1. Overlay Permission ఇవ్వండి"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                } else {
                    Toast.makeText(this@MainActivity, "ఇప్పటికే Overlay పర్మిషన్ ఉంది!", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val btnAccessibility = Button(this).apply {
            text = "2. Touch & Auto-Start (Accessibility) ఆన్ చేయండి"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val btnNotification = Button(this).apply {
            text = "3. Media & Call Access ఇవ్వండి"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }

        val btnCallPerm = Button(this).apply {
            text = "4. Call Answer/Decline Permission ఇవ్వండి"
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    requestPermissions(
                        arrayOf(
                            Manifest.permission.ANSWER_PHONE_CALLS,
                            Manifest.permission.READ_PHONE_STATE
                        ),
                        102
                    )
                }
            }
        }

        val btnUsage = Button(this).apply {
            text = "5. App Usage Access ఇవ్వండి"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            }
        }

        val btnBattery = Button(this).apply {
            text = "6. Battery Optimization ఆఫ్ చేయండి"
            setOnClickListener {
                try {
                    val intent = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
        }

        val btnStart = Button(this).apply {
            text = "7. Dynamic Island ఆన్ చేయండి"
            setOnClickListener {
                if (Settings.canDrawOverlays(this@MainActivity) || IslandAccessibilityService.instance != null) {
                    val intent = Intent(this@MainActivity, IslandOverlayService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(intent)
                    } else {
                        startService(intent)
                    }
                    Toast.makeText(this@MainActivity, "System Capsule సిద్ధంగా ఉంది!", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@MainActivity, "ముందుగా Overlay లేదా Accessibility పర్మిషన్ ఇవ్వండి", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val btnStop = Button(this).apply {
            text = "8. పూర్తిగా ఆపండి"
            setOnClickListener {
                stopService(Intent(this@MainActivity, IslandOverlayService::class.java))
                Toast.makeText(this@MainActivity, "System Capsule ఆగిపోయింది!", Toast.LENGTH_SHORT).show()
            }
        }

        layout.addView(title)
        layout.addView(btnOverlay)
        layout.addView(btnAccessibility)
        layout.addView(btnNotification)
        layout.addView(btnCallPerm)
        layout.addView(btnUsage)
        layout.addView(btnBattery)
        layout.addView(btnStart)
        layout.addView(btnStop)

        scroll.addView(layout)
        setContentView(scroll)
    }
}
