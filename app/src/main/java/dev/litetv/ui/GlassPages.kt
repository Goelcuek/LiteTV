package dev.litetv.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.graphics.drawable.toBitmap
import androidx.recyclerview.widget.RecyclerView
import coil.imageLoader
import coil.request.Disposable
import coil.request.ImageRequest
import dev.litetv.R
import dev.litetv.data.Store

/** Liquid glass building blocks shared by the screens. All of them do nothing in the classic theme. */
object GlassUi {
    val on get() = Store.theme == 1

    /**
     * Puts [view] inside live glass that shows [source] behind it. Returns the glass, or null where
     * live glass isn't possible (the view then keeps its normal frosted background).
     */
    fun wrap(view: View, source: View, radiusDp: Float = 0f, tint: Int = 0x33000000, blurDp: Float = 10f, lensDp: Float = 8f): GlassFrameLayout? {
        val parent = view.parent as? ViewGroup ?: return null
        if (!on || !GlassPainter.SUPPORTED || Device.isTv(view.context) || parent is GlassFrameLayout) return null
        val d = view.resources.displayMetrics.density
        val lp = view.layoutParams
        val at = parent.indexOfChild(view)
        parent.removeViewAt(at)
        val g = GlassFrameLayout(view.context)
        g.glass.apply {
            this.source = source; this.tint = tint; this.blurDp = blurDp; this.lensDp = lensDp
            pageColor = 0xFF000000.toInt(); radiusPx = radiusDp * d; on = true
        }
        if (radiusDp == 0f) g.addOnLayoutChangeListener { v, _, t, _, b, _, _, _, _ ->
            (v as GlassFrameLayout).glass.radiusPx = (b - t) / 2f // round ends
        }
        view.background = androidx.core.content.ContextCompat.getDrawable(view.context, R.drawable.glass_press)
        view.layoutParams = FrameLayout.LayoutParams(
            if (lp.width == ViewGroup.LayoutParams.WRAP_CONTENT) lp.width else ViewGroup.LayoutParams.MATCH_PARENT,
            if (lp.height == ViewGroup.LayoutParams.WRAP_CONTENT) lp.height else ViewGroup.LayoutParams.MATCH_PARENT,
        )
        // The glass follows the view's visibility (some buttons come and go).
        g.visibility = view.visibility
        view.viewTreeObserver.addOnGlobalLayoutListener { if (g.visibility != view.visibility) g.visibility = view.visibility }
        g.addView(view)
        parent.addView(g, at, lp)
        return g
    }

    /**
     * A page whose [list] scrolls under a [header]. The list starts below it. In the glass theme the
     * header blurs what slides under it and fades out; phones let it reach up behind the status bar.
     */
    fun page(a: Activity, page: View, header: GlassLinearLayout, list: RecyclerView, buttons: List<View> = emptyList()) {
        val d = a.resources.displayMetrics.density
        val phone = !Device.isTv(a)
        a.findViewById<View?>(R.id.back)?.apply {
            visibility = if (phone) View.VISIBLE else View.GONE
            setOnClickListener { a.finish() }
        }
        val fade = if (on) (26 * d).toInt() else 0
        if (fade > 0) header.setPadding(header.paddingLeft, header.paddingTop, header.paddingRight, fade)
        val gap = if (on) -(14 * d).toInt() else (4 * d).toInt()
        header.addOnLayoutChangeListener { _, _, t, _, b, _, _, _, _ ->
            val h = b - t
            if (h <= 0) return@addOnLayoutChangeListener
            if (fade > 0) header.glass.fadeStart = 1f - fade.toFloat() / h
            val top = h + gap
            if (list.paddingTop != top) list.post {
                val atTop = !list.canScrollVertically(-1)
                list.setPadding(list.paddingLeft, top, list.paddingRight, list.paddingBottom)
                if (atTop) list.scrollToPosition(0)
            }
        }
        // Glass: the header is clear at the top of the page and darkens as videos slide under it.
        val headerBg = if (on) header.background?.mutate() else null
        fun darken() {
            val level = (list.computeVerticalScrollOffset() / (48 * d)).coerceIn(0f, 1f)
            headerBg?.alpha = (255 * level).toInt()
            header.glass.scrimLevel = level
        }
        if (on) {
            darken()
            list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) = darken()
            })
        }
        if (phone) header.isClickable = true // touches on the header must not reach a video under it
        if (!on || !phone || !GlassPainter.SUPPORTED) return
        header.background = null
        header.glass.apply {
            source = page; tint = 0; blurDp = 22f; lensDp = 0f; rim = false; fadeOut = true
            scrim = 0x80000000.toInt(); pageColor = 0xFF000000.toInt(); on = true
        }
        buttons.forEach { wrap(it, page, tint = 0x73141418) }
        @Suppress("DEPRECATION")
        a.window.statusBarColor = android.graphics.Color.TRANSPARENT
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(a.window, false)
        val base = header.paddingTop
        Device.keepClearOfSystemBars(a) { status ->
            header.setPadding(header.paddingLeft, base + status, header.paddingRight, header.paddingBottom)
        }
    }

    /** A panel floating over the playing video: live glass on phones, smoked glass elsewhere. */
    fun floatOverVideo(panel: GlassLinearLayout, playerView: View, video: View?) {
        if (!on) return
        val d = panel.resources.displayMetrics.density
        (panel.layoutParams as ViewGroup.MarginLayoutParams).let {
            val m = (12 * d).toInt()
            it.setMargins(m, m, m, m)
            panel.layoutParams = it
        }
        val side = (20 * d).toInt()
        panel.setPadding(side, (16 * d).toInt(), side, (12 * d).toInt())
        if (!GlassPainter.SUPPORTED || Device.isTv(panel.context) || video !is android.view.TextureView) return
        panel.background = null
        panel.glass.apply {
            source = playerView; radiusPx = 28 * d; tint = 0x73101012; blurDp = 16f; lensDp = 20f
            pageColor = 0xFF000000.toInt(); on = true
        }
    }
}

