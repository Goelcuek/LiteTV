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

    /**
     * Progressive blur (the phone's top bar): no lens or rim; what's behind is blurred and fades
     * out towards the bottom edge, with a soft dark scrim at the very top for the status bar.
     */
    var fadeOut = false

    /** [fadeOut]: how far down (0..1) the blur stays full, and how dark the scrim over it is. */
    var fadeStart = 0.55f
        set(v) { if (field != v) { field = v; fadeFor = 0; host.invalidate() } }
    /** [fadeOut]: keep the scrim even down to [fadeStart], so text on the header stays readable. */
    var scrim = 0
    /** 0..1, how much of [scrim] shows (headers darken once something scrolls under them). */
    var scrimLevel = 1f
        set(v) { if (field != v) { field = v; host.invalidate() } }

    private val maskPaint = Paint().apply { xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN) }
    private val scrimPaint = Paint()
    private var fadeFor = 0

    /** Chromatic aberration: how far red and blue split apart where the glass bends (0 = none). */
    var dispersion = 1f // full strength, like BitChord

    /** How bright the lit rim is (0..255) and how tightly the light gathers at the lit corners. */
    var rimAlpha = 128
    var rimFalloff = 1f

    /** Soft light over the upper half and a hint of it along the bottom, like a curved surface. */
    var gloss = false
    private val glossPaint = Paint()
    private var glossFor = 0

    /**
     * What's behind only changes when it says so (see [Reflections]): redraw when the glass has
     * moved, not with every frame of the playing video.
     */
    var still = false
    private val drawnAt = intArrayOf(Int.MIN_VALUE, 0)

    private fun movedSinceDrawn(): Boolean {
        host.getLocationInWindow(pos)
        return pos[0] != drawnAt[0] || pos[1] != drawnAt[1]
    }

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
    private var guardedAt = 0L
    private var recording = false

    /**
     * Re-record the backdrop on every frame the window draws (as BlurView does). Lists scroll by
     * moving their children's display lists without marking anything dirty, so a backdrop that
     * waits for "dirty" shows stale or half-updated content. Invalidating here doesn't schedule
     * extra frames (the window is already about to draw), so an idle screen costs nothing.
     */
    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        if (on && live() && (!still || movedSinceDrawn())) host.invalidate()
        true
    }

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
        guardedAt = 0L
        host.viewTreeObserver.addOnPreDrawListener(preDraw)
    }
    fun onDetached() {
        host.viewTreeObserver.removeOnPreDrawListener(preDraw)
    }

    /** Draws the glass; call before the host draws its children. */
    fun draw(c: Canvas) {
        val w = host.width
        val h = host.height
        if (recording || capturing) {
            // Drawn as part of another glass's backdrop: draw again properly in the next frame.
            drawnAt[0] = Int.MIN_VALUE
            return
        }
        if (!on || w == 0 || h == 0) return
        val glassLive = live() && c.isHardwareAccelerated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        if (fadeOut) {
            if (fadeFor != h) {
                fadeFor = h
                // Fully blurred down to 55%, then fading to the sharp content below.
                maskPaint.shader = LinearGradient(0f, 0f, 0f, h.toFloat(),
                    intArrayOf(0xFF000000.toInt(), 0xFF000000.toInt(), 0x00000000),
                    floatArrayOf(0f, fadeStart, 1f), Shader.TileMode.CLAMP)
                scrimPaint.shader = if (scrim != 0) LinearGradient(0f, 0f, 0f, h.toFloat(),
                    intArrayOf(scrim, scrim, 0x00000000), floatArrayOf(0f, fadeStart, 1f), Shader.TileMode.CLAMP)
                else LinearGradient(0f, 0f, 0f, h * 0.7f, 0x73000000, 0x00000000, Shader.TileMode.CLAMP)
            }
            if (glassLive) {
                val save = c.saveLayer(0f, 0f, w.toFloat(), h.toFloat(), null)
                drawBackdrop(c, w, h)
                c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), maskPaint)
                c.restoreToCount(save)
            }
            scrimPaint.alpha = (255 * scrimLevel).toInt()
            c.drawRect(0f, 0f, w.toFloat(), if (scrim != 0) h.toFloat() else h * 0.7f, scrimPaint)
            return
        }
        if (glassLive) drawBackdrop(c, w, h)
        fill.color = tint
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), fill)
        if (!glassLive) {
            // Without a live backdrop: soft light across the top half, like a curved glass surface.
            if (sheenFor != h) {
                sheenFor = h
                sheen.shader = LinearGradient(0f, 0f, 0f, h * 0.6f, 0x1AFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
            }
            c.drawRect(0f, 0f, w.toFloat(), h * 0.6f, sheen)
        }
        if (gloss && glassLive) {
            if (glossFor != h) {
                glossFor = h
                glossPaint.shader = LinearGradient(0f, 0f, 0f, h.toFloat(),
                    intArrayOf(0x17FFFFFF, 0x05FFFFFF, 0x00FFFFFF, 0x0AFFFFFF), floatArrayOf(0f, 0.45f, 0.8f, 1f), Shader.TileMode.CLAMP)
            }
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), glossPaint)
        }
        if (rim && glassLive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            drawHighlight(c, w, h)
        } else if (rim) {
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

    private var hiPaint: Paint? = null
    private var hiShader: Any? = null // RuntimeShader on API 33+
    private var hiFor = ""

    /** Kyant0's default highlight: 0.5dp lit rim, from 45 degrees, half strength, added on top. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun drawHighlight(c: Canvas, w: Int, h: Int) {
        val r = radiusPx.coerceAtMost(minOf(w, h) / 2f)
        val key = "$w/$h/$r"
        val p = hiPaint ?: Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = kotlin.math.ceil(0.5f * d) * 2f // half of it falls outside and is clipped
            blendMode = android.graphics.BlendMode.PLUS
        }.also { hiPaint = it }
        if (key != hiFor) {
            hiFor = key
            val sh = (hiShader as? RuntimeShader) ?: RuntimeShader(HIGHLIGHT).also { hiShader = it }
            sh.setFloatUniform("size", w.toFloat(), h.toFloat())
            sh.setFloatUniform("cornerRadii", floatArrayOf(r, r, r, r))
            sh.setColorUniform("color", android.graphics.Color.WHITE)
            sh.setFloatUniform("angle", (45.0 * Math.PI / 180.0).toFloat())
            sh.setFloatUniform("falloff", rimFalloff)
            p.shader = sh
        }
        p.alpha = rimAlpha
        c.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), r, r, p)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun drawBackdrop(c: Canvas, w: Int, h: Int) {
        val src = source ?: return
        // Lists added since then too; a walk over the whole page is too much for every single frame.
        val now = android.os.SystemClock.uptimeMillis()
        if (now - guardedAt > 400) { guardedAt = now; GlassEdgeEffectFactory.guard(src) }
        val n = (node as? RenderNode) ?: RenderNode("glass").also { node = it }
        host.getLocationInWindow(pos)
        drawnAt[0] = pos[0]; drawnAt[1] = pos[1]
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
            capturing = true
            src.draw(rc)
        } finally {
            recording = false
            capturing = false
            n.endRecording()
        }
        val key = "$nw/$nh/$radiusPx/$blurDp/$lensDp/$dispersion/$fadeOut"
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

    /** Draws this glass as it last looked, for the tab bar's lens to look through ([TabLens]). */
    @RequiresApi(Build.VERSION_CODES.S)
    fun replay(c: Canvas) {
        val n = (node as? RenderNode)?.takeIf { it.hasDisplayList() } ?: return
        val pad = PAD_DP * d
        c.save()
        c.clipPath(android.graphics.Path().apply {
            addRoundRect(0f, 0f, host.width.toFloat(), host.height.toFloat(), radiusPx, radiusPx, android.graphics.Path.Direction.CW)
        })
        c.save()
        c.translate(-pad, -pad)
        c.scale(1 / SCALE, 1 / SCALE)
        c.drawRenderNode(n)
        c.restore()
        c.drawColor(tint)
        c.restore()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun effect(gw: Float, gh: Float, origin: Float, r: Float): RenderEffect {
        // Same chain as Kyant0/backdrop (BitChord): vibrancy, then blur, then the lens.
        val vivid = RenderEffect.createColorFilterEffect(
            ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.5f) })
        )
        val blur = RenderEffect.createBlurEffect(blurDp * d * SCALE, blurDp * d * SCALE, Shader.TileMode.CLAMP)
        val frosted = RenderEffect.createChainEffect(blur, vivid)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || lensDp <= 0f || fadeOut) return frosted
        val lens = RuntimeShader(if (dispersion > 0f) REFRACTION_DISPERSION else REFRACTION).apply {
            val rr = r.coerceAtMost(minOf(gw, gh) / 2)
            setFloatUniform("size", gw, gh)
            setFloatUniform("offset", -origin, -origin)
            setFloatUniform("cornerRadii", floatArrayOf(rr, rr, rr, rr))
            setFloatUniform("refractionHeight", lensDp * d * SCALE)
            setFloatUniform("refractionAmount", -lensDp * d * SCALE)
            setFloatUniform("depthEffect", 1f)
            if (dispersion > 0f) setFloatUniform("chromaticAberration", dispersion)
        }
        return RenderEffect.createChainEffect(RenderEffect.createRuntimeShaderEffect(lens, "content"), frosted)
    }

    companion object {
        val SUPPORTED = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        private const val SCALE = 1 / 3f
        private const val PAD_DP = 28f

        /** True while a glass view records what's behind it (see [GlassEdgeEffectFactory]). */
        @JvmStatic var capturing = false
            internal set

        /** Runs [record] with [capturing] on: other glass and stretch effects stay out of it. */
        inline fun capture(record: () -> Unit) {
            startCapture()
            try { record() } finally { endCapture() }
        }
        @PublishedApi internal fun startCapture() { capturing = true }
        @PublishedApi internal fun endCapture() { capturing = false }

        // The shaders below are Kyant0/backdrop v2.0.0's, unchanged
        // (https://github.com/Kyant0/backdrop, Copyright 2025 Kyant, Apache License 2.0).
        private const val SDF = """
float radiusAt(float2 coord, float4 radii) {
    if (coord.x >= 0.0) {
        if (coord.y <= 0.0) return radii.y;
        else return radii.z;
    } else {
        if (coord.y <= 0.0) return radii.x;
        else return radii.w;
    }
}

float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}

float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        return sign(coord) * normalize(max(cornerCoord, 0.0));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}
"""

        private const val REFRACTION = """
uniform shader content;
uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;
""" + SDF + """
float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(coord, cornerRadii);
    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) {
        return content.eval(coord);
    }
    sd = min(sd, 0.0);
    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * normalize(centeredCoord));
    float2 refractedCoord = coord + d * grad;
    return content.eval(refractedCoord);
}
"""

        internal const val REFRACTION_DISPERSION = """
uniform shader content;
uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;
uniform float chromaticAberration;
""" + SDF + """
float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(coord, cornerRadii);
    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) {
        return content.eval(coord);
    }
    sd = min(sd, 0.0);
    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * normalize(centeredCoord));
    float2 refractedCoord = coord + d * grad;
    float dispersionIntensity = chromaticAberration * ((centeredCoord.x * centeredCoord.y) / (halfSize.x * halfSize.y));
    float2 dispersedCoord = d * grad * dispersionIntensity;

    half4 color = half4(0.0);
    half4 red = content.eval(refractedCoord + dispersedCoord);
    color.r += red.r / 3.5;
    color.a += red.a / 7.0;
    half4 orange = content.eval(refractedCoord + dispersedCoord * (2.0 / 3.0));
    color.r += orange.r / 3.5;
    color.g += orange.g / 7.0;
    color.a += orange.a / 7.0;
    half4 yellow = content.eval(refractedCoord + dispersedCoord * (1.0 / 3.0));
    color.r += yellow.r / 3.5;
    color.g += yellow.g / 3.5;
    color.a += yellow.a / 7.0;
    half4 green = content.eval(refractedCoord);
    color.g += green.g / 3.5;
    color.a += green.a / 7.0;
    half4 cyan = content.eval(refractedCoord - dispersedCoord * (1.0 / 3.0));
    color.g += cyan.g / 3.5;
    color.b += cyan.b / 3.0;
    color.a += cyan.a / 7.0;
    half4 blue = content.eval(refractedCoord - dispersedCoord * (2.0 / 3.0));
    color.b += blue.b / 3.0;
    color.a += blue.a / 7.0;
    half4 purple = content.eval(refractedCoord - dispersedCoord);
    color.r += purple.r / 7.0;
    color.b += purple.b / 3.0;
    color.a += purple.a / 7.0;
    return color;
}
"""

        /** Kyant0's default highlight: a thin rim lit from 45 degrees, added on top (BlendMode.PLUS). */
        internal const val HIGHLIGHT = """
uniform float2 size;
uniform float4 cornerRadii;
layout(color) uniform half4 color;
uniform float angle;
uniform float falloff;
""" + SDF + """
half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = coord - halfSize;
    float radius = radiusAt(coord, cornerRadii);
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = gradSdRoundedRect(centeredCoord, halfSize, gradRadius);
    float2 normal = float2(cos(angle), sin(angle));
    float d = dot(grad, normal);
    float intensity = pow(abs(d), falloff);
    return color * intensity;
}
"""
    }
}

