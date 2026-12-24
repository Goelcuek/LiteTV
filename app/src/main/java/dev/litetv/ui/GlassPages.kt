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

    /** The phone player: the light is stronger and reaches further down the page. */
    var strong = false

    /** Glass on the page that mirrors the picture. */
    var reflections: Reflections? = null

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
                if (android.graphics.Color.alpha(frame.getPixel(W / 2, H / 2)) != 0) { live = true; take(frame) }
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
            .target { pic -> if (!live) runCatching { take(pic.toBitmap(W, H)) } }.build())
    }

    fun follow(view: () -> View?) {
        if (!GlassUi.on) return
        video = view
        if (isAttachedToWindow) { removeCallbacks(sample); post(sample) }
    }

    private fun take(b: Bitmap) {
        glow(edge(b))
        reflections?.show(b)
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
            val rgb = android.graphics.Color.rgb(c[0], c[1], c[2])
            if (strong) Reflections.tame(rgb) else rgb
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

    private fun reach() = minOf(height.toFloat(), (if (strong) STRONG_REACH_DP else REACH_DP) * resources.displayMetrics.density)

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        // How much black lies over the colours: mostly, then quickly all of it.
        fade.shader = if (strong) LinearGradient(0f, 0f, 0f, reach().coerceAtLeast(1f),
            intArrayOf(0x73000000, 0x94000000.toInt(), 0xBA000000.toInt(), 0xDE000000.toInt(), 0xF5000000.toInt(), BLACK),
            floatArrayOf(0f, 0.15f, 0.35f, 0.6f, 0.82f, 1f), Shader.TileMode.CLAMP)
        else LinearGradient(0f, 0f, 0f, reach().coerceAtLeast(1f),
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
        const val STRONG_REACH_DP = 340f
        const val BLACK = 0xFF000000.toInt()
    }
}

/**
 * What the phone player's glass reflects: a soft mirror image of the video plus two faint bands of
 * window light. It is never drawn on the page itself (it's invisible); only glass that has it as
 * its source shows it, so the page stays calm. It stays put while the page scrolls, so the light
 * glides through the glass.
 */
class Reflections(context: android.content.Context) : View(context) {
    private val glasses = ArrayList<View>()
    private var old: Bitmap? = null
    private var now: Bitmap? = null
    private var mix = 1f
    private var last = IntArray(COLS * ROWS)
    private var anim: android.animation.ValueAnimator? = null
    private val pic = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val shade = Paint()
    private val window = Paint()
    private val dst = android.graphics.RectF()

    init { visibility = INVISIBLE }

    /** Makes [view] a piece of glass that catches this light. Does nothing where glass can't be live. */
    fun glaze(view: View, radiusDp: Float, lensDp: Float) {
        val g = GlassUi.wrap(view, this, radiusDp, tint = 0x660A0A0E, blurDp = 6f, lensDp = lensDp) ?: return
        g.glass.apply { still = true; gloss = true; rimAlpha = 225; rimFalloff = 2.2f; dispersion = 0.5f }
        glasses += g
    }

    fun show(b: Bitmap) {
        // A handful of soft colour fields, not a picture: nothing recognisable to distract from the text.
        val cells = IntArray(COLS * ROWS) { i ->
            val x0 = i % COLS * b.width / COLS; val x1 = (i % COLS + 1) * b.width / COLS
            val y0 = i / COLS * b.height / ROWS; val y1 = (i / COLS + 1) * b.height / ROWS
            var r = 0; var g = 0; var l = 0; var n = 0
            for (y in y0 until y1) for (x in x0 until x1) {
                val p = b.getPixel(x, y)
                r += p shr 16 and 255; g += p shr 8 and 255; l += p and 255; n++
            }
            tame(android.graphics.Color.rgb(r / n, g / n, l / n))
        }
        val change = cells.indices.maxOf { k -> listOf(16, 8, 0).maxOf { s -> kotlin.math.abs((cells[k] shr s and 255) - (last[k] shr s and 255)) } }
        if (now != null && change < 10) return
        last = cells
        old = now
        // Enlarged in steps, which rounds off the corners between the fields.
        var up = Bitmap.createBitmap(cells, COLS, ROWS, Bitmap.Config.ARGB_8888)
        repeat(2) { up = Bitmap.createScaledBitmap(up, up.width * 2, up.height * 2, true) }
        now = up
        anim?.cancel()
        var step = -1
        anim = android.animation.ValueAnimator.ofInt(0, 14).apply {
            duration = 800
            interpolator = null
            addUpdateListener {
                val s = it.animatedValue as Int
                if (s != step) { step = s; mix = s / 14f; glasses.forEach { g -> g.invalidate() } }
            }
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        shade.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), 0x26000000, 0x73000000, Shader.TileMode.CLAMP)
        val len = 300 * resources.displayMetrics.density
        window.shader = LinearGradient(0f, 0f, len * 0.588f, len * 0.809f,
            intArrayOf(0x08FFFFFF, 0x08FFFFFF, 0x2BFFFFFF, 0x21FFFFFF, 0x08FFFFFF, 0x08FFFFFF, 0x21FFFFFF, 0x08FFFFFF, 0x08FFFFFF),
            floatArrayOf(0f, 0.16f, 0.24f, 0.38f, 0.46f, 0.54f, 0.57f, 0.60f, 1f), Shader.TileMode.REPEAT)
        glasses.forEach { it.invalidate() }
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        dst.set(0f, 0f, w, h)
        // Mirrored: the bottom of the video is nearest, as on a glossy table.
        c.save()
        c.scale(1f, -1f, 0f, h / 2)
        pic.alpha = 255
        if (mix < 1f) old?.let { c.drawBitmap(it, null, dst, pic) }
        pic.alpha = (255 * mix).toInt()
        now?.let { c.drawBitmap(it, null, dst, pic) }
        c.restore()
        c.drawRect(dst, shade)
        c.drawRect(dst, window)
    }

    override fun onDetachedFromWindow() { anim?.end(); super.onDetachedFromWindow() }

    companion object {
        private const val COLS = 8
        private const val ROWS = 5

        /** Lifts dark colours and holds back bright ones, so white text on top always reads well. */
        fun tame(c: Int): Int {
            val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            val k = 0.62f / (0.3f + (0.3f * r + 0.59f * g + 0.11f * b) / 255f)
            fun f(v: Int) = (v * k).toInt().coerceAtMost(255)
            return android.graphics.Color.rgb(f(r), f(g), f(b))
        }
    }
}
