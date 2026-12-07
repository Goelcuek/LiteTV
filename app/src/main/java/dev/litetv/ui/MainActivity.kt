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
import dev.litetv.BuildConfig
import dev.litetv.R
import dev.litetv.data.Card
import dev.litetv.data.Importer
import dev.litetv.data.Repo
import dev.litetv.data.Store
import dev.litetv.net.ImportServer
import dev.litetv.net.Updater
import dev.litetv.tv.TvHome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private enum class Section { HOME, SUBS, LATER, HISTORY }

    private lateinit var list: RecyclerView
    private lateinit var loading: ProgressBar
    private lateinit var message: TextView
    private lateinit var nav: ViewGroup
    private lateinit var navViews: Map<Section, View>

    private val rowAdapter = RowAdapter(
        onClick = { Nav.open(this, it) },
        onLongClick = { Nav.menu(this, it) { refreshLocalRows() } },
        onPlay = { Nav.play(this, it) },
    )
    private val gridAdapter = CardAdapter({ Nav.open(this, it) }, { Nav.menu(this, it) { refreshSection() } })

    private var section = Section.HOME
    private var homeLoaded = false
    private var focusedOnce = false
    /** Priority of the source the featured banner came from: lower is more personal. */
    private var featuredRank = Int.MAX_VALUE
    private var job: Job? = null
    private var navExpanded = true
    private var navAnim: ValueAnimator? = null
    private var tvChannelPublished = false

    private val rowOrder = listOf(
        ROW_FEATURED, ROW_CONTINUE, ROW_FOR_YOU, ROW_LATER, ROW_SUBS, ROW_CHANNELS,
    ) + Repo.HOME_KIOSKS.map { it.second }

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) importFromUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        list = findViewById(R.id.list)
        loading = findViewById(R.id.loading)
        message = findViewById(R.id.message)
        nav = findViewById(R.id.nav)
        list.itemAnimator = null
        list.setHasFixedSize(true)

        navViews = mapOf(
            Section.HOME to findViewById(R.id.nav_home),
            Section.SUBS to findViewById(R.id.nav_subs),
            Section.LATER to findViewById(R.id.nav_later),
            Section.HISTORY to findViewById(R.id.nav_history),
        )
        navViews.forEach { (s, v) -> v.setOnClickListener { show(s); focusContent() } }
        findViewById<View>(R.id.nav_search).setOnClickListener { startActivity(Intent(this, SearchActivity::class.java)) }
        findViewById<View>(R.id.nav_settings).setOnClickListener { showSettings() }

        // The side menu expands while it has focus and collapses to icons when you leave it.
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
            setNavExpanded(newFocus != null && isInside(newFocus, nav))
        }
        // Touch/mouse: tapping the content collapses it too.
        list.setOnTouchListener { _, _ -> setNavExpanded(false); false }

        show(Section.HOME)
        navViews.getValue(Section.HOME).requestFocus()

        lifecycleScope.launch { Updater.checkInBackground(this@MainActivity) }
    }

    override fun onResume() {
        super.onResume()
        refreshSection()
    }

    private fun refreshSection() = when (section) {
        Section.HOME -> if (homeLoaded) refreshLocalRows() else Unit
        Section.HISTORY -> showGrid(Store.history(), "Nothing watched yet.")
        Section.LATER -> showGrid(Store.watchLater(), "Nothing saved yet.\nLong-press a video and choose \"Save to Watch later\".")
        Section.SUBS -> Unit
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
        if (expand == navExpanded) return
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
        navViews.forEach { (k, v) -> v.isActivated = k == s }
        job?.cancel()
        message.visibility = View.GONE
        loading.visibility = View.GONE
        when (s) {
            Section.HOME -> showHome()
            Section.SUBS -> showSubs()
            Section.LATER -> showGrid(Store.watchLater(), "Nothing saved yet.\nLong-press a video and choose \"Save to Watch later\".")
            Section.HISTORY -> showGrid(Store.history(), "Nothing watched yet.")
        }
    }

    private fun showGrid(items: List<Card>, empty: String) {
        list.layoutManager = GridLayoutManager(this, 4)
        list.adapter = gridAdapter
        gridAdapter.submit(items)
        if (items.isEmpty()) showMessage(empty) else message.visibility = View.GONE
    }

    // ---- Home: featured + rows that fill in as each request completes ----
    private fun showHome() {
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = rowAdapter
        if (homeLoaded) return
        homeLoaded = true
        featuredRank = Int.MAX_VALUE
        refreshLocalRows()

        val subs = Store.subscriptions()
        if (subs.isNotEmpty()) {
            lifecycleScope.launch {
                val feed = runCatching { Repo.subscriptionFeed(subs) }.getOrNull().orEmpty()
                if (feed.isNotEmpty()) {
                    feature(feed.first(), "New from ${feed.first().channelName ?: "your subscriptions"}", RANK_NEW)
                    addRow(Row(ROW_SUBS, feed.take(30)))
                    publishTvChannel(feed)
                }
            }
        }
        lifecycleScope.launch {
            val fromChannels = runCatching { Repo.fromChannelsYouWatch() }.getOrNull().orEmpty()
            if (fromChannels.isNotEmpty()) {
                feature(fromChannels.first(), "New from ${fromChannels.first().channelName ?: "a channel you watch"}", RANK_NEW)
                addRow(Row(ROW_CHANNELS, fromChannels))
            }
        }
        if (Repo.forYou().isEmpty()) {
            // YouTube returned no related videos while watching: search for similar ones instead.
            lifecycleScope.launch {
                val recs = runCatching { Repo.forYouFromSearch() }.getOrNull().orEmpty()
                if (recs.isNotEmpty()) {
                    feature(recs.first(), recs.first().note, RANK_FOR_YOU)
                    addRow(Row(ROW_FOR_YOU, recs))
                    publishTvChannel(recs, preferred = true)
                }
            }
        }

        var pending = Repo.HOME_KIOSKS.size
        loading.visibility = View.VISIBLE
        for ((id, title) in Repo.HOME_KIOSKS) {
            lifecycleScope.launch {
                val cards = runCatching { Repo.kiosk(id) }.getOrNull().orEmpty()
                if (cards.isNotEmpty()) {
                    // No watch history yet? Feature something trending instead.
                    feature(cards.first(), "Trending now", RANK_TRENDING)
                    addRow(Row(title, cards))
                    publishTvChannel(cards)
                }
                if (--pending == 0) {
                    loading.visibility = View.GONE
                    if (rowAdapter.itemCount == 0) {
                        homeLoaded = false
                        showMessage("Couldn't load anything. Check the connection, or use Search.")
                    }
                }
            }
        }
    }

    /** Show [c] in the banner unless a more personal pick is already there. */
    private fun feature(c: Card, note: String, rank: Int) {
        if (rank > featuredRank) return
        featuredRank = rank
        addRow(Row(ROW_FEATURED, listOf(c.copy(note = note)), hero = true))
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

    /** Rows built from local data (instant): featured, continue watching, for you, watch later. */
    private fun refreshLocalRows() {
        val forYou = Repo.forYou()
        if (forYou.isNotEmpty()) {
            feature(forYou.first(), forYou.first().note, RANK_FOR_YOU)
            if (forYou.size > 1) addRow(Row(ROW_FOR_YOU, forYou.drop(1).take(30)))
            publishTvChannel(forYou, preferred = true)
        }
        val cont = Store.history().filter { it.positionMs > 15_000 }.take(20)
        cont.firstOrNull()?.let { feature(it, "Continue watching", RANK_CONTINUE) }
        if (cont.isNotEmpty()) addRow(Row(ROW_CONTINUE, cont)) else rowAdapter.remove(ROW_CONTINUE)
        val later = Store.watchLater().take(30)
        if (later.isNotEmpty()) addRow(Row(ROW_LATER, later)) else rowAdapter.remove(ROW_LATER)
    }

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
        list.layoutManager = GridLayoutManager(this, 4)
        gridAdapter.submit(emptyList())
        list.adapter = gridAdapter
        val subs = Store.subscriptions()
        if (subs.isEmpty()) {
            showMessage("No subscriptions yet.\nOpen a channel and choose Subscribe,\nor import them in Settings.")
            return
        }
        loading.visibility = View.VISIBLE
        job = lifecycleScope.launch {
            val feed = runCatching { Repo.subscriptionFeed(subs) }.getOrDefault(emptyList())
            loading.visibility = View.GONE
            if (feed.isEmpty()) showMessage("Nothing new from your subscriptions.")
            gridAdapter.submit(feed)
        }
    }

    private fun showMessage(text: String) {
        message.text = text
        message.visibility = View.VISIBLE
    }

    // ---------------------------------------------------------------- settings

    private fun onOff(b: Boolean) = if (b) "On" else "Off"

    private fun showSettings() {
        val heights = listOf(480, 720, 1080, 1440, 2160)
        val steps = listOf(5, 10, 15, 20, 30, 60)
        val codecs = listOf("avc1" to "H.264 (best compatibility)", "vp9" to "VP9", "av01" to "AV1")
        val items = arrayOf(
            "Max quality: ${Store.maxHeight}p",
            "Preferred codec: ${codecs.first { it.first == Store.codec }.second}",
            "Autoplay next video: ${onOff(Store.autoplay)}",
            "Left / right skips: ${Store.seekStep} seconds",
            "SponsorBlock (skip sponsors, intros…): ${onOff(Store.sponsorBlock)}",
            "Hide Shorts: ${onOff(Store.hideShorts)}",
            "Show details before playing: ${onOff(Store.showDetails)}",
            "Import subscriptions…",
            "Subscriptions: ${Store.subscriptions().size} channels",
            "Clear watch history",
            "Clear search history",
            "Check for updates (current ${BuildConfig.VERSION_NAME})",
        )
        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setItems(items) { _, which ->
                var reopen = true
                when (which) {
                    0 -> Store.maxHeight = heights[(heights.indexOf(Store.maxHeight) + 1) % heights.size]
                    1 -> Store.codec = codecs[(codecs.indexOfFirst { it.first == Store.codec } + 1) % codecs.size].first
                    2 -> Store.autoplay = !Store.autoplay
                    3 -> Store.seekStep = steps[(steps.indexOf(Store.seekStep) + 1) % steps.size]
                    4 -> Store.sponsorBlock = !Store.sponsorBlock
                    5 -> { Store.hideShorts = !Store.hideShorts; homeLoaded = false; rowAdapter.submit(emptyList()) }
                    6 -> Store.showDetails = !Store.showDetails
                    7 -> { reopen = false; showImport() }
                    8 -> { reopen = false; show(Section.SUBS) }
                    9 -> { Store.clearHistory(); toast("History cleared"); refreshLocalRows(); rowAdapter.remove(ROW_FEATURED); rowAdapter.remove(ROW_FOR_YOU); featuredRank = Int.MAX_VALUE }
                    10 -> { Store.clearSearches(); toast("Search history cleared") }
                    11 -> { reopen = false; lifecycleScope.launch { Updater.checkNow(this@MainActivity) } }
                }
                if (reopen) showSettings()
            }
            .setOnDismissListener { if (!homeLoaded && section == Section.HOME) showHome() }
            .show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- import

    private fun showImport() {
        val server = ImportServer { bytes ->
            val msg = runCatching { "Imported ${Importer.import(bytes)} new channels. You can close this page." }
                .getOrElse { "Import failed: ${it.message}" }
            runOnUiThread { toast(msg) }
            msg
        }
        val address = server.start()
        val text = buildString {
            append("Supported: Google Takeout subscriptions.csv (or the whole Takeout .zip), ")
            append("or a NewPipe subscriptions export (.json).\n\n")
            if (address != null) {
                append("On your phone or computer (same Wi-Fi), open:\n\n    $address\n\nand upload the file.")
            } else {
                append("Couldn't start the upload page (no Wi-Fi/Ethernet address found).")
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Import subscriptions")
            .setMessage(text)
            .setPositiveButton("Done", null)
            .setNeutralButton("Choose file on this TV") { _, _ ->
                runCatching { pickFile.launch(arrayOf("*/*")) }
                    .onFailure { toast("This TV has no file picker. Use the web page instead.") }
            }
            .setOnDismissListener {
                server.stop()
                homeLoaded = false
                if (section == Section.HOME) { rowAdapter.submit(emptyList()); showHome() }
            }
            .show()
    }

    private fun importFromUri(uri: Uri) {
        lifecycleScope.launch {
            val msg = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                    "Imported ${Importer.import(bytes)} new channels"
                }.getOrElse { "Import failed: ${it.message}" }
            }
            toast(msg)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_SEARCH) {
            startActivity(Intent(this, SearchActivity::class.java).putExtra(SearchActivity.EXTRA_VOICE, true))
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    companion object {
        private const val ROW_FEATURED = "Featured"
        private const val ROW_CONTINUE = "Continue watching"
        private const val ROW_FOR_YOU = "Recommended for you"
        private const val ROW_LATER = "Watch later"
        private const val ROW_SUBS = "From your subscriptions"
        private const val ROW_CHANNELS = "From channels you watch"
        private const val RANK_NEW = 0
        private const val RANK_FOR_YOU = 1
        private const val RANK_CONTINUE = 2
        private const val RANK_TRENDING = 9
    }
}
