package dev.litetv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import dev.litetv.R
import dev.litetv.data.Card
import dev.litetv.data.Fmt
import dev.litetv.data.Store
import dev.litetv.net.DeArrow

/** Adapter for video/channel/playlist tiles. Used for both grids and horizontal rows. */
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
        val known = items.map { it.url }.toHashSet()
        val fresh = list.filter { known.add(it.url) }
        items.addAll(fresh)
        notifyItemRangeInserted(start, fresh.size)
    }

    override fun getItemId(position: Int) = items[position].url.hashCode().toLong()
    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        // Phone lists use a phone-style card (full-width picture, avatar, ⋮ menu).
        val phone = fixedWidthPx == 0 && Device.isNarrow(parent.context)
        val v = LayoutInflater.from(parent.context)
            .inflate(if (phone) R.layout.item_card_phone else R.layout.item_card, parent, false)
        if (fixedWidthPx > 0) v.layoutParams = v.layoutParams.apply { width = fixedWidthPx }
        val glassTv = !phone && dev.litetv.data.Store.theme == 1
        if (phone || glassTv) {
            val d = v.resources.displayMetrics.density
            // Rounded pictures with room around them.
            v.findViewById<View>(R.id.thumb_frame).apply {
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, o: android.graphics.Outline) =
                        o.setRoundRect(0, 0, view.width, view.height, (if (phone) 14 else 11) * d)
                }
                clipToOutline = true
            }
        }
        if (phone) {
            if (dev.litetv.data.Store.cardSize == 0) {
                // Two small cards side by side: no avatar, tighter text, so titles aren't squeezed.
                v.findViewById<View>(R.id.avatar).visibility = View.GONE
                (v.findViewById<View>(R.id.title).parent as View).let { (it.layoutParams as ViewGroup.MarginLayoutParams).marginStart = 0 }
                v.findViewById<TextView>(R.id.title).textSize = 14f
                v.findViewById<TextView>(R.id.subtitle).textSize = 11.5f
            }
        }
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
        private val avatar: TextView? = v.findViewById(R.id.avatar)
        /** Phone-style card: the picture spans the screen, so it needs a big thumbnail. */
        private val bigPicture = avatar != null

        init {
            v.findViewById<View?>(R.id.more)?.apply {
                visibility = if (onLongClick != null) View.VISIBLE else View.GONE
                setOnClickListener { card?.let { onLongClick?.invoke(it) } }
            }
            v.setOnClickListener { Nav.from = thumb; card?.let(onClick) }
            v.setOnLongClickListener {
                val c = card ?: return@setOnLongClickListener false
                onLongClick?.invoke(c); onLongClick != null
            }
            if (avatar == null) v.setOnFocusChangeListener { view, has ->
                // Zoom the selected card and lift it above its neighbours.
                val s = if (has) 1.1f else 1f
                view.animate().scaleX(s).scaleY(s).setDuration(130).start()
                view.translationZ = if (has) 16f else 0f
                title.setTypeface(null, if (has) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            }
        }

        private var boundUrl: String? = null
        private var card: Card? = null

        fun bind(c: Card) {
            card = c
            boundUrl = c.url
            itemView.setTag(R.id.thumb, c.thumb) // for the glow on the TV's Home
            title.text = c.title
            subtitle.text = c.note.ifEmpty { c.subtitle }
            avatar?.let { a ->
                // Phone cards: channel · views · age, like other phone video apps.
                if (c.subtitle.isNotEmpty()) subtitle.text = c.subtitle
                // Letter avatar in a colour that stays the same for each channel.
                val name = (c.channelName ?: c.title).trim()
                a.text = name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "•"
                val hue = ((name.hashCode() % 360) + 360) % 360
                (a.background.mutate() as? android.graphics.drawable.GradientDrawable)
                    ?.setColor(android.graphics.Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.45f, 0.55f)))
                a.visibility = if (c.type == Card.CHANNEL || dev.litetv.data.Store.cardSize == 0) View.GONE else View.VISIBLE
            }
            val isChannel = c.type == Card.CHANNEL
            thumb.scaleType = if (isChannel) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
            val id = if (Store.deArrow) c.videoId else null
            val cached = id?.let { DeArrow.cached(it) }
            val hi = if (cached?.thumb == null && bigPicture) hiResThumb(c) else null
            if (hi != null) {
                // YouTube's 1280x720 (or 480x360 for small cards); the list's picture if a video has none.
                thumb.load(hi) {
                    listener(onError = { _, _ -> if (boundUrl == c.url) thumb.load(c.thumb) })
                }
            } else {
                thumb.load(cached?.thumb ?: c.thumb)
            }
            cached?.title?.let { title.text = it }
            if (id != null && cached == null) {
                // Community titles/thumbnails (DeArrow), applied if this view still shows the card.
                DeArrow.lookup(id) { b ->
                    if (boundUrl != c.url) return@lookup
                    b.title?.let { title.text = it }
                    b.thumb?.let { thumb.load(it) }
                }
            }

            when {
                c.live -> badge(R.drawable.badge_live, "LIVE")
                c.type == Card.PLAYLIST -> badge(R.drawable.badge, "PLAYLIST")
                c.duration > 0 -> badge(R.drawable.badge, Fmt.duration(c.duration))
                c.short -> badge(R.drawable.badge, "SHORT")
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

        private fun badge(bg: Int, text: String) {
            badge.text = text
            if (bg == R.drawable.badge) badge.background = Device.themed(badge.context, R.attr.ltBadge) else badge.setBackgroundResource(bg)
            badge.visibility = View.VISIBLE
        }
    }
}

