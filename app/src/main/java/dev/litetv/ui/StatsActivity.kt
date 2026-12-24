package dev.litetv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import dev.litetv.R
import dev.litetv.data.Store
import dev.litetv.data.WatchClock
import java.text.SimpleDateFormat
import java.util.Locale

/** "Your stats": time watched this week, streak and top channels. Everything stays on the device. */
class StatsActivity : ComponentActivity() {
    private val d by lazy { resources.displayMetrics.density }
    private fun dp(v: Int) = (v * d).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Device.setUpBrowse(this)
        val tv = Device.isTv(this)
        val s = WatchClock.stats()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (tv) 48 else 18), dp(20), dp(if (tv) 48 else 18), dp(48))
        }
        box.addView(text("Your stats", 30f, bold = true))
        box.addView(text("Counted on this device only, for the profile \"${dev.litetv.data.Profiles.current().name}\".", 14f, dim = true),
            gap(4))

        // ---- this week ----
        val sum = s.week.sumOf { it.second }
        val week = card(box)
        week.addView(text("Watched in the last 7 days", 14f, dim = true))
        week.addView(text(if (sum == 0) "Nothing yet" else WatchClock.label(sum), 40f, bold = true), gap(2))
        if (s.lastWeek > 0 && sum > 0) {
            val by = (sum - s.lastWeek) * 100 / s.lastWeek
            week.addView(text(
                if (by == 0) "The same as the 7 days before" else "${kotlin.math.abs(by)}% ${if (by > 0) "more" else "less"} than the 7 days before",
                14f, dim = true), gap(2))
        }
        week.addView(DayBars(this, s.week.map { SimpleDateFormat("EEE", Locale.getDefault()).format(it.first) to it.second }),
            LinearLayout.LayoutParams(-1, dp(190)).apply { topMargin = dp(18) })

        // ---- tiles ----
        val tiles = LinearLayout(this)
        fun tile(value: String, label: String, last: Boolean) {
            val t = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = panel()
                setPadding(dp(16), dp(14), dp(16), dp(14))
            }
            t.addView(text(value, 22f, bold = true))
            t.addView(text(label, 13f, dim = true))
            tiles.addView(t, LinearLayout.LayoutParams(0, -1, 1f).apply { if (!last) marginEnd = dp(12) })
        }
        tile(if (s.streak == 1) "1 day" else "${s.streak} days", "in a row", false)
        tile(if (s.total < 3600) "${s.total / 60} min" else String.format(Locale.getDefault(), "%.1f h", s.total / 3600f), "in total", false)
        tile("${Store.watched().size}", "finished", true)
        box.addView(tiles, gap(14))

        // ---- channels ----
        if (s.channels.isNotEmpty()) {
            val c = card(box)
            c.addView(text("Channels you watch most", 18f, bold = true))
            val top = s.channels.first().second
            for ((name, sec) in s.channels) {
                val line = LinearLayout(this)
                line.addView(text(name, 15f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END },
                    LinearLayout.LayoutParams(0, -2, 1f))
                line.addView(text(WatchClock.label(sec), 14f, dim = true))
                c.addView(line, gap(16))
                c.addView(Meter(this, sec / top.toFloat()), LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(7) })
            }
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            // The remote's up and down scroll the page.
            isFocusable = true
            defaultFocusHighlightOff()
            addView(box)
        }
        val root = FrameLayout(this).apply {
            background = Device.themed(this@StatsActivity, R.attr.ltPageBg)
            addView(scroll, FrameLayout.LayoutParams(-1, -1))
        }
        setContentView(root)
        scroll.requestFocus()
    }

    private fun View.defaultFocusHighlightOff() {
        if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
    }

    private fun gap(top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }

    private fun panel() = ContextCompat.getDrawable(this, if (GlassUi.on) R.drawable.glass_group else R.drawable.stats_card)

    private fun card(into: ViewGroup) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = panel()
        setPadding(dp(20), dp(18), dp(20), dp(20))
        into.addView(this, gap(18))
    }

    private fun text(s: String, size: Float, bold: Boolean = false, dim: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(ContextCompat.getColor(context, if (dim) R.color.text_dim else R.color.text))
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    /** One bar per day; the longest day carries its value. */
    private class DayBars(c: Context, private val days: List<Pair<String, Int>>) : View(c) {
        private val d = resources.displayMetrics.density
        private val sp = resources.displayMetrics.scaledDensity
        private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = BLUE }
        private val base = Paint().apply { color = 0x33FFFFFF }
        private val name = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFA0A0A0.toInt(); textSize = 12 * sp; textAlign = Paint.Align.CENTER }
        private val value = Paint(name).apply { color = 0xFFF1F1F1.toInt() }
        private val path = Path()
        private val r = RectF()
        private var grow = 0f

        init {
            contentDescription = days.joinToString { "${it.first}: ${if (it.second == 0) "nothing" else WatchClock.label(it.second)}" }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 600
                interpolator = android.view.animation.DecelerateInterpolator(2f)
                addUpdateListener { grow = it.animatedValue as Float; invalidate() }
                start()
            }
        }

        override fun onDraw(c: Canvas) {
            val max = days.maxOf { it.second }.coerceAtLeast(1)
            val top = 22 * d
            val bottom = height - 24 * d
            val slot = width / days.size.toFloat()
            val w = minOf(28 * d, slot * 0.55f)
            val rad = 4 * d
            days.forEachIndexed { i, (label, sec) ->
                val x = slot * i + slot / 2
                val h = (bottom - top) * sec / max * grow
                if (sec > 0) {
                    r.set(x - w / 2, bottom - h.coerceAtLeast(2 * d), x + w / 2, bottom)
                    path.reset()
                    path.addRoundRect(r, floatArrayOf(rad, rad, rad, rad, 0f, 0f, 0f, 0f), Path.Direction.CW)
                    c.drawPath(path, bar)
                    if (sec == max && days.indexOfFirst { it.second == max } == i) {
                        val t = WatchClock.label(sec)
                        val half = value.measureText(t) / 2
                        c.drawText(t, x.coerceIn(half, width - half), r.top - 7 * d, value)
                    }
                }
                c.drawText(label, x, height - 6 * d, if (i == days.lastIndex) value else name)
            }
            c.drawRect(0f, bottom, width.toFloat(), bottom + d, base)
        }
    }

    private class Meter(c: Context, private val part: Float) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        override fun onDraw(c: Canvas) {
            val rad = height / 2f
            r.set(0f, 0f, width.toFloat(), height.toFloat())
            p.color = 0x1FFFFFFF; c.drawRoundRect(r, rad, rad, p)
            r.right = (width * part).coerceAtLeast(height.toFloat())
            p.color = BLUE; c.drawRoundRect(r, rad, rad, p)
        }
    }

    private companion object { const val BLUE = 0xFF338CED.toInt() }
}
