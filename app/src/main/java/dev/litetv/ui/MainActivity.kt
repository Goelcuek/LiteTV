package dev.litetv.ui

import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import dev.litetv.BuildConfig
import dev.litetv.R
import dev.litetv.data.Card
import dev.litetv.data.Importer
import dev.litetv.data.Repo
import dev.litetv.data.Store
import dev.litetv.data.Profiles
import dev.litetv.net.PhoneServer
import dev.litetv.net.Updater
import dev.litetv.tv.TvHome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : ComponentActivity() {

    private enum class Section { HOME, MUSIC, KIDS, SUBS, LATER, PLAYLISTS, HISTORY, LIBRARY }

    private lateinit var list: RecyclerView
    private lateinit var loading: ProgressBar
    private var swipe: SwipeRefreshLayout? = null
    private lateinit var message: TextView
    private lateinit var nav: ViewGroup
    private lateinit var navViews: Map<Section, View>
    private var lens: TabLens? = null

    /** Phone layout (top bar, vertical feed, bottom tabs) instead of the TV one. */
    private val phone by lazy { Device.isPhone(this) }

    private fun makeRows(onLong: (Card) -> Unit, seeAll: (String, Boolean) -> Boolean = { _, _ -> false }): RowsAdapter =
        if (phone) FeedAdapter({ Nav.open(this, it) }, onLong,
            perRowFor = { if (it == ROW_FOR_YOU) 90 else 8 }, seeAll = seeAll,
            onShort = { cards, i -> Nav.shorts(this, cards, i) })
        else RowAdapter(onClick = { Nav.open(this, it) }, onLongClick = onLong, onPlay = { Nav.play(this, it) })

    private val rowAdapter by lazy {
        makeRows({ Nav.menu(this, it) { refreshLocalRows() } }) { title, open ->
            val target = when (title) {
                ROW_SUBS -> Section.SUBS
                ROW_LATER -> Section.LATER
                ROW_CONTINUE -> Section.HISTORY
                else -> null
            }
            if (open && target != null) show(target)
            target != null
        }
    }

    /** Phone "Library" tab: history, watch later and playlists. */
    private val libraryAdapter by lazy {
        makeRows({ Nav.menu(this, it) { showLibrary() } }) { title, open ->
            val target = when (title) {
                LIB_CONTINUE, LIB_HISTORY -> Section.HISTORY
                ROW_LATER -> Section.LATER
                LIB_PLAYLISTS -> Section.PLAYLISTS
                else -> null
            }
            if (open && target != null) show(target)
            target != null
        }
    }
    /** A section made of rows loaded from YouTube (Music, Kids); loaded once per launch. */
    private inner class Topic(val rows: List<Pair<String, String>>, val empty: String) {
        // On a phone, "See all" on a row searches for more of the same.
        val adapter = makeRows({ Nav.menu(this@MainActivity, it) }) { title, open ->
            val q = rows.firstOrNull { it.first == title }?.second?.takeUnless { it.startsWith("kiosk:") }
            if (open && q != null) {
                startActivity(Intent(this@MainActivity, SearchActivity::class.java).putExtra(SearchActivity.EXTRA_QUERY, q))
            }
            q != null
        }
        var loaded = false
    }

    private val topics by lazy {
        mapOf(
            Section.MUSIC to Topic(Repo.MUSIC_ROWS, "Couldn't load music. Check the connection."),
            Section.KIDS to Topic(Repo.KIDS_ROWS, "Couldn't load kids videos. Check the connection."),
        )
    }

    private val gridAdapter = CardAdapter({ Nav.open(this, it) }, { Nav.menu(this, it) { refreshSection() } })

    private var section = Section.HOME
    private var homeLoaded = false
    private var focusedOnce = false
    private var job: Job? = null
    private var navExpanded = true
    private var navAnim: ValueAnimator? = null
    private var tvChannelPublished = false

    private val rowOrder = listOf(
        ROW_FOR_YOU, ROW_SHORTS, ROW_CONTINUE, ROW_LATER, ROW_SUBS, ROW_CHANNELS,
    ) + Repo.HOME_KIOSKS.map { it.second }

    /** Profile and settings the home screen was built with; rebuilt if they change. */
    private val profileId = Profiles.current().id
    /** Look settings the screen was built with; changing them rebuilds the screen. */
    private var lookSig = ""
    private fun lookSignature() = "${Store.theme}/${Store.cardSize}"
    private var homeSig = ""

    private fun homeSignature() = listOf(
        Store.hideShorts, Store.hideWatched, Store.deArrow, Store.accountHome, dev.litetv.net.TvAuth.signedIn, Store.blockedUrls().size, Store.history().isEmpty(),
        Store.subscriptions().size,
    ).joinToString()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Device.setUpBrowse(this)
        lookSig = lookSignature()
        setContentView(if (phone) R.layout.activity_main_phone else R.layout.activity_main)
        list = findViewById(R.id.list)
        loading = findViewById(R.id.loading)
        message = findViewById(R.id.message)
        nav = findViewById(R.id.nav)
        list.itemAnimator = null
        list.setHasFixedSize(true)
        if (phone) {
            // Smooth scrolling: keep more cards ready off-screen and pre-load the next ones.
            list.setItemViewCacheSize(12)
            styleWordmark()
        }
        timesLeft = dev.litetv.App.instance.timesLeft
        swipe = findViewById<SwipeRefreshLayout?>(R.id.swipe)?.apply {
            setColorSchemeColors(0xFFFFFFFF.toInt())
            setProgressBackgroundColorSchemeColor(0xFF2C2C2E.toInt())
            setOnRefreshListener { pullRefresh() }
        }
        placeSwipeSpinner(0)
        setUpGlass()

        navViews = listOf(
            Section.HOME to R.id.nav_home,
            Section.MUSIC to R.id.nav_music,
            Section.KIDS to R.id.nav_kids,
            Section.SUBS to R.id.nav_subs,
            Section.LATER to R.id.nav_later,
            Section.PLAYLISTS to R.id.nav_playlists,
            Section.HISTORY to R.id.nav_history,
            Section.LIBRARY to R.id.nav_library,
        ).mapNotNull { (s, id) -> findViewById<View>(id)?.let { s to it } }.toMap()
        navViews.forEach { (s, v) -> v.setOnClickListener { show(s); focusContent(); if (v.isInTouchMode) setNavExpanded(false) } }
        // Touch screens: tap the logo to show the menu's labels (phones: back to Home).
        findViewById<View>(R.id.nav_logo).setOnClickListener {
            if (phone) show(Section.HOME) else setNavExpanded(!navExpanded)
        }
        findViewById<View>(R.id.nav_search).setOnClickListener { startActivity(Intent(this, SearchActivity::class.java)) }
        // TV mini player: "Now playing" brings the full player back.
        findViewById<View>(R.id.nav_now)?.let { now ->
            now.setOnClickListener { dev.litetv.player.MiniHost.expand(this) }
            val update = { now.visibility = if (dev.litetv.player.MiniHost.active) View.VISIBLE else View.GONE }
            dev.litetv.player.MiniHost.listeners += update
            nowListener = update
            update()
        }
        findViewById<View>(R.id.nav_settings).setOnClickListener {
            // Kids profiles need the PIN for settings.
            val open = { startActivity(Intent(this, SettingsActivity::class.java)) }
            if (Store.kids) ProfileUi.askPin(this) { open() } else open()
        }
        val kids = Store.kids
        findViewById<View>(R.id.nav_search).visibility = if (kids) View.GONE else View.VISIBLE
        // Kids profiles stay limited to the channels a grown-up chose.
        findViewById<View>(R.id.nav_music).visibility = if (kids) View.GONE else View.VISIBLE
        findViewById<View>(R.id.nav_kids).visibility = if (kids) View.GONE else View.VISIBLE

        // The side menu expands while it has focus and collapses to icons when you leave it.
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
            setNavExpanded(newFocus != null && isInside(newFocus, nav))
            if (newFocus != null && isInside(newFocus, list)) {
                lastContent = newFocus
                glowFor(newFocus)
            }
        }
        // Touch/mouse: tapping the content collapses it too.
        list.setOnTouchListener { _, _ -> setNavExpanded(false); false }

        show(Section.HOME)
        navViews.getValue(Section.HOME).requestFocus()
        // Touch screens start with the menu folded to icons (it never gets focus there).
        if (!phone && nav.isInTouchMode) {
            navExpanded = false
            nav.layoutParams = nav.layoutParams.apply { width = (72 * resources.displayMetrics.density).toInt() }
        }

        lifecycleScope.launch { Updater.checkInBackground(this@MainActivity) }
        showLastCrash()
        // More than one person uses this TV: ask who's watching.
        if (savedInstanceState == null && Profiles.all().size > 1 && !Store.kids) {
            ProfileUi.pick(this) { recreate() }
        }
    }

    private var nowListener: (() -> Unit)? = null

    private val glow = Runnable { glowUrl?.let { findViewById<AmbientView?>(R.id.ambient)?.show(it) } }
    private var glowUrl: String? = null

    /** TV: the top of the page takes on the colours of the selected video, once you rest on it. */
    private fun glowFor(v: View) {
        if (phone) return
        glowUrl = v.getTag(R.id.thumb) as? String ?: return
        list.removeCallbacks(glow)
        list.postDelayed(glow, 220)
    }

    override fun onDestroy() {
        nowListener?.let { dev.litetv.player.MiniHost.listeners -= it }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // Switched profile (e.g. in Settings): start over with that profile's data.
        if (Profiles.current().id != profileId || lookSignature() != lookSig) { recreate(); return }
        if (homeLoaded && homeSignature() != homeSig) {
            // A setting that changes what's shown (hide Shorts, history cleared, …): rebuild home.
            homeLoaded = false
            recsJob?.cancel(); remoteJob?.cancel()
            rowAdapter.submit(emptyList())
            if (section == Section.HOME) { showHome(); return }
        }
        // LiteTV was reopened: new recommendations. (Coming back from a video keeps your place.)
        val left = dev.litetv.App.instance.timesLeft
        val reopened = left != timesLeft
        timesLeft = left
        if (reopened && section == Section.HOME && homeLoaded) refreshHome() else refreshSection()
    }

    private fun refreshSection() = when (section) {
        Section.HOME -> if (homeLoaded) refreshLocalRows() else Unit
        Section.HISTORY -> showGrid(Store.history(), "Nothing watched yet.")
        Section.LATER -> showGrid(Store.watchLater(), "Nothing saved yet.\nLong-press a video and choose \"Save to Watch later\".")
        Section.PLAYLISTS -> showPlaylists()
        Section.SUBS, Section.MUSIC, Section.KIDS -> Unit
        Section.LIBRARY -> showLibrary()
    }

    /** Phone wordmark: "Lite" in white, "TV" in the logo's violet. */
    private fun styleWordmark() {
        val t = findViewById<android.widget.TextView>(R.id.nav_logo) ?: return
        val name = getString(R.string.app_name)
        val i = name.indexOf("TV")
        if (i < 0) return
        t.text = android.text.SpannableString(name).apply {
            setSpan(android.text.style.ForegroundColorSpan(0xFF8C7BFF.toInt()), i, i + 2, 0)
        }
        t.letterSpacing = -0.02f
    }

    /** The pull-to-refresh spinner comes to rest just below the top bar. */
    private fun placeSwipeSpinner(statusBar: Int) {
        val d = resources.displayMetrics.density
        swipe?.setProgressViewOffset(true, statusBar + (20 * d).toInt(), statusBar + (84 * d).toInt())
    }

    /** Glass TV menu: the content runs underneath it. Rows indent themselves; other lists get padding. */
    private fun fitUnderNav() {
        if (phone || Store.theme != 1) return
        val lead = (if (list.adapter is RowAdapter) 16 else 88) * resources.displayMetrics.density
        list.setPaddingRelative(lead.toInt(), list.paddingTop, list.paddingEnd, list.paddingBottom)
    }

    /** Liquid glass theme: the bars (phone) or the side menu (TV) become real glass over the content. */
    private fun setUpGlass() {
        val d = resources.displayMetrics.density
        rowLeadPx = if (!phone && Store.theme == 1) (72 * d).toInt() else 0
        if (Store.theme != 1) return
        val live = GlassPainter.SUPPORTED
        if (phone) {
            val top = findViewById<GlassFrameLayout>(R.id.top_glass)
            val bar = findViewById<GlassFrameLayout>(R.id.nav_glass)
            // Floating pill tab bar, like the reference design.
            bar.layoutParams = (bar.layoutParams as android.widget.FrameLayout.LayoutParams).apply {
                setMargins((12 * d).toInt(), 0, (12 * d).toInt(), (12 * d).toInt())
            }
            bar.glass.radiusPx = 32 * d
            bar.clipToOutline = true
            // Top: black fading out over the feed, with round glass buttons (no bar).
            top.background = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.top_fade_black)
            top.layoutParams = top.layoutParams.apply { height = (72 * d).toInt() }
            if (live) {
                // Top: the feed scrolls up under the status bar and blurs out, like a music app's header.
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
                top.background = null
                top.glass.apply { source = list; tint = 0; blurDp = 22f; lensDp = 0f; rim = false; fadeOut = true; pageColor = 0xFF000000.toInt(); on = true }
                val baseTop = list.paddingTop
                Device.keepClearOfSystemBars(this) { status ->
                    placeSwipeSpinner(status)
                    top.setPadding(0, status, 0, (28 * d).toInt())
                    top.layoutParams = top.layoutParams.apply { height = status + (84 * d).toInt() }
                    list.setPadding(list.paddingLeft, baseTop + status, list.paddingRight, list.paddingBottom)
                }
                // The round buttons are beads of glass over the feed too.
                for (id in listOf(R.id.nav_search, R.id.nav_settings)) GlassUi.wrap(findViewById(id), list, tint = 0x59141418, blurDp = 8f, lensDp = 20f)
                bar.background = null
                // BitChord's tab bar: 8dp blur, 24dp lens with depth and colour dispersion, #121212 at 40%.
                bar.glass.apply { source = list; tint = 0x66121212; blurDp = 8f; lensDp = 24f; dispersion = 1f; pageColor = 0xFF000000.toInt(); on = true }
                // The selected tab's pill is a clear lens that slides over the icons.
                val row = nav as android.view.ViewGroup
                for (i in 0 until row.childCount) row.getChildAt(i).background = null
                val root = bar.parent as android.widget.FrameLayout
                lens = TabLens(this, bar, row, list).also { root.addView(it, root.indexOfChild(bar) + 1, android.widget.FrameLayout.LayoutParams(-1, -2)) }
            }
        } else {
            // Content slides under the side menu so there is something behind the glass.
            findViewById<View>(R.id.content_frame).layoutParams =
                (findViewById<View>(R.id.content_frame).layoutParams as android.widget.FrameLayout.LayoutParams).apply { marginStart = 0 }
            fitUnderNav()
        }
        if (!phone) {
            val side = nav as GlassLinearLayout
            if (live) {
                side.background = null
                side.glass.apply {
                    source = findViewById(R.id.content_frame); tint = 0xB3141417.toInt(); blurDp = 28f
                    pageColor = 0xFF000000.toInt(); on = true
                }
            }
        }
    }

    /** If LiteTV crashed last time, show what happened so it can be sent to the developer. */
    private fun showLastCrash() {
        val f = filesDir.resolve(dev.litetv.App.CRASH_FILE)
        if (!f.exists()) return
        val text = runCatching { f.readText() }.getOrDefault("")
        f.delete()
        if (text.isBlank()) return
        dev.litetv.ui.GlassAlert.Builder(this)
            .setTitle("LiteTV closed unexpectedly last time")
            .setMessage(text.take(3000))
            .setPositiveButton("Share") { _, _ ->
                startActivity(Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share crash report"))
            }
            .setNeutralButton("Copy") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("LiteTV crash", text))
                toast("Copied")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---------------------------------------------------------------- side menu

    private fun isInside(v: View, parent: View): Boolean {
        var p: View? = v
        while (p != null) {
            if (p === parent) return true
            p = p.parent as? View
        }
        return false
    }

    private fun setNavExpanded(expand: Boolean) {
        if (phone || expand == navExpanded) return
        navExpanded = expand
        val d = resources.displayMetrics.density
        val from = nav.layoutParams.width
        val to = ((if (expand) 220 else 72) * d).toInt()
        navAnim?.cancel()
        navAnim = ValueAnimator.ofInt(from, to).apply {
            duration = 150
            addUpdateListener {
                nav.layoutParams = nav.layoutParams.apply { width = it.animatedValue as Int }
            }
            start()
        }
    }

    private fun focusContent() {
        list.post {
            val first = list.findViewHolderForAdapterPosition(0)
            val target: View? = when (first) {
                is RowAdapter.HeroVH -> first.play
                is RowAdapter.RowVH -> first.list.getChildAt(0)
                else -> list.getChildAt(0)
            }
            target?.requestFocus()
        }
    }

    // ---------------------------------------------------------------- sections

    private fun show(s: Section) {
        section = s
        swipe?.isRefreshing = false
        swipe?.isEnabled = s in setOf(Section.HOME, Section.SUBS, Section.MUSIC, Section.KIDS)
        val libs = setOf(Section.LATER, Section.PLAYLISTS, Section.HISTORY)
        navViews.forEach { (k, v) ->
            v.isActivated = k == s || (phone && k == Section.LIBRARY && s in libs)
            if (phone && Store.theme != 1) v.alpha = if (v.isActivated) 1f else 0.6f
            if (v.isActivated) lens?.select((nav as android.view.ViewGroup).indexOfChild(v))
            if (phone && lens == null && k == s && v.isLaidOut) {
                // The chosen tab gives a little bounce.
                v.scaleX = 0.86f; v.scaleY = 0.86f
                v.animate().scaleX(1f).scaleY(1f).setDuration(320)
                    .setInterpolator(android.view.animation.OvershootInterpolator(2.5f)).start()
            }
        }
        job?.cancel()
        message.visibility = View.GONE
        loading.visibility = View.GONE
        when (s) {
            Section.HOME -> showHome()
            Section.SUBS -> showSubs()
            Section.MUSIC, Section.KIDS -> showTopic(s, topics.getValue(s))
            Section.LIBRARY -> showLibrary()
            Section.LATER -> showGrid(Store.watchLater(), "Nothing saved yet.\nLong-press a video and choose \"Save to Watch later\".")
            Section.PLAYLISTS -> showPlaylists()
            Section.HISTORY -> showGrid(Store.history(), "Nothing watched yet.")
        }
    }

    private fun showPlaylists() = showGrid(
        Store.playlistNames().map { Nav.localPlaylistCard(it) },
        "No playlists yet.\nLong-press a video and choose \"Add to playlist…\"."
    )

    private fun showGrid(items: List<Card>, empty: String) {
        // Nothing changed (e.g. back from a video's menu): keep the scroll position and focus.
        if (list.adapter === gridAdapter && items.isNotEmpty() && gridAdapter.items == items) return
        list.layoutManager = GridKeepFocusLayoutManager(this, Device.gridSpan(this, 112))
        list.adapter = gridAdapter
        fitUnderNav()
        gridAdapter.submit(items)
        if (items.isEmpty()) showMessage(empty) else message.visibility = View.GONE
    }

    // ---- Home: rows that fill in as each request completes ----

    /** The recommendations on screen; a new mix is only made on a refresh. */
    private var forYou: List<Card> = emptyList()
    private var recsAt = 0L
    private var remoteAt = 0L
    private var recsJob: Job? = null
    private var remoteJob: Job? = null
    private var timesLeft = 0

    private fun showHome() {
        list.layoutManager = feedLayout()
        list.adapter = rowAdapter
        fitUnderNav()
        if (homeLoaded) { refreshHome(); return }
        homeLoaded = true
        homeSig = homeSignature()
        forYou = Repo.forYou()
        refreshLocalRows()
        loadRecs(replace = false)
        loadRemoteRows(force = false)
    }

    /**
     * Home was opened again: a new mix of recommendations at once. New searches run at most every
     * few minutes, because asking YouTube too often triggers its bot check.
     */
    private fun refreshHome() {
        val hadFocus = currentFocus?.let { isInside(it, list) } == true
        forYou = Repo.forYou()
        refreshLocalRows()
        list.scrollToPosition(0)
        if (hadFocus) focusContent()
        val now = System.currentTimeMillis()
        if (now - recsAt > 5 * 60_000) loadRecs(replace = false)
        if (now - remoteAt > 30 * 60_000) loadRemoteRows(force = true)
    }

    /** Pulled down from the top (phones): fetch everything on this page again. */
    private fun pullRefresh() {
        val s = section
        lifecycleScope.launch {
            val jobs = when (s) {
                Section.HOME -> listOfNotNull(loadRecs(replace = true), loadRemoteRows(force = true))
                Section.SUBS -> listOfNotNull(loadSubs(force = true))
                Section.MUSIC, Section.KIDS -> listOf(loadTopic(s, topics.getValue(s), fresh = true))
                else -> emptyList()
            }
            // Never leave the spinner hanging on a slow answer; late rows still fill in.
            withTimeoutOrNull(15_000) { jobs.joinAll() }
            swipe?.isRefreshing = false
        }
    }

    /**
     * Finds more recommendations by searching for videos like what you watched. They're added
     * below the current ones, or ([replace]) shown as a whole new mix.
     */
    private fun loadRecs(replace: Boolean): Job? {
        if (Store.kids) {
            if (replace) { forYou = Repo.forYou(); refreshLocalRows() }
            return null
        }
        recsJob?.cancel()
        recsAt = System.currentTimeMillis()
        return lifecycleScope.launch {
            // Signed in: YouTube's own recommendations come first, as soon as they're here.
            val account = launch {
                if (Repo.loadAccountRecs()) {
                    ensureActive()
                    forYou = Repo.forYou()
                    refreshLocalRows()
                }
            }
            val recs = runCatching { Repo.forYouFromSearch() }.getOrNull().orEmpty()
            account.join()
            ensureActive()
            if (recs.isEmpty()) recsAt -= 4 * 60_000 // failed: may try again in a minute
            val hadNone = forYou.isEmpty()
            forYou = if (replace) Repo.forYou() else (forYou + recs).distinctBy { it.url }.take(90)
            if (forYou.isEmpty()) return@launch
            addRow(Row(ROW_FOR_YOU, forYou))
            if (hadNone) publishTvChannel(forYou, preferred = true)
        }.also { recsJob = it }
    }

    /** Rows that come from YouTube: subscriptions, channels you watch, trending. */
    private fun loadRemoteRows(force: Boolean): Job {
        remoteJob?.cancel()
        remoteAt = System.currentTimeMillis()
        val subs = Store.subscriptions()
        // Kids profiles only see their subscriptions, never trending.
        val kiosks = if (Store.kids) emptyList() else Repo.HOME_KIOSKS
        if (Store.kids && subs.isEmpty()) {
            showMessage("This kids profile has no channels yet.\nA grown-up can open Settings (PIN), then subscribe to channels for it.")
        }
        if (subs.isNotEmpty() && !rowAdapter.has(ROW_SUBS)) {
            Repo.savedFeed(subs).takeIf { it.isNotEmpty() }?.let { addRow(Row(ROW_SUBS, it.take(30))) }
        }
        if (kiosks.isNotEmpty() && rowAdapter.itemCount == 0) loading.visibility = View.VISIBLE
        return lifecycleScope.launch {
            if (subs.isNotEmpty()) launch {
                val feed = runCatching { Repo.subscriptionFeed(subs, force) }.getOrNull().orEmpty()
                ensureActive()
                if (feed.isNotEmpty()) {
                    addRow(Row(ROW_SUBS, feed.take(30)))
                    publishTvChannel(feed)
                }
            }
            if (phone && !Store.hideShorts && !Store.kids) launch {
                val shorts = runCatching { Repo.shorts() }.getOrNull().orEmpty()
                ensureActive()
                if (shorts.size >= 4) addRow(Row(ROW_SHORTS, shorts, shorts = true))
            }
            launch {
                val fromChannels = runCatching { Repo.fromChannelsYouWatch() }.getOrNull().orEmpty()
                ensureActive()
                if (fromChannels.isNotEmpty()) addRow(Row(ROW_CHANNELS, fromChannels))
            }
            kiosks.map { (id, title) ->
                launch {
                    val cards = runCatching { Repo.kiosk(id) }.getOrNull().orEmpty()
                    ensureActive()
                    if (cards.isNotEmpty()) {
                        addRow(Row(title, cards))
                        publishTvChannel(cards)
                    }
                }
            }.joinAll()
            if (section != Section.HOME) {
                if (rowAdapter.itemCount == 0) homeLoaded = false
                return@launch
            }
            loading.visibility = View.GONE
            if (kiosks.isNotEmpty() && rowAdapter.itemCount == 0) {
                homeLoaded = false
                showMessage("Couldn't load anything. Check the connection, or use Search.")
            } else if (rowAdapter.itemCount > 0) message.visibility = View.GONE
        }.also { remoteJob = it }
    }

    private fun addRow(r: Row) {
        // Rows arrive in any order. If we're at the top and a row lands above what's on screen,
        // stay at the top instead of letting it slide in above the visible area.
        val atTop = !list.canScrollVertically(-1)
        rowAdapter.upsert(r, rowOrder)
        if (atTop) list.scrollToPosition(0)
        if (!focusedOnce && section == Section.HOME) {
            focusedOnce = true
            focusContent()
        }
    }

    /** Home-style lists: TV rows stack vertically; phones may show two small cards side by side. */
    private fun feedLayout(): RecyclerView.LayoutManager {
        val span = if (phone) Device.feedSpan() else 1
        if (span == 1) return LinearLayoutManager(this)
        return androidx.recyclerview.widget.GridLayoutManager(this, span).apply {
            spanSizeLookup = object : androidx.recyclerview.widget.GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int) =
                    if (list.adapter?.getItemViewType(position) == 1) 1 else span // headers and Shorts span the row
            }
        }
    }

    private fun showLibrary() {
        list.layoutManager = feedLayout()
        list.adapter = libraryAdapter
        fitUnderNav()
        val history = Store.history()
        val rows = listOfNotNull(
            continueWatching().takeIf { it.isNotEmpty() }?.let { Row(LIB_CONTINUE, it) },
            Store.watchLater().takeIf { it.isNotEmpty() }?.let { Row(ROW_LATER, it) },
            Store.playlistNames().map { Nav.localPlaylistCard(it) }.takeIf { it.isNotEmpty() }?.let { Row(LIB_PLAYLISTS, it) },
            history.takeIf { it.isNotEmpty() }?.let { Row(LIB_HISTORY, it) },
        )
        libraryAdapter.submit(rows)
        if (rows.isEmpty()) showMessage("Nothing here yet.\nVideos you watch, save for later or add to playlists show up here.")
        else message.visibility = View.GONE
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Phone: Back steps out of a list to Library / Home before leaving the app.
        if (phone) {
            when (section) {
                Section.LATER, Section.PLAYLISTS, Section.HISTORY -> { show(Section.LIBRARY); return }
                Section.HOME -> Unit
                else -> { show(Section.HOME); return }
            }
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun showTopic(s: Section, t: Topic) {
        list.layoutManager = feedLayout()
        list.adapter = t.adapter
        fitUnderNav()
        if (t.loaded) return
        loading.visibility = View.VISIBLE
        loadTopic(s, t, fresh = false)
    }

    private fun loadTopic(s: Section, t: Topic, fresh: Boolean): Job {
        t.loaded = true
        val order = t.rows.map { it.first }
        return lifecycleScope.launch {
            t.rows.map { (title, source) ->
                launch {
                    val cards = runCatching { Repo.topicRow(source, fresh) }.getOrNull().orEmpty()
                    if (cards.isNotEmpty()) {
                        val atTop = section == s && !list.canScrollVertically(-1)
                        t.adapter.upsert(Row(title, cards.take(30)), order)
                        if (atTop) list.scrollToPosition(0)
                    }
                }
            }.joinAll()
            if (t.adapter.itemCount == 0) t.loaded = false
            if (section == s) {
                loading.visibility = View.GONE
                if (t.adapter.itemCount == 0) showMessage(t.empty) else message.visibility = View.GONE
            }
        }
    }

    /** Rows built from local data (instant): for you, continue watching, watch later. */
    private fun refreshLocalRows() {
        // Same recommendations in the same order, minus what was watched or blocked meanwhile.
        forYou = Repo.recommendable(forYou)
        if (forYou.isNotEmpty()) {
            addRow(Row(ROW_FOR_YOU, forYou))
            publishTvChannel(forYou, preferred = true)
        } else rowAdapter.remove(ROW_FOR_YOU)
        val cont = continueWatching()
        if (cont.isNotEmpty()) addRow(Row(ROW_CONTINUE, cont)) else rowAdapter.remove(ROW_CONTINUE)
        val later = Store.watchLater().take(30)
        if (later.isNotEmpty()) addRow(Row(ROW_LATER, later)) else rowAdapter.remove(ROW_LATER)
    }

    /** Started but not finished: the last bit of a video (credits) counts as finished. */
    private fun continueWatching() = Store.history()
        .filter { it.positionMs > 15_000 && (it.duration <= 0 || it.positionMs < it.duration * 950) }
        .take(20)

    /** Fills the LiteTV row on the Android TV home screen (once per launch). */
    private fun publishTvChannel(cards: List<Card>, preferred: Boolean = false) {
        if (tvChannelPublished && !preferred) return
        tvChannelPublished = true
        val ctx = applicationContext
        val copy = cards.take(15)
        lifecycleScope.launch(Dispatchers.IO) { TvHome.publishChannel(ctx, copy) }
    }

    // ---- Subscriptions feed ----
    private fun showSubs() {
        list.layoutManager = GridKeepFocusLayoutManager(this, Device.gridSpan(this, 112))
        val subs = Store.subscriptions()
        // The last feed shows at once; new videos replace it when they arrive.
        val saved = if (subs.isEmpty()) emptyList() else Repo.savedFeed(subs)
        gridAdapter.submit(saved)
        list.adapter = gridAdapter
        fitUnderNav()
        if (subs.isEmpty()) {
            showMessage("No subscriptions yet.\nOpen a channel and choose Subscribe,\nor import them in Settings.")
            return
        }
        if (saved.isEmpty()) loading.visibility = View.VISIBLE
        loadSubs(force = false)
    }

    private fun loadSubs(force: Boolean): Job? {
        val subs = Store.subscriptions()
        if (subs.isEmpty()) return null
        job?.cancel()
        return lifecycleScope.launch {
            val feed = runCatching { Repo.subscriptionFeed(subs, force) }.getOrDefault(emptyList())
            ensureActive()
            loading.visibility = View.GONE
            if (feed.isEmpty() && gridAdapter.itemCount == 0) showMessage("Nothing new from your subscriptions.")
            if (feed.isNotEmpty() && feed != gridAdapter.items) {
                message.visibility = View.GONE
                gridAdapter.submit(feed)
            }
        }.also { job = it }
    }

    private fun showMessage(text: String) {
        message.text = text
        message.visibility = View.VISIBLE
    }

    // ---------------------------------------------------------------- settings

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    /** The content view that last had focus, so Right from the menu returns to it. */
    private var lastContent: View? = null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (dev.litetv.ui.GlassAlert.isShowing(this)) return super.dispatchKeyEvent(event)
        if (!phone && event.action == KeyEvent.ACTION_DOWN) {
            val f = currentFocus
            if (f != null && isInside(f, nav) && event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                // Back to where you were in the content, not whatever happens to sit next to the menu.
                val back = lastContent?.takeIf { it.isAttachedToWindow && it.isShown && isInside(it, list) }
                if (back != null && back.requestFocus()) return true
                focusContent(); return true
            }
            if (f != null && isInside(f, list) && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                // Left from the first video of a row opens the menu (never jumps to another row).
                val rv = f.parent as? RecyclerView
                val lm = rv?.layoutManager as? LinearLayoutManager
                if (rv != null && rv !== list && lm != null && lm.orientation == RecyclerView.HORIZONTAL) {
                    if (rv.getChildAdapterPosition(f) == 0) { focusNav(); return true }
                } else {
                    val next = android.view.FocusFinder.getInstance().findNextFocus(window.decorView as android.view.ViewGroup, f, View.FOCUS_LEFT)
                    if (next == null || (!isInside(next, nav) && next.parent !== f.parent)) { focusNav(); return true }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun focusNav() {
        (navViews[section] ?: navViews.getValue(Section.HOME)).requestFocus()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (dev.litetv.ui.GlassAlert.isShowing(this)) return super.onKeyDown(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_SEARCH && !Store.kids) {
            startActivity(Intent(this, SearchActivity::class.java).putExtra(SearchActivity.EXTRA_VOICE, true))
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    companion object {
        private const val ROW_CONTINUE = "Continue watching"
        private const val LIB_CONTINUE = "Continue watching"
        private const val LIB_HISTORY = "History"
        private const val LIB_PLAYLISTS = "Playlists"
        private const val ROW_FOR_YOU = "Recommended for you"
        private const val ROW_LATER = "Watch later"
        private const val ROW_SHORTS = "Shorts"
        private const val ROW_SUBS = "From your subscriptions"
        private const val ROW_CHANNELS = "From channels you watch"
    }
}
