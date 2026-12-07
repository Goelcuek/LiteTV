package dev.litetv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.litetv.R
import dev.litetv.data.Card
import dev.litetv.data.Repo
import dev.litetv.player.PlayerActivity
import kotlinx.coroutines.launch

/** A playlist: header, "Play all", and a grid. Selecting a video plays the playlist from there. */
class PlaylistActivity : ComponentActivity() {

    private lateinit var list: RecyclerView
    private lateinit var loading: ProgressBar
    private lateinit var name: TextView
    private lateinit var info: TextView
    private val adapter = CardAdapter({ playFrom(it) }, { Nav.menu(this, it) })

    private lateinit var feed: Repo.PlaylistFeed
    private var loadingMore = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_playlist)
        list = findViewById(R.id.list)
        loading = findViewById(R.id.loading)
        name = findViewById(R.id.name)
        info = findViewById(R.id.info)

        val url = intent.getStringExtra(EXTRA_URL) ?: run { finish(); return }
        name.text = intent.getStringExtra(EXTRA_NAME) ?: ""

        findViewById<View>(R.id.play_all).setOnClickListener {
            adapter.items.firstOrNull()?.let { playFrom(it) }
        }

        list.layoutManager = GridLayoutManager(this, 4)
        list.itemAnimator = null
        list.adapter = adapter
        list.onNearEnd { loadMore() }

        feed = Repo.PlaylistFeed(url)
        loading.visibility = View.VISIBLE
        lifecycleScope.launch {
            val r = runCatching { feed.load() }
            loading.visibility = View.GONE
            r.onSuccess { items ->
                feed.header?.let { h ->
                    name.text = h.name
                    info.text = listOfNotNull(
                        h.uploaderName?.takeIf { it.isNotBlank() },
                        h.streamCount.takeIf { it >= 0 }?.let { "$it videos" },
                    ).joinToString(" • ")
                }
                adapter.submit(items)
                findViewById<View>(R.id.play_all).requestFocus()
            }.onFailure { info.text = "Couldn't load playlist: ${it.message}" }
        }
    }

    private fun playFrom(c: Card) {
        val videos = adapter.items.filter { it.type == Card.VIDEO }
        val index = videos.indexOfFirst { it.url == c.url }.coerceAtLeast(0)
        startActivity(PlayerActivity.queueIntent(this, videos.map { it.url }, index))
    }

    private fun loadMore() {
        if (loadingMore || !feed.hasMore) return
        loadingMore = true
        lifecycleScope.launch {
            runCatching { feed.load() }.onSuccess { adapter.append(it) }
            loadingMore = false
        }
    }

    companion object {
        private const val EXTRA_URL = "url"
        private const val EXTRA_NAME = "name"

        fun intent(ctx: Context, url: String, name: String?) =
            Intent(ctx, PlaylistActivity::class.java).putExtra(EXTRA_URL, url).putExtra(EXTRA_NAME, name)
    }
}
