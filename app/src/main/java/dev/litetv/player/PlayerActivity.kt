package dev.litetv.player

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.TextView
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
import dev.litetv.R
import dev.litetv.data.Card
import dev.litetv.data.Fmt
import dev.litetv.data.Repo
import dev.litetv.data.Store
import dev.litetv.data.pick
import dev.litetv.ui.ChannelActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType

@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {

    private lateinit var playerView: PlayerView
    private lateinit var loading: ProgressBar
    private lateinit var errorText: TextView
    private lateinit var topBar: View
    private lateinit var titleText: TextView

    private var player: ExoPlayer? = null
    private var info: StreamInfo? = null
    private var url: String? = null
    private var loadJob: Job? = null
    /** Position to restore when the player is re-created (onStart after onStop). */
    private var pendingSeekMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.player)
        loading = findViewById(R.id.loading)
        errorText = findViewById(R.id.error)
        topBar = findViewById(R.id.top_bar)
        titleText = findViewById(R.id.title)

        playerView.setShowShuffleButton(false)
        playerView.setShowNextButton(false)
        playerView.setShowPreviousButton(false)
        playerView.setControllerShowTimeoutMs(4000)
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
            topBar.visibility = v
        })

        findViewById<View>(R.id.btn_quality).setOnClickListener { showQualityDialog() }
        findViewById<View>(R.id.btn_channel).setOnClickListener {
            val i = info ?: return@setOnClickListener
            if (!i.uploaderUrl.isNullOrEmpty()) {
                startActivity(ChannelActivity.intent(this, i.uploaderUrl, i.uploaderName))
            }
        }

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        saveHistory()
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        val u = intent.getStringExtra(EXTRA_URL) ?: intent.dataString ?: run { finish(); return }
        url = u
        info = null
        pendingSeekMs = Store.resumePosition(u)
        retried = false
        titleText.text = intent.getStringExtra(EXTRA_TITLE) ?: ""
        load()
    }

    override fun onStart() {
        super.onStart()
        if (player == null && info != null) {
            createPlayer()
            info?.let { prepare(it) }
        }
    }

    override fun onStop() {
        super.onStop()
        // Free decoders and buffers as soon as we're not visible: important on 1 GB devices.
        saveHistory()
        releasePlayer()
    }

    override fun onDestroy() {
        super.onDestroy()
        loadJob?.cancel()
        releasePlayer()
    }

    private fun createPlayer(): ExoPlayer {
        player?.let { return it }
        val maxHeight = Store.maxHeight
        val trackSelector = DefaultTrackSelector(this).apply {
            parameters = buildUponParameters()
                .setMaxVideoSize(Int.MAX_VALUE, maxHeight)
                .setExceedRendererCapabilitiesIfNecessary(false)
                .build()
        }
        // Small, time-based buffer: quick start, bounded memory.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 40_000,
                /* bufferForPlaybackMs = */ 1_000,
                /* bufferForPlaybackAfterRebufferMs = */ 2_500
            )
            .setTargetBufferBytes(28 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true)

        val p = ExoPlayer.Builder(this, renderers)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .setHandleAudioBecomingNoisy(true)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ true
            )
            .build()
        p.addListener(listener)
        playerView.player = p
        player = p
        return p
    }

    private fun releasePlayer() {
        val p = player ?: return
        if (p.playbackState != Player.STATE_IDLE && p.playbackState != Player.STATE_ENDED) {
            pendingSeekMs = p.currentPosition
        }
        playerView.player = null
        p.removeListener(listener)
        p.release()
        player = null
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            loading.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            if (state == Player.STATE_ENDED) onEnded()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        override fun onPlayerError(error: PlaybackException) {
            // Stream URLs expire after a few hours; one silent reload usually fixes it.
            val p = player
            if (!retried && info != null) {
                retried = true
                pendingSeekMs = p?.currentPosition ?: pendingSeekMs
                info = null
                load()
            } else {
                showError("Playback error: ${error.errorCodeName}")
            }
        }
    }
    private var retried = false

    private fun load() {
        val u = url ?: return
        loadJob?.cancel()
        errorText.visibility = View.GONE
        loading.visibility = View.VISIBLE
        loadJob = lifecycleScope.launch {
            try {
                val i = Repo.stream(u)
                info = i
                titleText.text = i.name
                createPlayer()
                prepare(i)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                showError(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun prepare(i: StreamInfo) {
        lifecycleScope.launch {
            try {
                val source = withContext(Dispatchers.IO) {
                    MediaBuilder.build(i, Store.maxHeight, Store.codec)
                }
                val p = player ?: return@launch
                p.setMediaSource(source, /* resetPosition = */ false)
                val live = i.streamType == StreamType.LIVE_STREAM || i.streamType == StreamType.AUDIO_LIVE_STREAM
                if (!live && pendingSeekMs > 0 && i.duration > 0 && pendingSeekMs < i.duration * 1000 - 10_000) {
                    p.seekTo(pendingSeekMs)
                } else {
                    p.seekTo(0)
                }
                p.prepare()
                p.playWhenReady = true
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                showError(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun onEnded() {
        pendingSeekMs = 0
        saveHistory(finished = true)
        if (!Store.autoplay) return
        val next = info?.relatedItems
            ?.filterIsInstance<StreamInfoItem>()
            ?.firstOrNull { it.streamType == StreamType.VIDEO_STREAM }
            ?: return
        url = next.url
        titleText.text = next.name
        info = null
        retried = false
        pendingSeekMs = 0
        load()
    }

    private fun saveHistory(finished: Boolean = false) {
        val i = info ?: return
        val pos = if (finished) 0 else player?.currentPosition ?: pendingSeekMs
        Store.addHistory(
            Card(
                type = Card.VIDEO,
                url = i.url,
                title = i.name ?: "",
                subtitle = listOfNotNull(i.uploaderName, i.viewCount.takeIf { it >= 0 }?.let { Fmt.views(it, false) })
                    .joinToString(" • "),
                thumb = i.thumbnails.pick(),
                duration = i.duration,
                channelUrl = i.uploaderUrl,
                channelName = i.uploaderName,
                time = System.currentTimeMillis(),
                positionMs = pos,
            )
        )
    }

    private fun showError(msg: String) {
        loading.visibility = View.GONE
        errorText.text = msg
        errorText.visibility = View.VISIBLE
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
                if (which == 0) {
                    params.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                } else {
                    params.setOverrideForType(
                        TrackSelectionOverride(group.mediaTrackGroup, options[which - 1].first)
                    )
                }
                p.trackSelectionParameters = params.build()
            }
            .show()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val p = player
        if (event.action == KeyEvent.ACTION_DOWN && p != null) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_INFO -> {
                    showQualityDialog(); return true
                }
                // With the controller hidden, left/right seek directly (like most TV players).
                KeyEvent.KEYCODE_DPAD_LEFT -> if (!playerView.isControllerFullyVisible) {
                    p.seekBack(); playerView.showController(); return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (!playerView.isControllerFullyVisible) {
                    p.seekForward(); playerView.showController(); return true
                }
            }
        }
        // First BACK hides the controls while playing; second BACK leaves the player.
        if (event.keyCode == KeyEvent.KEYCODE_BACK && playerView.isControllerFullyVisible &&
            p?.isPlaying == true
        ) {
            if (event.action == KeyEvent.ACTION_UP) playerView.hideController()
            return true
        }
        return playerView.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
    }

    companion object {
        private const val EXTRA_URL = "url"
        private const val EXTRA_TITLE = "title"

        fun intent(ctx: Context, url: String, title: String? = null) =
            Intent(ctx, PlayerActivity::class.java)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_TITLE, title)
    }
}
