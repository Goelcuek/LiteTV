package dev.litetv.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout

/** FrameLayout that is always 16:9 (height derived from width). Avoids layout passes for thumbnails. */
class Frame169 @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = w * 9 / 16
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
        )
    }
}

/**
 * Horizontal row of cards that copes with a held-down D-pad: if the next card isn't laid out
 * yet (the row can't scroll as fast as the key repeats), focus stays put and the row scrolls
 * to it, instead of Android picking some other card far away. At the last card focus stops.
 */
class RowLayoutManager(ctx: android.content.Context) :
    androidx.recyclerview.widget.LinearLayoutManager(ctx, HORIZONTAL, false) {

    override fun onInterceptFocusSearch(focused: android.view.View, direction: Int): android.view.View? {
        val dir = when (direction) {
            android.view.View.FOCUS_RIGHT -> 1
            android.view.View.FOCUS_LEFT -> -1
            else -> return null
        }
        val rv = focused.parent as? androidx.recyclerview.widget.RecyclerView
        val item = (if (rv != null) focused else null) ?: return null
        val pos = getPosition(item)
        if (pos == androidx.recyclerview.widget.RecyclerView.NO_POSITION) return null
        val next = pos + dir
        if (next >= itemCount) return focused          // last card: stay here
        if (next < 0) return null                      // first card: let Left go to the menu
        if (findViewByPosition(next) == null) {
            scrollToPosition(next)
            return focused                             // wait until it's laid out
        }
        return null
    }
}

/** Same idea as [RowLayoutManager] for grids: holding Up/Down/Left/Right never makes focus jump. */
class GridKeepFocusLayoutManager(ctx: android.content.Context, span: Int) :
    androidx.recyclerview.widget.GridLayoutManager(ctx, span) {

    override fun onInterceptFocusSearch(focused: android.view.View, direction: Int): android.view.View? {
        if (focused.parent !is androidx.recyclerview.widget.RecyclerView) return null
        val pos = getPosition(focused)
        if (pos == androidx.recyclerview.widget.RecyclerView.NO_POSITION) return null
        val next = when (direction) {
            android.view.View.FOCUS_DOWN -> pos + spanCount
            android.view.View.FOCUS_UP -> pos - spanCount
            android.view.View.FOCUS_RIGHT -> if (pos % spanCount == spanCount - 1) return null else pos + 1
            android.view.View.FOCUS_LEFT -> if (pos % spanCount == 0) return null else pos - 1
            else -> return null
        }
        if (next < 0) return null                                   // top row: go to whatever is above
        if (next >= itemCount) {
            // Bottom of the list: stay (more items may be loading); a partial last row is fine.
            val lastRowStart = (itemCount - 1) / spanCount * spanCount
            return if (direction == android.view.View.FOCUS_DOWN && pos < lastRowStart) findViewByPosition(itemCount - 1) ?: focused
            else focused
        }
        if (findViewByPosition(next) == null) {
            scrollToPosition(next)
            return focused
        }
        return null
    }
}

/** TV vs phone: the same APK adapts its layout to the device it runs on. */
object Device {
    fun isTv(c: android.content.Context): Boolean {
        val ui = c.getSystemService(android.content.Context.UI_MODE_SERVICE) as? android.app.UiModeManager
        return ui?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            c.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
    }

    /** A phone (small touch screen, not a TV). */
    fun isPhone(c: android.content.Context) = !isTv(c) && c.resources.configuration.smallestScreenWidthDp < 600

    /** Narrow screen right now (phone held upright). */
    fun isNarrow(c: android.content.Context) = !isTv(c) && c.resources.configuration.screenWidthDp < 600

    /** Browsing screens: phones stay upright; TVs and tablets do whatever the screen does. */
    /**
     * Phones: ask for the screen's fastest refresh rate (60, 90, 120 Hz…) at the current resolution,
     * so scrolling and animations are as smooth as the screen allows. Some phones otherwise keep apps at
     * a lower rate. TVs keep their mode (it is matched to the video).
     */
    fun fastestRefresh(a: android.app.Activity) {
        if (isTv(a) || android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) return
        runCatching {
            val on = dev.litetv.data.Store.highRefresh
            val best = bestMode(a)
            a.window.attributes = a.window.attributes.apply {
                preferredDisplayModeId = if (on && best != null) best.modeId else 0
                preferredRefreshRate = if (on && best != null) best.refreshRate else 0f
            }
            // Android 15+: also tell the renderer this window wants its frames at the high rate.
            if (android.os.Build.VERSION.SDK_INT >= 35) {
                // By default the system may trade smoothness for battery; the request alone loses to that.
                a.window.isFrameRatePowerSavingsBalanced = !on
                a.window.setFrameRateBoostOnTouchEnabled(true)
                voteHigh(a, on)
            }
        }
    }

    /**
     * Android 15+: each view asks for its own frame rate, and only the ones being redrawn count, so
     * asking on the window's root alone does nothing for the lists inside it. Lists (and the views
     * around them) ask here, including those added later.
     */
    @androidx.annotation.RequiresApi(35)
    private fun voteHigh(a: android.app.Activity, on: Boolean) {
        val root = a.window.decorView
        ask(root, if (on) android.view.View.REQUESTED_FRAME_RATE_CATEGORY_HIGH else android.view.View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT)
        if (root.getTag(dev.litetv.R.id.high_rate) != null) return
        root.setTag(dev.litetv.R.id.high_rate, true)
        root.viewTreeObserver.addOnGlobalLayoutListener {
            if (dev.litetv.data.Store.highRefresh) ask(root, android.view.View.REQUESTED_FRAME_RATE_CATEGORY_HIGH)
        }
    }

