package dev.litetv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageView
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
import kotlinx.coroutines.launch

class ChannelActivity : ComponentActivity() {

    private lateinit var list: RecyclerView
    private lateinit var loading: ProgressBar
    private lateinit var name: TextView
    private lateinit var subs: TextView
    private lateinit var avatar: ImageView
    private lateinit var subscribe: Button
    private val adapter = CardAdapter({ Nav.open(this, it) })

    private lateinit var feed: Repo.ChannelFeed
    private lateinit var channel: Card
    private var loadingMore = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_channel)
        list = findViewById(R.id.list)
        loading = findViewById(R.id.loading)
        name = findViewById(R.id.name)
        subs = findViewById(R.id.subs)
        avatar = findViewById(R.id.avatar)
        subscribe = findViewById(R.id.subscribe)

        val url = intent.getStringExtra(EXTRA_URL) ?: run { finish(); return }
        val title = intent.getStringExtra(EXTRA_NAME) ?: ""
        channel = Card(Card.CHANNEL, url, title, channelUrl = url, channelName = title)
        name.text = title
        updateSubscribeButton()
        subscribe.setOnClickListener {
            Store.setSubscribed(channel, !Store.isSubscribed(channel.url))
            updateSubscribeButton()
        }

        list.layoutManager = GridLayoutManager(this, 4)
        list.itemAnimator = null
        list.adapter = adapter
        list.onNearEnd { loadMore() }

        feed = Repo.ChannelFeed(url)
        loading.visibility = View.VISIBLE
        lifecycleScope.launch {
            val r = runCatching { feed.load() }
            loading.visibility = View.GONE
            r.onSuccess { items ->
                feed.header?.let { h ->
                    name.text = h.name
                    if (h.subscriberCount >= 0) subs.text = Fmt.count(h.subscriberCount) + " subscribers"
                    val avatarUrl = h.avatars.pick(88)
                    avatar.load(avatarUrl)
                    channel = channel.copy(title = h.name ?: title, channelName = h.name, thumb = avatarUrl,
                        subtitle = subs.text.toString())
                    // Keep the stored subscription's name/avatar fresh.
                    if (Store.isSubscribed(channel.url)) Store.setSubscribed(channel, true)
                }
                adapter.submit(items)
                list.post { list.getChildAt(0)?.requestFocus() }
            }.onFailure { subs.text = "Couldn't load channel: ${it.message}" }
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
