package dev.litetv.player

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import coil.transform.CircleCropTransformation
import dev.litetv.R
import dev.litetv.data.Card
import dev.litetv.data.Fmt
import dev.litetv.data.Repo
import dev.litetv.data.Store
import dev.litetv.data.Video
import dev.litetv.data.WatchClock
import dev.litetv.ui.ChannelActivity
import dev.litetv.ui.CommentsDialog
import dev.litetv.ui.Device
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Phones: Shorts, one per screen; swipe up for the next. One player moves from page to page, and
 * the next Short is looked up while this one plays, so it starts quickly.
 */
class ShortsActivity : ComponentActivity() {
    private lateinit var list: RecyclerView
    private lateinit var playerView: PlayerView
    private val items = ArrayList<Card>()
    private val videos = HashMap<String, Video>()
    private val adapter = Pages()
    private var player: ExoPlayer? = null
    private var at = -1
    private var page: Page? = null
    private var job: Job? = null
    private var moreJob: Job? = null
    private var bottomInset = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        Device.applyTheme(this, player = true)
        Device.fastestRefresh(this)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = 0
        window.navigationBarColor = 0

        items += pending
        pending = emptyList()
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@ShortsActivity)
            adapter = this@ShortsActivity.adapter
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            setHasFixedSize(true)
        }
        root.addView(list, FrameLayout.LayoutParams(-1, -1))
        val d = resources.displayMetrics.density
        val back = ImageView(this).apply {
            setImageResource(R.drawable.ic_arrow_back)
            setBackgroundResource(R.drawable.glass_round_video)
            contentDescription = "Back"
            val p = (10 * d).toInt(); setPadding(p, p, p, p)
            setOnClickListener { finish() }
        }
        root.addView(back, FrameLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt(), Gravity.TOP or Gravity.START))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, i ->
            val bars = i.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            (back.layoutParams as FrameLayout.LayoutParams).setMargins((12 * d).toInt(), bars.top + (8 * d).toInt(), 0, 0)
            back.requestLayout()
            if (bars.bottom != bottomInset) { bottomInset = bars.bottom; page?.inset() }
            i
        }
        playerView = LayoutInflater.from(this).inflate(R.layout.shorts_player, root, false) as PlayerView

        val snap = PagerSnapHelper().also { it.attachToRecyclerView(list) }
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                if (state != RecyclerView.SCROLL_STATE_IDLE) return
                val v = snap.findSnapView(rv.layoutManager) ?: return
                open(rv.getChildAdapterPosition(v))
            }
        })
        if (items.size < 3) loadMore()
    }

    override fun onStart() {
        super.onStart()
        at = -1
        val first = (list.layoutManager as LinearLayoutManager).findFirstCompletelyVisibleItemPosition().coerceAtLeast(start)
        start = 0
        if (first > 0 && page == null) list.scrollToPosition(first)
        list.post { open(first) }
    }

    override fun onStop() {
        super.onStop()
        job?.cancel()
        leave()
        player?.let { WatchClock.stop(it); it.release() }
        player = null
        list.removeCallbacks(tick)
    }

    // ---------------------------------------------------------------- playing

    private fun makePlayer(): ExoPlayer = player ?: ExoPlayer.Builder(
        applicationContext, DefaultRenderersFactory(applicationContext).setEnableDecoderFallback(true),
    ).setLoadControl(
        DefaultLoadControl.Builder().setBufferDurationsMs(8_000, 20_000, 500, 1_500)
            .setTargetBufferBytes(16 * 1024 * 1024).build()
    ).setAudioAttributes(
        AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true
    ).setHandleAudioBecomingNoisy(true).build().also { p ->
        p.repeatMode = Player.REPEAT_MODE_ONE
        if (Store.highRefresh) p.videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() { page?.playing() }
            override fun onIsPlayingChanged(isPlaying: Boolean) { page?.refreshPaused() }
            override fun onPlaybackStateChanged(state: Int) {
                page?.loading?.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            }
            override fun onVideoSizeChanged(v: VideoSize) {
                // Upright videos fill the screen; wide ones keep their whole picture.
                playerView.resizeMode = if (v.height > v.width) AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                else AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            override fun onPlayerError(e: PlaybackException) { page?.failed("Couldn't play this one. Swipe up for the next.") }
        })
        playerView.player = p
        WatchClock.follow(p) { items.getOrNull(at)?.channelName }
        player = p
        list.removeCallbacks(tick)
        list.post(tick)
    }

    private fun leave() {
        page?.reset()
        (playerView.parent as? ViewGroup)?.removeView(playerView)
        page = null
        at = -1
    }

    private fun open(pos: Int) {
        if (pos !in items.indices || pos == at) return
        val h = list.findViewHolderForAdapterPosition(pos) as? Page
        if (h == null) { if (!isFinishing) list.post { if (at == -1 && player == null) open(pos) }; return }
        job?.cancel()
        leave()
        at = pos
        page = h
        val c = items[pos]
        val p = makePlayer()
        p.stop()
        p.clearMediaItems()
        h.box.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        h.loading.visibility = View.VISIBLE
        job = lifecycleScope.launch {
            try {
                val v = video(c.url)
                h.details(v)
                val height = if (Store.quality in 1..719) Store.quality else 720
                val src = withContext(Dispatchers.IO) { MediaBuilder.build(v, MediaBuilder.Options(height, Store.codec)) }
                p.setMediaSource(src)
                p.prepare()
                p.playWhenReady = true
                Store.setWatched(c.url, true)
                if (pos >= items.size - 4) loadMore()
                delay(600) // the one on screen gets the connection first
                items.getOrNull(pos + 1)?.let { runCatching { video(it.url) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                h.failed(Repo.friendlyError(e))
            }
        }
    }

    private suspend fun video(url: String): Video = videos[url] ?: Repo.video(url).also {
        if (videos.size > 8) videos.clear()
        videos[url] = it
    }

    private fun loadMore() {
        if (moreJob?.isActive == true) return
        moreJob = lifecycleScope.launch {
            val known = items.map { it.url }.toHashSet()
            val more = runCatching { Repo.shorts() }.getOrDefault(emptyList()).filter { it.url !in known }
            val from = items.size
            items += more
            adapter.notifyItemRangeInserted(from, more.size)
            if (at == -1) list.post { open(0) }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (p.duration > 0) page?.progress?.scaleX = (p.currentPosition.toFloat() / p.duration).coerceIn(0f, 1f)
            list.postDelayed(this, 100)
        }
    }

    // ---------------------------------------------------------------- comments

    private var sheet: View? = null

    /** Comments slide up over the lower part while the Short keeps playing. */
    private fun showComments(url: String) {
        closeComments()
        val root = list.parent as FrameLayout
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), dp(24) + bottomInset) }
        val head = TextView(this).apply {
            text = "Comments"; textSize = 18f; setTextColor(0xFFF1F1F1.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
        }
        val close = TextView(this).apply {
            text = "Close"; textSize = 15f; setTextColor(0xFFF1F1F1.toInt()); gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0); setOnClickListener { closeComments() }
        }
        val bar = LinearLayout(this).apply {
            setPadding(dp(16), dp(6), dp(4), dp(6))
            addView(head, LinearLayout.LayoutParams(0, dp(44), 1f))
            addView(close, LinearLayout.LayoutParams(-2, dp(44)))
        }
        val h = (root.height * 0.64f).toInt()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.sheet_black)
            isClickable = true
            addView(bar)
            addView(android.widget.ScrollView(this@ShortsActivity).apply { addView(box) }, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val s = FrameLayout(this).apply {
            setOnClickListener { closeComments() }
            addView(panel, FrameLayout.LayoutParams(-1, h, Gravity.BOTTOM))
        }
        root.addView(s, FrameLayout.LayoutParams(-1, -1))
        sheet = s
        panel.translationY = h.toFloat()
        panel.animate().translationY(0f).setDuration(240).setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
        CommentsDialog.fill(this, url, box, setTitle = { head.text = it }, alive = { sheet === s })
    }

    private fun closeComments(): Boolean {
        val s = sheet as? FrameLayout ?: return false
        sheet = null
        val panel = s.getChildAt(0)
        panel.animate().translationY(panel.height.toFloat()).setDuration(180)
            .withEndAction { (s.parent as? ViewGroup)?.removeView(s) }.start()
        return true
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (closeComments()) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ---------------------------------------------------------------- pages

    private inner class Pages : RecyclerView.Adapter<Page>() {
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Page(LayoutInflater.from(parent.context).inflate(R.layout.item_short, parent, false))
        override fun onBindViewHolder(h: Page, position: Int) = h.bind(items[position])
        override fun onViewRecycled(h: Page) { h.thumb.dispose(); h.thumb.setImageDrawable(null) }
    }

    private inner class Page(v: View) : RecyclerView.ViewHolder(v) {
        val box: FrameLayout = v.findViewById(R.id.video_box)
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val loading: View = v.findViewById(R.id.loading)
        val progress: View = v.findViewById(R.id.progress)
        private val paused: View = v.findViewById(R.id.paused)
        private val title: TextView = v.findViewById(R.id.title)
        private val channel: TextView = v.findViewById(R.id.channel)
        private val avatar: ImageView = v.findViewById(R.id.avatar)
        private val subscribe: TextView = v.findViewById(R.id.subscribe)
        private val likes: TextView = v.findViewById(R.id.likes)
        private val save: TextView = v.findViewById(R.id.save)
        private lateinit var card: Card
        private var held = false

        init {
            progress.pivotX = 0f
            progress.scaleX = 0f
            v.setOnClickListener {
                val p = player ?: return@setOnClickListener
                if (page === this) { if (p.playWhenReady) p.pause() else p.play() }
            }
            v.setOnLongClickListener {
                val p = player
                if (page !== this || p?.isPlaying != true) return@setOnLongClickListener false
                held = true
                p.setPlaybackSpeed(2f)
                true
            }
            @Suppress("ClickableViewAccessibility")
            v.setOnTouchListener { _, ev ->
                if (held && (ev.actionMasked == android.view.MotionEvent.ACTION_UP || ev.actionMasked == android.view.MotionEvent.ACTION_CANCEL)) {
                    held = false
                    player?.setPlaybackSpeed(1f)
                }
                false
            }
            v.findViewById<View>(R.id.comments).setOnClickListener { showComments(card.url) }
            v.findViewById<View>(R.id.share).setOnClickListener {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "https://youtu.be/${card.videoId ?: return@setOnClickListener}"), "Share"))
            }
            save.setOnClickListener {
                Store.setLater(card, !Store.isLater(card.url))
                showSaved()
                pop(save)
            }
            val openChannel = View.OnClickListener {
                val u = videos[card.url]?.uploaderUrl ?: card.channelUrl ?: return@OnClickListener
                startActivity(ChannelActivity.intent(this@ShortsActivity, u, channel.text.toString()))
            }
            channel.setOnClickListener(openChannel)
            avatar.setOnClickListener(openChannel)
            subscribe.setOnClickListener {
                val x = videos[card.url] ?: return@setOnClickListener
                val u = x.uploaderUrl ?: return@setOnClickListener
                Store.setSubscribed(Card(Card.CHANNEL, u, x.uploader, thumb = x.uploaderAvatar, channelUrl = u, channelName = x.uploader),
                    !Store.isSubscribed(u))
                showSubscribed(u)
                pop(subscribe)
            }
        }

        private fun pop(v: View) {
            v.scaleX = 0.8f; v.scaleY = 0.8f
            v.animate().scaleX(1f).scaleY(1f).setDuration(260)
                .setInterpolator(android.view.animation.OvershootInterpolator(3f)).start()
        }

        fun bind(c: Card) {
            card = c
            reset()
            title.text = c.title
            channel.text = c.channelName ?: ""
            avatar.setImageDrawable(null)
            subscribe.visibility = View.GONE
            likes.text = "Likes"
            val id = c.videoId
            thumb.load(if (id != null) "https://i.ytimg.com/vi/$id/oardefault.jpg" else c.thumb) {
                listener(onError = { _, _ -> if (card === c) thumb.load(c.thumb) })
            }
            showSaved()
            inset()
            videos[c.url]?.let { details(it) }
        }

        fun details(v: Video) {
            if (v.url != card.url && v.id != card.videoId) return
            title.text = v.title
            channel.text = v.uploader
            avatar.load(v.uploaderAvatar) { transformations(CircleCropTransformation()) }
            likes.text = if (v.likes >= 0) Fmt.count(v.likes) else "Likes"
            v.uploaderUrl?.let { showSubscribed(it) }
        }

        private fun showSaved() { save.text = if (Store.isLater(card.url)) "Saved" else "Save" }

        private fun showSubscribed(u: String) {
            subscribe.visibility = View.VISIBLE
            subscribe.text = if (Store.isSubscribed(u)) "Subscribed" else "Subscribe"
        }

        /** Keeps the texts and the progress line above the phone's navigation bar. */
        fun inset() {
            val d = resources.displayMetrics.density
            for ((v, gap) in listOf(itemView.findViewById<View>(R.id.buttons) to 24, itemView.findViewById<View>(R.id.texts) to 24, progress to 0)) {
                (v.layoutParams as FrameLayout.LayoutParams).bottomMargin = bottomInset + (gap * d).toInt()
                v.requestLayout()
            }
        }

        fun playing() {
            loading.visibility = View.GONE
            thumb.animate().alpha(0f).setDuration(120).start()
        }

        fun refreshPaused() {
            val p = player ?: return
            val show = p.playbackState == Player.STATE_READY && !p.playWhenReady
            if (show && paused.visibility != View.VISIBLE) pop(paused)
            paused.visibility = if (show) View.VISIBLE else View.GONE
        }

        fun failed(msg: String) {
            loading.visibility = View.GONE
            title.maxLines = 6
            title.text = msg
        }

        fun reset() {
            thumb.animate().cancel()
            thumb.alpha = 1f
            title.maxLines = 2
            loading.visibility = View.GONE
            paused.visibility = View.GONE
            progress.scaleX = 0f
        }
    }

    companion object {
        // Too big for an Intent, and only needed once.
        private var pending: List<Card> = emptyList()
        private var start = 0

        fun open(a: Activity, cards: List<Card>, index: Int, animation: Bundle? = null) {
            pending = cards
            start = index
            a.startActivity(Intent(a, ShortsActivity::class.java), animation)
        }
    }
}
