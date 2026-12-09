package com.cgparanoia.giveawaytracker

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    companion object { private const val REQUEST_SCREEN_CAPTURE = 4102 }

    private var waitingForOverlayPermission = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showStartScreen()
    }

    private fun showStartScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 36, 28, 28)
        }
        root.addView(TextView(this).apply {
            text = "Givvy Goblin"
            textSize = 28f
        })
        root.addView(TextView(this).apply {
            text = "Tap Start Goblin. Approve screen sharing when Android asks, and Goblin will start the overlay and open TikTok."
            textSize = 15f
            setPadding(0, 12, 0, 24)
        })
        root.addView(Button(this).apply {
            text = "Start Goblin"
            setOnClickListener { startGoblinFlow() }
        })
        setContentView(root)
    }

    private fun startGoblinFlow() {
        if (!Settings.canDrawOverlays(this)) {
            waitingForOverlayPermission = true
            Toast.makeText(this, "Allow Givvy Goblin to display over other apps, then return here.", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        requestScreenCapturePermission()
    }

    private fun requestScreenCapturePermission() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_SCREEN_CAPTURE)
    }

    override fun onResume() {
        super.onResume()
        if (waitingForOverlayPermission) {
            waitingForOverlayPermission = false
            if (Settings.canDrawOverlays(this)) {
                requestScreenCapturePermission()
            } else {
                Toast.makeText(this, "Overlay permission is needed to start Goblin.", Toast.LENGTH_LONG).show()
            }
        }
    }

    @Deprecated("Deprecated by Android; retained for compatibility with the screen-capture consent flow")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SCREEN_CAPTURE) return

        if (resultCode == RESULT_OK && data != null) {
            val captureIntent = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(ScreenCaptureService.EXTRA_DATA, data)
            }
            startForegroundService(captureIntent)
            startForegroundService(Intent(this, OverlayService::class.java))

            val tikTokIntent = packageManager.getLaunchIntentForPackage("com.zhiliaoapp.musically")
            if (tikTokIntent != null) {
                tikTokIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                startActivity(tikTokIntent)
                finish()
            } else {
                Toast.makeText(this, "Goblin is running, but TikTok was not found. Open TikTok manually.", Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, "Screen sharing was not approved. Goblin was not started.", Toast.LENGTH_LONG).show()
        }
    }
}
