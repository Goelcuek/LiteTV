package dev.litetv.player

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.abs

/**
 * Phone mini player, like YouTube's: swipe the upright video down and it shrinks into a small
 * video at the bottom right while the page you came from shows (and works) behind it. Tap it or
 * swipe it up to bring the player back; swipe it sideways to close it.
 *
 * The player window itself becomes small: the activity turns translucent (Activity.setTranslucent,
 * Android 11+) so the page below is drawn, and the window stops taking focus and touches outside
 * it, so that page can be used normally.
 */
@RequiresApi(Build.VERSION_CODES.R)
class MiniPlayer(
    private val a: Activity,
    private val root: FrameLayout,
    private val ui: PhonePlayerUi,
    private val hooks: Hooks,
) {
    interface Hooks {
        fun setControlsEnabled(on: Boolean)
        fun beforeMinimize() // close panels, hide controls
        fun close()
    }

    var isMini = false
        private set

    private val d = a.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(a).scaledTouchSlop
    private var anim: ValueAnimator? = null

    // Full-window geometry, measured when a drag starts.
    private var fullW = 0
    private var fullH = 0
    private val miniW get() = (fullW * 0.5f).toInt()
    private val miniH get() = miniW * 9 / 16
    private val margin get() = (12 * d).toInt()
    /** Above the navigation bar and the browse screens' floating tab bar. */
    private val bottomGap: Int
        get() {
            val nav = root.rootWindowInsets?.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.navigationBars())?.bottom ?: 0
            return nav + (88 * d).toInt()
        }

    init {
        // Opaque while playing normally: the page below isn't drawn and orientation works as usual.
        runCatching { a.setTranslucent(false) }
    }

    // ------------------------------------------------------------------ touch

    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var tracking = false
    private var vt: VelocityTracker? = null

    /** Called from the activity's dispatchTouchEvent; true = consumed. */
    fun onTouch(ev: MotionEvent): Boolean = if (isMini) miniTouch(ev) else fullTouch(ev)

    private fun fullTouch(ev: MotionEvent): Boolean {
        val row = ui.videoRow
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (anim?.isRunning == true) return true
                // Only drags that start on the upright video.
                tracking = ui.portrait && ev.y >= row.top && ev.y <= row.bottom
                dragging = false
                downX = ev.rawX; downY = ev.rawY
                vt?.recycle(); vt = VelocityTracker.obtain().also { it.addMovement(ev) }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return false
                vt?.addMovement(ev)
                val dy = ev.rawY - downY
                val dx = ev.rawX - downX
                if (!dragging) {
                    if (dy > slop * 2 && dy > abs(dx) * 1.5f) {
                        dragging = true
                        startDrag()
                        // Children (controls, seek bar) lose this gesture.
                        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        root.dispatchTouchEvent(cancel); cancel.recycle()
                    } else return false
                }
                setProgress((dy / (fullH * 0.55f)).coerceIn(0f, 1f))
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val was = dragging
                tracking = false; dragging = false
                if (!was) return false
                vt?.addMovement(ev); vt?.computeCurrentVelocity(1000)
                val vy = vt?.yVelocity ?: 0f
                if (ev.actionMasked == MotionEvent.ACTION_UP && (progress > 0.3f || vy > 1500 * d)) animateTo(1f) { enterMini() }
                else animateTo(0f) { backToFull() }
                return true
            }
        }
        return dragging
    }

    private fun miniTouch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX; downY = ev.rawY; dragging = false
                vt?.recycle(); vt = VelocityTracker.obtain().also { it.addMovement(ev) }
            }
            MotionEvent.ACTION_MOVE -> {
                vt?.addMovement(ev)
                val dx = ev.rawX - downX
                if (dragging || abs(dx) > slop) {
                    dragging = true
                    // Sideways: slide it away to close.
                    root.translationX = dx
                    root.alpha = (1f - abs(dx) / (root.width * 1.2f)).coerceIn(0.2f, 1f)
                }
            }
            MotionEvent.ACTION_UP -> {
                vt?.addMovement(ev); vt?.computeCurrentVelocity(1000)
                val dx = ev.rawX - downX
                val dy = ev.rawY - downY
                val vx = vt?.xVelocity ?: 0f
                when {
                    dragging && (abs(dx) > root.width * 0.4f || abs(vx) > 1200 * d) -> dismiss(if (dx > 0) 1 else -1)
                    dragging -> root.animate().translationX(0f).alpha(1f).setDuration(180).start()
                    // Tap or swipe up: back to the full player.
                    else -> if (dy < -slop || abs(dy) <= slop) expand()
                }
                dragging = false
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                root.animate().translationX(0f).alpha(1f).setDuration(180).start()
            }
        }
        return true // the mini player never passes touches to the controls
    }

    // ------------------------------------------------------------------ states

    private var progress = 0f

    private fun startDrag() {
        fullW = root.width; fullH = root.height
        hooks.beforeMinimize()
        hooks.setControlsEnabled(false)
        runCatching { a.setTranslucent(true) }
        a.window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    }

    /** 0 = full player, 1 = the mini rectangle (still in the full-size window). */
    private fun setProgress(p: Float) {
        progress = p
        val row = ui.videoRow
        val s = 1f + (miniW.toFloat() / fullW - 1f) * p
        row.pivotX = 0f; row.pivotY = 0f
        row.scaleX = s; row.scaleY = s
        row.translationX = (fullW - margin - miniW) * p
        row.translationY = (fullH - bottomGap - miniH - row.top) * p
        ui.details.alpha = (1f - p * 1.6f).coerceIn(0f, 1f)
        root.setBackgroundColor(Color.argb(((1f - p) * 255).toInt(), 0, 0, 0))
    }

    private fun animateTo(target: Float, end: () -> Unit) {
        anim?.cancel()
        anim = ValueAnimator.ofFloat(progress, target).apply {
            duration = (260 * abs(target - progress)).toLong().coerceAtLeast(120)
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { setProgress(it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { if (anim === animation) { anim = null; end() } }
            })
            start()
        }
    }

    private fun resetRow() {
        val row = ui.videoRow
        row.scaleX = 1f; row.scaleY = 1f; row.translationX = 0f; row.translationY = 0f
    }

    /** The window shrinks to the mini rectangle; touches elsewhere go to the page below. */
    private fun enterMini() {
        isMini = true
        val lp = a.window.attributes
        lp.width = miniW; lp.height = miniH
        lp.gravity = Gravity.BOTTOM or Gravity.END
        lp.x = margin; lp.y = bottomGap
        lp.dimAmount = 0f
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND.inv()
        a.window.attributes = lp
        ui.setMini(true)
        resetRow()
        root.setBackgroundColor(Color.BLACK)
        root.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, o: Outline) = o.setRoundRect(0, 0, view.width, view.height, 12 * d)
        }
        root.clipToOutline = true
        root.elevation = 0f
        WindowCompat.getInsetsController(a.window, a.window.decorView).show(WindowInsetsCompat.Type.systemBars())
    }

    /** Back to the full-size player, growing out of the mini rectangle. */
    fun expand() {
        if (!isMini) return
        isMini = false
        root.clipToOutline = false
        root.translationX = 0f; root.alpha = 1f
        val lp = a.window.attributes
        lp.width = WindowManager.LayoutParams.MATCH_PARENT; lp.height = WindowManager.LayoutParams.MATCH_PARENT
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 0; lp.y = 0
        lp.flags = lp.flags and (WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE).inv()
        a.window.attributes = lp
        ui.setMini(false)
        ui.details.alpha = 0f
        setProgress(1f)
        // Wait for the full-size layout, then grow.
        root.post { animateTo(0f) { backToFull() } }
    }

    private fun backToFull() {
        resetRow()
        ui.details.alpha = 1f
        root.setBackgroundColor(Color.TRANSPARENT)
        a.window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        hooks.setControlsEnabled(true)
        runCatching { a.setTranslucent(false) }
    }

    private fun dismiss(dir: Int) {
        root.animate().translationX(dir * root.width * 1.2f).alpha(0f).setDuration(160)
            .withEndAction { hooks.close() }.start()
    }
}
