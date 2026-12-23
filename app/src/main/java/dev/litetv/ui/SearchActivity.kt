package dev.litetv.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.litetv.R
import dev.litetv.data.Card
import dev.litetv.data.Repo
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import dev.litetv.data.Store
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class SearchActivity : ComponentActivity() {

    private lateinit var input: EditText
    private lateinit var list: RecyclerView
    private lateinit var chips: RecyclerView
    private lateinit var chipsLabel: TextView
    private lateinit var loading: ProgressBar
    private lateinit var message: TextView
    private val adapter = CardAdapter({ Nav.open(this, it) }, { Nav.menu(this, it) })
    private val chipAdapter = ChipAdapter { q -> input.setText(q); search(q) }

    private var feed: Repo.SearchFeed? = null
    private var query = ""

    // Filters. Type is applied by YouTube; date, length and sort are applied to the results here.
    private val types = listOf(
        YoutubeSearchQueryHandlerFactory.ALL to "All", YoutubeSearchQueryHandlerFactory.VIDEOS to "Videos",
        YoutubeSearchQueryHandlerFactory.CHANNELS to "Channels", YoutubeSearchQueryHandlerFactory.PLAYLISTS to "Playlists",
    )
    private val dates = listOf("Any time", "Today", "This week", "This month", "This year")
    private val dateMs = listOf(0L, 86_400_000L, 7 * 86_400_000L, 31 * 86_400_000L, 366 * 86_400_000L)
    private val lengths = listOf("Any length", "Under 4 minutes", "4–20 minutes", "Over 20 minutes")
    private val sorts = listOf("Relevance", "Newest first", "Most viewed")
    private var type = 0
    private var date = 0
    private var length = 0
    private var sort = 0
    /** Everything loaded so far for this search, before the local filters. */
    private val all = ArrayList<Card>()
    private var autoPages = 0
    private lateinit var filtersBtn: TextView
    private var job: Job? = null
    private var suggestJob: Job? = null
    private var loadingMore = false
    private var suppressSuggest = false

    private val voice = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val text = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!text.isNullOrBlank()) {
            suppressSuggest = true
            input.setText(text)
            suppressSuggest = false
            search(text)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Device.setUpBrowse(this)
        if (Store.kids) { finish(); return }
        setContentView(R.layout.activity_search)
        input = findViewById(R.id.query)
        list = findViewById(R.id.list)
        chips = findViewById(R.id.chips)
        chipsLabel = findViewById(R.id.chips_label)
        loading = findViewById(R.id.loading)
        message = findViewById(R.id.message)

        filtersBtn = findViewById(R.id.filters)
        if (Device.isNarrow(this)) {
            // Narrow screens: a round button instead of the word "Filters", so the search box keeps its room.
            filtersBtn.contentDescription = "Filters"
            filtersBtn.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_tune, 0, 0, 0)
            filtersBtn.compoundDrawablePadding = 0
            input.textSize = 17f
            updateFiltersLabel()
        }
        if (GlassUi.on) input.setHintTextColor(0xB3FFFFFF.toInt())
        GlassUi.page(this, findViewById(R.id.page), findViewById(R.id.header), list,
            listOf<View>(input, findViewById(R.id.back), findViewById(R.id.mic), filtersBtn))

        list.layoutManager = GridKeepFocusLayoutManager(this, Device.gridSpan(this, 40))
        list.itemAnimator = null
        list.adapter = adapter
        list.onNearEnd { loadMore() }

        chips.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        chips.adapter = chipAdapter
        showRecent()

        findViewById<View>(R.id.mic).setOnClickListener { startVoice() }
        filtersBtn.setOnClickListener { showFilters() }

        input.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE || enter) {
                search(input.text.toString()); true
            } else false
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressSuggest) return
                val q = s?.toString()?.trim().orEmpty()
                suggestJob?.cancel()
                if (q.isEmpty()) { showRecent(); return }
                suggestJob = lifecycleScope.launch {
                    delay(250) // debounce typing
                    val sug = Repo.suggestions(q)
                    chipsLabel.text = "Suggestions"
                    chipAdapter.submit(sug)
                    chips.visibility = if (sug.isEmpty()) View.GONE else View.VISIBLE
                    chipsLabel.visibility = chips.visibility
                }
            }
        })

        val q = intent.getStringExtra(EXTRA_QUERY)
        when {
            !q.isNullOrBlank() -> { input.setText(q); search(q) }
            intent.getBooleanExtra(EXTRA_VOICE, false) -> startVoice()
            else -> input.requestFocus()
        }
    }

    private fun showRecent() {
        val recent = Store.recentSearches()
        chipsLabel.text = "Recent searches"
        chipAdapter.submit(recent)
        chips.visibility = if (recent.isEmpty()) View.GONE else View.VISIBLE
        chipsLabel.visibility = chips.visibility
    }

    private fun startVoice() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Search YouTube")
        runCatching { voice.launch(i) }
            .onFailure { Toast.makeText(this, "Voice search isn't available on this device", Toast.LENGTH_LONG).show() }
    }

    private fun localFiltersOn() = date != 0 || length != 0 || sort != 0

    private fun applyFilters(list: List<Card>): List<Card> {
        val now = System.currentTimeMillis()
        var out = list.filter { c ->
            val okDate = date == 0 || c.type != Card.VIDEO || (c.time > 0 && now - c.time <= dateMs[date])
            val okLen = length == 0 || c.type != Card.VIDEO || when (length) {
                1 -> c.duration in 1 until 240
                2 -> c.duration in 240..1200
                else -> c.duration > 1200
            }
            okDate && okLen && (length == 0 && date == 0 || c.type == Card.VIDEO)
        }
        out = when (sort) {
            1 -> out.sortedByDescending { it.time }
            2 -> out.sortedByDescending { it.views }
            else -> out
        }
        return out
    }

    private fun showFilters() {
        val items = arrayOf(
            "Type: ${types[type].second}", "Upload date: ${dates[date]}",
            "Length: ${lengths[length]}", "Sort: ${sorts[sort]}", "Reset filters",
        )
        dev.litetv.ui.GlassAlert.Builder(this).setTitle("Search filters")
            .setItems(items) { _, w ->
                when (w) {
                    0 -> type = (type + 1) % types.size
                    1 -> date = (date + 1) % dates.size
                    2 -> length = (length + 1) % lengths.size
                    3 -> sort = (sort + 1) % sorts.size
                    4 -> { type = 0; date = 0; length = 0; sort = 0 }
                }
                updateFiltersLabel()
                showFilters()
            }
            .setOnDismissListener { if (query.isNotEmpty()) search(query) }
            .show()
    }

    private fun updateFiltersLabel() {
        val n = listOf(type, date, length, sort).count { it != 0 }
        filtersBtn.text = if (Device.isNarrow(this)) (if (n == 0) "" else " $n") else if (n == 0) "Filters" else "Filters ($n)"
        filtersBtn.isActivated = n > 0
    }

    /** Shows the loaded results through the local filters, loading more pages if too few match. */
    private fun render(fresh: List<Card>, first: Boolean) {
        if (!localFiltersOn()) {
            if (first) adapter.submit(fresh) else adapter.append(fresh)
        } else {
            adapter.submit(applyFilters(all))
        }
        val f = feed ?: return
        if (adapter.itemCount < 12 && f.hasMore && autoPages < 6) { autoPages++; loadMore() }
    }

    private fun search(q: String) {
        val query = q.trim()
        if (query.isEmpty()) return
        this.query = query
        all.clear()
        autoPages = 0
        Store.addSearch(query)
        suggestJob?.cancel()
        chips.visibility = View.GONE
        chipsLabel.visibility = View.GONE
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(input.windowToken, 0)
        job?.cancel()
        adapter.submit(emptyList())
        message.visibility = View.GONE
        loading.visibility = View.VISIBLE
        val f = Repo.SearchFeed(query, types[type].first)
        feed = f
        job = lifecycleScope.launch {
            val r = runCatching { f.load() }
            loading.visibility = View.GONE
            r.onSuccess {
                all.addAll(it)
                render(it, first = true)
                if (adapter.itemCount == 0 && !loadingMore) showMessage(
                    if (localFiltersOn()) "No results for \"$query\" with these filters" else "No results for \"$query\""
                )
                else list.post { list.getChildAt(0)?.requestFocus() }
            }.onFailure { showMessage("Search failed: ${it.message}") }
        }
    }

    private fun loadMore() {
        val f = feed ?: return
        if (loadingMore || !f.hasMore) return
        loadingMore = true
        lifecycleScope.launch {
            val r = runCatching { f.load() }
            loadingMore = false
            if (feed !== f) return@launch
            r.onSuccess {
                all.addAll(it)
                message.visibility = View.GONE
                render(it, first = false)
                if (adapter.itemCount == 0 && !loadingMore) showMessage("No results for \"$query\" with these filters")
            }
        }
    }

    private fun showMessage(text: String) {
        message.text = text
        message.visibility = View.VISIBLE
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (dev.litetv.ui.GlassAlert.isShowing(this)) return super.onKeyDown(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_SEARCH || keyCode == KeyEvent.KEYCODE_VOICE_ASSIST) {
            startVoice(); return true
        }
        return super.onKeyDown(keyCode, event)
    }

    companion object {
        const val EXTRA_QUERY = "query"
        const val EXTRA_VOICE = "voice"
    }
}