/**
 * Edge effects for lists behind glass. On Android 12+ the overscroll "stretch" is applied to
 * whichever display list is being recorded when the list draws; while a glass view records the
 * list for its backdrop that is the glass's own node, which then stays stretched (the backdrop
 * slid down after the list hit the top). This skips the edge effect during that recording; the
 * real list still stretches as usual.
 */
object GlassEdgeEffectFactory : androidx.recyclerview.widget.RecyclerView.EdgeEffectFactory() {
    override fun createEdgeEffect(view: androidx.recyclerview.widget.RecyclerView, direction: Int): android.widget.EdgeEffect =
        object : android.widget.EdgeEffect(view.context) {
            override fun draw(canvas: Canvas): Boolean = if (GlassPainter.capturing) false else super.draw(canvas)
        }

    /** Installs the factory on [root] and every list inside it (once each). */
    fun guard(root: View?) {
        when (root) {
            is androidx.recyclerview.widget.RecyclerView -> if (root.edgeEffectFactory !== this) root.edgeEffectFactory = this
            else -> {}
        }
        if (root is android.view.ViewGroup) for (k in 0 until root.childCount) guard(root.getChildAt(k))
    }
}

/** A FrameLayout drawn as liquid glass. */
class GlassFrameLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {
    val glass = GlassPainter(this)
    /** The phone's tab bar: sideways drags carry the selection along. */
    var tabLens: TabLens? = null
    override fun onInterceptTouchEvent(e: android.view.MotionEvent) = tabLens?.intercept(e) ?: super.onInterceptTouchEvent(e)
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: android.view.MotionEvent) = tabLens?.touch(e) ?: super.onTouchEvent(e)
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