    @androidx.annotation.RequiresApi(35)
    private fun ask(v: android.view.View, rate: Float) {
        if (v is android.view.TextureView || v is android.view.SurfaceView) return // the video keeps its own rate
        if (v.requestedFrameRate != rate) v.requestedFrameRate = rate
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) ask(v.getChildAt(i), rate)
    }

    /** The fastest mode at the current resolution (null if the screen has only one rate). */
    fun bestMode(a: android.app.Activity): android.view.Display.Mode? {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) return null
        @Suppress("DEPRECATION")
        val disp = a.windowManager.defaultDisplay
        val cur = disp.mode
        return disp.supportedModes
            .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
            .maxByOrNull { it.refreshRate }
            ?.takeIf { it.refreshRate > 61f }
    }

    fun setUpBrowse(a: android.app.Activity) {
        applyTheme(a)
        fastestRefresh(a)
        if (isPhone(a)) a.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
        if (!isTv(a)) {
            // Phones and tablets keep the status bar (clock, battery) while browsing.
            @Suppress("DEPRECATION")
            a.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
            @Suppress("DEPRECATION")
            a.window.statusBarColor = if (dev.litetv.data.Store.theme == 1) 0xFF0B1024.toInt() else 0xFF0F0F0F.toInt()
            androidx.core.view.WindowCompat.getInsetsController(a.window, a.window.decorView).apply {
                show(androidx.core.view.WindowInsetsCompat.Type.statusBars())
                isAppearanceLightStatusBars = false
            }
            keepClearOfSystemBars(a)
        }
    }

    /**
     * Newer Android draws apps behind the status/navigation bars: pad the screen so nothing
     * (like the bottom tabs) ends up under the system buttons or the keyboard.
     */
    /** [onTop] set: the screen draws under the status bar itself and gets its height here. */
    fun keepClearOfSystemBars(a: android.app.Activity, onTop: ((Int) -> Unit)? = null) {
        val content = a.findViewById<android.view.View>(android.R.id.content) ?: return
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val t = androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            val bars = insets.getInsets(t)
            val ime = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, if (onTop != null) 0 else bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            onTop?.invoke(bars.top)
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(content)
    }

    /** Grid columns for the space available ([usedDp] = menu and padding beside the grid). */
    fun gridSpan(c: android.content.Context, usedDp: Int = 80): Int {
        val size = dev.litetv.data.Store.cardSize
        if (isTv(c)) return listOf(5, 4, 3)[size.coerceIn(0, 2)]
        val per = listOf(150, 190, 260)[size.coerceIn(0, 2)]
        return ((c.resources.configuration.screenWidthDp - usedDp) / per).coerceIn(1, 6)
    }

    /** Card width in sideways rows (TV home), from the "Video size" setting. */
    fun rowCardDp() = listOf(160, 200, 250)[dev.litetv.data.Store.cardSize.coerceIn(0, 2)]

    /** Phone feed columns: two small cards side by side, or one big one. */
    fun feedSpan() = if (dev.litetv.data.Store.cardSize == 0) 2 else 1

    /** Scale for the player's buttons, from the "Player buttons" setting. */
    fun playerScale() = listOf(0.8f, 1f, 1.3f)[dev.litetv.data.Store.playerButtons.coerceIn(0, 2)]

    /** Makes every button inside [groups] bigger or smaller by [scale] (text and padding). */
    fun scaleButtons(scale: Float, vararg groups: android.view.View?) {
        if (scale == 1f) return
        fun walk(v: android.view.View) {
            if (v is android.widget.TextView && v.isClickable) {
                v.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, v.textSize * scale)
                v.setPadding((v.paddingLeft * scale).toInt(), (v.paddingTop * scale).toInt(),
                    (v.paddingRight * scale).toInt(), (v.paddingBottom * scale).toInt())
                v.layoutParams?.let { lp -> if (lp.height > 0) { lp.height = (lp.height * scale).toInt(); v.layoutParams = lp } }
            } else if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        groups.filterNotNull().forEach { walk(it) }
    }

    /** Applies the chosen look (classic or liquid glass). Call before setContentView. */
    fun applyTheme(a: android.app.Activity, player: Boolean = false) {
        if (dev.litetv.data.Store.theme != 1) return
        a.setTheme(if (player) dev.litetv.R.style.Theme_LiteTV_Player_Glass else dev.litetv.R.style.Theme_LiteTV_Glass)
        if (!player) a.window.setBackgroundDrawableResource(dev.litetv.R.drawable.glass_window)
    }

    /** A drawable from the current theme (e.g. R.attr.ltPageBg). */
    fun themed(c: android.content.Context, attr: Int): android.graphics.drawable.Drawable? {
        val tv = android.util.TypedValue()
        if (!c.theme.resolveAttribute(attr, tv, true)) return null
        return if (tv.resourceId != 0) androidx.core.content.ContextCompat.getDrawable(c, tv.resourceId)
        else android.graphics.drawable.ColorDrawable(tv.data)
    }
}
