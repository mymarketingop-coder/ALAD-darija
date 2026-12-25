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
import android.widget.FrameLayout
import android.widget.TextView
import com.alad.app.core.LiveControls
import kotlin.math.abs

/**
 * A round pause / play button over the other apps, with a small cross that ends the dubbing
 * and closes it. It can be dragged out of the way.
 */
class FloatingButton(private val context: Context, private val onClose: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val windows = context.getSystemService(WindowManager::class.java)
    private var view: FrameLayout? = null
    private var removed = false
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

    /** Shows the button, redraws it, or hides it when the user does not want it. */
    fun update(size: Int, paused: Boolean, shown: Boolean) {
        main.post {
            if (removed) return@post
            if (!shown || !Settings.canDrawOverlays(context)) {
                detach()
                return@post
            }
            val density = context.resources.displayMetrics.density
            val px = (size * density).toInt()
            val cross = (CROSS_DP * density).toInt()
            val container = view ?: create()
            val button = container.getChildAt(0) as TextView
            button.text = if (paused) "▶" else "❚❚"
            button.textSize = size * 0.34f
            (button.background as GradientDrawable).setColor(Color.parseColor(if (paused) "#DD4F46E5" else "#DDC62F45"))
            // The cross sits beside the top corner, so a tap on one does not hit the other
            button.layoutParams = FrameLayout.LayoutParams(px, px, Gravity.BOTTOM or Gravity.START)
            container.getChildAt(1).layoutParams = FrameLayout.LayoutParams(cross, cross, Gravity.TOP or Gravity.END)
            params.width = px + cross * 3 / 4
            params.height = px + cross / 2
            try {
                if (view == null) {
                    windows.addView(container, params)
                    view = container
                } else {
                    windows.updateViewLayout(container, params)
                }
            } catch (e: Exception) {
                Log.w("FloatingButton", "Could not show the button", e)
            }
        }
    }

    /** For good: a late redraw must not bring it back. */
    fun remove() {
        main.post {
            removed = true
            detach()
        }
    }

    private fun detach() {
        view?.let { runCatching { windows.removeView(it) } }
        view = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun create(): FrameLayout {
        val container = FrameLayout(context)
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
        button.setOnTouchListener { _, event ->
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
                        runCatching { windows.updateViewLayout(container, params) }
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) LiveControls.setPaused(!LiveControls.paused.value)
            }
            true
        }
        val close = TextView(context)
        close.text = "✕"
        close.textSize = 13f
        close.gravity = Gravity.CENTER
        close.setTextColor(Color.WHITE)
        close.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#EE222235"))
        }
        close.contentDescription = "✕"
        close.setOnClickListener { onClose() }
        container.addView(button)
        container.addView(close)
        return container
    }

    private companion object {
        const val CROSS_DP = 26
    }
}
