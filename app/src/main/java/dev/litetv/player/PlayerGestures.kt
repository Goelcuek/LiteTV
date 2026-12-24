package dev.litetv.player

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.media3.common.Player
import dev.litetv.data.Store
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Touch gestures on the video (phones and tablets):
 *  - double-tap left or right: skip back or ahead; keep tapping to skip further
 *  - hold: plays at 2x until you let go
 *  - fullscreen, slide up or down: brightness on the left, volume on the right
 *  - fullscreen, pinch: fill the screen, or fit the whole picture
 */
class PlayerGestures(private val a: Activity, private val area: FrameLayout, private val hooks: Hooks) {
    interface Hooks {
        fun player(): Player?
        /** False while a panel, message or the mini player is showing. */
        fun allowed(): Boolean
        fun live(): Boolean
        fun fullscreen(): Boolean
        fun hideControls()
        fun fill(on: Boolean)
        /** The gesture took over: take the touch away from the views below. */
        fun cancelTouch(ev: MotionEvent)
    }

    private enum class Mode { NONE, WATCH, SEEK, HOLD, SLIDE, PINCH }

    private val hud = Hud(a).also { area.addView(it, FrameLayout.LayoutParams(-1, -1)) }
    private val slop = ViewConfiguration.get(a).scaledTouchSlop
    private val main = Handler(Looper.getMainLooper())
    private val audio = a.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var mode = Mode.NONE
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var lastTapAt = 0L
    private var lastTapSide = 0
    private var lastSeekAt = 0L
    private var seekSide = 0
    private var skipped = 0
    private var normalSpeed = 1f
    private var level = 0f
    private var lastY = 0f
    private var pinchFrom = 0f

    private val hold = Runnable {
        val p = hooks.player() ?: return@Runnable
        if (mode != Mode.WATCH || !p.isPlaying) return@Runnable
        mode = Mode.HOLD
        normalSpeed = p.playbackParameters.speed
        p.setPlaybackSpeed(2f)
        area.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        hooks.hideControls()
        hud.message("2x speed", null, stay = true)
    }

    /** Something else took the touch (the swipe to the mini player). */
    fun cancel() {
        main.removeCallbacks(hold)
        if (mode == Mode.HOLD) endHold()
        mode = Mode.NONE
    }

    private fun endHold() {
        hooks.player()?.setPlaybackSpeed(normalSpeed)
        hud.hide()
    }

