package dev.litetv.ui

import android.content.Context
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.litetv.R
import dev.litetv.data.Repo
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class SearchActivity : ComponentActivity() {

    private lateinit var input: EditText
    private lateinit var list: RecyclerView
    private lateinit var loading: ProgressBar
    private lateinit var message: TextView
    private val adapter = CardAdapter({ Nav.open(this, it) }, { Nav.openChannel(this, it) })

    private var feed: Repo.SearchFeed? = null
    private var job: Job? = null
    private var loadingMore = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_search)
        input = findViewById(R.id.query)
        list = findViewById(R.id.list)
        loading = findViewById(R.id.loading)
        message = findViewById(R.id.message)

        list.layoutManager = GridLayoutManager(this, 4)
        list.itemAnimator = null
        list.adapter = adapter
        list.onNearEnd { loadMore() }

        input.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE || enter) {
                search(input.text.toString()); true
            } else false
        }
        input.requestFocus()
    }

    private fun search(q: String) {
        val query = q.trim()
        if (query.isEmpty()) return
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
}
