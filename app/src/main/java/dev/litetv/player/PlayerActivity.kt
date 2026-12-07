package dev.litetv.player

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.litetv.R
import dev.litetv.data.Card
import dev.litetv.data.Repo
import dev.litetv.data.Store
import dev.litetv.data.Sub
import dev.litetv.data.Video
import dev.litetv.net.SponsorBlock
import dev.litetv.tv.TvHome
import dev.litetv.ui.CardAdapter
import dev.litetv.ui.ChannelActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {

    private lateinit var playerView: PlayerView
    private lateinit var loading: ProgressBar
    private lateinit var errorBox: View
    private lateinit var errorText: TextView
    private lateinit var topBar: View
    private lateinit var titleText: TextView
    private lateinit var audioBtn: View
    private lateinit var captionsBtn: TextView
    private lateinit var upNext: View
    private lateinit var upNextTitle: TextView
    private lateinit var upNextAdapter: CardAdapter

    private var player: ExoPlayer? = null
    private var video: Video? = null
    private var url: String? = null
    private var loadJob: Job? = null
    private var pendingSeekMs = 0L

    // Per-session choices
    private var speed = 1f
    private var subtitle: Sub? = null
    private var audioTrackId: String? = null
    private var attempt = 0
    private var segments: List<SponsorBlock.Segment> = emptyList()
    private var lastSkippedEnd = -1L

    // Playlist / queue support
    private var queue: List<String> = emptyList()
    private var queueIndex = 0

    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.player)
        // Seeking on the focused progress bar uses the same step as left/right.
        playerView.findViewById<androidx.media3.ui.DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)
            ?.setKeyTimeIncrement(Store.seekStep * 1000L)
        loading = findViewById(R.id.loading)
        errorBox = findViewById(R.id.error_box)
        errorText = findViewById(R.id.error)
        topBar = findViewById(R.id.top_bar)
        titleText = findViewById(R.id.title)
        audioBtn = findViewById(R.id.btn_audio)
        captionsBtn = findViewById(R.id.btn_captions)
        upNext = findViewById(R.id.up_next)
        upNextTitle = findViewById(R.id.up_next_title)

        playerView.setShowShuffleButton(false)
        playerView.setShowNextButton(false)
        playerView.setShowPreviousButton(false)
        playerView.setControllerShowTimeoutMs(4000)
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
            topBar.visibility = v
        })

        findViewById<View>(R.id.btn_quality).setOnClickListener { showQualityDialog() }
        findViewById<View>(R.id.btn_speed).setOnClickListener { showSpeedDialog() }
        captionsBtn.setOnClickListener { showCaptionsDialog() }
        audioBtn.setOnClickListener { showAudioDialog() }
        findViewById<View>(R.id.btn_channel).setOnClickListener {
            val v = video ?: return@setOnClickListener
            v.uploaderUrl?.let { startActivity(ChannelActivity.intent(this, it, v.uploader)) }
        }
        findViewById<View>(R.id.btn_retry).setOnClickListener { attempt = 0; video = null; load(force = true) }
        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }

        upNextAdapter = CardAdapter(
            onClick = { c -> hideUpNext(); playUrl(c.url, c.title) },
            fixedWidthPx = (200 * resources.displayMetrics.density).toInt()
        )
        findViewById<RecyclerView>(R.id.up_next_list).apply {
            layoutManager = LinearLayoutManager(this@PlayerActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = upNextAdapter
            itemAnimator = null
        }
        findViewById<View>(R.id.btn_play_next).setOnClickListener { playNextNow() }
        findViewById<View>(R.id.btn_cancel_next).setOnClickListener { cancelCountdown() }

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        saveProgress()
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        queue = intent.getStringArrayListExtra(EXTRA_QUEUE).orEmpty()
        queueIndex = intent.getIntExtra(EXTRA_INDEX, 0)
        val u = intent.getStringExtra(EXTRA_URL) ?: queue.getOrNull(queueIndex) ?: intent.dataString
        if (u == null) { finish(); return }
        playUrl(u, intent.getStringExtra(EXTRA_TITLE))
        if (intent.getBooleanExtra(EXTRA_FROM_START, false)) pendingSeekMs = 0
    }

    private fun playUrl(u: String, title: String?) {
        url = u
        video = null
        attempt = 0
        segments = emptyList()
        lastSkippedEnd = -1
        audioTrackId = null
        pendingSeekMs = Store.resumePosition(u)
        titleText.text = title ?: ""
        hideUpNext()
        load()
    }

    override fun onStart() {
        super.onStart()
        if (player == null && video != null) {
            createPlayer()
            prepare()
        }
    }

    override fun onStop() {
        super.onStop()
        // Free decoders and buffers as soon as we're not visible: important on 1 GB devices.
        saveProgress()
        releasePlayer()
        cancelCountdown()
    }

    override fun onDestroy() {
        super.onDestroy()
        loadJob?.cancel()
        handler.removeCallbacksAndMessages(null)
        releasePlayer()
    }

    // ---------------------------------------------------------------- player setup

    private fun createPlayer(): ExoPlayer {
        player?.let { return it }
        val trackSelector = DefaultTrackSelector(this).apply {
            parameters = buildUponParameters()
                .setMaxVideoSize(Int.MAX_VALUE, Store.maxHeight)
                .setExceedRendererCapabilitiesIfNecessary(false)
                .build()
        }
        // Small, time-based buffer: quick start, bounded memory.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 40_000, 1_000, 2_500)
            .setTargetBufferBytes(28 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true)

        val p = ExoPlayer.Builder(this, renderers)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setSeekBackIncrementMs(Store.seekStep * 1000L)
            .setSeekForwardIncrementMs(Store.seekStep * 1000L)
            .setHandleAudioBecomingNoisy(true)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                true
            )
            .build()
        p.addListener(listener)
        p.setPlaybackSpeed(speed)
        playerView.player = p
        player = p
        return p
    }

    private fun releasePlayer() {
        val p = player ?: return
        if (p.playbackState != Player.STATE_IDLE && p.playbackState != Player.STATE_ENDED) {
            pendingSeekMs = p.currentPosition
        }
        handler.removeCallbacks(sponsorTick)
        playerView.player = null
        p.removeListener(listener)
        p.release()
        player = null
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            loading.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            if (state == Player.STATE_READY) attempt = attempt.coerceAtMost(1)
            if (state == Player.STATE_ENDED) onEnded()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                handler.removeCallbacks(sponsorTick)
                if (segments.isNotEmpty()) handler.post(sponsorTick)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                handler.removeCallbacks(sponsorTick)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            pendingSeekMs = player?.currentPosition?.takeIf { it > 0 } ?: pendingSeekMs
            // Fallback chain: refresh URLs -> other codec -> 360p muxed -> give up.
            attempt++
            when (attempt) {
                1 -> { toast("Playback problem, retrying…"); video = null; load(force = true) }
                2 -> { toast("Trying another video format…"); prepare() }
                3 -> { toast("Trying basic quality…"); prepare() }
                else -> showError("Couldn't play this video (${error.errorCodeName}).")
            }
        }
    }

    // ---------------------------------------------------------------- loading

    private fun load(force: Boolean = false) {
        val u = url ?: return
        loadJob?.cancel()
        errorBox.visibility = View.GONE
        loading.visibility = View.VISIBLE
        loadJob = lifecycleScope.launch {
            try {
                val v = Repo.video(u, force)
                video = v
                titleText.text = v.title
                audioBtn.visibility = if (v.audioChoices.size > 1) View.VISIBLE else View.GONE
                captionsBtn.visibility = if (v.subtitles.isNotEmpty()) View.VISIBLE else View.GONE
                if (subtitle == null || v.subtitles.none { it.url == subtitle?.url }) subtitle = autoSubtitle(v)
                updateCaptionsLabel()
                if (v.fallback != null) toast("Limited by YouTube: playing this video in basic quality (360p)")
                Store.addRelated(v.title, v.related)
                if (Store.sponsorBlock && !v.live) {
                    launch { segments = SponsorBlock.segments(v.id); if (player?.isPlaying == true) handler.post(sponsorTick) }
                }
                createPlayer()
                prepare()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                showError(Repo.friendlyError(e))
            }
        }
    }

    private fun autoSubtitle(v: Video): Sub? {
        val lang = Store.captionLang
        if (lang.isEmpty()) return null
        val base = lang.substringBefore('-')
        return v.subtitles.firstOrNull { it.lang == lang && !it.auto }
            ?: v.subtitles.firstOrNull { it.lang.substringBefore('-') == base && !it.auto }
            ?: v.subtitles.firstOrNull { it.lang.substringBefore('-') == base }
    }

    private fun prepare() {
        val v = video ?: return
        lifecycleScope.launch {
            try {
                val mode = when (attempt) {
                    2 -> MediaBuilder.Mode.ADAPTIVE_OTHER_CODEC
                    3 -> MediaBuilder.Mode.MUXED
                    else -> MediaBuilder.Mode.ADAPTIVE
                }
                val opts = MediaBuilder.Options(Store.maxHeight, Store.codec, audioTrackId, subtitle, mode)
                val source = withContext(Dispatchers.IO) { MediaBuilder.build(v, opts) }
                val p = player ?: return@launch
                subtitle?.let {
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setPreferredTextLanguage(it.lang)
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .build()
                }
                p.setMediaSource(source, false)
                val seek = pendingSeekMs
                if (!v.live && seek > 0 && v.duration > 0 && seek < v.duration * 1000 - 10_000) p.seekTo(seek) else p.seekTo(0)
                p.prepare()
                p.playWhenReady = true
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                showError(Repo.friendlyError(e))
            }
        }
    }

    /** Re-creates the media source (e.g. after changing captions/audio) and keeps the position. */
    private fun rebuild() {
        pendingSeekMs = player?.currentPosition ?: pendingSeekMs
        prepare()
    }

    // ---------------------------------------------------------------- SponsorBlock

    private val sponsorTick = object : Runnable {
        override fun run() {
            val p = player ?: return
            val pos = p.currentPosition
            val seg = segments.firstOrNull { pos >= it.startMs && pos < it.endMs - 500 }
            if (seg != null && seg.endMs != lastSkippedEnd) {
                lastSkippedEnd = seg.endMs
                p.seekTo(seg.endMs)
                toast("Skipped ${SponsorBlock.label(seg.category)}")
            }
            if (p.isPlaying) handler.postDelayed(this, 500)
        }
    }

    // ---------------------------------------------------------------- end of video / up next

    private var countdown = 0
    private var nextUrl: String? = null
    private var nextTitle: String? = null

    private fun onEnded() {
        pendingSeekMs = 0
        saveProgress(finished = true)
        val v = video
        val inQueue = queueIndex + 1 < queue.size
        val related = v?.related.orEmpty().filter { it.type == Card.VIDEO && !it.live }
        when {
            inQueue -> { nextUrl = queue[queueIndex + 1]; nextTitle = null }
            related.isNotEmpty() -> { nextUrl = related.first().url; nextTitle = related.first().title }
            else -> { nextUrl = null }
        }
        upNextAdapter.submit(related.take(10))
        upNext.visibility = View.VISIBLE
        val autoplay = nextUrl != null && (inQueue || Store.autoplay)
        if (autoplay) {
            countdown = 5
            countdownTick.run()
        } else {
            upNextTitle.text = if (related.isEmpty()) "Finished" else "Watch next"
        }
        findViewById<View>(R.id.btn_play_next).visibility = if (nextUrl != null) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btn_play_next).requestFocus()
    }

    private val countdownTick = object : Runnable {
        override fun run() {
            val label = nextTitle?.let { "Up next in $countdown s: $it" } ?: "Next in playlist in $countdown s"
            upNextTitle.text = label
            if (countdown <= 0) { playNextNow(); return }
            countdown--
            handler.postDelayed(this, 1000)
        }
    }

    private fun cancelCountdown() {
        handler.removeCallbacks(countdownTick)
        if (upNext.visibility == View.VISIBLE) upNextTitle.text = "Watch next"
    }

    private fun playNextNow() {
        handler.removeCallbacks(countdownTick)
        val n = nextUrl ?: return
        if (queueIndex + 1 < queue.size && queue[queueIndex + 1] == n) queueIndex++
        hideUpNext()
        playUrl(n, nextTitle)
    }

    private fun hideUpNext() {
        handler.removeCallbacks(countdownTick)
        upNext.visibility = View.GONE
    }

    // ---------------------------------------------------------------- persistence

    private fun saveProgress(finished: Boolean = false) {
        val v = video ?: return
        val pos = if (finished) 0 else player?.currentPosition ?: pendingSeekMs
        val card = v.toCard(pos)
        Store.addHistory(card)
        val ctx = applicationContext
        Thread { TvHome.updateWatchNext(ctx, card, if (finished) 0 else pos) }.start()
    }

    private fun showError(msg: String) {
        loading.visibility = View.GONE
        errorText.text = msg
        errorBox.visibility = View.VISIBLE
        findViewById<View>(R.id.btn_retry).requestFocus()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- dialogs

    private fun showOptions() {
        val v = video
        val items = mutableListOf("Quality", "Playback speed (${speed}x)")
        if (v?.subtitles?.isNotEmpty() == true) items += "Captions"
        if ((v?.audioChoices?.size ?: 0) > 1) items += "Audio language"
        items += "SponsorBlock: " + if (Store.sponsorBlock) "On" else "Off"
        AlertDialog.Builder(this).setTitle("Options").setItems(items.toTypedArray()) { _, w ->
            when {
                items[w] == "Quality" -> showQualityDialog()
                items[w].startsWith("Playback speed") -> showSpeedDialog()
                items[w] == "Captions" -> showCaptionsDialog()
                items[w] == "Audio language" -> showAudioDialog()
                items[w].startsWith("SponsorBlock") -> {
                    Store.sponsorBlock = !Store.sponsorBlock
                    if (!Store.sponsorBlock) segments = emptyList()
                    toast("SponsorBlock " + if (Store.sponsorBlock) "on (from the next video)" else "off")
                }
            }
        }.show()
    }

    private fun showSpeedDialog() {
        val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
        val labels = speeds.map { (if (it == 1f) "Normal" else "${it}x") }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Playback speed")
            .setSingleChoiceItems(labels, speeds.indexOfFirst { it == speed }) { d, w ->
                speed = speeds[w]
                player?.setPlaybackSpeed(speed)
                d.dismiss()
            }.show()
    }

    private fun updateCaptionsLabel() {
        captionsBtn.text = if (subtitle != null) "CC ✓" else "CC"
    }

    private fun showCaptionsDialog() {
        val v = video ?: return
        val subs = v.subtitles.sortedWith(compareBy<Sub> { it.auto }.thenBy { it.label })
        val labels = listOf("Off") + subs.map { it.label + if (it.auto) " (auto-generated)" else "" }
        val current = subs.indexOfFirst { it.url == subtitle?.url } + 1
        AlertDialog.Builder(this).setTitle("Captions")
            .setSingleChoiceItems(labels.toTypedArray(), current) { d, w ->
                d.dismiss()
                subtitle = if (w == 0) null else subs[w - 1]
                Store.captionLang = subtitle?.lang ?: ""
                updateCaptionsLabel()
                player?.let { p ->
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subtitle == null).build()
                }
                rebuild()
            }.show()
    }

    private fun showAudioDialog() {
        val v = video ?: return
        val choices = v.audioChoices
        if (choices.size < 2) return
        val current = choices.indexOfFirst { it.id == audioTrackId }
        AlertDialog.Builder(this).setTitle("Audio language")
            .setSingleChoiceItems(choices.map { it.label }.toTypedArray(), current) { d, w ->
                d.dismiss()
                audioTrackId = choices[w].id
                rebuild()
            }.show()
    }

    private fun showQualityDialog() {
        val p = player ?: return
        val group = p.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO } ?: return
        val options = (0 until group.length)
            .filter { group.isTrackSupported(it) }
            .map { it to group.getTrackFormat(it) }
            .sortedByDescending { it.second.height }
        val labels = listOf("Auto") + options.map { (_, f) ->
            "${f.height}p" + (if (f.frameRate > 30f) "${f.frameRate.toInt()}" else "") +
                (if (f.bitrate > 0) "  (${f.bitrate / 1000} kbps)" else "")
        }
        AlertDialog.Builder(this)
            .setTitle("Quality")
            .setItems(labels.toTypedArray()) { _, which ->
                val params = p.trackSelectionParameters.buildUpon()
                if (which == 0) params.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                else params.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, options[which - 1].first))
                p.trackSelectionParameters = params.build()
            }
            .show()
    }

    // ---------------------------------------------------------------- keys

    private var lastSeekAt = 0L

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val p = player
        if (upNext.visibility == View.VISIBLE && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER && event.keyCode != KeyEvent.KEYCODE_ENTER
        ) {
            // Any navigation while the countdown runs means the user wants to choose.
            if (countdown > 0) cancelCountdown().also { countdown = 0 }
            return super.dispatchKeyEvent(event)
        }
        if (errorBox.visibility == View.VISIBLE) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && p != null) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_INFO -> {
                    showOptions(); return true
                }
                KeyEvent.KEYCODE_CAPTIONS -> { showCaptionsDialog(); return true }
                // Left/right skip by the step from Settings while the controls are hidden, and keep
                // skipping on repeated presses (the controls popping up doesn't steal the keys).
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val now = SystemClock.uptimeMillis()
                    if (!playerView.isControllerFullyVisible || now - lastSeekAt < 3000) {
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) p.seekBack() else p.seekForward()
                        lastSeekAt = now
                        playerView.showController()
                        return true
                    }
                }
            }
        }
        // First BACK hides the controls while playing; second BACK leaves the player.
        if (event.keyCode == KeyEvent.KEYCODE_BACK && playerView.isControllerFullyVisible && p?.isPlaying == true) {
            if (event.action == KeyEvent.ACTION_UP) playerView.hideController()
            return true
        }
        return playerView.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
    }

    companion object {
        private const val EXTRA_URL = "url"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_QUEUE = "queue"
        private const val EXTRA_INDEX = "index"
        private const val EXTRA_FROM_START = "from_start"

        fun intent(ctx: Context, url: String, title: String? = null, fromStart: Boolean = false) =
            Intent(ctx, PlayerActivity::class.java)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_FROM_START, fromStart)

        /** Plays [urls] in order, starting at [index] (playlists). */
        fun queueIntent(ctx: Context, urls: List<String>, index: Int) =
            Intent(ctx, PlayerActivity::class.java)
                .putStringArrayListExtra(EXTRA_QUEUE, ArrayList(urls))
                .putExtra(EXTRA_INDEX, index)
    }
}
