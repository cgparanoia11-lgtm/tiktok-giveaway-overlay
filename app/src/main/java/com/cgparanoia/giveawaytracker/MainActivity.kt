package com.cgparanoia.giveawaytracker

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Toast

class MainActivity : Activity() {
    companion object { private const val REQUEST_SCREEN_CAPTURE = 4102 }

    private var waitingForOverlayPermission = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(0.58f)

        val root = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }

        val startButton = ImageView(this).apply {
            setImageBitmap(assets.open("goblin_start_button.png").use { android.graphics.BitmapFactory.decodeStream(it) })
            contentDescription = "Start Goblin"
            scaleType = ImageView.ScaleType.FIT_CENTER
            isClickable = true
            isFocusable = true
            setOnClickListener { startGoblinFlow() }
        }

        root.addView(startButton, FrameLayout.LayoutParams(dp(280), dp(136), Gravity.CENTER))
        setContentView(root)

        window.setLayout(dp(304), dp(156))
        window.setGravity(Gravity.CENTER)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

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
