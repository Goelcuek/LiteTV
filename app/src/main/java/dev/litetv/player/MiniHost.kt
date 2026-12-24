package dev.litetv.player

import android.app.Activity
import android.app.Application
import android.graphics.Outline
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.TextView
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import dev.litetv.App
import dev.litetv.data.Card
import dev.litetv.data.Store

/**
 * TV mini player: the video keeps playing in a small box at the bottom right of every LiteTV
 * screen (home, search, channels...) while the remote drives that screen. It works on any TV,
 * without the system's picture-in-picture (which many TVs leave out).
 *
 * The player moves out of PlayerActivity into here; each screen shows it while it's in front.
 * "Now playing" in the TV menu (or picking another video) brings back the full player.
 */
object MiniHost {
    private var player: ExoPlayer? = null
    private var card: Card? = null
    private var session: MediaSession? = null
    private var box: View? = null
    private var view: PlayerView? = null
    private var started = 0
    private val main = Handler(Looper.getMainLooper())

    /** Listeners (the TV menu's "Now playing") told when the mini player comes or goes. */
    val listeners = mutableSetOf<() -> Unit>()

    val active get() = player != null

    /** Call once at app start, so it always knows which screens are showing. */
    fun init(app: Application) = app.registerActivityLifecycleCallbacks(callbacks)

    fun start(p: ExoPlayer, c: Card, activity: Activity) {
        stop()
        player = p
        card = c
        session = runCatching { MediaSession.Builder(App.instance, p).setId("litetv-mini").build() }.getOrNull()
        p.addListener(endListener)
        dev.litetv.data.WatchClock.follow(p) { card?.channelName }
        listeners.forEach { it() }
    }

    /** Stops the mini player, remembering where it got to. */
    fun stop() {
        val p = player ?: return
        val ended = p.playbackState == Player.STATE_ENDED
        card?.let { c ->
            if (ended) Store.setWatched(c.url, true)
            Store.addHistory(c.copy(positionMs = if (ended) 0 else p.currentPosition))
        }
        view?.player = null
        (box?.parent as? ViewGroup)?.removeView(box)
        box = null; view = null
        session?.release(); session = null
        p.removeListener(endListener)
        dev.litetv.data.WatchClock.stop(p)
        p.release()
        player = null
        card = null
        main.removeCallbacks(stopIfHidden)
        listeners.forEach { it() }
    }

    /** Back to the full player, carrying on from the same spot. */
    fun expand(from: Activity) {
        val c = card ?: return
        stop()
        from.startActivity(PlayerActivity.intent(from, c.url, c.title))
    }

    private val endListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED) main.post { stop() }
        }
    }

    private fun attach(a: Activity) {
        val p = player ?: return
        if (a is PlayerActivity) return
        val root = a.findViewById<ViewGroup>(android.R.id.content) ?: return
        if (box?.parent === root) return
        detach()
        val d = a.resources.displayMetrics.density
        val w = (a.resources.displayMetrics.widthPixels * 0.28f).toInt()
        val frame = FrameLayout(a).apply {
            setBackgroundColor(0xFF000000.toInt())
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, 12 * d)
            }
            clipToOutline = true
            elevation = 12 * d
            if (Store.theme == 1 && android.os.Build.VERSION.SDK_INT >= 23) {
                // A lit glass rim around the small player.
                foreground = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 12 * d; setStroke((1.5f * d).toInt(), 0x66FFFFFF)
                }
            }
            isFocusable = false
        }
        val pv = PlayerView(a).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            isFocusable = false
        }
        frame.addView(pv, FrameLayout.LayoutParams(-1, -1))
        val hint = TextView(a).apply {
            text = "Now playing · menu → Now playing"
            textSize = 11f
            setTextColor(0xCCFFFFFF.toInt())
            if (Store.theme == 1) setBackgroundResource(dev.litetv.R.drawable.glass_badge) else setBackgroundColor(0x99000000.toInt())
            val pd = (6 * d).toInt()
            setPadding(pd, pd / 2, pd, pd / 2)
        }
        frame.addView(hint, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))
        root.addView(frame, FrameLayout.LayoutParams(w, w * 9 / 16, Gravity.BOTTOM or Gravity.END).apply {
            val m = (28 * d).toInt(); setMargins(m, m, m, m)
        })
        pv.player = p
        box = frame; view = pv
    }

    private fun detach() {
        view?.player = null
        (box?.parent as? ViewGroup)?.removeView(box)
        box = null; view = null
    }

    /** Left LiteTV (Home button, another app): stop rather than play on unseen. */
    private val stopIfHidden = Runnable { if (started <= 0) stop() }

    private val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(a: Activity) { if (a is PlayerActivity) stop() else attach(a) }
        override fun onActivityPaused(a: Activity) { if (box?.context === a) detach() }
        override fun onActivityStarted(a: Activity) { started++; main.removeCallbacks(stopIfHidden) }
        override fun onActivityStopped(a: Activity) {
            started = (started - 1).coerceAtLeast(0)
            if (started == 0 && player != null) { main.removeCallbacks(stopIfHidden); main.postDelayed(stopIfHidden, 1500) }
        }
        override fun onActivityCreated(a: Activity, b: Bundle?) {}
        override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
        override fun onActivityDestroyed(a: Activity) {}
    }
}
