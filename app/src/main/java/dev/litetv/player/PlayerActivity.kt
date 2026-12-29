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
import android.widget.ImageView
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
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TimeBar
import coil.imageLoader
import coil.request.ImageRequest
import dev.litetv.data.Chapter
import dev.litetv.data.Fmt
import dev.litetv.data.Repo.kidsSafe
import dev.litetv.data.Repo.visible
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
import dev.litetv.ui.CommentsDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(UnstableApi::class)
open class PlayerActivity : ComponentActivity() {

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
    private lateinit var chapterText: TextView
    private lateinit var dim: View
    private lateinit var preview: SeekPreview
    private var timeBar: DefaultTimeBar? = null

    /** Videos to offer when this one ends (YouTube's related videos, or similar ones we found). */
    private var related: List<Card> = emptyList()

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

    /** Phone layout (video on top, details and up next below when upright); null on TVs. */
    private var phoneUi: PhonePlayerUi? = null
    private var mini: MiniPlayer? = null
    private var gestures: PlayerGestures? = null

    /** Another LiteTV screen (or a share sheet) was opened from here, so this isn't leaving the app. */
    private var ownLeave = false
    private var inPip = false
    /** The screen is off or another app is in front, and the sound goes on. */
    private var inBackground = false

    override fun onCreate(savedInstanceState: Bundle?) {
        dev.litetv.ui.Device.applyTheme(this, player = true)
        dev.litetv.ui.Device.fastestRefresh(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        if (this is PhonePlayerActivity) window.setFormat(android.graphics.PixelFormat.TRANSLUCENT)
        if (this is PhonePlayerActivity ||
            (!dev.litetv.ui.Device.isTv(this) && Store.theme == 1 && dev.litetv.ui.GlassPainter.SUPPORTED)) {
            // Texture-drawn video: it can be scaled (mini player) and seen through glass.
            // Liquid glass on phones: a texture-drawn player, so the glass buttons can see the video.
            val old = findViewById<View>(R.id.player)
            val parent = old.parent as android.view.ViewGroup
            val i = parent.indexOfChild(old)
            val lp = old.layoutParams
            parent.removeViewAt(i)
            parent.addView(layoutInflater.inflate(R.layout.player_texture, parent, false), i, lp)
        }
        playerView = findViewById(R.id.player)
        // Seeking on the focused progress bar uses the same step as left/right.
        timeBar = playerView.findViewById<DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)
        timeBar?.setKeyTimeIncrement(Store.seekStep * 1000L)
        compactPhoneControls()
        timeBar?.addListener(object : TimeBar.OnScrubListener {
            override fun onScrubStart(tb: TimeBar, position: Long) = showPreview(position, 0)
            override fun onScrubMove(tb: TimeBar, position: Long) = showPreview(position, 0)
            override fun onScrubStop(tb: TimeBar, position: Long, canceled: Boolean) = preview.hide()
        })
        chapterText = findViewById(R.id.chapter)
        commentsPanel = findViewById(R.id.comments_panel)
        findViewById<View>(R.id.comments_close).setOnClickListener { closeComments() }
        // The hint is about the remote.
        if (!dev.litetv.ui.Device.isTv(this)) findViewById<View>(R.id.comments_hint).visibility = View.GONE
        dim = findViewById(R.id.dim)
        preview = SeekPreview(
            findViewById(R.id.preview_box), findViewById<ImageView>(R.id.preview_image),
            findViewById(R.id.preview_time), findViewById(R.id.preview_chapter), lifecycleScope
        )
        loading = findViewById(R.id.loading)
        errorBox = findViewById(R.id.error_box)
        errorText = findViewById(R.id.error)
        if (dev.litetv.ui.Device.isPhone(this)) {
            // The upright video area is short: keep the message compact so the buttons below it
            // aren't squeezed to nothing (they used to show as empty slivers).
            errorText.textSize = 14f
            errorText.maxLines = 4
            errorText.ellipsize = android.text.TextUtils.TruncateAt.END
            val pad = (12 * resources.displayMetrics.density).toInt()
            findViewById<View>(R.id.error_box).setPadding(pad, pad, pad, pad)
            (findViewById<View>(R.id.btn_retry).parent as View).layoutParams =
                ((findViewById<View>(R.id.btn_retry).parent as View).layoutParams as android.widget.LinearLayout.LayoutParams)
                    .apply { topMargin = pad }
        }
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
            // Upright on a phone the title and buttons live under the video instead.
            topBar.visibility = if (phoneUi?.portrait == true) View.GONE else v
            phoneUi?.onControls(v)
            // The recommendations panel sits where the controls would: keep them out of its way.
            if (v == View.VISIBLE && ::recsPanel.isInitialized && recsPanel.visibility == View.VISIBLE) {
                // A tap on the video (touch screens) closes the panel; anything else keeps it.
                if (SystemClock.uptimeMillis() - lastTouchAt < 500) playerView.post { closeRecs() }
                else playerView.post { playerView.hideController() }
            }
            handler.removeCallbacks(chapterTick)
            if (v == View.VISIBLE) chapterTick.run()
        })

        findViewById<View>(R.id.btn_quality).setOnClickListener { showQualityDialog() }
        findViewById<View>(R.id.btn_mini).apply {
            visibility = if (canMini()) View.VISIBLE else View.GONE
            setOnClickListener { enterMini() }
        }
        findViewById<View>(R.id.btn_screen_off).apply {
            visibility = if (dev.litetv.ui.Device.isTv(this@PlayerActivity)) View.VISIBLE else View.GONE
            setOnClickListener { screenOff(true) }
        }
        findViewById<View>(R.id.btn_chapters).setOnClickListener { showChaptersDialog() }
        findViewById<View>(R.id.btn_speed).setOnClickListener { showSpeedDialog() }
        findViewById<View>(R.id.btn_comments).apply {
            visibility = if (Store.kids) View.GONE else View.VISIBLE
            setOnClickListener { showComments() }
        }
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
            layoutManager = dev.litetv.ui.RowLayoutManager(this@PlayerActivity)
            adapter = upNextAdapter
            itemAnimator = null
        }
        findViewById<View>(R.id.btn_play_next).setOnClickListener { playNextNow() }
        setUpRecs()
        // "Player buttons" setting: make LiteTV's own buttons over the video bigger or smaller.
        val tv = dev.litetv.ui.Device.isTv(this)
        val scale = dev.litetv.ui.Device.playerScale()
        dev.litetv.ui.Device.scaleButtons(if (tv) scale * 0.82f else scale, findViewById(R.id.top_buttons), findViewById(R.id.recs_actions))
        dev.litetv.ui.Device.scaleButtons(scale, upNext, errorBox, findViewById(R.id.comments_close))
        if (tv) roomyTvTitle()
        // Media3's own gear: the remote can't reach it (left/right skip) and Speed, Audio and Quality cover it.
        playerView.findViewById<View>(androidx.media3.ui.R.id.exo_settings)?.visibility = View.GONE
        dev.litetv.ui.GlassUi.floatOverVideo(findViewById(R.id.up_next), playerView, playerView.videoSurfaceView)
        dev.litetv.ui.GlassUi.floatOverVideo(findViewById(R.id.recs_panel), playerView, playerView.videoSurfaceView)
        if (dev.litetv.ui.GlassUi.on) findViewById<View>(R.id.preview_box).apply {
            setBackgroundResource(R.drawable.glass_sheet)
            val p = (8 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p)
        }
        if (dev.litetv.ui.Device.isPhone(this)) {
            phoneUi = PhonePlayerUi(
                this,
                (findViewById<android.view.ViewGroup>(android.R.id.content)).getChildAt(0) as android.widget.FrameLayout,
                findViewById(R.id.video_area),
                commentsPanel,
                object : PhonePlayerUi.Hooks {
                    override fun play(c: Card) { saveProgress(); playUrl(c.url, c.title) }
                    override fun showComments() = this@PlayerActivity.showComments()
                    override fun showOptions() = this@PlayerActivity.showOptions()
                    override fun toggleAudioOnly() = this@PlayerActivity.toggleAudioOnly()
                    override fun currentPositionMs() = player?.currentPosition ?: 0L
                    override fun playerView(): View = playerView
                    override fun videoView(): View? = playerView.videoSurfaceView
                },
            )
            phoneUi?.glassPills(findViewById(R.id.top_buttons))
            if (this is PhonePlayerActivity && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                mini = MiniPlayer(this, findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0) as android.widget.FrameLayout,
                    phoneUi!!, object : MiniPlayer.Hooks {
                        override fun setControlsEnabled(on: Boolean) {
                            playerView.useController = on
                            if (!on) { playerView.hideController(); phoneUi?.onControls(View.GONE) }
                        }
                        override fun beforeMinimize() {
                            if (commentsPanel.visibility == View.VISIBLE) closeComments()
                            if (recsPanel.visibility == View.VISIBLE) closeRecs()
                            hideUpNext()
                        }
                        override fun close() = finish()
                    })
            }
        }
        findViewById<View>(R.id.btn_cancel_next).setOnClickListener { cancelCountdown() }
        if (!dev.litetv.ui.Device.isTv(this)) gestures = PlayerGestures(this, findViewById(R.id.video_area), gestureHooks)

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // The media notification was tapped: just come back.
        if (intent.getBooleanExtra(EXTRA_RETURN, false) && url != null) return
        // A video picked on the page behind the mini player: grow back and play it.
        if (mini?.isMini == true) mini?.expand()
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
        related = emptyList()
        if (commentsPanel.visibility == View.VISIBLE) closeComments()
        if (recsPanel.visibility == View.VISIBLE) closeRecs()
        commentsUrl = null
        preview.setFrames(emptyList())
        playerView.setExtraAdGroupMarkers(null, null)
        chapterText.visibility = View.GONE
        findViewById<View>(R.id.btn_chapters).visibility = View.GONE
        pendingSeekMs = Store.resumePosition(u)
        titleText.text = title ?: ""
        findViewById<View>(R.id.byline).visibility = View.GONE
        phoneUi?.reset(title)
        hideUpNext()
        load()
    }

    override fun onStart() {
        super.onStart()
        if (inBackground) leaveBackground()
        handler.removeCallbacks(waitTick)
        handler.post(waitTick)
        if (waitingSince != 0L) waitingSince = android.os.SystemClock.elapsedRealtime()
        if (player == null && video != null) {
            createPlayer()
            prepare()
        }
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(waitTick)
        if (blackout != null) screenOff(false)
        if (enterBackground()) return
        // Free decoders and buffers as soon as we're not visible: important on 1 GB devices.
        saveProgress()
        releasePlayer()
        cancelCountdown()
    }

    override fun onDestroy() {
        super.onDestroy()
        loadJob?.cancel()
        handler.removeCallbacksAndMessages(null)
        preview.release()
        if (inBackground) { inBackground = false; PlaybackService.stop(this) }
        releasePlayer()
    }

    // ---------------------------------------------------------------- leaving the app (phones)

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        ownLeave = true
        super.startActivityForResult(intent, requestCode, options)
    }

    /** Home was pressed: a playing video shrinks into Android's floating window. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (android.os.Build.VERSION.SDK_INT < 30 || this !is PhonePlayerActivity) return
        val p = player ?: return
        if (!Store.pip || ownLeave || isFinishing || !p.isPlaying || Store.audioOnly || mini?.isMini == true) return
        val s = p.videoSize
        val ratio = if (s.width > 0 && s.height > 0) (s.width.toFloat() / s.height).coerceIn(0.45f, 2.3f) else 16f / 9
        val at = android.graphics.Rect().also { playerView.getGlobalVisibleRect(it) }
        runCatching {
            enterPictureInPictureMode(android.app.PictureInPictureParams.Builder()
                .setAspectRatio(android.util.Rational((ratio * 1000).toInt(), 1000)).setSourceRectHint(at).build())
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        gestures?.cancel()
        if (inPip) {
            if (commentsPanel.visibility == View.VISIBLE) closeComments()
            if (recsPanel.visibility == View.VISIBLE) closeRecs()
        }
        playerView.useController = !inPip
        if (inPip) { playerView.hideController(); topBar.visibility = View.GONE; phoneUi?.onControls(View.GONE) }
        phoneUi?.setMini(inPip)
        // The window's X was tapped.
        if (!inPip && !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) finish()
    }

    /** Called when this screen goes away; true if the sound carries on. */
    private fun enterBackground(): Boolean {
        val p = player ?: return false
        if (dev.litetv.ui.Device.isTv(this) || !Store.background || isFinishing || isChangingConfigurations || ownLeave) return false
        if (dev.litetv.App.instance.inFront || !p.playWhenReady || p.playbackState == Player.STATE_ENDED) return false
        // The floating window went away: with the screen still on, that means it was closed.
        val screenOn = (getSystemService(POWER_SERVICE) as android.os.PowerManager).isInteractive
        if (inPip && screenOn) return false
        if (!PlaybackService.start(this, serviceHost)) return false
        inBackground = true
        saveProgress()
        showPicture(false)
        armSleep()
        return true
    }

    private fun leaveBackground() {
        inBackground = false
        PlaybackService.stop(this)
        showPicture(!Store.audioOnly)
    }

    /** No picture is fetched or decoded while nobody can see it. */
    private fun showPicture(on: Boolean) {
        val p = player ?: return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !on).build()
    }

    private val serviceHost = object : PlaybackService.Host {
        override val session get() = this@PlayerActivity.session
        override val title get() = titleText.text.toString()
        override val channel get() = video?.uploader.orEmpty()
        override val playing get() = player?.playWhenReady == true
        override val open get() = returnIntent()
        override fun toggle() { player?.let { if (it.playWhenReady) it.pause() else it.play() } }
        override fun next() {
            val inQueue = queue.getOrNull(queueIndex + 1)
            if (inQueue != null) { saveProgress(); queueIndex++; playUrl(inQueue, null) }
            else related.firstOrNull()?.let { saveProgress(); playUrl(it.url, it.title) }
        }
        override fun stopped() {
            inBackground = false
            saveProgress()
            releasePlayer()
            PlaybackService.stop(this@PlayerActivity)
        }
    }

    private fun returnIntent() = android.app.PendingIntent.getActivity(
        this, 1, Intent(this, javaClass).putExtra(EXTRA_RETURN, true),
        android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)

    private val gestureHooks = object : PlayerGestures.Hooks {
        override fun player(): Player? = player
        override fun allowed() = !inPip && mini?.isMini != true && errorBox.visibility != View.VISIBLE &&
            upNext.visibility != View.VISIBLE && recsPanel.visibility != View.VISIBLE &&
            !dev.litetv.ui.GlassAlert.isShowing(this@PlayerActivity)
        override fun live() = video?.live != false
        override fun fullscreen() = phoneUi?.portrait != true
        override fun hideControls() = playerView.hideController()
        override fun fill(on: Boolean) {
            playerView.resizeMode = if (on) androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            else androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        override fun cancelTouch(ev: android.view.MotionEvent) {
            val c = android.view.MotionEvent.obtain(ev).apply { action = android.view.MotionEvent.ACTION_CANCEL }
            findViewById<View>(android.R.id.content).dispatchTouchEvent(c)
            c.recycle()
        }
    }

    // ---------------------------------------------------------------- player setup

    private fun createPlayer(): ExoPlayer {
        player?.let { return it }
        val trackSelector = DefaultTrackSelector(applicationContext).apply {
            parameters = buildUponParameters()
                .applyQuality()
                .setExceedRendererCapabilitiesIfNecessary(false)
                .build()
        }
        // Small, time-based buffer: quick start, bounded memory.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 40_000, 1_000, 2_500)
            .setTargetBufferBytes(28 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val renderers = DefaultRenderersFactory(applicationContext).setEnableDecoderFallback(true)

        val p = ExoPlayer.Builder(applicationContext, renderers)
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
        // Otherwise a 30 fps video may pull the whole screen, scrolling included, down to its rate.
        if (!dev.litetv.ui.Device.isTv(this) && Store.highRefresh) p.videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        p.addListener(listener)
        p.setPlaybackSpeed(speed)
        if (!dev.litetv.ui.Device.isTv(this)) p.setWakeMode(C.WAKE_MODE_NETWORK) // screen off: keep the stream coming
        dev.litetv.data.WatchClock.follow(p) { video?.uploader }
        playerView.player = p
        player = p
        // Play/pause from the remote and the system's mini-player controls while browsing.
        session?.release()
        session = runCatching { androidx.media3.session.MediaSession.Builder(this, p)
            .apply { if (!dev.litetv.ui.Device.isTv(this@PlayerActivity)) setSessionActivity(returnIntent()) }.build() }.getOrNull()
        return p
    }

    private fun releasePlayer() {
        val p = player ?: return
        if (p.playbackState != Player.STATE_IDLE && p.playbackState != Player.STATE_ENDED) {
            pendingSeekMs = p.currentPosition
        }
        handler.removeCallbacks(sponsorTick)
        playerView.player = null
        session?.release()
        session = null
        p.removeListener(listener)
        dev.litetv.data.WatchClock.stop(p)
        p.release()
        player = null
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            loading.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            waitingSince = if (state == Player.STATE_BUFFERING) android.os.SystemClock.elapsedRealtime() else 0
            if (state == Player.STATE_READY) attempt = attempt.coerceAtMost(1)
            if (state == Player.STATE_ENDED) onEnded()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            scheduleDim()
            if (inBackground) PlaybackService.update()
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

    /** When the current wait (loading or buffering) began; 0 = not waiting. */
    private var waitingSince = 0L

    /** Says what a long wait is about, and ends waits that would otherwise go on forever. */
    private val waitTick = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 1000)
            val text = findViewById<TextView>(R.id.loading_text)
            val waited = if (waitingSince == 0L || loading.visibility != View.VISIBLE) 0
            else android.os.SystemClock.elapsedRealtime() - waitingSince
            val v = video
            text.visibility = if (waited > 4_000) View.VISIBLE else View.GONE
            text.text = if (v == null) Repo.stage else "Buffering…"
            val p = player
            when {
                v == null && waited > 60_000 -> {
                    loadJob?.cancel()
                    waitingSince = 0
                    showError("YouTube didn't answer in time. Check the connection and try again.")
                }
                v != null && !v.live && p != null && p.playWhenReady && waited > 25_000 -> {
                    pendingSeekMs = p.currentPosition.takeIf { it > 0 } ?: pendingSeekMs
                    waitingSince = 0
                    if (attempt >= 3 || v.fallback != null) {
                        p.stop()
                        showError("The video is arriving too slowly to play. Check the connection and try again.")
                    } else {
                        attempt = 3
                        toast("Slow connection: switching to basic quality…")
                        prepare()
                    }
                }
            }
        }
    }

    private fun load(force: Boolean = false) {
        val u = url ?: return
        loadJob?.cancel()
        errorBox.visibility = View.GONE
        loading.visibility = View.VISIBLE
        waitingSince = android.os.SystemClock.elapsedRealtime()
        loadJob = lifecycleScope.launch {
            try {
                val v = Repo.video(u, force)
                video = v
                titleText.text = v.title
                if (dev.litetv.ui.Device.isTv(this@PlayerActivity)) showByline(v)
                phoneUi?.let { ui ->
                    ui.showVideo(v)
                    if (!v.live) launch { dev.litetv.net.Dislikes.get(v.id)?.let { if (video === v) ui.showDislikes(it.dislikes) } }
                }
                audioBtn.visibility = if (v.audioChoices.size > 1) View.VISIBLE else View.GONE
                captionsBtn.visibility = if (v.subtitles.isNotEmpty()) View.VISIBLE else View.GONE
                if (subtitle == null || v.subtitles.none { it.url == subtitle?.url }) subtitle = autoSubtitle(v)
                updateCaptionsLabel()
                if (v.fallback != null && v.fallback.videoOnly.isEmpty() && !v.live) toast("Limited by YouTube: playing this video in basic quality (360p)")
                // Speed remembered for this channel (if any).
                speed = Store.speedFor(v.uploaderUrl) ?: 1f
                player?.setPlaybackSpeed(speed)
                setUpChapters(v)
                preview.setFrames(v.frames)
                if (Store.audioOnly) loadArtwork(v)
                related = v.related.filter { it.type == Card.VIDEO && !it.live }.visible().kidsSafe()
                Store.addRelated(v.title, related)
                updateRecs()
                updateRecActions()
                if (related.isEmpty() && !v.live) {
                    // YouTube sent no related videos: find similar ones for "up next".
                    launch {
                        val found = runCatching { Repo.similarTo(v.url, v.title, v.uploader) }.getOrDefault(emptyList())
                        if (video === v) {
                            related = found
                            Store.addRelated(v.title, found)
                            updateRecs()
                        }
                    }
                }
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
                val opts = MediaBuilder.Options(Store.streamHeight, Store.codec, audioTrackId, subtitle, mode)
                val source = withContext(Dispatchers.IO) { MediaBuilder.build(v, opts) }
                val p = player ?: return@launch
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, Store.audioOnly || inBackground)
                    .build()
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
                if (inBackground) PlaybackService.update()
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
        if (recsPanel.visibility == View.VISIBLE) closeRecs(showControls = false)
        pendingSeekMs = 0
        saveProgress(finished = true)
        if (sleepAfterVideo) {
            sleepAfterVideo = false
            toast("Sleep timer: stopped at the end of the video")
            finish()
            return
        }
        val inQueue = queueIndex + 1 < queue.size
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
        if (finished || (v.duration > 0 && pos > v.duration * 900)) Store.setWatched(v.url, true)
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
        if (v?.chapters?.isNotEmpty() == true) items += "Chapters"
        if (!Store.kids && v?.live == false) items += "Comments"
        items += "Audio only: " + if (Store.audioOnly) "On" else "Off"
        items += "Sleep timer: " + sleepLabel()
        items += "SponsorBlock: " + if (Store.sponsorBlock) "On" else "Off"
        dev.litetv.ui.GlassAlert.Builder(this).setTitle("Options").setItems(items.toTypedArray()) { _, w ->
            when {
                items[w] == "Quality" -> showQualityDialog()
                items[w].startsWith("Playback speed") -> showSpeedDialog()
                items[w] == "Captions" -> showCaptionsDialog()
                items[w] == "Audio language" -> showAudioDialog()
                items[w] == "Chapters" -> showChaptersDialog()
                items[w] == "Comments" -> showComments()
                items[w].startsWith("Audio only") -> toggleAudioOnly()
                items[w].startsWith("Sleep timer") -> showSleepDialog()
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
        dev.litetv.ui.GlassAlert.Builder(this).setTitle("Playback speed")
            .setSingleChoiceItems(labels, speeds.indexOfFirst { it == speed }) { d, w ->
                speed = speeds[w]
                player?.setPlaybackSpeed(speed)
                d.dismiss()
                val ch = video?.uploaderUrl
                if (ch != null) {
                    Store.setSpeedFor(ch, speed)
                    val name = video?.uploader?.ifBlank { null } ?: "this channel"
                    toast(if (speed == 1f) "Normal speed for $name" else "${labels[w]} will be used for $name")
                }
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
        dev.litetv.ui.GlassAlert.Builder(this).setTitle("Captions")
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
        dev.litetv.ui.GlassAlert.Builder(this).setTitle("Audio language")
            .setSingleChoiceItems(choices.map { it.label }.toTypedArray(), current) { d, w ->
                d.dismiss()
                audioTrackId = choices[w].id
                rebuild()
            }.show()
    }

    /**
     * The chosen quality: always the best stream at or below it (no adapting, so videos open
     * at that quality instead of starting low). Auto: adapt to the connection.
     */
    private fun <B : androidx.media3.common.TrackSelectionParameters.Builder> B.applyQuality(): B = apply {
        val q = Store.quality
        if (q > 0) {
            setMaxVideoSize(Int.MAX_VALUE, q)
            setForceHighestSupportedBitrate(true)
        } else {
            setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
            setForceHighestSupportedBitrate(false)
        }
    }

    private fun showQualityDialog() {
        val p = player ?: return
        val group = p.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO } ?: return
        val options = (0 until group.length)
            .filter { group.isTrackSupported(it) }
            .map { it to group.getTrackFormat(it) }
            .sortedByDescending { it.second.height }
        val labels = listOf(if (Store.quality > 0) "Default (${Store.quality}p)" else "Auto") + options.map { (_, f) ->
            "${f.height}p" + (if (f.frameRate > 30f) "${f.frameRate.toInt()}" else "") +
                (if (f.bitrate > 0) "  (${f.bitrate / 1000} kbps)" else "")
        }
        dev.litetv.ui.GlassAlert.Builder(this)
            .setTitle("Quality")
            .setItems(labels.toTypedArray()) { _, which ->
                val params = p.trackSelectionParameters.buildUpon()
                if (which == 0) params.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                else params.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, options[which - 1].first))
                p.trackSelectionParameters = params.build()
            }
            .show()
    }

    private lateinit var commentsPanel: View
    private var commentsUrl: String? = null

    /** Comments in a panel on the right; the video shrinks beside it and keeps playing. */
    private fun showComments() {
        val u = video?.url ?: url ?: return
        if (commentsPanel.visibility == View.VISIBLE) { closeComments(); return }
        playerView.hideController()
        commentsPanel.visibility = View.VISIBLE
        val box = findViewById<android.widget.LinearLayout>(R.id.comments_box)
        val title = findViewById<TextView>(R.id.comments_title)
        if (commentsUrl != u) {
            commentsUrl = u
            title.text = "Comments"
            findViewById<View>(R.id.comments_scroll).scrollTo(0, 0)
            CommentsDialog.fill(
                this, u, box,
                setTitle = { title.text = it },
                alive = { commentsPanel.visibility == View.VISIBLE && commentsUrl == u },
                textSize = 16f,
            )
        }
        // Focus the first comment (or Close while they load).
        (box.getChildAt(1) ?: findViewById(R.id.comments_close)).requestFocus()
    }

    private fun closeComments() {
        commentsPanel.visibility = View.GONE
        playerView.requestFocus()
        playerView.showController()
    }


    // ---------------------------------------------------------------- recommendations overlay

    private lateinit var recsPanel: View
    private lateinit var recsList: RecyclerView
    private lateinit var recsAdapter: CardAdapter
    private lateinit var laterBtn: TextView
    private lateinit var subscribeBtn: TextView

    private fun setUpRecs() {
        recsPanel = findViewById(R.id.recs_panel)
        recsList = findViewById(R.id.recs_list)
        laterBtn = findViewById(R.id.btn_later)
        subscribeBtn = findViewById(R.id.btn_subscribe)
        recsAdapter = CardAdapter(
            onClick = { c ->
                saveProgress()
                closeRecs(showControls = false)
                playUrl(c.url, c.title)
            },
            onLongClick = { c -> dev.litetv.ui.Nav.menu(this, c) },
            fixedWidthPx = ((if (dev.litetv.ui.Device.isTv(this)) 220 else 160) * resources.displayMetrics.density).toInt(),
        )
        recsList.layoutManager = dev.litetv.ui.RowLayoutManager(this)
        recsList.adapter = recsAdapter
        recsList.itemAnimator = null

        laterBtn.setOnClickListener {
            val v = video ?: return@setOnClickListener
            val on = !Store.isLater(v.url)
            Store.setLater(v.toCard(player?.currentPosition ?: 0), on)
            toast(if (on) "Saved to Watch later" else "Removed from Watch later")
            updateRecActions()
        }
        findViewById<View>(R.id.btn_playlist).setOnClickListener {
            val v = video ?: return@setOnClickListener
            dev.litetv.ui.Nav.addToPlaylist(this, v.toCard())
        }
        subscribeBtn.setOnClickListener {
            val v = video ?: return@setOnClickListener
            val ch = v.uploaderUrl ?: return@setOnClickListener
            val on = !Store.isSubscribed(ch)
            Store.setSubscribed(Card(Card.CHANNEL, ch, v.uploader, channelUrl = ch, channelName = v.uploader), on)
            toast(if (on) "Subscribed to ${v.uploader}" else "Unsubscribed from ${v.uploader}")
            updateRecActions()
        }
        findViewById<View>(R.id.btn_info).setOnClickListener {
            val v = video ?: return@setOnClickListener
            val info = listOfNotNull(
                v.uploader.ifBlank { null },
                v.views.takeIf { it >= 0 }?.let { Fmt.views(it, v.live) },
                v.date,
                v.likes.takeIf { it >= 0 }?.let { Fmt.count(it) + " likes" },
            ).joinToString(" • ")
            dev.litetv.ui.GlassAlert.Builder(this).setTitle(v.title)
                .setMessage(if (info.isEmpty()) v.description else "$info\n\n${v.description}")
                .setPositiveButton("Close", null).show()
        }
        findViewById<View>(R.id.btn_recs_close).setOnClickListener { closeRecs() }
        // Touch screens have no Down key: a button in the top bar opens the panel.
        findViewById<View>(R.id.btn_recs).apply {
            visibility = if (dev.litetv.ui.Device.isTv(this@PlayerActivity)) View.GONE else View.VISIBLE
            setOnClickListener { showRecs() }
        }
        findViewById<View>(R.id.btn_start_over).setOnClickListener {
            player?.seekTo(0)
            player?.play()
            closeRecs()
        }
    }

    private fun updateRecActions() {
        val v = video
        laterBtn.text = if (v != null && Store.isLater(v.url)) "Saved ✓" else "Watch later"
        val ch = v?.uploaderUrl
        subscribeBtn.visibility = if (ch == null || Store.kids) View.GONE else View.VISIBLE
        subscribeBtn.text = if (ch != null && Store.isSubscribed(ch)) "Subscribed ✓" else "Subscribe"
    }

    private fun updateRecs() {
        phoneUi?.setRelated(related)
        if (!::recsAdapter.isInitialized) return
        recsAdapter.submit(related.take(30))
        val empty = related.isEmpty()
        findViewById<TextView>(R.id.recs_empty).apply {
            visibility = if (empty) View.VISIBLE else View.GONE
            text = if (video == null || video?.live == false) "Finding videos like this one…" else "No recommendations for live videos."
        }
        recsList.visibility = if (empty) View.GONE else View.VISIBLE
    }

    /** Down: videos like this one, over the picture; playback carries on underneath. */
    private fun showRecs() {
        if (commentsPanel.visibility == View.VISIBLE) closeComments()
        playerView.hideController()
        preview.hide()
        updateRecs()
        updateRecActions()
        recsPanel.visibility = View.VISIBLE
        recsList.scrollToPosition(0)
        recsList.post {
            val first = recsList.getChildAt(0)
            if (first != null && recsList.visibility == View.VISIBLE) first.requestFocus() else laterBtn.requestFocus()
        }
    }

    private fun closeRecs(showControls: Boolean = true) {
        recsPanel.visibility = View.GONE
        playerView.requestFocus()
        if (showControls) playerView.showController()
    }

    /** Keys while the recommendations are open. */
    private fun recsKey(event: KeyEvent, p: ExoPlayer): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            KeyEvent.KEYCODE_BACK -> { if (event.action == KeyEvent.ACTION_UP) closeRecs(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (down) { if (p.playWhenReady) p.pause() else p.play() }; return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { if (down) p.play(); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (down) p.pause(); return true }
            KeyEvent.KEYCODE_DPAD_UP -> {
                // Up from the buttons row (or with nothing focused there) closes the panel.
                val f = currentFocus
                if (f == null || !isInside(f, recsPanel) || isInside(f, findViewById(R.id.recs_actions))) {
                    if (down && event.repeatCount == 0) closeRecs()
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> if (isInside(currentFocus, recsList)) return true
        }
        if (!isInside(currentFocus, recsPanel) && down) {
            // Focus slipped out of the panel: bring it back instead of acting on the video.
            (recsList.getChildAt(0) ?: laterBtn).requestFocus()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------------------------------------------------------------- chapters

    private fun chapters(): List<Chapter> = video?.chapters.orEmpty()

    private fun chapterAt(posMs: Long): Chapter? = chapters().lastOrNull { it.startMs <= posMs }

    private fun setUpChapters(v: Video) {
        findViewById<View>(R.id.btn_chapters).visibility = if (v.chapters.isNotEmpty()) View.VISIBLE else View.GONE
        val starts = v.chapters.map { it.startMs }.filter { it > 0 }
        if (starts.isEmpty()) {
            playerView.setExtraAdGroupMarkers(null, null)
            chapterText.visibility = View.GONE
        } else {
            // Chapter starts are drawn as markers on the progress bar.
            playerView.setExtraAdGroupMarkers(starts.toLongArray(), BooleanArray(starts.size))
        }
    }

    private val chapterTick = object : Runnable {
        override fun run() {
            val c = player?.let { chapterAt(it.currentPosition) }
            chapterText.text = c?.title ?: ""
            chapterText.visibility = if (c == null || c.title.isEmpty()) View.GONE else View.VISIBLE
            if (playerView.isControllerFullyVisible) handler.postDelayed(this, 1000)
        }
    }

    private fun jumpChapter(dir: Int) {
        val p = player ?: return
        val list = chapters()
        val pos = p.currentPosition
        val cur = list.indexOfLast { it.startMs <= pos }.coerceAtLeast(0)
        val target = if (dir > 0) list.getOrNull(cur + 1) ?: return
        else {
            // Like a CD player: back goes to the start of this chapter, unless we're at its start.
            if (pos - list[cur].startMs > 3000) list[cur] else list.getOrNull(cur - 1) ?: list[0]
        }
        p.seekTo(target.startMs)
        playerView.showController()
        showPreview(target.startMs, 1500)
    }

    private fun showChaptersDialog() {
        val list = chapters()
        if (list.isEmpty()) return
        val cur = player?.let { p -> list.indexOfLast { it.startMs <= p.currentPosition } } ?: -1
        val labels = list.map { Fmt.duration(it.startMs / 1000).ifEmpty { "0:00" } + "   " + it.title }
        dev.litetv.ui.GlassAlert.Builder(this).setTitle("Chapters")
            .setSingleChoiceItems(labels.toTypedArray(), cur) { d, w ->
                d.dismiss()
                player?.seekTo(list[w].startMs)
                playerView.showController()
            }.show()
    }

    private fun showPreview(posMs: Long, hideAfterMs: Long) {
        val d = player?.duration?.takeIf { it > 0 } ?: video?.duration?.times(1000) ?: 0L
        preview.show(posMs, d, timeBar, chapterAt(posMs)?.title, hideAfterMs)
    }

    // ---------------------------------------------------------------- audio only

    private fun toggleAudioOnly() {
        Store.audioOnly = !Store.audioOnly
        val p = player
        if (p != null) {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, Store.audioOnly).build()
        }
        if (Store.audioOnly) video?.let { loadArtwork(it) } else playerView.defaultArtwork = null
        toast(if (Store.audioOnly) "Audio only: uses much less data" else "Video on")
        scheduleDim()
    }

    /** Shows the thumbnail while only the sound plays. */
    private fun loadArtwork(v: Video) {
        val url = v.bigThumb ?: v.thumb ?: return
        lifecycleScope.launch {
            val d = imageLoader.execute(ImageRequest.Builder(this@PlayerActivity).data(url).build()).drawable
            if (video === v) playerView.defaultArtwork = d
        }
    }

    private val dimRunnable = Runnable {
        if (phoneUi == null && Store.audioOnly && player?.isPlaying == true && upNext.visibility != View.VISIBLE &&
            recsPanel.visibility != View.VISIBLE
        ) {
            playerView.hideController()
            dim.visibility = View.VISIBLE
        }
    }

    private fun scheduleDim() {
        handler.removeCallbacks(dimRunnable)
        if (Store.audioOnly) handler.postDelayed(dimRunnable, 30_000)
    }

    // ---------------------------------------------------------------- sleep timer

    private val sleepRunnable = Runnable {
        sleepAt = 0
        player?.pause()
        toast("Sleep timer: paused")
    }

    private fun sleepLabel(): String = when {
        sleepAfterVideo -> "end of video"
        sleepAt > 0 -> "${((sleepAt - SystemClock.elapsedRealtime()) / 60_000 + 1).coerceAtLeast(1)} min left"
        else -> "Off"
    }

    private fun armSleep() {
        handler.removeCallbacks(sleepRunnable)
        val left = sleepAt - SystemClock.elapsedRealtime()
        if (sleepAt > 0) handler.postDelayed(sleepRunnable, left.coerceAtLeast(0))
    }

    private fun showSleepDialog() {
        val mins = listOf(0, 15, 30, 45, 60, 90, 120)
        val labels = mins.map { if (it == 0) "Off" else "$it minutes" } + "End of this video"
        dev.litetv.ui.GlassAlert.Builder(this).setTitle("Sleep timer").setItems(labels.toTypedArray()) { _, w ->
            sleepAfterVideo = w == mins.size
            sleepAt = if (w in 1 until mins.size) SystemClock.elapsedRealtime() + mins[w] * 60_000L else 0
            armSleep()
            toast(if (w == 0) "Sleep timer off" else "Sleep timer: ${labels[w].lowercase()}")
        }.show()
    }

    override fun onResume() {
        super.onResume()
        ownLeave = false
        armSleep()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(sleepRunnable)
    }

    // ---------------------------------------------------------------- keys

    private fun isInside(v: View?, parent: View): Boolean {
        var x: View? = v
        while (x != null) {
            if (x === parent) return true
            x = x.parent as? View
        }
        return false
    }

    /** Focuses the first visible button in the top bar (Channel, CC, Audio, Speed, Quality). */
    private fun focusTopBar() {
        val bar = findViewById<android.view.ViewGroup>(R.id.top_buttons) ?: return
        for (i in 0 until bar.childCount) {
            val c = bar.getChildAt(i)
            if (c.visibility == View.VISIBLE && c.isFocusable) { c.requestFocus(); return }
        }
    }

    private fun togglePlay(p: ExoPlayer) {
        when {
            p.playbackState == Player.STATE_ENDED -> { p.seekTo(0); p.play() }
            p.playWhenReady -> p.pause()
            else -> p.play()
        }
        playerView.showController()
    }

    private var lastTouchAt = 0L

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        lastTouchAt = SystemClock.uptimeMillis()
        if (blackout != null) { if (ev.actionMasked == android.view.MotionEvent.ACTION_UP) screenOff(false); return true }
        if (inPip) return super.dispatchTouchEvent(ev)
        if (mini?.onTouch(ev) == true) { gestures?.cancel(); return true }
        if (gestures?.onTouch(ev) == true) return true
        return super.dispatchTouchEvent(ev)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && mini?.isMini != true) updateSystemBars()
    }

    /**
     * Upright on a phone, the status bar and the Back/Home/Recents buttons stay; the page makes room
     * for them. Sideways they hide for the video (swipe from an edge to see them).
     */
    private fun updateSystemBars() {
        val c = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        if (phoneUi != null) {
            @Suppress("DEPRECATION")
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
        if (phoneUi?.portrait == true) {
            c.isAppearanceLightStatusBars = false
            c.isAppearanceLightNavigationBars = false
            c.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            return
        }
        c.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
    }

    /** TV: the title gets the whole width, with the channel under it and the buttons on their own row. */
    private fun roomyTvTitle() {
        val d = resources.displayMetrics.density
        (topBar as android.widget.LinearLayout).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.START
            setPadding(paddingLeft, paddingTop, paddingRight, (56 * d).toInt())
        }
        (titleText.parent as View).layoutParams = android.widget.LinearLayout.LayoutParams(-1, -2)
        titleText.isSingleLine = false
        titleText.maxLines = 2
        titleText.textSize = 22f
        titleText.typeface = android.graphics.Typeface.DEFAULT_BOLD
        for (t in listOf(titleText, findViewById(R.id.byline), chapterText)) t.setShadowLayer(4 * d, 0f, d, 0xCC000000.toInt())
        findViewById<View>(R.id.top_scroll).layoutParams = android.widget.LinearLayout.LayoutParams(-2, -2).apply {
            marginStart = (-10 * d).toInt() // the first button's own margin: line it up with the title
            topMargin = (6 * d).toInt()
        }
    }

    private fun showByline(v: Video) {
        val parts = listOfNotNull(
            v.uploader.takeIf { it.isNotBlank() },
            v.views.takeIf { it >= 0 }?.let { Fmt.views(it, v.live) },
            v.date?.let { Fmt.ago(it) ?: it }?.takeIf { it.isNotBlank() },
        )
        findViewById<TextView>(R.id.byline).apply {
            text = parts.joinToString("  •  ")
            visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    /** Phones: smaller centre buttons, no gear (Quality & more covers it), quiet white seek bar. */
    private fun compactPhoneControls() {
        if (dev.litetv.ui.Device.isTv(this)) return
        playerView.findViewById<View>(androidx.media3.ui.R.id.exo_settings)?.visibility = View.GONE
        // Slim bottom strip: time sits just under the seek bar, no heavy black band.
        val d = resources.displayMetrics.density
        playerView.findViewById<View>(androidx.media3.ui.R.id.exo_bottom_bar)?.apply {
            setBackgroundColor(0)
            layoutParams = layoutParams.apply { height = (40 * d).toInt() }
        }
        // Time centred in the strip under the seek bar.
        playerView.findViewById<View>(androidx.media3.ui.R.id.exo_time)?.apply {
            setPadding(paddingLeft, 0, paddingRight, 0)
            (layoutParams as? android.widget.FrameLayout.LayoutParams)?.let {
                it.gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
                it.topMargin = 0; it.bottomMargin = 0
                it.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                layoutParams = it
            }
        }
        playerView.findViewById<View>(androidx.media3.ui.R.id.exo_progress)?.apply {
            (layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { it.bottomMargin = (22 * d).toInt(); layoutParams = it }
        }
        playerView.findViewById<View>(androidx.media3.ui.R.id.exo_center_controls)?.apply { scaleX = 0.72f; scaleY = 0.72f }
        timeBar?.apply {
            setPlayedColor(0xFFFFFFFF.toInt()); setScrubberColor(0xFFFFFFFF.toInt())
            setBufferedColor(0x66FFFFFF); setUnplayedColor(0x33FFFFFF)
            setAdMarkerColor(0x99FFFFFF.toInt()); setPlayedAdMarkerColor(0x66000000)
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        phoneUi?.applyOrientation()
        gestures?.cancel()
        if (phoneUi?.portrait == true) playerView.resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        updateSystemBars()
    }

    private var blackout: View? = null
    private var session: androidx.media3.session.MediaSession? = null

    /** TV: keep watching in a small box while browsing LiteTV (see [MiniHost]). */
    private fun canMini() = dev.litetv.ui.Device.isTv(this)

    private fun enterMini() {
        val p = player ?: return
        val v = video ?: return
        saveProgress()
        // Hand the playing player over without stopping it.
        handler.removeCallbacks(sponsorTick)
        cancelCountdown()
        playerView.player = null
        p.removeListener(listener)
        session?.release(); session = null
        player = null
        MiniHost.start(p, v.toCard(p.currentPosition), this)
        val alone = isTaskRoot // opened from a link: there's no LiteTV screen behind it
        if (alone) startActivity(Intent(this, dev.litetv.ui.MainActivity::class.java))
        finish()
    }

    /** TV "Screen off": the picture goes black (sound keeps playing) until any button is pressed. */
    private fun screenOff(on: Boolean) {
        val root = findViewById<android.view.ViewGroup>(android.R.id.content)
        if (on) {
            if (blackout != null) return
            playerView.hideController()
            blackout = View(this).apply { setBackgroundColor(android.graphics.Color.BLACK); isClickable = true }
                .also { root.addView(it, android.view.ViewGroup.LayoutParams(-1, -1)) }
            // Lowest backlight too, on TVs that let apps set it.
            window.attributes = window.attributes.apply { screenBrightness = 0f }
        } else {
            blackout?.let { root.removeView(it) }
            blackout = null
            window.attributes = window.attributes.apply {
                screenBrightness = android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (blackout != null) {
            // Any button wakes the picture; that press does nothing else.
            if (event.action == KeyEvent.ACTION_UP) screenOff(false)
            return true
        }
        if (dev.litetv.ui.GlassAlert.isShowing(this)) return super.dispatchKeyEvent(event)
        // Phone held sideways: Back returns to the upright layout first.
        if (event.keyCode == KeyEvent.KEYCODE_BACK && phoneUi?.portrait == false &&
            commentsPanel.visibility != View.VISIBLE && recsPanel.visibility != View.VISIBLE &&
            upNext.visibility != View.VISIBLE
        ) {
            if (event.action == KeyEvent.ACTION_UP) phoneUi?.onBack()
            return true
        }
        val p = player
        // Audio-only dimmed screen: the first key just wakes it up.
        if (dim.visibility == View.VISIBLE) {
            if (event.action == KeyEvent.ACTION_UP) { dim.visibility = View.GONE; scheduleDim() }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN) scheduleDim()
        if (upNext.visibility == View.VISIBLE && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER && event.keyCode != KeyEvent.KEYCODE_ENTER
        ) {
            // Any navigation while the countdown runs means the user wants to choose.
            if (countdown > 0) cancelCountdown().also { countdown = 0 }
            return super.dispatchKeyEvent(event)
        }
        if (upNext.visibility == View.VISIBLE || errorBox.visibility == View.VISIBLE) return super.dispatchKeyEvent(event)
        if (p == null) return super.dispatchKeyEvent(event)

        if (recsPanel.visibility == View.VISIBLE) return recsKey(event, p)
        val down = event.action == KeyEvent.ACTION_DOWN
        // Comments panel: Back closes it; with focus in it, up/down read and left/right still skip.
        if (commentsPanel.visibility == View.VISIBLE) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) closeComments()
                return true
            }
            if (isInside(currentFocus, commentsPanel)) {
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (down) {
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) p.seekBack() else p.seekForward()
                        showPreview(p.currentPosition, 1500)
                    }
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }
        // While a top-bar button has focus, the D-pad moves between those buttons and OK presses
        // them; Down goes back to the video.
        if (topBar.visibility == View.VISIBLE && isInside(currentFocus, topBar)) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (down) { playerView.requestFocus(); playerView.showController() }
                return true
            }
            // Back leaves the buttons (and hides the controls) instead of closing the video.
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) { playerView.requestFocus(); playerView.hideController() }
                return true
            }
            if (down) playerView.showController() // keep the controls up while choosing
            return super.dispatchKeyEvent(event)
        }

        when (event.keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_INFO -> {
                if (down) showOptions(); return true
            }
            KeyEvent.KEYCODE_CAPTIONS -> { if (down) showCaptionsDialog(); return true }
            // Chapters: channel up/down and next/previous keys jump between them.
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP -> if (chapters().isNotEmpty()) {
                if (down) jumpChapter(+1); return true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN -> if (chapters().isNotEmpty()) {
                if (down) jumpChapter(-1); return true
            }
            // Left/right always skip (holding the key keeps skipping).
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (down) {
                    if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) p.seekBack() else p.seekForward()
                    playerView.showController()
                    showPreview(p.currentPosition, 1500)
                }
                return true
            }
            // OK / play-pause: start and stop.
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                if (down && event.repeatCount == 0) togglePlay(p)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { if (down) { p.play(); playerView.showController() }; return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (down) { p.pause(); playerView.showController() }; return true }
            // Up: the buttons along the top (Chapters is one of them when the video has any).
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (down && event.repeatCount == 0) {
                    playerView.showController(); focusTopBar()
                }
                return true
            }
            // Down: recommendations over the video (it keeps playing).
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (down && event.repeatCount == 0 && video != null) showRecs()
                return true
            }
        }
        // First BACK hides the controls, playing or paused; second BACK leaves the player.
        if (phoneUi == null && event.keyCode == KeyEvent.KEYCODE_BACK && playerView.isControllerFullyVisible) {
            if (event.action == KeyEvent.ACTION_UP) playerView.hideController()
            return true
        }
        return playerView.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
    }

    companion object {
        /** Sleep timer survives moving to the next video (elapsedRealtime deadline, 0 = off). */
        private var sleepAt = 0L
        private var sleepAfterVideo = false

        private const val EXTRA_URL = "url"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_QUEUE = "queue"
        private const val EXTRA_INDEX = "index"
        private const val EXTRA_FROM_START = "from_start"
        private const val EXTRA_RETURN = "return"

        /** Phones (Android 11+) get the player that can shrink into a mini player. */
        fun playerClass(ctx: Context): Class<out PlayerActivity> =
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R && dev.litetv.ui.Device.isPhone(ctx))
                PhonePlayerActivity::class.java else PlayerActivity::class.java

        fun intent(ctx: Context, url: String, title: String? = null, fromStart: Boolean = false) =
            Intent(ctx, playerClass(ctx))
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_FROM_START, fromStart)

        /** Plays [urls] in order, starting at [index] (playlists). */
        fun queueIntent(ctx: Context, urls: List<String>, index: Int) =
            Intent(ctx, playerClass(ctx))
                .putStringArrayListExtra(EXTRA_QUEUE, ArrayList(urls))
                .putExtra(EXTRA_INDEX, index)
    }
}