/**
 * A little light spilling from the picture above onto the page (glass theme only): a faint band of
 * the colours along its bottom edge, gone after a short distance, black below. Only a row of colours
 * is kept, never a stretched picture, so there are no smears.
 *
 * With [follow] it takes the colours from the playing video itself, about once a second.
 */
class AmbientView @JvmOverloads constructor(
    context: android.content.Context, attrs: android.util.AttributeSet? = null,
) : View(context, attrs) {
    private var from = IntArray(N) // black
    private var now = IntArray(N)
    private var to = IntArray(N)
    private var shown: String? = null
    private var load: Disposable? = null
    private var anim: android.animation.ValueAnimator? = null
    private val light = Paint().apply { isDither = true }
    private val fade = Paint().apply { isDither = true }

    private var video: (() -> View?)? = null
    private var live = false
    private val frame by lazy { Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888) }
    private val sample = object : Runnable {
        override fun run() {
            val t = video?.invoke() as? android.view.TextureView
            if (t != null && t.isAvailable && isShown && windowVisibility == VISIBLE) runCatching {
                frame.eraseColor(0)
                t.getBitmap(frame)
                // Still transparent: no frame has been drawn yet.
                if (android.graphics.Color.alpha(frame.getPixel(W / 2, H / 2)) != 0) { live = true; glow(edge(frame)) }
            }
            postDelayed(this, 1000)
        }
    }

    /** Colours from a still picture, until (or instead of) a playing video. */
    fun show(url: String?) {
        if (!GlassUi.on || url.isNullOrEmpty() || url == shown) return
        shown = url
        live = false
        load?.dispose()
        load = context.imageLoader.enqueue(ImageRequest.Builder(context).data(url).size(96).allowHardware(false)
            .bitmapConfig(Bitmap.Config.ARGB_8888)
            .target { pic -> if (!live) runCatching { glow(edge(pic.toBitmap(W, H))) } }.build())
    }

    fun follow(view: () -> View?) {
        if (!GlassUi.on) return
        video = view
        if (isAttachedToWindow) { removeCallbacks(sample); post(sample) }
    }

    /** The colours along the bottom of the picture, evened out sideways. */
    private fun edge(b: Bitmap): IntArray {
        val raw = Array(N) { k ->
            val sum = FloatArray(3)
            var n = 0
            for (x in k * W / N until (k + 1) * W / N) for (y in H - 3 until H) {
                val p = b.getPixel(x, y)
                sum[0] += p shr 16 and 255; sum[1] += p shr 8 and 255; sum[2] += p and 255
                n++
            }
            FloatArray(3) { sum[it] / n }
        }
        return IntArray(N) { k ->
            val l = raw[maxOf(k - 1, 0)]; val r = raw[minOf(k + 1, N - 1)]
            val c = IntArray(3) { ((l[it] + 2 * raw[k][it] + r[it]) / 4).toInt() }
            android.graphics.Color.rgb(c[0], c[1], c[2])
        }
    }

    private fun glow(colors: IntArray) {
        // Nothing worth redrawing for in a still scene.
        val change = (0 until N).maxOf { k -> listOf(16, 8, 0).maxOf { s -> kotlin.math.abs((colors[k] shr s and 255) - (to[k] shr s and 255)) } }
        if (change < 10) return
        from = now.copyOf(); to = colors
        anim?.cancel()
        anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 800
            addUpdateListener {
                val f = it.animatedValue as Float
                for (k in 0 until N) now[k] = androidx.core.graphics.ColorUtils.blendARGB(from[k] or BLACK, to[k], f)
                tint(); invalidate()
            }
            start()
        }
    }

    private fun tint() {
        light.shader = LinearGradient(0f, 0f, width.coerceAtLeast(1).toFloat(), 0f, now, null, Shader.TileMode.CLAMP)
    }

    private fun reach() = minOf(height.toFloat(), REACH_DP * resources.displayMetrics.density)

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        // How much black lies over the colours: mostly, then quickly all of it.
        fade.shader = LinearGradient(0f, 0f, 0f, reach().coerceAtLeast(1f),
            intArrayOf(0xB8000000.toInt(), 0xD9000000.toInt(), 0xF2000000.toInt(), BLACK),
            floatArrayOf(0f, 0.35f, 0.7f, 1f), Shader.TileMode.CLAMP)
        tint()
    }

    override fun onDraw(c: Canvas) {
        if (to.all { it == 0 }) return
        c.drawRect(0f, 0f, width.toFloat(), reach(), light)
        c.drawRect(0f, 0f, width.toFloat(), reach(), fade)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (video != null) { removeCallbacks(sample); post(sample) }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(sample)
        load?.dispose(); anim?.end()
        super.onDetachedFromWindow()
    }

    private companion object {
        const val N = 8
        const val W = 32
        const val H = 18
        const val REACH_DP = 150f
        const val BLACK = 0xFF000000.toInt()
    }
}
