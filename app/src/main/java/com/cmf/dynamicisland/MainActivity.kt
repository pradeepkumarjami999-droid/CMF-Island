package com.cmf.dynamicisland

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(60, 60, 60, 60)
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
                    Toast.makeText(this@MainActivity, "ఇప్పటికే పర్మిషన్ ఉంది!", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val btnNotification = Button(this).apply {
            text = "2. Media Access Permission ఇవ్వండి"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }

        val btnStart = Button(this).apply {
            text = "3. Dynamic Island ఆన్ చేయండి"
            setOnClickListener {
                if (Settings.canDrawOverlays(this@MainActivity)) {
                    val intent = Intent(this@MainActivity, IslandOverlayService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(intent)
                    } else {
                        startService(intent)
                    }
                    Toast.makeText(this@MainActivity, "System Capsule సిద్ధంగా ఉంది!", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@MainActivity, "ముందుగా Overlay పర్మిషన్ ఇవ్వండి", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val btnStop = Button(this).apply {
            text = "4. పూర్తిగా ఆపండి"
            setOnClickListener {
                stopService(Intent(this@MainActivity, IslandOverlayService::class.java))
                Toast.makeText(this@MainActivity, "System Capsule ఆగిపోయింది!", Toast.LENGTH_SHORT).show()
            }
        }

        layout.addView(title)
        layout.addView(btnOverlay)
        layout.addView(btnNotification)
        layout.addView(btnStart)
        layout.addView(btnStop)

        setContentView(layout)
    }
}
