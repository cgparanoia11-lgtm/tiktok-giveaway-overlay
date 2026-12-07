package com.cgparanoia.giveawaytracker

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.*

class MainActivity : Activity() {
    companion object { private const val REQUEST_SCREEN_CAPTURE = 4102 }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        root.addView(TextView(this).apply { text = "Givvy Goblin v1.0"; textSize = 26f })
        root.addView(TextView(this).apply {
            text = "Floating giveaway countdowns with optional on-screen timer detection."
        })
        root.addView(Button(this).apply {
            text = "Allow display over other apps"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        })
        root.addView(Button(this).apply {
            text = "Start floating overlay"
            setOnClickListener {
                if (Settings.canDrawOverlays(this@MainActivity)) {
                    // Start the floating panel first, then bring TikTok's existing task
                    // to the foreground. The system overlay remains above the TikTok activity.
                    startForegroundService(Intent(this@MainActivity, OverlayService::class.java))
                    val tikTokIntent = packageManager.getLaunchIntentForPackage("com.zhiliaoapp.musically")
                    if (tikTokIntent != null) {
                        tikTokIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                        startActivity(tikTokIntent)
                        finish()
                    } else {
                        Toast.makeText(this@MainActivity, "TikTok was not found. Open TikTok, then try again.", Toast.LENGTH_LONG).show()
                    }
                } else {
                    Toast.makeText(this@MainActivity, "Allow overlay permission first", Toast.LENGTH_LONG).show()
                }
            }
        })
        root.addView(Button(this).apply {
            text = "Enable automatic timer detection"
            setOnClickListener {
                val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_SCREEN_CAPTURE)
            }
        })
        root.addView(TextView(this).apply {
            text = "Android will ask permission to share your screen. Timer recognition happens on this phone."
            textSize = 13f
        })
        root.addView(Button(this).apply {
            text = "Stop automatic detection"
            setOnClickListener { stopService(Intent(this@MainActivity, ScreenCaptureService::class.java)) }
        })
        setContentView(root)
    }

    @Deprecated("Deprecated by Android; retained for compatibility with the screen-capture consent flow")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_SCREEN_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                    putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(ScreenCaptureService.EXTRA_DATA, data)
                }
                startForegroundService(serviceIntent)
                Toast.makeText(this, "Automatic timer detection started", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Screen capture permission was not granted", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