/** A titled home-screen row; [hero] rows show their first card as a big featured banner. */
data class Row(val title: String, val cards: List<Card>, val hero: Boolean = false, val shorts: Boolean = false)

/** Vertical list of rows (the home screen): one optional hero banner + horizontal card rows. */
/** A sharper thumbnail for full-width phone cards (lists give about 320x180). */
private fun hiResThumb(c: Card): String? {
    if (c.type != Card.VIDEO || c.live) return null
    val id = c.videoId ?: return null
    if (c.thumb != null && !c.thumb.contains("ytimg.com")) return null
    return if (dev.litetv.data.Store.cardSize == 0) "https://i.ytimg.com/vi/$id/hqdefault.jpg"
    else "https://i.ytimg.com/vi/$id/hq720.jpg"
}

/** A list made of titled rows; TVs show them as sideways shelves, phones as one vertical feed. */
abstract class RowsAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    abstract fun submit(list: List<Row>)
    abstract fun remove(title: String)
    abstract fun has(title: String): Boolean
    abstract fun upsert(row: Row, order: List<String>)
}

/** Phone feed: a header per row, then its videos one under another at full width. */
class FeedAdapter(
    onClick: (Card) -> Unit,
    onLongClick: (Card) -> Unit,
    /** Videos shown per row (the header's "See all" can open the rest). */
    private val perRow: Int = 8,
    /** How many videos a given row shows, when it differs from [perRow]. */
    private val perRowFor: (title: String) -> Int = { perRow },
    /** Returns true if the row [title] has a "See all" page, and opens it when [open] is set. */
    private val seeAll: (title: String, open: Boolean) -> Boolean = { _, _ -> false },
    private val onShort: (cards: List<Card>, index: Int) -> Unit = { _, _ -> },
) : RowsAdapter() {

    private val rows = ArrayList<Row>()
    private val entries = ArrayList<Any>() // String = header, Card = video, Row = the Shorts shelf
    private val cards = CardAdapter(onClick, onLongClick)

    private fun rebuild() {
        val old = ArrayList(entries)
        entries.clear()
        // Shorts sit a few videos into the first section, like a break in the feed.
        var shelf = rows.firstOrNull { it.shorts }
        for (r in rows) {
            if (r.shorts) continue
            entries += r.title
            val cards = r.cards.take(perRowFor(r.title))
            val s = shelf
            if (s != null) {
                entries.addAll(cards.take(4)); entries += s; entries.addAll(cards.drop(4))
                shelf = null
            } else entries.addAll(cards)
        }
        shelf?.let { entries += it }
        // Only touch what changed: rows arriving one by one don't redraw every picture or
        // move what you're looking at.
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = old.size
            override fun getNewListSize() = entries.size
            override fun areItemsTheSame(o: Int, n: Int): Boolean {
                val a = old[o]; val b = entries[n]
                return if (a is Card && b is Card) a.url == b.url else if (a is Row && b is Row) true else a == b
            }
            override fun areContentsTheSame(o: Int, n: Int) = old[o] == entries[n]
        }, false).dispatchUpdatesTo(this)
    }

    override fun submit(list: List<Row>) { rows.clear(); rows.addAll(list); rebuild() }

    override fun remove(title: String) {
        if (rows.removeAll { it.title == title }) rebuild()
    }

    override fun has(title: String) = rows.any { it.title == title }

    override fun upsert(row: Row, order: List<String>) {
        val i = rows.indexOfFirst { it.title == row.title }
        if (i >= 0) rows[i] = row else {
            fun rank(t: String) = order.indexOf(t).let { if (it < 0) Int.MAX_VALUE else it }
            val r = rank(row.title)
            var at = rows.indexOfFirst { rank(it.title) > r }
            if (at < 0) at = rows.size
            rows.add(at, row)
        }
        rebuild()
    }

    override fun getItemCount() = entries.size
    override fun getItemViewType(position: Int) = when (entries[position]) { is String -> 0; is Row -> 2; else -> 1 }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        if (viewType == 1) return cards.onCreateViewHolder(parent, 0)
        if (viewType == 2) return ShelfVH(LayoutInflater.from(parent.context).inflate(R.layout.item_shorts_shelf, parent, false))
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_feed_header, parent, false)
        return object : RecyclerView.ViewHolder(v) {}
    }

    override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
        when (val e = entries[position]) {
            is Card -> (h as CardAdapter.VH).bind(e)
            is Row -> (h as ShelfVH).adapter.submit(e.cards.take(24))
            is String -> {
                h.itemView.findViewById<TextView>(R.id.header_title).text = e
                val more = h.itemView.findViewById<TextView>(R.id.header_more)
                val has = seeAll(e, false)
                more.visibility = if (has) View.VISIBLE else View.GONE
                h.itemView.isClickable = has
                h.itemView.setOnClickListener(if (has) View.OnClickListener { seeAll(e, true) } else null)
            }
        }
    }

    private inner class ShelfVH(v: View) : RecyclerView.ViewHolder(v) {
        val adapter = ShortsShelf(onShort)
        init {
            v.findViewById<RecyclerView>(R.id.shelf).apply {
                layoutManager = LinearLayoutManager(v.context, LinearLayoutManager.HORIZONTAL, false)
                itemAnimator = null
                adapter = this@ShelfVH.adapter
            }
        }
    }

    override fun onViewRecycled(h: RecyclerView.ViewHolder) {
        if (h is CardAdapter.VH) { h.thumb.dispose(); h.thumb.setImageDrawable(null) }
    }
}

