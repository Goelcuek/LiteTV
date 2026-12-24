package dev.litetv.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.os.Build
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.annotation.RequiresApi
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * The clear lens that carries the selection along the phone's tab bar.
 *
 * At rest it is only a light pill. When a tab is chosen (or the bar is dragged) it lifts off the
 * bar, a little taller than it, and slides over the icons. It isn't frosted, so the crisp white
 * icons and labels bend and split into colours under its edge. Android 13+; on 12 it is a plain
 * light pill that makes the same moves.
 *
 * The motion and the lens values are ported from BitChord's GlassSelectionPill
 * (https://github.com/kushagrasinghx/BitChord, GPL-3.0); the shader is Kyant0/backdrop's.
 *
 * It sits right above [bar] in the same parent and never takes touches itself.
 */
class TabLens(
    context: Context,
    private val bar: GlassFrameLayout,
    private val row: ViewGroup,
    private val page: View,
) : View(context) {

    val motion = PillMotion()

    /** Screenshot tests: draw everything but the bending on Android 12, which has no shaders. */
    internal var withoutShader = false
    private val d = resources.displayMetrics.density
    private val over = (OVER_DP * d).toInt()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shape = Path()
    private var node: Any? = null // RenderNode
    private var lens: Any? = null // RuntimeShader
    private var light: Any? = null
    private val lightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val here = IntArray(2)
    private val there = IntArray(2)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        bar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> follow() }
        bar.tabLens = this
    }

    override fun onMeasure(w: Int, h: Int) =
        setMeasuredDimension(MeasureSpec.getSize(w), (BAR_DP * d).toInt() + 2 * over)

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = follow()

    private fun follow() { translationY = (bar.top - over - top).toFloat() }

    // ------------------------------------------------------------------ motion

    private var running = false
    private var last = 0L
    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            if (!running) return
            // A slow frame (the new page being built) pauses the pill instead of making it jump.
            val dt = if (last == 0L) 0.0 else ((now - last) / 1e9).coerceIn(0.0, 0.034)
            last = now
            motion.stepDp = abs(step()) / d
            val more = motion.tick(dt)
            invalidate()
            if (more) Choreographer.getInstance().postFrameCallback(this) else running = false
        }
    }

    private fun run() {
        invalidate()
        if (running || motion.isFlat) return
        running = true
        last = 0L
        Choreographer.getInstance().postFrameCallback(frame)
    }

    override fun onDetachedFromWindow() {
        running = false
        Choreographer.getInstance().removeFrameCallback(frame)
        motion.snapTo(motion.index)
        super.onDetachedFromWindow()
    }

    fun select(index: Int) {
        if (index < 0) return
        motion.reduceMotion = Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()
        if (isLaidOut) motion.animateTo(index) else motion.snapTo(index)
        run()
    }

    /** Distance from one tab to the next (negative when the layout runs right to left). */
    private fun step(): Float =
        if (row.childCount < 2) 0f else (row.getChildAt(1).left - row.getChildAt(0).left).toFloat()

    // ------------------------------------------------------------------ dragging along the bar

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var from = 0
    private var dragging = false
    private var ticked = 0

    /** The bar's touches; true once a sideways drag has picked the pill up. */
    fun intercept(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; dragging = false }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - downX
                if (!dragging && step() != 0f && abs(dx) > slop && abs(dx) > abs(e.y - downY)) {
                    dragging = true
                    downX = e.x
                    from = motion.index
                    ticked = from
                    motion.reduceMotion = Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()
                    motion.startDrag()
                    run()
                }
            }
        }
        return dragging
    }

    fun touch(e: MotionEvent): Boolean {
        if (!dragging) { intercept(e); return true }
        val at = (from + (e.x - downX) / step()).coerceIn(0f, row.childCount - 1f)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                motion.dragTo(at)
                run()
                if (at.roundToInt() != ticked) {
                    ticked = at.roundToInt()
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
            MotionEvent.ACTION_UP -> {
                dragging = false
                val to = at.roundToInt()
                motion.release(to)
                run()
                if (to != from) row.getChildAt(to).performClick()
            }
            MotionEvent.ACTION_CANCEL -> { dragging = false; motion.release(from); run() }
        }
        return true
    }

    // ------------------------------------------------------------------ drawing

    override fun onDraw(c: Canvas) {
        val first = row.getChildAt(0) ?: return
        if (first.width == 0) return
        val m = motion
        val restW = first.width.toFloat()
        val restH = first.height.toFloat()
        val grow = (restH + GROW_DP * d) / restH
        val w = restW * (1 + (grow - 1) * m.liftX) * (1 + m.deviation)
        val h = restH * (1 + (grow - 1) * m.liftY) * (1 - m.deviation)
        val cx = bar.left + row.left + first.left + restW / 2 + step() * m.position - left
        val cy = over + row.top + first.top + restH / 2
        val r = minOf(w, h) / 2
        val x = cx - w / 2
        val y = cy - h / 2

        val glass = Build.VERSION.SDK_INT >= (if (withoutShader) Build.VERSION_CODES.S else Build.VERSION_CODES.TIRAMISU) &&
            c.isHardwareAccelerated && !GlassPainter.capturing && !m.isFlat
        if (!glass) {
            fill.color = FILL
            c.drawRoundRect(x, y, x + w, y + h, r, r, fill)
            return
        }
        val rimLeft = m.material * ((m.glassPresence - 0.45f) / 0.55f).coerceIn(0f, 1f)
        if (rimLeft > 0.01f) {
            shadow.color = 0x01000000 // only the shadow layer below is meant to be seen
            shadow.setShadowLayer(12 * d, 0f, 2 * d, ((0.3f * 255 * rimLeft).toInt() shl 24))
            c.drawRoundRect(x, y, x + w, y + h, r, r, shadow)
        }
        shape.rewind()
        shape.addRoundRect(x, y, x + w, y + h, r, r, Path.Direction.CW)
        c.save()
        c.clipPath(shape)
        refract(c, x, y, w, h, r)
        c.restore()
        if (rimLeft > 0.01f && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) shine(c, x, y, w, h, r, rimLeft)
    }

    /** The page, the bar's own glass, the fill and the tabs, seen through the lens. */
    @RequiresApi(Build.VERSION_CODES.S)
    private fun refract(c: Canvas, x: Float, y: Float, w: Float, h: Float, r: Float) {
        val n = (node as? RenderNode) ?: RenderNode("tab-lens").also { node = it }
        val pad = 8 * d
        val nw = kotlin.math.ceil(w + 2 * pad).toInt()
        val nh = kotlin.math.ceil(h + 2 * pad).toInt()
        n.setPosition(0, 0, nw, nh)
        getLocationInWindow(here)
        val rc = n.beginRecording(nw, nh)
        try {
            GlassPainter.capture {
                rc.drawColor(bar.glass.pageColor)
                rc.translate(pad - x, pad - y)
                fun part(v: View, draw: () -> Unit) {
                    v.getLocationInWindow(there)
                    rc.save()
                    rc.translate((there[0] - here[0]).toFloat(), (there[1] - here[1]).toFloat())
                    draw()
                    rc.restore()
                }
                part(page) { page.draw(rc) }
                part(bar) { bar.glass.replay(rc) }
                // Clear while lifted; the selection's light comes back as it lands.
                fill.color = ((FILL ushr 24) * (1 - motion.material)).toInt() shl 24 or 0xFFFFFF
                rc.drawRect(x - pad, y - pad, x + w + pad, y + h + pad, fill)
                part(row) { row.draw(rc) }
            }
        } finally {
            n.endRecording()
        }
        val depth = LENS_DP * d * motion.glassPresence
        val amount = BEND_DP * d * motion.material
        n.setRenderEffect(if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || depth < 0.5f || amount < 0.5f) null else {
            val s = (lens as? RuntimeShader) ?: RuntimeShader(GlassPainter.REFRACTION_DISPERSION).also { lens = it }
            s.setFloatUniform("size", w, h)
            s.setFloatUniform("offset", -pad, -pad)
            s.setFloatUniform("cornerRadii", floatArrayOf(r, r, r, r))
            s.setFloatUniform("refractionHeight", depth)
            s.setFloatUniform("refractionAmount", -amount)
            s.setFloatUniform("depthEffect", 0f)
            s.setFloatUniform("chromaticAberration", 1f)
            RenderEffect.createRuntimeShaderEffect(s, "content")
        })
        c.save()
        c.translate(x - pad, y - pad)
        c.drawRenderNode(n)
        c.restore()
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun shine(c: Canvas, x: Float, y: Float, w: Float, h: Float, r: Float, alpha: Float) {
        val s = (light as? RuntimeShader) ?: RuntimeShader(GlassPainter.HIGHLIGHT).also { light = it }
        s.setFloatUniform("size", w, h)
        s.setFloatUniform("cornerRadii", floatArrayOf(r, r, r, r))
        s.setColorUniform("color", android.graphics.Color.WHITE)
        s.setFloatUniform("angle", (Math.PI / 4).toFloat())
        s.setFloatUniform("falloff", 1f)
        lightPaint.apply {
            style = Paint.Style.STROKE
            strokeWidth = d
            blendMode = BlendMode.PLUS
            shader = s
            this.alpha = (150 * alpha).toInt()
        }
        c.save()
        c.translate(x, y)
        c.drawRoundRect(0f, 0f, w, h, r, r, lightPaint)
        c.restore()
    }

    private companion object {
        const val FILL = 0x24FFFFFF
        const val BAR_DP = 64
        const val OVER_DP = 24
        const val GROW_DP = 18
        const val LENS_DP = 12
        const val BEND_DP = 14
    }
}

