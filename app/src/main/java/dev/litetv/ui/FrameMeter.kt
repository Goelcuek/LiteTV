package dev.litetv.ui

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.FrameMetrics
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.TextView
import dev.litetv.R
import dev.litetv.data.Store
import kotlin.math.roundToInt

/**
 * The "Show frame rate" counter: "Screen 120 Hz · LiteTV 118 fps · 3% late". It tells apart a phone
 * that refuses the fast rate from an app that can't keep up with it.
 */
object FrameMeter {
    private val main = Handler(Looper.getMainLooper())
    private val thread by lazy { HandlerThread("frame-meter").apply { start() } }

    /** Adds or removes the counter on [a], as the setting says. */
    fun update(a: Activity) {
        if (Build.VERSION.SDK_INT < 26) return
        val root = a.window.decorView as? ViewGroup ?: return
        val there = root.findViewById<TextView?>(R.id.frame_meter)
        if (!Store.showFps || Device.isTv(a)) {
            (there?.tag as? Window.OnFrameMetricsAvailableListener)?.let { l -> runCatching { a.window.removeOnFrameMetricsAvailableListener(l) } }
            there?.let { root.removeView(it) }
            return
        }
        if (there != null) return
        val d = a.resources.displayMetrics.density
        val label = TextView(a).apply {
            id = R.id.frame_meter
            textSize = 12f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding((10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt())
            background = android.graphics.drawable.GradientDrawable().apply { setColor(0xCC000000.toInt()); cornerRadius = 12 * d }
            text = "Scroll to measure"
        }
        root.addView(label, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = (36 * d).toInt() })
        val counter = Counter()
        val listener = Window.OnFrameMetricsAvailableListener { _, m, _ ->
            @Suppress("DEPRECATION")
            val hz = a.windowManager.defaultDisplay.refreshRate
            counter.frame(m.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP), m.getMetric(FrameMetrics.TOTAL_DURATION), hz)?.let { r ->
                val s = "Screen ${hz.roundToInt()} Hz  ·  LiteTV ${r.fps} fps  ·  ${r.late}% late"
                main.post { if (label.text != s) label.text = s }
            }
        }
        label.tag = listener
        a.window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
    }

    class Result(val fps: Int, val late: Int)

    /** Averages over half-second stretches of movement; pauses don't count as slow frames. */
    class Counter {
        private var last = 0L
        private var moving = 0L
        private var frames = 0
        private var late = 0

        fun frame(at: Long, took: Long, hz: Float): Result? {
            val gap = at - last
            last = at
            if (gap <= 0 || gap > 100_000_000L) { moving = 0; frames = 0; late = 0; return null }
            moving += gap
            frames++
            // Drawing overlaps the next frame by design, so late means more than two frames' time.
            if (took > 2_000_000_000.0 / hz.coerceAtLeast(30f)) late++
            if (moving < 500_000_000L) return null
            val r = Result((frames * 1e9 / moving).roundToInt(), late * 100 / frames)
            moving = 0; frames = 0; late = 0
            return r
        }
    }
}
