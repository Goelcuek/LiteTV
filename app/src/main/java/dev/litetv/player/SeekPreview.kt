package dev.litetv.player

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import coil.imageLoader
import coil.request.ImageRequest
import coil.size.Size
import dev.litetv.data.Fmt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.schabi.newpipe.extractor.stream.Frameset

/**
 * Shows a small frame of the video above the progress bar while you skip, using YouTube's
 * storyboards (sprite sheets of tiny frames). Only one sheet is kept in memory.
 */
class SeekPreview(
    private val box: View,
    private val image: ImageView,
    private val time: TextView,
    private val chapter: TextView,
    private val scope: CoroutineScope,
) {
    private var set: Frameset? = null
    private var pageIndex = -1
    private var page: Bitmap? = null
    private var loadingIndex = -1
    private var job: Job? = null
    private var wantedPos = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable { box.visibility = View.GONE }

    fun setFrames(frames: List<Frameset>) {
        // Largest frames up to ~320 px wide: sharp enough, still small to download.
        set = frames.filter { it.frameWidth in 1..320 && it.urls.isNotEmpty() }.maxByOrNull { it.frameWidth }
            ?: frames.filter { it.urls.isNotEmpty() }.minByOrNull { it.frameWidth }
        pageIndex = -1
        page = null
        loadingIndex = -1
        job?.cancel()
        image.setImageDrawable(null)
    }

    /** Shows the preview for [posMs]; hides it again after [hideAfterMs] (0 = stay). */
    fun show(posMs: Long, durationMs: Long, timeBar: View?, chapterTitle: String?, hideAfterMs: Long = 1500) {
        wantedPos = posMs
        time.text = Fmt.duration(posMs / 1000).ifEmpty { "0:00" }
        chapter.text = chapterTitle ?: ""
        chapter.visibility = if (chapterTitle.isNullOrEmpty()) View.GONE else View.VISIBLE
        image.visibility = if (set != null) View.VISIBLE else View.GONE
        box.visibility = View.VISIBLE
        place(posMs, durationMs, timeBar)
        drawFrame(posMs)
        handler.removeCallbacks(hideRunnable)
        if (hideAfterMs > 0) handler.postDelayed(hideRunnable, hideAfterMs)
    }

    fun hide() {
        handler.removeCallbacks(hideRunnable)
        box.visibility = View.GONE
    }

    fun release() {
        hide()
        job?.cancel()
        image.setImageDrawable(null)
        page = null
    }

    /** Centres the box over the position on the progress bar. */
    private fun place(posMs: Long, durationMs: Long, timeBar: View?) {
        val parent = box.parent as? View ?: return
        box.post {
            val w = box.width.takeIf { it > 0 } ?: return@post
            val margin = (16 * box.resources.displayMetrics.density)
            var center = parent.width / 2f
            if (timeBar != null && timeBar.width > 0 && durationMs > 0) {
                val loc = IntArray(2); timeBar.getLocationInWindow(loc)
                val ploc = IntArray(2); parent.getLocationInWindow(ploc)
                val frac = (posMs.toFloat() / durationMs).coerceIn(0f, 1f)
                center = loc[0] - ploc[0] + frac * timeBar.width
            }
            box.translationX = (center - w / 2f).coerceIn(margin, parent.width - w - margin)
        }
    }

    private fun drawFrame(posMs: Long) {
        val fs = set ?: return
        val perPage = (fs.framesPerPageX * fs.framesPerPageY).coerceAtLeast(1)
        val frame = if (fs.durationPerFrame > 0) (posMs / fs.durationPerFrame).toInt() else 0
        val n = frame.coerceIn(0, (fs.totalCount - 1).coerceAtLeast(0))
        val idx = (n / perPage).coerceAtMost(fs.urls.size - 1)
        val rel = n % perPage
        val col = rel % fs.framesPerPageX
        val row = rel / fs.framesPerPageX
        val bmp = page
        if (idx == pageIndex && bmp != null) {
            crop(bmp, col * fs.frameWidth, row * fs.frameHeight, fs.frameWidth, fs.frameHeight)
            return
        }
        if (loadingIndex == idx) return
        loadingIndex = idx
        job?.cancel()
        job = scope.launch {
            val ctx = image.context
            val req = ImageRequest.Builder(ctx)
                .data(fs.urls[idx])
                .allowHardware(false)
                .size(Size.ORIGINAL)
                .build()
            val d = ctx.imageLoader.execute(req).drawable as? BitmapDrawable ?: return@launch
            page = d.bitmap
            pageIndex = idx
            loadingIndex = -1
            if (box.visibility == View.VISIBLE) drawFrame(wantedPos)
        }
    }

    private fun crop(bmp: Bitmap, x: Int, y: Int, w: Int, h: Int) {
        val cx = x.coerceIn(0, (bmp.width - 1).coerceAtLeast(0))
        val cy = y.coerceIn(0, (bmp.height - 1).coerceAtLeast(0))
        val cw = w.coerceAtMost(bmp.width - cx)
        val ch = h.coerceAtMost(bmp.height - cy)
        if (cw <= 0 || ch <= 0) return
        image.setImageBitmap(Bitmap.createBitmap(bmp, cx, cy, cw, ch))
    }
}