/**
 * How the pill moves: it lifts on two bouncy springs (width overshoots a little more than height),
 * travels on its own spring, stretches as it speeds up and squashes as it brakes, and settles back
 * into the bar once it has arrived. Positions are in tabs: 0 is the first.
 */
class PillMotion {
    var position = 0f; private set
    /** 0 at rest, 1 lifted; both overshoot. */
    var liftX = 0f; private set
    var liftY = 0f; private set
    /** How much of the glass is on, 0..1. */
    var material = 0f; private set
    /** Width scales by 1 + this, height by 1 - this. */
    var deviation = 0f; private set
    /** How much it still reads as glass: 1 lifted, 0 flat. */
    var glassPresence = 0f; private set
    var isFlat = true; private set
    var index = 0; private set
    var stepDp = 0f
    var reduceMotion = false

    private class Spring(var x: Double = 0.0, var v: Double = 0.0) {
        /** Small fixed steps, so a long frame can't blow it up. */
        fun step(target: Double, dt: Double, stiffness: Double, damping: Double) {
            var t = dt
            while (t > 0) {
                val s = minOf(t, 1 / 240.0)
                v += (-stiffness * (x - target) - damping * v) * s
                x += v * s
                t -= s
            }
        }
        fun lift(target: Double, dt: Double, stiffness: Double, damping: Double) {
            step(target, dt, stiffness, damping)
            if (abs(x - target) < 0.0008 && abs(v) < 0.01) set(target)
        }
        fun set(to: Double) { x = to; v = 0.0 }
    }

