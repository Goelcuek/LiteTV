package dev.litetv.ui

import android.app.AlertDialog
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.litetv.R
import dev.litetv.data.Fmt
import dev.litetv.data.Repo
import kotlinx.coroutines.launch
import org.schabi.newpipe.extractor.Page

/** A scrollable list of a video's comments; each comment is focusable so the D-pad scrolls. */
object CommentsDialog {
    fun show(a: ComponentActivity, url: String) {
        val d = a.resources.displayMetrics.density
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), (8 * d).toInt())
        }
        val scroll = ScrollView(a).apply { addView(box) }
        val dialog = dev.litetv.ui.GlassAlert.Builder(a).setTitle("Comments").setView(scroll)
            .setPositiveButton("Close", null).show()
        // Large enough to read from the sofa: most of the screen.
        val dm = a.resources.displayMetrics
        dialog.window?.setLayout((dm.widthPixels * 0.72f).toInt(), (dm.heightPixels * 0.86f).toInt())
        fill(a, url, box, setTitle = { dialog.setTitle(it) }, alive = { dialog.isShowing })
    }

    /**
     * Loads a video's comments into [box] page by page (a "Load more" button at the end).
     * [alive] says whether the screen showing them is still open; [textSize] is in sp.
     */
    fun fill(
        a: ComponentActivity, url: String, box: LinearLayout,
        setTitle: (String) -> Unit, alive: () -> Boolean,
        textSize: Float = 18f, focusFirst: Boolean = true,
    ) {
        val d = a.resources.displayMetrics.density
        box.removeAllViews()
        val status = TextView(a).apply {
            text = "Loading comments…"
            setTextColor(ContextCompat.getColor(a, R.color.text_dim))
            this.textSize = 16f
            setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt())
        }
        box.addView(status)
        val more = LayoutInflater.from(a).inflate(R.layout.item_chip, box, false) as TextView
        more.text = "Load more"
        val comments = Repo.Comments(url)
        var busy = false

        fun loadPage(first: Boolean) {
            if (busy) return
            busy = true
            a.lifecycleScope.launch {
                val r = runCatching { comments.load() }
                busy = false
                if (!alive()) return@launch
                r.onFailure {
                    status.text = "Couldn't load comments: ${it.message}"
                    status.visibility = View.VISIBLE
                }.onSuccess { list ->
                    if (comments.disabled) { status.text = "Comments are turned off for this video."; return@onSuccess }
                    if (list.isEmpty() && box.childCount <= 1) { status.text = "No comments yet."; return@onSuccess }
                    status.visibility = View.GONE
                    if (comments.total > 0) setTitle("Comments (${Fmt.count(comments.total.toLong())})")
                    box.removeView(more)
                    val firstNew = box.childCount
                    for (c in list) box.addView(thread(a, c, textSize, comments::replies))
                    if (comments.hasMore) box.addView(more)
                    if (!first) box.getChildAt(firstNew)?.requestFocus()
                    else if (focusFirst) box.getChildAt(1)?.requestFocus()
                }
            }
        }
        more.setOnClickListener { loadPage(false) }
        loadPage(true)
    }

    /**
     * A comment with its replies folded away. Clicking the comment (or "N replies" under it)
     * opens them; clicking again closes them. [load] fetches one page of replies.
     */
    internal fun thread(
        a: ComponentActivity, c: Repo.Comment, size: Float,
        load: suspend (Page) -> Pair<List<Repo.Comment>, Page?>,
    ): View {
        val top = row(a, c, size)
        val firstPage = c.repliesPage ?: return top
        val d = a.resources.displayMetrics.density
        val wrap = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val replies = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPaddingRelative((22 * d).toInt(), 0, 0, (6 * d).toInt())
        }
        fun link(label: String) = TextView(a).apply {
            text = label
            textSize = size - 2
            setTypeface(null, Typeface.BOLD)
            setTextColor(0xFF6CB4FF.toInt())
            setPadding((10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt(), (10 * d).toInt())
        }
        val count = when {
            c.replies == 1 -> "1 reply"
            c.replies > 1 -> "${Fmt.count(c.replies.toLong())} replies"
            else -> "Replies"
        }
        val toggle = link("▸  $count")
        var next: Page? = firstPage
        var busy = false

        fun loadMore() {
            val page = next ?: return
            if (busy) return
            busy = true
            val hadFocus = replies.focusedChild != null
            // The last line is "Show more" (or an error to retry): it says so while loading.
            (replies.findViewWithTag<View>("more"))?.let { replies.removeView(it) }
            val status = link("Loading replies…").apply { tag = "more"; isFocusable = true }
            replies.addView(status)
            if (hadFocus) status.requestFocus()
            a.lifecycleScope.launch {
                val r = runCatching { load(page) }
                busy = false
                val focused = status.isFocused
                r.onSuccess { (list, after) ->
                    next = after
                    val at = replies.childCount - 1
                    list.forEach { replies.addView(row(a, it, size - 1), replies.childCount - 1) }
                    if (focused) replies.getChildAt(if (list.isEmpty()) 0 else at)?.requestFocus()
                    if (after == null) replies.removeView(status) else status.text = "Show more replies"
                }.onFailure { status.text = "Couldn't load replies. Tap to try again." }
                status.background = Device.themed(a, R.attr.ltNavBg)
                status.setOnClickListener { loadMore() }
            }
        }

        val flip = View.OnClickListener {
            val open = replies.visibility != View.VISIBLE
            replies.visibility = if (open) View.VISIBLE else View.GONE
            toggle.text = if (open) "▾  Hide replies" else "▸  $count"
            if (open && replies.childCount == 0) loadMore()
        }
        top.setOnClickListener(flip)
        toggle.setOnClickListener(flip)
        wrap.addView(top)
        wrap.addView(toggle)
        wrap.addView(replies)
        return wrap
    }

    private fun row(a: ComponentActivity, c: Repo.Comment, size: Float): TextView {
        val d = a.resources.displayMetrics.density
        val sb = SpannableStringBuilder()
        val head = buildString {
            if (c.pinned) append("📌 ")
            append(c.author.ifBlank { "Someone" })
        }
        sb.append(head)
        sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val meta = listOfNotNull(
            c.date,
            c.likes.takeIf { it > 0 }?.let { "👍 " + Fmt.count(it.toLong()) },
            if (c.hearted) "❤ by creator" else null,
        ).joinToString(" • ")
        if (meta.isNotEmpty()) {
            val start = sb.length
            sb.append("   ").append(meta)
            sb.setSpan(ForegroundColorSpan(ContextCompat.getColor(a, R.color.text_dim)), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        sb.append("\n").append(c.text)
        return TextView(a).apply {
            text = sb
            textSize = size
            setTextColor(ContextCompat.getColor(a, R.color.text))
            setLineSpacing(0f, 1.1f)
            isFocusable = true
            background = Device.themed(a, R.attr.ltNavBg)
            setPadding((10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt())
        }
    }
}
