package dev.litetv.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.content.DialogInterface
import android.graphics.Typeface
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import dev.litetv.R
import dev.litetv.data.Store

/**
 * Menus and dialogs as real liquid glass (phones, Android 12+, Liquid glass theme).
 *
 * A drop-in for [AlertDialog.Builder]: everything the app sets (title, message, items, single choice,
 * custom view, buttons, listeners) is recorded, and [show] draws the dialog as a glass panel inside the
 * activity's own window, so the glass can bend, split (chromatic aberration) and blur what's actually
 * behind it, including the playing video. Anywhere real glass isn't possible (TV, older Android,
 * Classic theme) it is a normal, theme-styled AlertDialog.
 */
class GlassAlert private constructor(ctx: Context, private val b: Builder) : AlertDialog(ctx) {

    class Builder(private val ctx: Context) : AlertDialog.Builder(ctx) {
        internal var title: CharSequence? = null
        internal var message: CharSequence? = null
        internal var items: Array<out CharSequence>? = null
        internal var itemsListener: DialogInterface.OnClickListener? = null
        internal var checked = -1
        internal var single = false
        internal var view: View? = null
        internal var viewRes = 0
        internal val buttons = arrayOfNulls<Pair<CharSequence, DialogInterface.OnClickListener?>>(3) // pos, neg, neutral
        internal var dismissListener: DialogInterface.OnDismissListener? = null
        internal var cancelListener: DialogInterface.OnCancelListener? = null
        internal var keyListener: DialogInterface.OnKeyListener? = null
        internal var cancelable = true

        private fun s(id: Int) = ctx.getString(id)

        override fun setTitle(t: CharSequence?) = apply { title = t; super.setTitle(t) }
        override fun setTitle(id: Int) = apply { title = s(id); super.setTitle(id) }
        override fun setMessage(m: CharSequence?) = apply { message = m; super.setMessage(m) }
        override fun setMessage(id: Int) = apply { message = s(id); super.setMessage(id) }
        override fun setItems(i: Array<out CharSequence>?, l: DialogInterface.OnClickListener?) =
            apply { items = i; itemsListener = l; single = false; super.setItems(i, l) }
        override fun setSingleChoiceItems(i: Array<out CharSequence>?, c: Int, l: DialogInterface.OnClickListener?) =
            apply { items = i; checked = c; itemsListener = l; single = true; super.setSingleChoiceItems(i, c, l) }
        override fun setView(v: View?) = apply { view = v; super.setView(v) }
        override fun setView(id: Int) = apply { viewRes = id; super.setView(id) }
        override fun setPositiveButton(t: CharSequence?, l: DialogInterface.OnClickListener?) =
            apply { buttons[0] = t?.let { it to l }; super.setPositiveButton(t, l) }
        override fun setPositiveButton(id: Int, l: DialogInterface.OnClickListener?) = setPositiveButton(s(id), l)
        override fun setNegativeButton(t: CharSequence?, l: DialogInterface.OnClickListener?) =
            apply { buttons[1] = t?.let { it to l }; super.setNegativeButton(t, l) }
        override fun setNegativeButton(id: Int, l: DialogInterface.OnClickListener?) = setNegativeButton(s(id), l)
        override fun setNeutralButton(t: CharSequence?, l: DialogInterface.OnClickListener?) =
            apply { buttons[2] = t?.let { it to l }; super.setNeutralButton(t, l) }
        override fun setNeutralButton(id: Int, l: DialogInterface.OnClickListener?) = setNeutralButton(s(id), l)
        override fun setOnDismissListener(l: DialogInterface.OnDismissListener?) = apply { dismissListener = l; super.setOnDismissListener(l) }
        override fun setOnCancelListener(l: DialogInterface.OnCancelListener?) = apply { cancelListener = l; super.setOnCancelListener(l) }
        override fun setOnKeyListener(l: DialogInterface.OnKeyListener?) = apply { keyListener = l; super.setOnKeyListener(l) }
        override fun setCancelable(c: Boolean) = apply { cancelable = c; super.setCancelable(c) }

