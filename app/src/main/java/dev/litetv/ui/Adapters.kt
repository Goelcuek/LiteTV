package dev.litetv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import dev.litetv.R
import dev.litetv.data.Card
import dev.litetv.data.Fmt

/** Adapter for video/channel tiles. Used for both grids and horizontal rows. */
class CardAdapter(
    private val onClick: (Card) -> Unit,
    private val onLongClick: ((Card) -> Unit)? = null,
    /** Fixed card width in px for horizontal rows; 0 = fill the grid cell. */
    private val fixedWidthPx: Int = 0,
) : RecyclerView.Adapter<CardAdapter.VH>() {

    val items = ArrayList<Card>()

    init { setHasStableIds(true) }

    fun submit(list: List<Card>) {
        items.clear(); items.addAll(list); notifyDataSetChanged()
    }

    fun append(list: List<Card>) {
        val start = items.size
        val fresh = list.filter { c -> items.none { it.url == c.url } }
        items.addAll(fresh)
        notifyItemRangeInserted(start, fresh.size)
    }

    override fun getItemId(position: Int) = items[position].url.hashCode().toLong()
    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_card, parent, false)
        if (fixedWidthPx > 0) v.layoutParams = v.layoutParams.apply { width = fixedWidthPx }
        return VH(v)
    }

    override fun onBindViewHolder(h: VH, position: Int) = h.bind(items[position])

    override fun onViewRecycled(h: VH) {
        // Release the bitmap right away so recycled views don't pin memory.
        h.thumb.dispose()
        h.thumb.setImageDrawable(null)
    }

    inner class VH(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        private val title: TextView = v.findViewById(R.id.title)
        private val subtitle: TextView = v.findViewById(R.id.subtitle)
        private val badge: TextView = v.findViewById(R.id.badge)
        private val progress: View = v.findViewById(R.id.progress)

        init {
            v.setOnClickListener { items.getOrNull(bindingAdapterPosition)?.let(onClick) }
            v.setOnLongClickListener {
                val c = items.getOrNull(bindingAdapterPosition) ?: return@setOnLongClickListener false
                onLongClick?.invoke(c); onLongClick != null
            }
            v.setOnFocusChangeListener { view, has ->
                val s = if (has) 1.06f else 1f
                view.animate().scaleX(s).scaleY(s).setDuration(120).start()
                view.elevation = if (has) 8f else 0f
            }
        }

        fun bind(c: Card) {
            title.text = c.title
            subtitle.text = c.subtitle
            val isChannel = c.type == Card.CHANNEL
            thumb.scaleType = if (isChannel) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
            thumb.load(c.thumb)

            when {
                c.live -> { badge.text = "LIVE"; badge.setBackgroundResource(R.drawable.badge_live); badge.visibility = View.VISIBLE }
                c.duration > 0 -> { badge.text = Fmt.duration(c.duration); badge.setBackgroundResource(R.drawable.badge); badge.visibility = View.VISIBLE }
                else -> badge.visibility = View.GONE
            }

            if (c.positionMs > 0 && c.duration > 0) {
                val frac = (c.positionMs / 1000f / c.duration).coerceIn(0f, 1f)
                progress.visibility = View.VISIBLE
                progress.post {
                    val parentW = (progress.parent as View).width
                    progress.layoutParams = progress.layoutParams.apply { width = (parentW * frac).toInt() }
                }
            } else {
                progress.visibility = View.GONE
            }
        }
    }
}

data class Row(val title: String, val cards: List<Card>)

/** Vertical list of titled horizontal rows (the home screen). */
class RowAdapter(
    private val onClick: (Card) -> Unit,
    private val onLongClick: (Card) -> Unit,
) : RecyclerView.Adapter<RowAdapter.VH>() {

    private val rows = ArrayList<Row>()
    // One shared pool: all rows recycle the same card views, keeping view count (and RAM) low.
    private val pool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0, 24) }

    fun submit(list: List<Row>) {
        rows.clear(); rows.addAll(list); notifyDataSetChanged()
    }

    fun upsert(row: Row, order: List<String>) {
        val i = rows.indexOfFirst { it.title == row.title }
        if (i >= 0) { rows[i] = row; notifyItemChanged(i); return }
        val rank = order.indexOf(row.title).let { if (it < 0) Int.MAX_VALUE else it }
        var at = rows.indexOfFirst { order.indexOf(it.title).let { r -> if (r < 0) Int.MAX_VALUE else r } > rank }
        if (at < 0) at = rows.size
        rows.add(at, row)
        notifyItemInserted(at)
    }

    override fun getItemCount() = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_row, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(h: VH, position: Int) {
        val r = rows[position]
        h.title.text = r.title
        h.adapter.submit(r.cards)
    }

    inner class VH(v: View) : RecyclerView.ViewHolder(v) {
        val title: TextView = v.findViewById(R.id.row_title)
        val list: RecyclerView = v.findViewById(R.id.row_list)
        val adapter = CardAdapter(
            onClick, onLongClick,
            fixedWidthPx = (200 * v.resources.displayMetrics.density).toInt()
        )

        init {
            list.layoutManager = LinearLayoutManager(v.context, LinearLayoutManager.HORIZONTAL, false).apply {
                initialPrefetchItemCount = 5
            }
            list.setRecycledViewPool(pool)
            list.setHasFixedSize(true)
            list.itemAnimator = null
            list.adapter = adapter
        }
    }
}

/** Calls [onNearEnd] when the user scrolls/focuses close to the end of a list. */
fun RecyclerView.onNearEnd(threshold: Int = 8, onNearEnd: () -> Unit) {
    addOnScrollListener(object : RecyclerView.OnScrollListener() {
        override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
            val lm = rv.layoutManager as? LinearLayoutManager ?: return
            val total = rv.adapter?.itemCount ?: return
            if (total > 0 && lm.findLastVisibleItemPosition() >= total - threshold) onNearEnd()
        }
    })
}