    /** Called for every touch before the views get it; true = used up here. */
    fun onTouch(ev: MotionEvent): Boolean {
        val at = IntArray(2)
        area.getLocationInWindow(at)
        val x = ev.x - at[0]
        val y = ev.y - at[1]
        val w = area.width.toFloat()
        val h = area.height.toFloat()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancel()
                if (!hooks.allowed() || x < 0 || y < 0 || x > w || y > h) return false
                downX = x; downY = y; downAt = ev.eventTime
                val side = if (x < w * 0.28f) -1 else if (x > w * 0.72f) 1 else 0
                val middle = y > h * 0.2f && y < h * 0.78f // not the buttons on top or the seek bar
                val again = side == seekSide && ev.eventTime - lastSeekAt < 700
                val double = side == lastTapSide && ev.eventTime - lastTapAt < 300
                if (side != 0 && middle && !hooks.live() && (again || double)) {
                    if (!again) skipped = 0
                    mode = Mode.SEEK
                    skip(side, ev.eventTime, x, y)
                    return true
                }
                mode = Mode.WATCH
                if (middle && !hooks.live()) main.postDelayed(hold, 450)
                return false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (mode == Mode.WATCH && hooks.fullscreen()) {
                    main.removeCallbacks(hold)
                    mode = Mode.PINCH
                    pinchFrom = spread(ev)
                    hooks.cancelTouch(ev)
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> when (mode) {
                Mode.WATCH -> {
                    val dx = x - downX
                    val dy = y - downY
                    if (hypot(dx, dy) > slop) main.removeCallbacks(hold)
                    val sideways = downX < w * 0.42f || downX > w * 0.58f
                    if (hooks.fullscreen() && sideways && downY > h * 0.12f && downY < h * 0.85f &&
                        abs(dy) > slop * 2 && abs(dy) > abs(dx) * 1.5f
                    ) {
                        mode = Mode.SLIDE
                        lastY = y
                        level = if (downX < w / 2) brightness() else volume()
                        hooks.cancelTouch(ev)
                        hooks.hideControls()
                    } else return false
                }
                Mode.SLIDE -> {
                    level = (level + (lastY - y) / (h * 0.75f)).coerceIn(0f, 1f)
                    lastY = y
                    if (downX < w / 2) {
                        a.window.attributes = a.window.attributes.apply { screenBrightness = level.coerceAtLeast(0.01f) }
                        hud.message("Brightness", level)
                    } else {
                        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, (level * max + 0.5f).toInt(), 0) }
                        hud.message("Volume", level)
                    }
                }
                Mode.PINCH -> if (ev.pointerCount >= 2 && pinchFrom > 0) {
                    val by = spread(ev) / pinchFrom
                    if (by > 1.15f || by < 0.87f) {
                        hooks.fill(by > 1)
                        hud.message(if (by > 1) "Fill the screen" else "Whole picture", null)
                        pinchFrom = 0f
                    }
                }
                else -> Unit
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                main.removeCallbacks(hold)
                val was = mode
                mode = Mode.NONE
                when (was) {
                    Mode.HOLD -> { endHold(); hooks.cancelTouch(ev) }
                    Mode.WATCH -> {
                        val tap = ev.actionMasked == MotionEvent.ACTION_UP && ev.eventTime - downAt < 250 && hypot(x - downX, y - downY) < slop
                        lastTapAt = if (tap) ev.eventTime else 0
                        lastTapSide = if (x < w * 0.28f) -1 else if (x > w * 0.72f) 1 else 0
                        return false
                    }
                    Mode.NONE -> return false
                    else -> Unit
                }
                return true
            }
        }
        return mode != Mode.NONE && mode != Mode.WATCH
    }

    private fun spread(ev: MotionEvent) =
        if (ev.pointerCount < 2) 0f else hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1))

    private fun skip(side: Int, at: Long, x: Float, y: Float) {
        val p = hooks.player() ?: return
        seekSide = side
        lastSeekAt = at
        lastTapAt = 0
        val step = Store.seekStep
        val to = p.currentPosition + side * step * 1000L
        p.seekTo(if (p.duration > 0) to.coerceIn(0, p.duration) else to.coerceAtLeast(0))
        skipped += step
        hooks.hideControls()
        area.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        hud.skip(side, "$skipped seconds", x, y)
    }

    private fun volume() = audio.getStreamVolume(AudioManager.STREAM_MUSIC) /
        audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1).toFloat()

    private fun brightness(): Float {
        val own = a.window.attributes.screenBrightness
        if (own >= 0) return own
        return runCatching {
            android.provider.Settings.System.getInt(a.contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f
        }.getOrDefault(0.5f).coerceIn(0f, 1f)
    }

    /** Draws what a gesture is doing; never takes touches. */
    class Hud(c: Context) : View(c) {
        private val d = resources.displayMetrics.density
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt(); textAlign = Paint.Align.CENTER; textSize = 14 * d
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = d; color = 0x40FFFFFF }
        private val arrow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 2.5f * d; color = 0xFFFFFFFF.toInt()
            strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        private val r = RectF()
        private val path = android.graphics.Path()

        private var label = ""
        private var bar: Float? = null
        private var side = 0
        private var touchX = 0f
        private var touchY = 0f
        private var wave = 0f
        private var anim: android.animation.ValueAnimator? = null
        private val away = Runnable { hide() }

        init { isClickable = false; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO; alpha = 0f }

        fun message(s: String, level: Float?, stay: Boolean = false) {
            label = s; bar = level; side = 0
            appear(if (stay) 0 else 700)
        }

        fun skip(dir: Int, s: String, x: Float, y: Float) {
            label = s; bar = null; side = dir; touchX = x; touchY = y
            anim?.cancel()
            anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 450
                interpolator = android.view.animation.DecelerateInterpolator()
                addUpdateListener { wave = it.animatedValue as Float; invalidate() }
                start()
            }
            appear(650)
        }

        private fun appear(ms: Long) {
            animate().cancel()
            alpha = 1f
            invalidate()
            removeCallbacks(away)
            if (ms > 0) postDelayed(away, ms)
        }

        fun hide() { removeCallbacks(away); animate().alpha(0f).setDuration(200).start() }

        override fun onDetachedFromWindow() { anim?.cancel(); removeCallbacks(away); super.onDetachedFromWindow() }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (side != 0) {
                // A lens-shaped area at the side, with a wave from the finger.
                path.reset()
                val edge = if (side < 0) 0f else w
                val reach = w * 0.34f
                r.set(edge - reach, -h * 0.35f, edge + reach, h * 1.35f)
                path.addOval(r, android.graphics.Path.Direction.CW)
                c.save()
                c.clipPath(path)
                fill.color = 0x2EFFFFFF; c.drawRect(0f, 0f, w, h, fill)
                fill.color = android.graphics.Color.argb((60 * (1 - wave)).toInt(), 255, 255, 255)
                c.drawCircle(touchX, touchY, w * 0.45f * wave, fill)
                c.restore()
                val cx = edge - side * reach * 0.52f
                val cy = h / 2
                for (k in 0..2) {
                    // The arrows light up one after another, in the direction of the skip.
                    val on = 1f - abs(wave * 3.2f - 0.6f - k).coerceAtMost(1f)
                    arrow.alpha = (90 + 165 * on).toInt()
                    val x = cx + side * (k - 1) * 11 * d
                    path.reset()
                    path.moveTo(x - side * 3 * d, cy - 20 * d); path.lineTo(x + side * 3 * d, cy - 13 * d); path.lineTo(x - side * 3 * d, cy - 6 * d)
                    c.drawPath(path, arrow)
                }
                c.drawText(label, cx, cy + 18 * d, text)
                return
            }
            val b = bar
            val pw = if (b == null) text.measureText(label) + 36 * d else 190 * d
            val ph = if (b == null) 34 * d else 52 * d
            r.set((w - pw) / 2, 18 * d, (w + pw) / 2, 18 * d + ph)
            fill.color = 0xB31C1C20.toInt()
            c.drawRoundRect(r, 17 * d, 17 * d, fill)
            c.drawRoundRect(r, 17 * d, 17 * d, rim)
            c.drawText(if (b == null) label else "$label  ${(b * 100).toInt()}%", w / 2, r.top + 22 * d, text)
            if (b != null) {
                r.set(r.left + 18 * d, r.top + 34 * d, r.right - 18 * d, r.top + 38 * d)
                fill.color = 0x40FFFFFF; c.drawRoundRect(r, 2 * d, 2 * d, fill)
                r.right = r.left + r.width() * b
                fill.color = 0xFFFFFFFF.toInt(); c.drawRoundRect(r, 2 * d, 2 * d, fill)
            }
        }
    }
}