        override fun create(): AlertDialog {
            val a = activityOf(ctx)
            return if (a != null && canGlass(a)) GlassAlert(ctx, this) else super.create()
        }

        override fun show(): AlertDialog = create().also { it.show() }
    }

    private var overlay: FrameLayout? = null
    private var blocked: View? = null
    private var blockedMode = 0

    override fun isShowing() = overlay != null

    override fun show() {
        val a = activityOf(context) ?: return
        val content = a.findViewById<ViewGroup>(android.R.id.content) ?: return
        val behind = content.getChildAt(0) ?: return
        val d = a.resources.displayMetrics.density
        fun dp(v: Float) = (v * d).toInt()

        // ---- the panel
        val panel = GlassFrameLayout(a).apply {
            glass.apply {
                source = behind
                radiusPx = 30 * d
                tint = 0x2E0C0C10        // mostly clear: what's behind stays visible
                blurDp = 10f            // gentle frost, keeps shapes readable through it
                lensDp = 26f            // thick glass: strong bend at the rim
                dispersion = 0.55f      // colour fringing where the glass bends
                pageColor = 0xFF000000.toInt()
                on = true
            }
            isClickable = true // taps on the panel don't fall through to the scrim
        }
        val col = MaxHeightLinearLayout(a, (a.resources.displayMetrics.heightPixels * 0.78f).toInt()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(22f), 0, dp(10f))
        }
        panel.addView(col, FrameLayout.LayoutParams(-1, -2))

        b.title?.let { t ->
            col.addView(text(a, t, 21f, true).apply { setPadding(dp(24f), 0, dp(24f), dp(10f)) })
        }

