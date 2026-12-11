package com.cgparanoia.giveawaytracker

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast

/**
 * Shows Givvy Goblin status messages centered on the display, including while TikTok
 * is in the foreground. The message surface is deliberately NOT_TOUCHABLE so it
 * cannot intercept TikTok interactions. A separate, small Copy control is touchable.
 * Falls back to a centered system Toast before overlay permission has been granted.
 */
object GoblinNotice {
    private val handler = Handler(Looper.getMainLooper())
    private var currentView: TextView? = null
    private var currentManager: WindowManager? = null
    private var currentCopyView: TextView? = null
    private var currentCopyManager: WindowManager? = null
    private var dismissRunnable: Runnable? = null

    fun show(context: Context, message: CharSequence, duration: Int = Toast.LENGTH_LONG) {
        handler.post {
            val appContext = context.applicationContext
            if (!appContext.getSharedPreferences("overlay_settings", Context.MODE_PRIVATE)
                    .getBoolean("debug_notifications_enabled", true)) {
                dismissCurrent()
                return@post
            }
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
                // Scale both visible dimensions to 75% of the previous notice.
                scaleX = 0.75f
                scaleY = 0.75f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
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

                // Keep the message window non-touchable. Only this small, separate
                // Copy control receives touches, so the notice cannot cover TikTok
                // with a large touchable overlay.
                notice.post {
                    if (currentView !== notice) return@post
                    val copyButton = TextView(appContext).apply {
                        text = "Copy"
                        setTextColor(0xFFFFFFFF.toInt())
                        textSize = 11f
                        gravity = Gravity.CENTER
                        setPadding(dp(10), dp(6), dp(10), dp(6))
                        background = GradientDrawable().apply {
                            setColor(0xFF287A3D.toInt())
                            cornerRadius = dp(8).toFloat()
                            setStroke(dp(1), 0xFF9BEEA8.toInt())
                        }
                        elevation = dp(10).toFloat()
                        contentDescription = "Copy notification text"
                    }
                    copyButton.measure(
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                    )
                    val visibleWidth = notice.width * 0.75f
                    val visibleHeight = notice.height * 0.75f
                    val copyParams = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.CENTER
                        // Anchor the small touchable control to the notice's upper-right corner.
                        x = (visibleWidth / 2f - copyButton.measuredWidth / 2f + dp(2)).toInt()
                        y = (-visibleHeight / 2f + copyButton.measuredHeight / 2f - dp(2)).toInt()
                    }
                    copyButton.setOnClickListener {
                        try {
                            val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("Givvy Goblin notification", message.toString()))
                            copyButton.text = "Copied"
                            handler.postDelayed({
                                if (currentCopyView === copyButton) copyButton.text = "Copy"
                            }, 1000L)
                        } catch (_: Exception) {
                            copyButton.text = "Copy"
                        }
                    }
                    try {
                        manager.addView(copyButton, copyParams)
                        currentCopyView = copyButton
                        currentCopyManager = manager
                    } catch (_: Exception) {
                        // The notification remains visible and non-touchable if the
                        // optional Copy control cannot be attached.
                    }
                }

                val delay = if (duration == Toast.LENGTH_SHORT) 2600L else 3500L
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

    fun setEnabled(enabled: Boolean) {
        if (!enabled) handler.post { dismissCurrent() }
    }

    private fun dismissCurrent() {
        dismissRunnable?.let { handler.removeCallbacks(it) }
        dismissRunnable = null
        val copyView = currentCopyView
        val copyManager = currentCopyManager
        if (copyView != null && copyManager != null) {
            try {
                copyManager.removeView(copyView)
            } catch (_: Exception) {
            }
        }
        currentCopyView = null
        currentCopyManager = null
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