/** The sideways strip of Shorts in the phone feed. */
private class ShortsShelf(private val onClick: (List<Card>, Int) -> Unit) : RecyclerView.Adapter<ShortsShelf.VH>() {
    private var items: List<Card> = emptyList()

    fun submit(list: List<Card>) {
        if (list == items) return
        items = list
        notifyDataSetChanged()
    }

    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_short_card, parent, false))

    override fun onBindViewHolder(h: VH, position: Int) {
        val c = items[position]
        h.title.text = c.title
        h.subtitle.text = if (c.views >= 0) Fmt.views(c.views, false) else c.channelName.orEmpty()
        val id = c.videoId
        // The upright picture, or the usual one if a Short has none.
        h.thumb.load(if (id != null) "https://i.ytimg.com/vi/$id/oardefault.jpg" else c.thumb) {
            listener(onError = { _, _ -> if (items.getOrNull(h.bindingAdapterPosition) == c) h.thumb.load(c.thumb) })
        }
    }

    override fun onViewRecycled(h: VH) { h.thumb.dispose(); h.thumb.setImageDrawable(null) }

    inner class VH(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val title: TextView = v.findViewById(R.id.title)
        val subtitle: TextView = v.findViewById(R.id.subtitle)
        init {
            v.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, o: android.graphics.Outline) =
                    o.setRoundRect(0, 0, view.width, view.height, 16 * view.resources.displayMetrics.density)
            }
            v.clipToOutline = true
            v.setOnClickListener { bindingAdapterPosition.let { if (it >= 0) { Nav.from = v; onClick(items, it) } } }
        }
    }
}

/** Space at the start of every row, so cards can slide under the TV's glass side menu. */
var rowLeadPx = 0

private fun applyLead(row: View) {
    if (rowLeadPx == 0) return
    val title = row.findViewById<View>(R.id.row_title)
    (title.layoutParams as ViewGroup.MarginLayoutParams).marginStart += rowLeadPx
    val rv = row.findViewById<View>(R.id.row_list)
    rv.setPaddingRelative(rv.paddingStart + rowLeadPx, rv.paddingTop, rv.paddingEnd, rv.paddingBottom)
}

