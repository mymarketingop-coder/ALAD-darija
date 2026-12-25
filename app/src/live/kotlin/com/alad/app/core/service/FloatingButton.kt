package com.alad.app.core.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.TextView
import com.alad.app.core.LiveControls
import kotlin.math.abs

/** A round pause / play button over the other apps. It can be dragged out of the way. */
class FloatingButton(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val windows = context.getSystemService(WindowManager::class.java)
    private var view: TextView? = null
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = 24
        y = 500
    }

    /** Shows the button, or redraws it after a change of size or state. */
    fun update(size: Int, paused: Boolean) {
        main.post {
            if (!Settings.canDrawOverlays(context)) return@post
            val px = (size * context.resources.displayMetrics.density).toInt()
            val button = view ?: create()
            button.text = if (paused) "▶" else "❚❚"
            button.textSize = size * 0.34f
            (button.background as GradientDrawable).setColor(Color.parseColor(if (paused) "#DD4F46E5" else "#DDC62F45"))
            params.width = px
            params.height = px
            try {
                if (view == null) {
                    windows.addView(button, params)
                    view = button
                } else {
                    windows.updateViewLayout(button, params)
                }
            } catch (e: Exception) {
                Log.w("FloatingButton", "Could not show the button", e)
            }
        }
    }

    fun remove() {
        main.post {
            view?.let { runCatching { windows.removeView(it) } }
            view = null
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun create(): TextView {
        val button = TextView(context)
        button.gravity = Gravity.CENTER
        button.setTextColor(Color.WHITE)
        button.background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
        button.contentDescription = "ALAD Direct"
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var startX = 0f
        var startY = 0f
        var fromX = 0
        var fromY = 0
        var moved = false
        button.setOnTouchListener { touched, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    fromX = params.x
                    fromY = params.y
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    if (abs(dx) > slop || abs(dy) > slop) moved = true
                    if (moved) {
                        params.x = fromX + dx.toInt()
                        params.y = fromY + dy.toInt()
                        runCatching { windows.updateViewLayout(touched, params) }
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) LiveControls.setPaused(!LiveControls.paused.value)
            }
            true
        }
        return button
    }
}
