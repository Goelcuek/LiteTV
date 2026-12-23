package dev.litetv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import dev.litetv.R
import dev.litetv.data.Card
import dev.litetv.data.Fmt
import dev.litetv.data.Repo
import dev.litetv.data.Store
import dev.litetv.data.pick
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class ChannelActivity : ComponentActivity() {

    private lateinit var list: RecyclerView
    private lateinit var loading: ProgressBar
    private lateinit var name: TextView
    private lateinit var subs: TextView
    private lateinit var avatar: ImageView
    private lateinit var subscribe: Button
    private lateinit var tabsBox: LinearLayout
    private val adapter = CardAdapter({ Nav.open(this, it) }, { Nav.menu(this, it) })

    private lateinit var feed: Repo.ChannelFeed
    private lateinit var channel: Card
    private var loadingMore = false
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Device.setUpBrowse(this)
        setContentView(R.layout.activity_channel)
        list = findViewById(R.id.list)
        loading = findViewById(R.id.loading)
        name = findViewById(R.id.name)
        subs = findViewById(R.id.subs)
        avatar = findViewById(R.id.avatar)
        subscribe = findViewById(R.id.subscribe)
        tabsBox = findViewById(R.id.tabs)

        GlassUi.page(this, findViewById(R.id.page), findViewById(R.id.header), list, listOf(findViewById(R.id.back)))
        avatar.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, o: android.graphics.Outline) = o.setOval(0, 0, v.width, v.height)
        }
        avatar.clipToOutline = true
        if (Device.isNarrow(this)) {
            avatar.layoutParams = avatar.layoutParams.apply { width = (44 * resources.displayMetrics.density).toInt(); height = width }
            name.textSize = 18f
        }

        val url = intent.getStringExtra(EXTRA_URL) ?: run { finish(); return }
        val title = intent.getStringExtra(EXTRA_NAME) ?: ""
        channel = Card(Card.CHANNEL, url, title, subtitle = "Channel", channelUrl = url, channelName = title)
        name.text = title
        updateSubscribeButton()
        subscribe.setOnClickListener {
            Store.setSubscribed(channel, !Store.isSubscribed(channel.url))
            updateSubscribeButton()
        }

        list.layoutManager = GridKeepFocusLayoutManager(this, Device.gridSpan(this, 40))
        list.itemAnimator = null
        list.adapter = adapter
        list.onNearEnd { loadMore() }

        feed = Repo.ChannelFeed(url)
        loadFirst(initial = true)
    }

    private fun loadFirst(initial: Boolean) {
        job?.cancel()
        adapter.submit(emptyList())
        loading.visibility = View.VISIBLE
        job = lifecycleScope.launch {
            val r = runCatching { feed.load() }
            loading.visibility = View.GONE
            r.onSuccess { items ->
                if (initial) {
                    applyHeader()
                    buildTabs()
                }
                adapter.submit(items)
                if (initial) list.post { list.getChildAt(0)?.requestFocus() }
            }.onFailure { subs.text = "Couldn't load channel: ${it.message}" }
        }
    }

    private fun applyHeader() {
        val h = feed.header ?: return
        name.text = h.name
        if (h.subscriberCount >= 0) subs.text = Fmt.count(h.subscriberCount) + " subscribers"
        val avatarUrl = h.avatars.pick(88)
        avatar.load(avatarUrl)
        findViewById<AmbientView>(R.id.ambient).show(avatarUrl)
        channel = channel.copy(
            title = h.name ?: channel.title, channelName = h.name, thumb = avatarUrl,
            subtitle = subs.text.toString().ifEmpty { "Channel" }
        )
        // Keep the stored subscription's name/avatar fresh.
        if (Store.isSubscribed(channel.url)) Store.setSubscribed(channel, true)
    }

    private fun buildTabs() {
        tabsBox.removeAllViews()
        if (feed.tabs.size < 2) return
        val inf = LayoutInflater.from(this)
        for ((filter, label) in feed.tabs) {
            val t = inf.inflate(R.layout.item_chip, tabsBox, false) as TextView
            t.text = label
            t.isActivated = filter == feed.selected
            t.setOnClickListener {
                if (filter == feed.selected) return@setOnClickListener
                feed.select(filter)
                for (i in 0 until tabsBox.childCount) tabsBox.getChildAt(i).isActivated = tabsBox.getChildAt(i) === t
                loadFirst(initial = false)
            }
            tabsBox.addView(t)
        }
    }

    private fun updateSubscribeButton() {
        subscribe.text = if (Store.isSubscribed(channel.url)) "Subscribed ✓" else "Subscribe"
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
            Intent(ctx, ChannelActivity::class.java).putExtra(EXTRA_URL, url).putExtra(EXTRA_NAME, name)
    }
}