class RowAdapter(
    private val onClick: (Card) -> Unit,
    private val onLongClick: (Card) -> Unit,
    private val onPlay: (Card) -> Unit,
) : RowsAdapter() {

    private val rows = ArrayList<Row>()
    // One shared pool: all rows recycle the same card views, keeping view count (and RAM) low.
    private val pool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0, 24) }

    override fun submit(list: List<Row>) {
        rows.clear(); rows.addAll(list); notifyDataSetChanged()
    }

    override fun remove(title: String) {
        val i = rows.indexOfFirst { it.title == title }
        if (i >= 0) { rows.removeAt(i); notifyItemRemoved(i) }
    }

    override fun has(title: String) = rows.any { it.title == title }

    override fun upsert(row: Row, order: List<String>) {
        val i = rows.indexOfFirst { it.title == row.title }
        if (i >= 0) {
            if (rows[i] != row) { rows[i] = row; notifyItemChanged(i) }
            return
        }
        fun rank(t: String) = order.indexOf(t).let { if (it < 0) Int.MAX_VALUE else it }
        val r = rank(row.title)
        var at = rows.indexOfFirst { rank(it.title) > r }
        if (at < 0) at = rows.size
        rows.add(at, row)
        notifyItemInserted(at)
    }

    override fun getItemCount() = rows.size
    override fun getItemViewType(position: Int) = if (rows[position].hero) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inf = LayoutInflater.from(parent.context)
        return if (viewType == 1) HeroVH(inf.inflate(R.layout.item_hero, parent, false))
        else RowVH(inf.inflate(R.layout.item_row, parent, false).also { applyLead(it) })
    }

    override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
        val r = rows[position]
        when (h) {
            is HeroVH -> h.bind(r)
            is RowVH -> { h.title.text = r.title; h.adapter.submit(r.cards) }
        }
    }

    override fun onViewRecycled(h: RecyclerView.ViewHolder) {
        if (h is HeroVH) { h.image.dispose(); h.image.setImageDrawable(null) }
    }

    inner class RowVH(v: View) : RecyclerView.ViewHolder(v) {
        val title: TextView = v.findViewById(R.id.row_title)
        val list: RecyclerView = v.findViewById(R.id.row_list)
        val adapter = CardAdapter(
            onClick, onLongClick,
            fixedWidthPx = (Device.rowCardDp() * v.resources.displayMetrics.density).toInt()
        )

        init {
            list.layoutManager = RowLayoutManager(v.context).apply {
                initialPrefetchItemCount = 5
            }
            list.setRecycledViewPool(pool)
            list.setHasFixedSize(true)
            list.itemAnimator = null
            list.adapter = adapter
        }
    }

    inner class HeroVH(v: View) : RecyclerView.ViewHolder(v) {
        val image: ImageView = v.findViewById(R.id.hero_image)
        private val label: TextView = v.findViewById(R.id.hero_label)
        private val title: TextView = v.findViewById(R.id.hero_title)
        private val subtitle: TextView = v.findViewById(R.id.hero_subtitle)
        val play: View = v.findViewById(R.id.hero_play)
        private val details: View = v.findViewById(R.id.hero_details)
        private var card: Card? = null

        init {
            play.setOnClickListener { card?.let(onPlay) }
            details.setOnClickListener { card?.let(onClick) }
            details.setOnLongClickListener { card?.let(onLongClick); true }
            // Focusing the banner's buttons brings the whole banner (title included) into view.
            val toTop = View.OnFocusChangeListener { _, has ->
                if (has) (itemView.parent as? RecyclerView)?.smoothScrollToPosition(0)
            }
            play.onFocusChangeListener = toTop
            details.onFocusChangeListener = toTop
        }

        fun bind(r: Row) {
            val c = r.cards.firstOrNull() ?: return
            card = c
            label.text = c.note.ifEmpty { r.title }
            title.text = c.title
            subtitle.text = listOfNotNull(
                c.channelName,
                Fmt.duration(c.duration).ifEmpty { null },
            ).joinToString(" • ")
            // A larger thumbnail for the banner (still JPEG ~480p, decoded at view size).
            image.load(bigThumb(c))
        }

        private fun bigThumb(c: Card): String? {
            val id = Regex("[?&]v=([\\w-]{11})").find(c.url)?.groupValues?.get(1)
                ?: Regex("/(?:shorts|live)/([\\w-]{11})").find(c.url)?.groupValues?.get(1)
            return if (id != null) "https://i.ytimg.com/vi/$id/hqdefault.jpg" else c.thumb
        }
    }
}

/** Horizontal chips (search suggestions / recent searches). */
class ChipAdapter(private val onClick: (String) -> Unit) : RecyclerView.Adapter<ChipAdapter.VH>() {
    private val items = ArrayList<String>()

    fun submit(list: List<String>) { items.clear(); items.addAll(list); notifyDataSetChanged() }

    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_chip, parent, false) as TextView)

    override fun onBindViewHolder(h: VH, position: Int) { h.text.text = items[position] }

    inner class VH(val text: TextView) : RecyclerView.ViewHolder(text) {
        init { text.setOnClickListener { items.getOrNull(bindingAdapterPosition)?.let(onClick) } }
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
