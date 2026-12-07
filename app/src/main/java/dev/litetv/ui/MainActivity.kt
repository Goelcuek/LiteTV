package dev.litetv.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.litetv.R
import dev.litetv.data.Repo
import dev.litetv.data.Store
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private enum class Section { HOME, SUBS, HISTORY }

    private lateinit var list: RecyclerView
    private lateinit var loading: ProgressBar
    private lateinit var message: TextView
    private lateinit var navViews: Map<Section, View>

    private val rowAdapter = RowAdapter({ Nav.open(this, it) }, { Nav.openChannel(this, it) })
    private val gridAdapter = CardAdapter({ Nav.open(this, it) }, { Nav.openChannel(this, it) })

    private var section = Section.HOME
    private var homeLoaded = false
    private var job: Job? = null

    private val rowOrder = listOf(ROW_CONTINUE, ROW_SUBS) + Repo.HOME_KIOSKS.map { it.second }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        list = findViewById(R.id.list)
        loading = findViewById(R.id.loading)
        message = findViewById(R.id.message)
        list.itemAnimator = null
        list.setHasFixedSize(true)

        navViews = mapOf(
            Section.HOME to findViewById(R.id.nav_home),
            Section.SUBS to findViewById(R.id.nav_subs),
            Section.HISTORY to findViewById(R.id.nav_history),
        )
        navViews.forEach { (s, v) -> v.setOnClickListener { show(s) } }
        findViewById<View>(R.id.nav_search).setOnClickListener {
            startActivity(Intent(this, SearchActivity::class.java))
        }
        findViewById<View>(R.id.nav_settings).setOnClickListener { showSettings() }

        show(Section.HOME)
        navViews.getValue(Section.HOME).requestFocus()
    }

    override fun onResume() {
        super.onResume()
        when (section) {
            Section.HOME -> if (homeLoaded) refreshContinueRow()
            Section.HISTORY -> showHistory()
            Section.SUBS -> {}
        }
    }

    private fun show(s: Section) {
        section = s
        navViews.forEach { (k, v) -> v.isActivated = k == s }
        job?.cancel()
        message.visibility = View.GONE
        loading.visibility = View.GONE
        when (s) {
            Section.HOME -> showHome()
            Section.SUBS -> showSubs()
            Section.HISTORY -> showHistory()
        }
    }

    // ---- Home: rows that fill in as each request completes ----
    private fun showHome() {
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = rowAdapter
        if (homeLoaded) return
        homeLoaded = true
        refreshContinueRow()

        val subs = Store.subscriptions()
        if (subs.isNotEmpty()) {
            lifecycleScope.launch {
                runCatching { Repo.subscriptionFeed(subs) }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { rowAdapter.upsert(Row(ROW_SUBS, it.take(30)), rowOrder) }
            }
        }

        var pending = Repo.HOME_KIOSKS.size
        loading.visibility = View.VISIBLE
        for ((id, title) in Repo.HOME_KIOSKS) {
            lifecycleScope.launch {
                runCatching { Repo.kiosk(id) }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { rowAdapter.upsert(Row(title, it), rowOrder) }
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

    private fun refreshContinueRow() {
        val cont = Store.history().filter { it.positionMs > 15_000 }.take(20)
        if (cont.isNotEmpty()) rowAdapter.upsert(Row(ROW_CONTINUE, cont), rowOrder)
    }

    // ---- Subscriptions feed ----
    private fun showSubs() {
        list.layoutManager = GridLayoutManager(this, 4)
        gridAdapter.submit(emptyList())
        list.adapter = gridAdapter
        val subs = Store.subscriptions()
        if (subs.isEmpty()) {
            showMessage("No subscriptions yet.\nOpen a channel (long-press a video) and choose Subscribe.")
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

    // ---- History ----
    private fun showHistory() {
        list.layoutManager = GridLayoutManager(this, 4)
        list.adapter = gridAdapter
        val h = Store.history()
        gridAdapter.submit(h)
        if (h.isEmpty()) showMessage("Nothing watched yet.") else message.visibility = View.GONE
    }

    private fun showMessage(text: String) {
        message.text = text
        message.visibility = View.VISIBLE
    }

    // ---- Settings ----
    private fun showSettings() {
        val heights = listOf(480, 720, 1080, 1440, 2160)
        val codecs = listOf("avc1" to "H.264 (best compatibility)", "vp9" to "VP9", "av01" to "AV1")
        val items = arrayOf(
            "Max quality: ${Store.maxHeight}p",
            "Preferred codec: ${codecs.first { it.first == Store.codec }.second}",
            "Autoplay next video: ${if (Store.autoplay) "On" else "Off"}",
            "Clear watch history",
            "Subscriptions: ${Store.subscriptions().size} channels",
        )
        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val i = heights.indexOf(Store.maxHeight)
                        Store.maxHeight = heights[(i + 1) % heights.size]
                    }
                    1 -> {
                        val i = codecs.indexOfFirst { it.first == Store.codec }
                        Store.codec = codecs[(i + 1) % codecs.size].first
                    }
                    2 -> Store.autoplay = !Store.autoplay
                    3 -> {
                        Store.clearHistory()
                        Toast.makeText(this, "History cleared", Toast.LENGTH_SHORT).show()
                        if (section == Section.HISTORY) showHistory()
                    }
                    4 -> { show(Section.SUBS); return@setItems }
                }
                if (which != 3) showSettings()
            }
            .show()
    }

    companion object {
        private const val ROW_CONTINUE = "Continue watching"
        private const val ROW_SUBS = "From your subscriptions"
    }
}
