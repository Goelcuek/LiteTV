package dev.litetv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.annotation.RequiresApi

/**
 * Liquid glass for plain Android views.
 *
 * What is behind the glass ([source], e.g. the scrolling video feed) is recorded into a small
 * RenderNode at a third of the resolution, then the GPU boosts its colour, blurs it and, on
 * Android 13+, bends it near the edges like a thick lens. A dark tint and a light-catching rim go
 * on top. Recording only references the source's existing display lists, and all the pixel work is
 * on a third-size image, so it stays cheap; it only redraws when the screen redraws anyway.
 *
 * Before Android 12 (no RenderEffect) the glass falls back to the theme's plain frosted look.
 *
 * The approach (low-resolution backdrop, colour controls, blur, rounded-rect lens refraction and
 * directional rim) follows Kyant0/backdrop (Apache-2.0), as used by the BitChord player.
 */
class GlassPainter(private val host: View) {

    /** The view behind the glass that it shows, blurred and bent. Must not contain [host]. */
    var source: View? = null
        set(v) { field = v; host.invalidate() }

    var radiusPx = 0f
        set(v) { field = v; host.invalidateOutline(); host.invalidate() }

    /** Colour laid over the glass (dark, see-through). */
    var tint = 0x66121214

    /** Opaque colour under the backdrop, so empty parts of the source aren't see-through. */
    var pageColor = 0xFF0F0F0F.toInt()

    /** Directional rim highlight. */
    var rim = true

    /** Frost: how much what's behind is blurred (dp). More = calmer, easier to read on top. */
    var blurDp = 18f

    /** How far in from the rim the glass bends what's behind (dp). */
    var lensDp = 16f

    /** Chromatic aberration: how far red and blue split apart where the glass bends (0 = none). */
    var dispersion = 0.35f

    private val sheen = Paint(Paint.ANTI_ALIAS_FLAG)
    private var sheenFor = 0

