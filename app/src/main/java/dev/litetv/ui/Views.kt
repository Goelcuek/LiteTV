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
    fun setUpBrowse(a: android.app.Activity) {
        if (isPhone(a)) a.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
        if (!isTv(a)) {
            // Phones and tablets keep the status bar (clock, battery) while browsing.
            @Suppress("DEPRECATION")
            a.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
            @Suppress("DEPRECATION")
            a.window.statusBarColor = 0xFF0F0F0F.toInt()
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
    fun keepClearOfSystemBars(a: android.app.Activity) {
        val content = a.findViewById<android.view.View>(android.R.id.content) ?: return
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val t = androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            val bars = insets.getInsets(t)
            val ime = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(content)
    }

    /** Grid columns for the space available ([usedDp] = menu and padding beside the grid). */
    fun gridSpan(c: android.content.Context, usedDp: Int = 80): Int {
        if (isTv(c)) return 4
        return ((c.resources.configuration.screenWidthDp - usedDp) / 190).coerceIn(1, 6)
    }
}
