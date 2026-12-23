package dev.litetv.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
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
        buttons.forEach { wrap(it, page, tint = 0x2EFFFFFF) }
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
 * Soft glow behind a page, in the colours of its picture, fading to black (glass theme only).
 * The picture is shrunk to a few pixels and stretched back up, so it's a blur that costs nothing:
 * one tiny bitmap, drawn once, on any Android version.
 */
class AmbientView @JvmOverloads constructor(
    context: android.content.Context, attrs: android.util.AttributeSet? = null,
) : View(context, attrs) {
    private var glow: Bitmap? = null
    private var shown: String? = null
    private var load: Disposable? = null
    private var strength = 0f
    private var anim: android.animation.ValueAnimator? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fade = Paint()
    private val dst = RectF()

    fun show(url: String?) {
        if (!GlassUi.on || url.isNullOrEmpty() || url == shown) return
        shown = url
        load?.dispose()
        load = context.imageLoader.enqueue(ImageRequest.Builder(context).data(url).size(96).allowHardware(false)
            .bitmapConfig(Bitmap.Config.ARGB_8888) // the app's usual 16-bit thumbnails would show bands here
            .target { pic -> runCatching { set(pic.toBitmap(12, 7)) } }.build())
    }

    private fun set(tiny: Bitmap) {
        // Two smooth steps up hide the pixel grid.
        glow = Bitmap.createScaledBitmap(Bitmap.createScaledBitmap(tiny, 40, 24, true), 128, 72, true)
        anim?.cancel()
        anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 450
            addUpdateListener { strength = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun reach() = minOf(height * 0.75f, width * 1.1f)

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        fade.shader = LinearGradient(0f, 0f, 0f, reach().coerceAtLeast(1f),
            intArrayOf(0x80000000.toInt(), 0xA6000000.toInt(), 0xFF000000.toInt()), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
    }

    override fun onDraw(c: Canvas) {
        val g = glow ?: return
        dst.set(0f, 0f, width.toFloat(), reach())
        paint.alpha = (255 * strength).toInt()
        c.drawBitmap(g, null, dst, paint)
        c.drawRect(dst, fade)
    }

    override fun onDetachedFromWindow() {
        load?.dispose(); anim?.end()
        super.onDetachedFromWindow()
    }
}