    private val d = host.resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * d }
    private var rimFor = 0L
    private val pos = IntArray(2)
    private val srcPos = IntArray(2)
    private var node: Any? = null // RenderNode on API 29+
    private var effectKey = ""
    private var recording = false

    /**
     * Re-record the backdrop on every frame the window draws (as BlurView does). Lists scroll by
     * moving their children's display lists without marking anything dirty, so a backdrop that
     * waits for "dirty" shows stale or half-updated content. Invalidating here doesn't schedule
     * extra frames (the window is already about to draw), so an idle screen costs nothing.
     */
    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        if (on && live()) host.invalidate()
        moved = false
        true
    }

    /** Lists scroll by moving their children, which doesn't mark the list itself as changed. */
    private var moved = false
    private val scrolled = ViewTreeObserver.OnScrollChangedListener { moved = true }

    /** Off (classic theme): the host shows its normal background and nothing extra is drawn. */
    var on = false
        set(v) {
            field = v
            host.clipToOutline = v
            host.invalidate()
        }

    init {
        host.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
        host.setWillNotDraw(false)
    }

    /** Real glass needs Android 12+ and a hardware-drawn window. */
    fun live() = SUPPORTED && source != null && host.isHardwareAccelerated

    fun onAttached() {
        host.viewTreeObserver.addOnPreDrawListener(preDraw)
        host.viewTreeObserver.addOnScrollChangedListener(scrolled)
    }
    fun onDetached() {
        host.viewTreeObserver.removeOnPreDrawListener(preDraw)
        host.viewTreeObserver.removeOnScrollChangedListener(scrolled)
    }

    /** Draws the glass; call before the host draws its children. */
    fun draw(c: Canvas) {
        val w = host.width
        val h = host.height
        if (!on || w == 0 || h == 0 || recording) return
        if (live() && c.isHardwareAccelerated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) drawBackdrop(c, w, h)
        fill.color = tint
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), fill)
        // Soft light across the top half, like a curved glass surface.
        if (sheenFor != h) {
            sheenFor = h
            sheen.shader = LinearGradient(0f, 0f, 0f, h * 0.6f, 0x1AFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
        }
        c.drawRect(0f, 0f, w.toFloat(), h * 0.6f, sheen)
        if (rim) {
            val key = (w.toLong() shl 32) or h.toLong()
            if (key != rimFor) {
                rimFor = key
                // Light from the top left: bright on that edge and the opposite one, dim on the others.
                rimPaint.shader = LinearGradient(
                    0f, 0f, w.toFloat(), h.toFloat(),
                    intArrayOf(0x8CFFFFFF.toInt(), 0x14FFFFFF, 0x14FFFFFF, 0x59FFFFFF),
                    floatArrayOf(0f, 0.35f, 0.65f, 1f), Shader.TileMode.CLAMP,
                )
            }
            val i = rimPaint.strokeWidth / 2
            c.drawRoundRect(i, i, w - i, h - i, radiusPx, radiusPx, rimPaint)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun drawBackdrop(c: Canvas, w: Int, h: Int) {
        val src = source ?: return
        val n = (node as? RenderNode) ?: RenderNode("glass").also { node = it }
        host.getLocationInWindow(pos)
        src.getLocationInWindow(srcPos)
        val pad = PAD_DP * d // extra around the glass for the blur and the lens to sample
        val nw = ((w + 2 * pad) * SCALE).toInt().coerceAtLeast(1)
        val nh = ((h + 2 * pad) * SCALE).toInt().coerceAtLeast(1)
        n.setPosition(0, 0, nw, nh)
        val rc = n.beginRecording(nw, nh)
        try {
            rc.drawColor(pageColor)
            rc.scale(SCALE, SCALE)
            rc.translate(-(pos[0] - srcPos[0] - pad), -(pos[1] - srcPos[1] - pad))
            recording = true
            src.draw(rc)
        } finally {
            recording = false
            n.endRecording()
        }
        val key = "$nw/$nh/$radiusPx/$blurDp/$lensDp/$dispersion"
        if (key != effectKey) {
            effectKey = key
            n.setRenderEffect(effect(w * SCALE, h * SCALE, pad * SCALE, radiusPx * SCALE))
        }
        c.save()
        c.translate(-pad, -pad)
        c.scale(1 / SCALE, 1 / SCALE)
        c.drawRenderNode(n)
        c.restore()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun effect(gw: Float, gh: Float, origin: Float, r: Float): RenderEffect {
        val vivid = RenderEffect.createColorFilterEffect(
            ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.6f) })
        )
        val blur = RenderEffect.createBlurEffect(blurDp * d * SCALE, blurDp * d * SCALE, Shader.TileMode.CLAMP)
        val frosted = RenderEffect.createChainEffect(blur, vivid) // colour first, then blur
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return frosted
        val lens = RuntimeShader(LENS).apply {
            setFloatUniform("size", gw, gh)
            setFloatUniform("origin", origin, origin)
            setFloatUniform("radius", r.coerceAtMost(minOf(gw, gh) / 2))
            setFloatUniform("refractionHeight", lensDp * d * SCALE)
            setFloatUniform("refractionAmount", lensDp * d * SCALE)
            setFloatUniform("dispersion", dispersion)
        }
        return RenderEffect.createChainEffect(RenderEffect.createRuntimeShaderEffect(lens, "content"), frosted)
    }

    companion object {
        val SUPPORTED = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        private const val SCALE = 1 / 3f
        private const val PAD_DP = 28f

        /** Rounded-rectangle lens: near the rim, pixels are pulled from further inside. */
        private const val LENS = """
uniform shader content;
uniform float2 size;
uniform float2 origin;
uniform float radius;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float dispersion;

float sdRoundRect(float2 p, float2 hs, float r) {
    float2 q = abs(p) - (hs - float2(r));
    return length(max(q, 0.0)) - r + min(max(q.x, q.y), 0.0);
}

float2 gradRoundRect(float2 p, float2 hs, float r) {
    float2 q = abs(p) - (hs - float2(r));
    if (q.x >= 0.0 || q.y >= 0.0) return sign(p) * normalize(max(q, 0.0));
    float gx = step(q.y, q.x);
    return sign(p) * float2(gx, 1.0 - gx);
}

half4 main(float2 coord) {
    float2 hs = size * 0.5;
    float2 p = coord - origin - hs;
    float sd = sdRoundRect(p, hs, radius);
    if (sd > 0.0 || -sd >= refractionHeight) return content.eval(coord);
    // How far in from the rim (0 at the rim, 1 where the glass is flat). The bend fades out smoothly and
    // never changes faster than the content itself moves, so what's behind always slides the same way
    // you scroll (a steeper curve folds the image over and makes it run backwards near the edge).
    float t = (-sd) / refractionHeight;
    float amount = min(refractionAmount, refractionHeight * 0.45);
    float bend = amount * (1.0 - t) * (1.0 - t);
    float gr = min(radius * 1.5, min(hs.x, hs.y));
    float2 g = normalize(gradRoundRect(p, hs, gr) + normalize(p + float2(0.0001)));
    // Dispersion: red, green and blue bend by different amounts, so edges pick up colour fringes.
    float split = bend * dispersion;
    half4 cg = content.eval(coord - bend * g);
    half r = content.eval(coord - (bend + split) * g).r;
    half b = content.eval(coord - (bend - split) * g).b;
    half4 c = half4(r, cg.g, b, cg.a);
    // Specular: a thin bright band right at the rim, strongest where it faces the light (top left).
    float rimBand = 1.0 - smoothstep(0.0, refractionHeight * 0.28, -sd);
    float facing = max(dot(g, normalize(float2(-0.7, -1.0))), 0.0) + 0.35 * max(dot(g, normalize(float2(0.7, 1.0))), 0.0);
    c.rgb += half3(rimBand * facing * 0.45);
    return c;
}
"""
    }
}

/** A FrameLayout drawn as liquid glass. */
class GlassFrameLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {
    val glass = GlassPainter(this)
    override fun draw(canvas: Canvas) { glass.draw(canvas); super.draw(canvas) }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); glass.onAttached() }
    override fun onDetachedFromWindow() { glass.onDetached(); super.onDetachedFromWindow() }
}

/** A LinearLayout drawn as liquid glass (the TV side menu). */
class GlassLinearLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {
    val glass = GlassPainter(this)
    override fun draw(canvas: Canvas) { glass.draw(canvas); super.draw(canvas) }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); glass.onAttached() }
    override fun onDetachedFromWindow() { glass.onDetached(); super.onDetachedFromWindow() }
}