    private val travel = Spring()
    private val lx = Spring()
    private val ly = Spring()
    private val mat = Spring()
    private var target = 0.0
    private var origin = 0.0
    private var travelling = false
    private var lifted = false
    private var dragging = false
    private var dragTarget = 0.0
    private var drag = 0.0
    private var direction = 0.0
    private var eased = 0.0
    private var handover = 1.0
    private var squash = 0.0
    private var clock = 0.0
    private val trail = ArrayDeque<DoubleArray>() // position (dp), time (s)
    private var force = 0.0

    fun animateTo(next: Int) {
        if (next == index) return
        if (reduceMotion) return snapTo(next)
        index = next
        head(next)
        lifted = true
        isFlat = false
    }

    fun snapTo(next: Int) {
        index = next
        target = next.toDouble(); origin = target
        travel.set(target); lx.set(0.0); ly.set(0.0); mat.set(0.0)
        travelling = false; dragging = false; lifted = false
        handover = 1.0
        calm()
        publish()
        isFlat = true
    }

    fun startDrag() {
        dragging = true
        travelling = false
        lifted = !reduceMotion
        direction = 0.0
        drag = travel.x; dragTarget = drag
        travel.v = 0.0
        isFlat = false
    }

    fun dragTo(at: Float) { if (dragging) dragTarget = at.toDouble() }

