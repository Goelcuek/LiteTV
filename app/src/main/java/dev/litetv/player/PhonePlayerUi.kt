package dev.litetv.player

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.CircleCropTransformation
import dev.litetv.R
import dev.litetv.data.Card
import dev.litetv.data.Fmt
import dev.litetv.data.Store
import dev.litetv.data.Video
import dev.litetv.ui.CardAdapter
import dev.litetv.ui.Nav

/**
 * Phone player. Held upright: the video sits at the top and the details, actions, comments and
 * up-next videos scroll underneath (like phone video apps). Turned sideways or after the fullscreen
 * button: the video fills the screen, with the TV-style overlays.
 */
class PhonePlayerUi(
    private val a: Activity,
    private val root: FrameLayout,
    private val videoArea: FrameLayout,
    private val commentsPanel: View,
    private val hooks: Hooks,
) {
    interface Hooks {
        fun play(c: Card)
        fun showComments()
        fun showOptions()
        fun toggleAudioOnly()
        fun currentPositionMs(): Long
        fun playerView(): View
        fun videoView(): View?
    }

    private val d = a.resources.displayMetrics.density
    private val row = videoArea.parent as LinearLayout
    private val area = FrameLayout(a)
    private val info: View = LayoutInflater.from(a).inflate(R.layout.player_phone_info, area, false)
    private val list = RecyclerView(a)
    private val cards = CardAdapter({ hooks.play(it) }, { Nav.menu(a, it) })
    private val ambient = dev.litetv.ui.AmbientView(a)
    private val reflections = dev.litetv.ui.Reflections(a)
    private var video: Video? = null
    private var expanded = false
    /** Room for the status bar or camera notch, and for the phone's navigation buttons. */
    private var topInset = 0
    private var bottomInset = 0
    /** Dark backing for the navigation buttons, over whatever scrolls under them. */
    private val navStrip = View(a).apply { setBackgroundColor(0xD9000000.toInt()) }

    /** Buttons over the video while the controls are showing. */
    private val overlay = FrameLayout(a).apply { visibility = View.GONE }
    private val fullBtn = icon(R.drawable.ic_fullscreen)
    private lateinit var moreWrap: View
    private lateinit var fullWrap: View

    val portrait get() = a.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    init {
        a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER

        list.layoutManager = LinearLayoutManager(a)
        list.itemAnimator = null
        list.clipToPadding = false
        list.setPadding(0, 0, 0, (24 * d).toInt())
        list.adapter = ConcatAdapter(HeaderAdapter(), cards)
        area.background = dev.litetv.ui.Device.themed(a, R.attr.ltPageBg)
        ambient.strong = true
        area.addView(ambient, FrameLayout.LayoutParams(-1, -1))
        area.addView(reflections, FrameLayout.LayoutParams(-1, -1))
        ambient.reflections = reflections
        ambient.follow { hooks.videoView() }
        area.addView(list, FrameLayout.LayoutParams(-1, -1))
        area.addView(navStrip, FrameLayout.LayoutParams(-1, 0, Gravity.BOTTOM))
        root.addView(area, root.childCount - 1) // below the audio-only dim layer

        // Overlay buttons: collapse (top left), options + fullscreen (top right).
        val back = icon(R.drawable.ic_expand_more).apply { setOnClickListener { onBack() || run { a.finish(); true } } }
        val more = icon(R.drawable.ic_more_vert).apply { setOnClickListener { hooks.showOptions() } }
        fullBtn.setOnClickListener { setFullscreen(portrait) }
        val m = (8 * d).toInt()
        overlay.addView(glassy(back), FrameLayout.LayoutParams(size(), size(), Gravity.TOP or Gravity.START).apply { setMargins(m, m, m, m) })
        moreWrap = glassy(more)
        fullWrap = glassy(fullBtn)
        overlay.addView(moreWrap, FrameLayout.LayoutParams(size(), size(), Gravity.TOP or Gravity.END))
        overlay.addView(fullWrap, FrameLayout.LayoutParams(size(), size(), Gravity.TOP or Gravity.END))
        videoArea.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        // The screen reaches behind the system bars; the layout below keeps clear of them.
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(a.window, false)
        @Suppress("DEPRECATION")
        a.window.statusBarColor = 0
        @Suppress("DEPRECATION")
        a.window.navigationBarColor = 0
        if (android.os.Build.VERSION.SDK_INT >= 29) a.window.isNavigationBarContrastEnforced = false
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            if (!mini) { // the small mini player window has no bars of its own
                val i = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                topInset = i.top
                bottomInset = i.bottom
                applyOrientation()
            }
            insets
        }
        bindActions()
        dev.litetv.ui.Device.scaleButtons(
            dev.litetv.ui.Device.playerScale(), v<View>(R.id.pi_likes).parent as View, v(R.id.pi_subscribe),
        )
        // After sizing: the buttons and cards under the video become glass that mirrors it.
        val chips = v<View>(R.id.pi_likes).parent as ViewGroup
        (0 until chips.childCount).map { chips.getChildAt(it) }.forEach { reflections.glaze(it, 0f, 10f) }
        reflections.glaze(v(R.id.pi_desc), 22f, 16f)
        reflections.glaze(v(R.id.pi_comments), 22f, 16f)
        applyOrientation()
    }

    private fun size() = (44 * d * dev.litetv.ui.Device.playerScale()).toInt()

    private fun icon(res: Int) = ImageView(a).apply {
        setImageResource(res)
        setBackgroundResource(R.drawable.scrim_round)
        val p = (10 * d).toInt()
        setPadding(p, p, p, p)
        isClickable = true
    }

    /** Liquid glass: the button is a glass bead over the playing video (Android 12+, texture video). */
    private fun glassy(btn: ImageView): View {
        if (dev.litetv.data.Store.theme != 1) return btn
        val g = dev.litetv.ui.GlassFrameLayout(a)
        val live = dev.litetv.ui.GlassPainter.SUPPORTED && hooks.videoView() is android.view.TextureView
        btn.background = null
        g.isClickable = false
        g.addView(btn, FrameLayout.LayoutParams(-1, -1))
        if (live) g.glass.apply {
            source = hooks.playerView(); radiusPx = size() / 2f; tint = 0x33000000; blurDp = 10f; lensDp = 8f
            pageColor = 0xFF000000.toInt(); on = true
        } else {
            g.setBackgroundResource(R.drawable.glass_round_video)
        }
        return g
    }

    /**
     * Sideways: ⋮ alone at the top right (the title and buttons bar fits between it and ⌄) and the
     * fullscreen button at the bottom right by the seek bar. Upright: ⋮ and fullscreen side by side.
     */
    private fun topBarPad(on: Boolean) {
        val m = (8 * d).toInt()
        if (::fullWrap.isInitialized) {
            moreWrap.layoutParams = (moreWrap.layoutParams as FrameLayout.LayoutParams).apply {
                setMargins(m, m, if (on) m else size() + 2 * m, m)
            }
            fullWrap.layoutParams = (fullWrap.layoutParams as FrameLayout.LayoutParams).apply {
                if (on) {
                    width = (36 * d).toInt(); height = width
                    gravity = Gravity.BOTTOM or Gravity.END
                    // Just above the seek bar (its line sits ~46dp up), not on it.
                    setMargins(m, m, m, (60 * d).toInt())
                } else {
                    width = size(); height = size()
                    gravity = Gravity.TOP or Gravity.END
                    setMargins(m, m, m, m)
                }
            }
            (fullWrap as? dev.litetv.ui.GlassFrameLayout)?.glass?.radiusPx = fullWrap.layoutParams.width / 2f
        }
        val bar = a.findViewById<View>(R.id.top_bar) ?: return
        val start = if (on) size() + 2 * m else (32 * d).toInt()
        val end = if (on) size() + 2 * m else (32 * d).toInt()
        bar.setPaddingRelative(start, bar.paddingTop, end, bar.paddingBottom)
    }

    /** Liquid glass: the player's pill buttons become glass over the video too, like ⋮ and fullscreen. */
    fun glassPills(row: android.view.ViewGroup) {
        if (dev.litetv.data.Store.theme != 1) return
        if (!(dev.litetv.ui.GlassPainter.SUPPORTED && hooks.videoView() is android.view.TextureView)) return
        for (i in 0 until row.childCount) {
            dev.litetv.ui.GlassUi.wrap(row.getChildAt(i), hooks.playerView(), blurDp = 10f, lensDp = 6f)
        }
    }

    /** The video (with its overlay) and the details under it, for the mini player. */
    val videoRow: View get() = row
    val details: View get() = area
    private var mini = false

    /** Mini player: the video fills the (small) window and nothing else shows. */
    fun setMini(on: Boolean) {
        mini = on
        if (on) {
            row.layoutParams = FrameLayout.LayoutParams(-1, -1)
            area.visibility = View.GONE
            overlay.visibility = View.GONE
        } else applyOrientation()
    }

    /** Lays the screen out for the current orientation (call on every configuration change). */
    fun applyOrientation() {
        if (mini) return
        val w = a.resources.displayMetrics.widthPixels
        if (portrait) {
            val h = w * 9 / 16
            row.layoutParams = FrameLayout.LayoutParams(-1, h, Gravity.TOP).apply { topMargin = topInset }
            area.layoutParams = FrameLayout.LayoutParams(-1, -1).apply { topMargin = topInset + h }
            area.visibility = View.VISIBLE
            moveComments(intoArea = true)
            bottomRoom(bottomInset)
            fullBtn.setImageResource(R.drawable.ic_fullscreen)
            topBarPad(false)
        } else {
            topBarPad(true)
            row.layoutParams = FrameLayout.LayoutParams(-1, -1)
            area.visibility = View.GONE
            moveComments(intoArea = false)
            bottomRoom(0)
            fullBtn.setImageResource(R.drawable.ic_fullscreen_exit)
        }
    }

    /** The last video and the last comment can scroll clear of the navigation buttons. */
    private fun bottomRoom(px: Int) {
        val pad = (24 * d).toInt() + px
        list.setPadding(0, 0, 0, pad)
        commentsPanel.findViewById<View>(R.id.comments_scroll)?.let { it.setPadding(it.paddingLeft, it.paddingTop, it.paddingRight, pad) }
        // Gesture navigation is only a thin line: no backing needed.
        navStrip.visibility = if (px > 32 * d) View.VISIBLE else View.GONE
        navStrip.layoutParams = FrameLayout.LayoutParams(-1, px, Gravity.BOTTOM)
    }

    /** Upright, comments replace the details under the video; sideways they sit beside it. */
    private fun moveComments(intoArea: Boolean) {
        val parent = commentsPanel.parent as ViewGroup
        if (intoArea && parent !== area) {
            parent.removeView(commentsPanel)
            area.addView(commentsPanel, FrameLayout.LayoutParams(-1, -1))
        } else if (!intoArea && parent !== row) {
            parent.removeView(commentsPanel)
            row.addView(commentsPanel, LinearLayout.LayoutParams((400 * d).toInt(), -1))
        }
    }

    private fun setFullscreen(on: Boolean) {
        a.requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
    }

    /** Back while sideways goes back to upright first. */
    fun onBack(): Boolean {
        if (portrait) return false
        setFullscreen(false)
        return true
    }

    /** Controls shown/hidden: show our overlay buttons with them. */
    fun onControls(visible: Int) {
        overlay.visibility = visible
    }

    // ---------------------------------------------------------------- content

    fun reset(title: String?) {
        video = null
        expanded = false
        cards.submit(emptyList())
        v<TextView>(R.id.pi_title).text = title ?: ""
        v<TextView>(R.id.pi_meta).text = ""
        v<TextView>(R.id.pi_channel).text = ""
        v<TextView>(R.id.pi_subs).text = ""
        v<TextView>(R.id.pi_desc).visibility = View.GONE
        v<TextView>(R.id.pi_likes).text = "Like"
        v<View>(R.id.pi_dislikes).visibility = View.GONE
        v<ImageView>(R.id.pi_avatar).setImageDrawable(null)
        list.scrollToPosition(0)
    }

    fun showVideo(x: Video) {
        video = x
        v<TextView>(R.id.pi_title).text = x.title
        v<TextView>(R.id.pi_meta).text = listOfNotNull(
            x.views.takeIf { it >= 0 }?.let { Fmt.views(it, x.live) },
            Fmt.ago(x.date),
        ).joinToString("  ·  ") + "  ...more"
        v<TextView>(R.id.pi_channel).text = x.uploader
        v<TextView>(R.id.pi_subs).text = x.uploaderSubs.takeIf { it >= 0 }?.let { Fmt.count(it) + " subscribers" } ?: ""
        v<ImageView>(R.id.pi_avatar).load(x.uploaderAvatar) { transformations(CircleCropTransformation()) }
        v<TextView>(R.id.pi_likes).text = if (x.likes >= 0) Fmt.count(x.likes) else "Like"
        v<View>(R.id.pi_dislikes).visibility = View.GONE
        v<TextView>(R.id.pi_desc).apply {
            text = x.description
            visibility = if (x.description.isBlank()) View.GONE else View.VISIBLE
            maxLines = 3
        }
        v<View>(R.id.pi_comments).visibility = if (Store.kids || x.live) View.GONE else View.VISIBLE
        ambient.show(x.thumb ?: x.bigThumb)
        updateButtons()
    }

    fun showDislikes(dislikes: Long) {
        val x = video ?: return
        if (x.likes < 0 && dislikes < 0) return
        v<TextView>(R.id.pi_dislikes).apply { text = Fmt.count(dislikes); visibility = View.VISIBLE }
    }

    fun setRelated(related: List<Card>) {
        cards.submit(related.take(30))
        v<View>(R.id.pi_next_label).visibility = if (related.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun updateButtons() {
        val x = video
        v<TextView>(R.id.pi_save).text = if (x != null && Store.isLater(x.url)) "Saved" else "Save"
        v<TextView>(R.id.pi_audio).text = if (Store.audioOnly) "Audio on" else "Audio only"
        val sub = v<TextView>(R.id.pi_subscribe)
        val ch = x?.uploaderUrl
        sub.visibility = if (ch == null || Store.kids) View.GONE else View.VISIBLE
        val on = ch != null && Store.isSubscribed(ch)
        sub.isActivated = on
        sub.text = if (on) "Subscribed" else "Subscribe"
        sub.setTextColor(if (on) 0xFFFFFFFF.toInt() else 0xFF0F0F0F.toInt())
    }

    private fun bindActions() {
        val toggleDesc = View.OnClickListener {
            val desc = v<TextView>(R.id.pi_desc)
            expanded = !expanded
            desc.maxLines = if (expanded) Int.MAX_VALUE else 3
            v<TextView>(R.id.pi_title).maxLines = if (expanded) Int.MAX_VALUE else 2
        }
        v<View>(R.id.pi_title).setOnClickListener(toggleDesc)
        v<View>(R.id.pi_meta).setOnClickListener(toggleDesc)
        v<View>(R.id.pi_desc).setOnClickListener(toggleDesc)
        v<View>(R.id.pi_channel_row).setOnClickListener {
            val x = video ?: return@setOnClickListener
            x.uploaderUrl?.let { a.startActivity(dev.litetv.ui.ChannelActivity.intent(a, it, x.uploader)) }
        }
        v<View>(R.id.pi_subscribe).setOnClickListener {
            val x = video ?: return@setOnClickListener
            val ch = x.uploaderUrl ?: return@setOnClickListener
            Store.setSubscribed(Card(Card.CHANNEL, ch, x.uploader, thumb = x.uploaderAvatar, channelUrl = ch, channelName = x.uploader), !Store.isSubscribed(ch))
            updateButtons()
        }
        v<View>(R.id.pi_save).setOnClickListener {
            val x = video ?: return@setOnClickListener
            Store.setLater(x.toCard(hooks.currentPositionMs()), !Store.isLater(x.url))
            updateButtons()
        }
        v<View>(R.id.pi_playlist).setOnClickListener { video?.let { Nav.addToPlaylist(a, it.toCard()) } }
        v<View>(R.id.pi_share).setOnClickListener {
            val x = video ?: return@setOnClickListener
            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, x.title)
                .putExtra(Intent.EXTRA_TEXT, "https://youtu.be/${x.id}")
            a.startActivity(Intent.createChooser(send, "Share video"))
        }
        v<View>(R.id.pi_audio).setOnClickListener { hooks.toggleAudioOnly(); updateButtons() }
        v<View>(R.id.pi_options).setOnClickListener { hooks.showOptions() }
        v<View>(R.id.pi_comments).setOnClickListener { hooks.showComments() }
    }

    private fun <T : View> v(id: Int): T = info.findViewById(id)

    /** The details block as the first item of the list. */
    private inner class HeaderAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = 1
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            (info.parent as? ViewGroup)?.removeView(info)
            info.layoutParams = RecyclerView.LayoutParams(-1, -2)
            return object : RecyclerView.ViewHolder(info) {}
        }
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {}
        override fun getItemViewType(position: Int) = 0x5EAD
    }
}
