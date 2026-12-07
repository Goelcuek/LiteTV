package dev.litetv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.channel.ChannelInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabs
import org.schabi.newpipe.extractor.kiosk.KioskInfo
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandler
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.StreamInfo

/** All network access to YouTube goes through here; every call runs on Dispatchers.IO. */
object Repo {
    private val yt get() = ServiceList.YouTube

    /** Home rows, in display order. Kiosks YouTube no longer serves are just skipped. */
    val HOME_KIOSKS = listOf(
        "trending_music" to "Trending music",
        "trending_gaming" to "Gaming",
        "live" to "Live now",
        "trending_movies_and_shows" to "Movies & trailers",
        "trending_podcasts_episodes" to "Podcasts",
    )

    suspend fun kiosk(id: String): List<Card> = withContext(Dispatchers.IO) {
        val ex = yt.kioskList.getExtractorById(id, null)
        ex.fetchPage()
        KioskInfo.getInfo(ex).relatedItems.mapNotNull { it.toCard() }
    }

    suspend fun stream(url: String): StreamInfo = withContext(Dispatchers.IO) {
        StreamInfo.getInfo(yt, url)
    }

    /** A paged list (search results, channel uploads). Not thread-safe; use from one coroutine. */
    abstract class Feed {
        protected var next: Page? = null
        private var started = false
        val hasMore get() = !started || Page.isValid(next)

        suspend fun load(): List<Card> = withContext(Dispatchers.IO) {
            val items = if (!started) first().also { started = true }
            else next?.let { more(it) } ?: emptyList()
            items.mapNotNull { it.toCard() }
        }

        protected abstract fun first(): List<InfoItem>
        protected abstract fun more(page: Page): List<InfoItem>
    }

    class SearchFeed(query: String) : Feed() {
        private val handler = ServiceList.YouTube.searchQHFactory
            .fromQuery(query, listOf(YoutubeSearchQueryHandlerFactory.ALL), "")

        override fun first(): List<InfoItem> {
            val info = SearchInfo.getInfo(ServiceList.YouTube, handler)
            next = info.nextPage
            return info.relatedItems
        }

        override fun more(page: Page): List<InfoItem> {
            val p = SearchInfo.getMoreItems(ServiceList.YouTube, handler, page)
            next = p.nextPage
            return p.items
        }
    }

    class ChannelFeed(private val url: String) : Feed() {
        var header: ChannelInfo? = null
            private set
        private var tab: ListLinkHandler? = null

        override fun first(): List<InfoItem> {
            val info = ChannelInfo.getInfo(ServiceList.YouTube, url)
            header = info
            val tabs = info.tabs
            val videos = tabs.firstOrNull { ChannelTabs.VIDEOS in it.contentFilters }
                ?: tabs.firstOrNull { ChannelTabs.LIVESTREAMS in it.contentFilters }
                ?: tabs.firstOrNull()
                ?: return emptyList()
            tab = videos
            val tabInfo = ChannelTabInfo.getInfo(ServiceList.YouTube, videos)
            next = tabInfo.nextPage
            return tabInfo.relatedItems
        }

        override fun more(page: Page): List<InfoItem> {
            val t = tab ?: return emptyList()
            val p = ChannelTabInfo.getMoreItems(ServiceList.YouTube, t, page)
            next = p.nextPage
            return p.items
        }
    }

    // ---- Subscription feed (local subscriptions, no Google account) ----

    private var feedCache: List<Card>? = null
    private var feedCacheAt = 0L
    private var feedCacheKey = 0

    suspend fun subscriptionFeed(subs: List<Card>, force: Boolean = false): List<Card> {
        val key = subs.joinToString { it.url }.hashCode()
        val cached = feedCache
        if (!force && cached != null && key == feedCacheKey &&
            System.currentTimeMillis() - feedCacheAt < 15 * 60_000
        ) return cached

        val gate = Semaphore(4) // limit parallel requests: kind to CPU, RAM and YouTube
        val all = coroutineScope {
            subs.map { s ->
                async {
                    gate.withPermit { runCatching { ChannelFeed(s.url).load().take(15) }.getOrDefault(emptyList()) }
                }
            }.awaitAll().flatten()
        }
        val result = all.filter { it.type == Card.VIDEO }
            .distinctBy { it.url }
            .sortedByDescending { it.time }
            .take(150)
        feedCache = result
        feedCacheAt = System.currentTimeMillis()
        feedCacheKey = key
        return result
    }
}
