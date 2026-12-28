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
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.alad.app.R
import com.alad.app.core.LiveControls
import com.alad.app.core.LocaleHelper
import kotlin.math.abs

/**
 * A round pause / play button over the other apps, with a small cross that ends the dubbing
 * and closes it, and a small one that records. It can be dragged out of the way.
 * [onRecord] gets true for landscape, false for portrait, null to stop.
 */
class FloatingButton(
    private val context: Context,
    private val onRecord: (Boolean?) -> Unit,
    private val onClose: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val windows = context.getSystemService(WindowManager::class.java)
    private var view: FrameLayout? = null
    private var removed = false
    private var choosing = false
    private var recording = false
    private var lastSize = 56
    private var lastPaused = false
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
    fun update(size: Int, paused: Boolean, shown: Boolean, isRecording: Boolean) {
        main.post {
            if (removed) return@post
            lastSize = size
            lastPaused = paused
            recording = isRecording
            if (recording) choosing = false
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
            // The small buttons sit beside the corners, so a tap on one does not hit the other
            button.layoutParams = FrameLayout.LayoutParams(px, px, Gravity.CENTER_VERTICAL or Gravity.START)
            val side = px - cross / 4
            container.getChildAt(1).layoutParams =
                FrameLayout.LayoutParams(cross, cross, Gravity.TOP or Gravity.START).apply { leftMargin = side }
            val record = container.getChildAt(2) as TextView
            record.layoutParams =
                FrameLayout.LayoutParams(cross, cross, Gravity.BOTTOM or Gravity.START).apply { leftMargin = side }
            record.text = if (recording) "■" else "●"
            record.setTextColor(Color.parseColor(if (recording) "#FFFFFF" else "#FF5A6E"))
            (record.background as GradientDrawable).setColor(Color.parseColor(if (recording) "#EEC62F45" else "#EE222235"))
            val choices = container.getChildAt(3) as LinearLayout
            val choiceWidth = (CHOICE_DP * density).toInt()
            choices.visibility = if (choosing) View.VISIBLE else View.GONE
            choices.layoutParams =
                FrameLayout.LayoutParams(choiceWidth, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.START)
                    .apply { leftMargin = side + cross + (4 * density).toInt() }
            params.width = side + cross + if (choosing) choiceWidth + (4 * density).toInt() else 0
            params.height = maxOf(px + cross / 2, cross * 2 + (8 * density).toInt(), if (choosing) (112 * density).toInt() else 0)
            // Seen less in the recorded picture
            container.alpha = if (recording) 0.55f else 1f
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
        val record = TextView(context)
        record.textSize = 13f
        record.gravity = Gravity.CENTER
        record.background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
        record.contentDescription = "REC"
        record.setOnClickListener {
            if (recording) {
                onRecord(null)
            } else {
                choosing = !choosing
                update(lastSize, lastPaused, true, false)
            }
        }
        val texts = LocaleHelper.wrap(context.applicationContext)
        val choices = LinearLayout(context)
        choices.orientation = LinearLayout.VERTICAL
        listOf(true to R.string.record_landscape, false to R.string.record_portrait).forEach { (landscape, label) ->
            val choice = TextView(context)
            choice.text = texts.getString(label)
            choice.textSize = 13f
            choice.gravity = Gravity.CENTER
            choice.setTextColor(Color.WHITE)
            val pad = (8 * context.resources.displayMetrics.density).toInt()
            choice.setPadding(pad, pad, pad, pad)
            choice.background = GradientDrawable().apply {
                cornerRadius = pad.toFloat()
                setColor(Color.parseColor("#EE222235"))
            }
            choice.setOnClickListener {
                choosing = false
                update(lastSize, lastPaused, true, false)
                onRecord(landscape)
            }
            choices.addView(choice, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 2 })
        }
        container.addView(button)
        container.addView(close)
        container.addView(record)
        container.addView(choices)
        return container
    }

    private companion object {
        const val CROSS_DP = 28
        const val CHOICE_DP = 130
    }
}