    fun release(next: Int) {
        if (!dragging) return
        dragging = false
        if (reduceMotion) return snapTo(next)
        index = next
        travel.set(drag)
        head(next)
    }

    private fun head(next: Int) {
        travelling = true
        origin = travel.x
        target = next.toDouble()
        direction = if (abs(target - origin) < 1e-6) 0.0 else sign(target - origin)
    }

    private fun calm() { squash = 0.0; force = 0.0; direction = 0.0; eased = 0.0; trail.clear() }

    /** One frame; false once everything has settled, or is held still. */
    fun tick(dt: Double): Boolean {
        clock += dt
        var arrived = true
        if (travelling) {
            travel.step(target, dt, 280.0, 31.4)
            arrived = abs(travel.x - target) < 0.003 && abs(travel.v) < 0.05
            if (arrived) travel.set(target)
        }
        if (dragging) {
            drag += if (reduceMotion) dragTarget - drag else (dragTarget - drag) * (1 - exp(-dt / 0.05))
            travel.x = drag
        }
        // Held up for the whole journey, let go on landing.
        val span = abs(target - origin)
        val done = if (span < 1e-6) 1.0 else 1 - abs(target - travel.x) / span
        if (!dragging && (arrived || done >= 0.92)) lifted = false
        val up = if (lifted) 1.0 else 0.0
        lx.lift(up, dt, 250.0, 19.0)
        ly.lift(up, dt, 250.0, 22.1)
        mat.lift(up, dt, 1000.0, 63.3)
        val down = !lifted && lx.x == 0.0 && ly.x == 0.0 && mat.x == 0.0
        if (travelling && arrived && down) travelling = false

        if (stepDp > 0f && dt > 0) {
            squash = push(travel.x * stepDp, dt)
            if (eased == 0.0) eased = direction
            else eased += (direction - eased) * (1 - exp(-dt / 0.25))
            // One sense of stretch for a whole trip, keyed to where it is going.
            if (eased != 0.0) squash = squash * (1 - abs(eased)) - eased * abs(squash)
        }
        val flat = if (lifted) 0.0 else 1.0
        handover += (flat - handover) * (1 - exp(-dt / if (flat > handover) 0.09 else 0.05))
        if (abs(flat - handover) < 0.002) handover = flat

        val settled = !travelling && !dragging && down && abs(squash) < 0.0005 && handover >= 1.0
        if (settled) calm()
        // Held still by a finger: nothing changes until it moves again ([dragTo]).
        val held = dragging && abs(dragTarget - drag) < 0.001 && lx.x == up && ly.x == up && mat.x == up &&
            abs(squash) < 0.0005 && handover == flat
        if (held) { drag = dragTarget; travel.x = drag; calm() }
        publish()
        isFlat = settled
        return !settled && !held
    }

    /** Average acceleration over the last 0.3 s, as a gentle deformation of at most 12%. */
    private fun push(at: Double, dt: Double): Double {
        trail.addLast(doubleArrayOf(at, clock))
        while (trail.first()[1] < clock - 0.3) trail.removeFirst()
        var sum = 0.0
        var count = 0
        for (i in 2 until trail.size) {
            val (a, b, c) = Triple(trail[i - 2], trail[i - 1], trail[i])
            val t1 = b[1] - a[1]
            val t2 = c[1] - b[1]
            if (t1 <= 0 || t2 <= 0) continue
            sum += ((c[0] - b[0]) / t2 - (b[0] - a[0]) / t1) / ((t1 + t2) / 2)
            count++
        }
        val raw = if (count == 0) 0.0 else (sum / count * 0.00007).coerceIn(-0.12, 0.12)
        force += (raw - force) * (dt / 0.18).coerceIn(0.0, 1.0)
        return force
    }

    private fun publish() {
        position = (if (dragging) drag else travel.x).toFloat()
        liftX = lx.x.toFloat()
        liftY = ly.x.toFloat()
        material = mat.x.coerceIn(0.0, 1.0).toFloat()
        deviation = squash.toFloat()
        glassPresence = (1 - handover).coerceIn(0.0, 1.0).toFloat()
    }
}
