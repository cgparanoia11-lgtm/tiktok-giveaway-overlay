package com.cgparanoia.giveawaytracker

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast

/**
 * Shows Givvy Goblin status messages in the center of the display, including
 * while TikTok is in the foreground. Falls back to a centered system Toast
 * before overlay permission has been granted.
 */
object GoblinNotice {
    private val handler = Handler(Looper.getMainLooper())
    private var currentView: TextView? = null
    private var currentManager: WindowManager? = null
    private var dismissRunnable: Runnable? = null

    fun show(context: Context, message: CharSequence, duration: Int = Toast.LENGTH_LONG) {
        handler.post {
            val appContext = context.applicationContext
            if (!Settings.canDrawOverlays(appContext)) {
                Toast.makeText(appContext, message, duration).apply {
                    setGravity(Gravity.CENTER, 0, 0)
                }.show()
                return@post
            }

            dismissCurrent()
            val density = appContext.resources.displayMetrics.density
            fun dp(value: Int) = (value * density + 0.5f).toInt()
            val notice = TextView(appContext).apply {
                text = message
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 16f
                gravity = Gravity.CENTER
                maxWidth = dp(330)
                setPadding(dp(22), dp(15), dp(22), dp(15))
                background = GradientDrawable().apply {
                    setColor(0xE6202532.toInt())
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), 0xFF49D66D.toInt())
                }
                elevation = dp(8).toFloat()
                importantForAccessibility = TextView.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val manager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val type = if (android.os.Build.VERSION.SDK_INT >= 26) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
                x = 0
                y = 0
            }
            try {
                manager.addView(notice, params)
                currentView = notice
                currentManager = manager
                val delay = if (duration == Toast.LENGTH_SHORT) 2200L else 3500L
                val dismiss = Runnable { dismissCurrent() }
                dismissRunnable = dismiss
                handler.postDelayed(dismiss, delay)
            } catch (_: Exception) {
                Toast.makeText(appContext, message, duration).apply {
                    setGravity(Gravity.CENTER, 0, 0)
                }.show()
            }
        }
    }

    private fun dismissCurrent() {
        dismissRunnable?.let { handler.removeCallbacks(it) }
        dismissRunnable = null
        val view = currentView
        val manager = currentManager
        if (view != null && manager != null) {
            try {
                manager.removeView(view)
            } catch (_: Exception) {
            }
        }
        currentView = null
        currentManager = null
    }
}
