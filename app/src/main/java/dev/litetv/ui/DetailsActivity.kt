package dev.litetv.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import dev.litetv.R
import dev.litetv.data.Fmt
import dev.litetv.data.Repo
import dev.litetv.data.Repo.kidsSafe
import dev.litetv.data.Repo.visible
import dev.litetv.net.DeArrow
import dev.litetv.net.Dislikes
import dev.litetv.data.Store
import dev.litetv.data.Video
import dev.litetv.player.PlayerActivity
import kotlinx.coroutines.launch

/** Video page: big thumbnail, metadata, description, actions and related videos. */
class DetailsActivity : ComponentActivity() {

    private lateinit var url: String
    private var video: Video? = null

    private lateinit var thumb: ImageView
    private lateinit var title: TextView
    private lateinit var channel: TextView
    private lateinit var stats: TextView
    private lateinit var description: TextView
    private lateinit var play: TextView
    private lateinit var startOver: View
    private lateinit var later: TextView
    private lateinit var loading: ProgressBar
    private lateinit var relatedLabel: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Device.setUpBrowse(this)
        setContentView(R.layout.activity_details)
        url = intent.getStringExtra(EXTRA_URL) ?: run { finish(); return }

        thumb = findViewById(R.id.thumb)
        title = findViewById(R.id.title)
        channel = findViewById(R.id.channel)
        stats = findViewById(R.id.stats)
        description = findViewById(R.id.description)
        play = findViewById(R.id.play)
        startOver = findViewById(R.id.start_over)
        later = findViewById(R.id.later)
        loading = findViewById(R.id.loading)
        relatedLabel = findViewById(R.id.related_label)

        title.text = intent.getStringExtra(EXTRA_TITLE) ?: ""
        if (GlassUi.on) findViewById<View>(R.id.thumb_frame).apply {
            val r = 18 * resources.displayMetrics.density
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, r)
            }
            clipToOutline = true
        }

        if (Device.isNarrow(this)) {
            // Phone held upright: picture on top, text below.
            val frame = thumb.parent as android.view.View
            val row = frame.parent as android.widget.LinearLayout
            row.orientation = android.widget.LinearLayout.VERTICAL
            val w = resources.displayMetrics.widthPixels - 2 * resources.getDimensionPixelSize(R.dimen.page_pad)
            frame.layoutParams = frame.layoutParams.apply { width = w; height = w * 9 / 16 }
            (row.getChildAt(1).layoutParams as android.widget.LinearLayout.LayoutParams).apply {
                weight = 0f
                marginStart = 0
                topMargin = (16 * resources.displayMetrics.density).toInt()
                width = android.view.ViewGroup.LayoutParams.MATCH_PARENT
            }
        }
        val relatedList = findViewById<RecyclerView>(R.id.related)
        val cardWidth = (200 * resources.displayMetrics.density).toInt()
        relatedList.layoutManager = RowLayoutManager(this)
        relatedList.adapter = CardAdapter({ Nav.open(this, it) }, { Nav.menu(this, it) }, fixedWidthPx = cardWidth)
            .also { relatedAdapter = it }
        relatedList.itemAnimator = null

        play.setOnClickListener { startActivity(PlayerActivity.intent(this, url, title.text.toString())) }
        startOver.setOnClickListener {
            startActivity(PlayerActivity.intent(this, url, title.text.toString(), fromStart = true))
        }
        later.setOnClickListener {
            val v = video ?: return@setOnClickListener
            Store.setLater(v.toCard(), !Store.isLater(url))
            updateLater()
        }
        findViewById<View>(R.id.add_playlist).setOnClickListener {
            val v = video ?: return@setOnClickListener
            Nav.addToPlaylist(this, v.toCard())
        }
        findViewById<View>(R.id.comments).apply {
            visibility = if (Store.kids) View.GONE else View.VISIBLE
            setOnClickListener { CommentsDialog.show(this@DetailsActivity, url) }
        }
        findViewById<View>(R.id.go_channel).setOnClickListener {
            val v = video ?: return@setOnClickListener
            v.uploaderUrl?.let { startActivity(ChannelActivity.intent(this, it, v.uploader)) }
        }
        description.setOnClickListener {
            val v = video ?: return@setOnClickListener
            dev.litetv.ui.GlassAlert.Builder(this).setTitle(v.title).setMessage(v.description).setPositiveButton("Close", null).show()
        }

        play.requestFocus()
        load()
    }

    private var relatedAdapter: CardAdapter? = null

    override fun onResume() {
        super.onResume()
        updateResume()
        updateLater()
    }

    private fun updateResume() {
        val pos = Store.resumePosition(url)
        play.text = if (pos > 15_000) "Resume (${Fmt.duration(pos / 1000)})" else "Play"
        startOver.visibility = if (pos > 15_000) View.VISIBLE else View.GONE
    }

    private fun updateLater() {
        later.text = if (Store.isLater(url)) "Saved ✓" else "Watch later"
    }

    private fun load() {
        loading.visibility = View.VISIBLE
        lifecycleScope.launch {
            val r = runCatching { Repo.video(url) }
            loading.visibility = View.GONE
            r.onSuccess { v ->
                video = v
                Store.addRelated(v.title, v.related)
                title.text = v.title
                thumb.load(v.bigThumb ?: v.thumb)
                findViewById<AmbientView>(R.id.ambient).show(v.thumb ?: v.bigThumb)
                channel.text = listOfNotNull(
                    v.uploader.ifBlank { null },
                    v.uploaderSubs.takeIf { it >= 0 }?.let { Fmt.count(it) + " subscribers" },
                ).joinToString(" • ")
                stats.text = listOfNotNull(
                    v.views.takeIf { it >= 0 }?.let { Fmt.views(it, v.live) },
                    v.date,
                    v.likes.takeIf { it >= 0 }?.let { Fmt.count(it) + " likes" },
                    Fmt.duration(v.duration).ifEmpty { null },
                    if (v.fallback != null) "plays in 360p (YouTube limit)" else null,
                ).joinToString(" • ")
                description.text = v.description
                val rel = v.related.visible().kidsSafe()
                showRelated(rel)
                if (rel.isEmpty() && !v.live) launch {
                    // YouTube sent no related videos: show similar ones instead.
                    showRelated(runCatching { Repo.similarTo(v.url, v.title, v.uploader) }.getOrDefault(emptyList()))
                }
                if (!v.live) launch {
                    val votes = Dislikes.get(v.id) ?: return@launch
                    stats.text = listOfNotNull(
                        stats.text.toString().ifEmpty { null },
                        "👎 " + Fmt.count(votes.dislikes),
                    ).joinToString(" • ")
                }
                if (Store.deArrow) launch { DeArrow.get(v.id)?.title?.let { title.text = it } }
            }.onFailure {
                stats.text = Repo.friendlyError(it)
            }
        }
    }

    private fun showRelated(rel: List<dev.litetv.data.Card>) {
        relatedAdapter?.submit(rel)
        relatedLabel.visibility = if (rel.isEmpty()) View.GONE else View.VISIBLE
    }

    companion object {
        private const val EXTRA_URL = "url"
        private const val EXTRA_TITLE = "title"

        fun intent(ctx: Context, url: String, title: String?) =
            Intent(ctx, DetailsActivity::class.java).putExtra(EXTRA_URL, url).putExtra(EXTRA_TITLE, title)
    }
}