        val body = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        b.message?.let { m ->
            body.addView(text(a, m, 15.5f, false).apply {
                alpha = 0.85f
                setLineSpacing(0f, 1.15f)
                setPadding(dp(24f), dp(2f), dp(24f), dp(12f))
            })
        }
        b.items?.forEachIndexed { i, label ->
            body.addView(row(a, label, b.single && i == b.checked).apply {
                setOnClickListener {
                    b.itemsListener?.onClick(this@GlassAlert, i)
                    if (!b.single) dismiss()
                }
            })
        }
        if (body.childCount > 0) {
            val scroll = ScrollView(a).apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER }
            scroll.addView(body)
            col.addView(scroll, LinearLayout.LayoutParams(-1, -2, 1f))
        }
        val custom = b.view ?: b.viewRes.takeIf { it != 0 }?.let { LayoutInflater.from(a).inflate(it, col, false) }
        if (custom != null) {
            (custom.parent as? ViewGroup)?.removeView(custom)
            col.addView(custom, LinearLayout.LayoutParams(-1, -2, 1f))
        }

        if (b.buttons.any { it != null }) {
            val bar = LinearLayout(a).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(dp(14f), dp(8f), dp(14f), dp(4f))
            }
            b.buttons[2]?.let { (t, l) -> bar.addView(button(a, t, false) { l?.onClick(this, BUTTON_NEUTRAL); dismiss() }) }
            bar.addView(View(a), LinearLayout.LayoutParams(0, 1, 1f))
            b.buttons[1]?.let { (t, l) -> bar.addView(button(a, t, false) { l?.onClick(this, BUTTON_NEGATIVE); dismiss() }) }
            b.buttons[0]?.let { (t, l) -> bar.addView(button(a, t, true) { l?.onClick(this, BUTTON_POSITIVE); dismiss() }) }
            col.addView(bar)
        }

        // ---- the overlay: a soft scrim; tapping it closes like a normal dialog
        val ov = object : FrameLayout(a) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (b.keyListener?.onKey(this@GlassAlert, event.keyCode, event) == true) return true
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP && b.cancelable) cancel()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(0x40000000)
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { if (b.cancelable) cancel() }
        }
        val w = minOf(a.resources.displayMetrics.widthPixels - dp(40f), dp(440f))
        ov.addView(panel, FrameLayout.LayoutParams(w, -2, Gravity.CENTER))
        content.addView(ov, FrameLayout.LayoutParams(-1, -1))
        overlay = ov
        showing += a

        // Keep focus (remote, keyboard) inside the dialog.
        blocked = behind
        blockedMode = (behind as? ViewGroup)?.descendantFocusability ?: 0
        (behind as? ViewGroup)?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        ov.requestFocus()

        // Liquid entrance: the glass swells in with a little overshoot.
        ov.alpha = 0f
        ov.animate().alpha(1f).setDuration(160).start()
        panel.scaleX = 0.88f; panel.scaleY = 0.88f
        panel.animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(OvershootInterpolator(1.6f)).start()
    }

    override fun cancel() {
        if (overlay == null) return super.cancel()
        b.cancelListener?.onCancel(this)
        dismiss()
    }

    override fun dismiss() {
        val ov = overlay ?: return super.dismiss()
        overlay = null
        activityOf(context)?.let { showing -= it }
        (blocked as? ViewGroup)?.descendantFocusability = blockedMode
        blocked = null
        ov.animate().alpha(0f).setDuration(130).withEndAction { (ov.parent as? ViewGroup)?.removeView(ov) }.start()
        (ov.getChildAt(0))?.animate()?.scaleX(0.94f)?.scaleY(0.94f)?.setDuration(130)?.start()
        b.dismissListener?.onDismiss(this)
    }

    private fun text(c: Context, t: CharSequence, sp: Float, bold: Boolean) = TextView(c).apply {
        text = t
        textSize = sp
        setTextColor(0xFFFFFFFF.toInt())
        if (bold) setTypeface(typeface, Typeface.BOLD)
        // Keeps text crisp over bright parts of what's behind the glass.
        setShadowLayer(8f, 0f, 1f, 0x99000000.toInt())
    }

    private fun row(c: Context, label: CharSequence, checked: Boolean) = text(c, label, 16.5f, checked).apply {
        val d = c.resources.displayMetrics.density
        minHeight = (50 * d).toInt()
        gravity = Gravity.CENTER_VERTICAL
        setPadding((24 * d).toInt(), 0, (20 * d).toInt(), 0)
        background = ContextCompat.getDrawable(c, R.drawable.glass_menu_row)
        isFocusable = true
        isClickable = true
        if (checked) setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, ContextCompat.getDrawable(c, R.drawable.ic_check), null)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
            val m = (8 * d).toInt(); setMargins(m, 0, m, 0)
        }
    }

    private fun button(c: Context, t: CharSequence, primary: Boolean, click: () -> Unit) = text(c, t, 15.5f, primary).apply {
        val d = c.resources.displayMetrics.density
        gravity = Gravity.CENTER
        minHeight = (42 * d).toInt()
        setPadding((18 * d).toInt(), 0, (18 * d).toInt(), 0)
        background = ContextCompat.getDrawable(c, if (primary) R.drawable.glass_menu_primary else R.drawable.glass_menu_row)
        isFocusable = true
        isClickable = true
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = (6 * d).toInt() }
    }

    /** A vertical LinearLayout that never grows past [maxH]; long lists scroll inside it. */
    private class MaxHeightLinearLayout(c: Context, private val maxH: Int) : LinearLayout(c) {
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            val size = View.MeasureSpec.getSize(heightSpec)
            val cap = if (View.MeasureSpec.getMode(heightSpec) == View.MeasureSpec.UNSPECIFIED) maxH else minOf(size, maxH)
            super.onMeasure(widthSpec, View.MeasureSpec.makeMeasureSpec(cap, View.MeasureSpec.AT_MOST))
        }
    }

    companion object {
        private val showing = mutableSetOf<Activity>()

        /** True while a glass dialog is up in [a]: the activity's own key handling should stand aside. */
        fun isShowing(a: Activity) = a in showing

        fun canGlass(a: Activity) =
            Store.theme == 1 && GlassPainter.SUPPORTED && !Device.isTv(a)

        fun activityOf(c: Context): Activity? {
            var x: Context? = c
            while (x is ContextWrapper) {
                if (x is Activity) return x
                x = x.baseContext
            }
            return null
        }
    }
}
