package dev.litetv.ui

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
import dev.litetv.data.Repo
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
        setContentView(R.layout.activity_search)
        input = findViewById(R.id.query)
        list = findViewById(R.id.list)
        chips = findViewById(R.id.chips)
        chipsLabel = findViewById(R.id.chips_label)
        loading = findViewById(R.id.loading)
        message = findViewById(R.id.message)

        list.layoutManager = GridLayoutManager(this, 4)
        list.itemAnimator = null
        list.adapter = adapter
        list.onNearEnd { loadMore() }

        chips.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        chips.adapter = chipAdapter
        showRecent()

        findViewById<View>(R.id.mic).setOnClickListener { startVoice() }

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

    private fun search(q: String) {
        val query = q.trim()
        if (query.isEmpty()) return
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
        val f = Repo.SearchFeed(query)
        feed = f
        job = lifecycleScope.launch {
            val r = runCatching { f.load() }
            loading.visibility = View.GONE
            r.onSuccess {
                adapter.submit(it)
                if (it.isEmpty()) showMessage("No results for \"$query\"")
                else list.post { list.getChildAt(0)?.requestFocus() }
            }.onFailure { showMessage("Search failed: ${it.message}") }
        }
    }

    private fun loadMore() {
        val f = feed ?: return
        if (loadingMore || !f.hasMore) return
        loadingMore = true
        lifecycleScope.launch {
            runCatching { f.load() }.onSuccess { adapter.append(it) }
            loadingMore = false
        }
    }

    private fun showMessage(text: String) {
        message.text = text
        message.visibility = View.VISIBLE
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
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
