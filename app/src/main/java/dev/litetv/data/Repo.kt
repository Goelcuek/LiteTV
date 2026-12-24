package dev.litetv.data

import dev.litetv.net.KidsFallback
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
import org.schabi.newpipe.extractor.exceptions.AccountTerminatedException
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.PaidContentException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException
import org.schabi.newpipe.extractor.exceptions.YoutubeMusicPremiumContentException
import org.schabi.newpipe.extractor.kiosk.KioskInfo
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandler
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory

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

    /** Music section rows: (title, kiosk id or search query). Kiosk ids start with "kiosk:". */
    val MUSIC_ROWS = listOf(
        "Trending music" to "kiosk:trending_music",
        "Pop hits" to "pop hits official music video",
        "Hip-hop & rap" to "hip hop rap official music video",
        "Rock" to "rock songs official music video",
        "Dance & electronic" to "dance electronic music official video",
        "Chill & lo-fi" to "lofi chill music mix",
        "Live performances" to "live music performance concert",
        "Workout music" to "workout music mix",
    )

    /** Kids section rows. */
    val KIDS_ROWS = listOf(
        "Cartoons" to "cartoons for kids full episodes",
        "Nursery rhymes" to "nursery rhymes for children",
        "Kids songs" to "songs for kids sing along",
        "Learning" to "educational videos for kids learning",
        "Science & nature" to "science for kids nature animals",
        "Bedtime stories" to "bedtime stories for kids",
        "Drawing & crafts" to "drawing for kids easy crafts",
    )

    /** One row of a topic section: a kiosk ("kiosk:id") or a video search. */
    suspend fun topicRow(source: String, fresh: Boolean = false): List<Card> {
        if (source.startsWith("kiosk:")) return kiosk(source.removePrefix("kiosk:"))
        val feed = SearchFeed(source, YoutubeSearchQueryHandlerFactory.VIDEOS)
        var cards = feed.load()
        // Refreshing: the same search returns the same videos, so look further down and reshuffle.
        if (fresh) cards = (cards + runCatching { feed.load() }.getOrDefault(emptyList())).shuffled()
        return cards.filter { it.type == Card.VIDEO && !it.live }.distinctBy { it.url }
    }

    /**
     * Applies the user's filters: hide Shorts, never-recommend channels, watched videos and
     * (kids profiles) anything outside the subscribed channels.
     */
    fun List<Card>.visible(blocked: Boolean = true, watched: Boolean = true): List<Card> {
        val hideShorts = Store.hideShorts
        val blockedSet = if (blocked) Store.blockedUrls() else emptySet()
        val watchedSet = if (watched && Store.hideWatched) Store.watched() else emptySet()
        if (!hideShorts && blockedSet.isEmpty() && watchedSet.isEmpty()) return this
        return filter { c ->
            !(hideShorts && c.short) &&
                (c.channelUrl == null || c.channelUrl !in blockedSet) &&
                c.url !in watchedSet
        }
    }

    /** Kids profiles only get videos from channels the parent subscribed to. */
    fun List<Card>.kidsSafe(): List<Card> {
        if (!Store.kids) return this
        val allowed = Store.subscriptions().map { it.url }.toHashSet()
        return filter { it.channelUrl != null && it.channelUrl in allowed }
    }

    fun clearCaches() {
        synchronized(videoCache) { videoCache.clear() }
        feedCache = null
    }

    suspend fun kiosk(id: String): List<Card> = withContext(Dispatchers.IO) {
        val ex = yt.kioskList.getExtractorById(id, null)
        ex.fetchPage()
        KioskInfo.getInfo(ex).relatedItems.mapNotNull { it.toCard() }.visible()
    }

    // ---- Videos (with a tiny cache so details -> player doesn't fetch twice) ----

    private val videoCache = object : LinkedHashMap<String, Pair<Long, Video>>(8, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Pair<Long, Video>>) = size > 4
    }

    /** What [video] is doing right now, shown under the player's spinner. */
    @Volatile var stage = ""

    suspend fun video(url: String, force: Boolean = false): Video = withContext(Dispatchers.IO) {
        if (!force) synchronized(videoCache) {
            videoCache[url]?.let { (at, v) -> if (System.currentTimeMillis() - at < 20 * 60_000) return@withContext v }
        }
        stage = "Asking YouTube…"
        val v = try {
            Video.from(org.schabi.newpipe.extractor.stream.StreamInfo.getInfo(yt, url))
        } catch (e: Exception) {
            val id = runCatching { yt.streamLHFactory.getId(url) }.getOrNull() ?: throw e
            stage = "YouTube refused, trying another way…"
            val signedIn = dev.litetv.net.TvAuth.signedIn && !Store.kids
            when {
                // Bot check, or a video that needs an account: ask as YouTube's TV app,
                // the way SmartTube does (signed in, when the user has signed in).
                isBotCheck(e) || (signedIn && e is AgeRestrictedContentException) ->
                    try { fallbackVideo(url, id) { dev.litetv.net.TvClient.fetch(id) } } catch (fe: Exception) {
                        android.util.Log.w("Repo", "TV client fallback failed", fe)
                        throw e
                    }
                // e.g. "made for kids" videos: the TV client (HD), then the Android client (360p).
                isFallbackCandidate(e) ->
                    try { fallbackVideo(url, id) { dev.litetv.net.TvClient.fetch(id) } } catch (te: Exception) {
                        android.util.Log.w("Repo", "TV client failed", te)
                        stage = "Trying basic quality…"
                        try { fallbackVideo(url, id) { KidsFallback.fetch(id) } } catch (fe: Exception) {
                            throw FallbackFailed(e, te)
                        }
                    }
                else -> throw e
            }
        }
        synchronized(videoCache) { videoCache[url] = System.currentTimeMillis() to v }
        v
    }

    private fun isFallbackCandidate(e: Exception): Boolean = when (e) {
        is AgeRestrictedContentException, is GeographicRestrictionException, is PaidContentException,
        is PrivateContentException, is SignInConfirmNotBotException, is ReCaptchaException,
        is AccountTerminatedException, is YoutubeMusicPremiumContentException -> false
        is ContentNotAvailableException -> true
        else -> e.message?.contains("UNPLAYABLE", ignoreCase = true) == true
    }

    /** Every way to play it was refused; [tv] is what the TV-app request said. */
    class FallbackFailed(val first: Exception, val tv: Exception) : Exception(first.message, first)

    private fun isBotCheck(e: Exception): Boolean =
        e is SignInConfirmNotBotException || e is ReCaptchaException ||
            e.message?.contains("not a bot", ignoreCase = true) == true

    private inline fun fallbackVideo(url: String, id: String, fetch: () -> KidsFallback.Result): Video {
        val r = fetch()
        return Video(
            url = url, id = id, title = r.title, uploader = r.author,
            uploaderUrl = r.channelId?.let { "https://www.youtube.com/channel/$it" },
            uploaderAvatar = null, uploaderSubs = -1,
            thumb = r.thumb, bigThumb = "https://i.ytimg.com/vi/$id/hqdefault.jpg",
            duration = r.lengthSeconds, views = r.viewCount, likes = -1, date = null,
            description = r.description, live = r.isLive,
            related = emptyList(), subtitles = r.subtitles, audioChoices = emptyList(),
            info = null, fallback = r,
        )
    }

    /** Human-readable reason for a failure, shown in the player and on the details page. */
    fun friendlyError(e: Throwable): String = when (e) {
        is FallbackFailed -> when {
            (e.tv.message.orEmpty().let { "LOGIN_REQUIRED" in it || dev.litetv.net.TvClient.REFUSED in it }) && !dev.litetv.net.TvAuth.signedIn ->
                "YouTube wants you to sign in before it plays this video (common for 'made for kids' videos).\n\n" +
                    "Go to Settings → Account → Sign in, then try again."
            else -> friendlyError(e.first).substringBefore("\n\n") + "\n\n" + e.tv.message.orEmpty()
        }
        is AgeRestrictedContentException -> "This video is age-restricted and can't be watched without signing in."
        is GeographicRestrictionException -> "This video isn't available in your country."
        is PaidContentException -> "This is a paid or members-only video."
        is PrivateContentException -> "This video is private."
        is YoutubeMusicPremiumContentException -> "This video needs YouTube Music Premium."
        is SignInConfirmNotBotException, is ReCaptchaException ->
            "YouTube is temporarily blocking this network (\"confirm you're not a bot\"), and LiteTV's TV-app fallback " +
                if (dev.litetv.net.TvAuth.signedIn) "didn't work either. Try again later." else
                    "didn't work either. Signing in (Settings → Account) usually fixes this."
        is AccountTerminatedException -> "The channel that uploaded this video was terminated."
        is ContentNotAvailableException ->
            if (e.message?.contains("UNPLAYABLE", true) == true)
                "YouTube doesn't let third-party apps play this video (common for 'made for kids' videos), " +
                    "and the fallback didn't work either.\n\n${e.message}"
            else "This video isn't available.\n\n${e.message}"
        else -> e.message ?: e.javaClass.simpleName
    }

    suspend fun suggestions(q: String): List<String> = withContext(Dispatchers.IO) {
        runCatching { yt.suggestionExtractor.suggestionList(q) }.getOrDefault(emptyList()).take(8)
    }

    // ---- Paged lists ----

    /** A paged list (search results, channel tab, playlist). Use from one coroutine at a time. */
    abstract class Feed {
        protected var next: Page? = null
        private var started = false
        val hasMore get() = !started || Page.isValid(next)

        protected fun reset() { started = false; next = null }

        /** Recommendation-like lists hide blocked channels; a channel's own page doesn't. */
        protected open val hideBlocked = false

        suspend fun load(): List<Card> = withContext(Dispatchers.IO) {
            val items = if (!started) first().also { started = true }
            else next?.let { more(it) } ?: emptyList()
            items.mapNotNull { it.toCard() }.visible(blocked = hideBlocked, watched = false)
        }

        protected abstract fun first(): List<InfoItem>
        protected abstract fun more(page: Page): List<InfoItem>
    }

    /** [type] is one of YoutubeSearchQueryHandlerFactory.ALL / VIDEOS / CHANNELS / PLAYLISTS. */
    class SearchFeed(query: String, type: String = YoutubeSearchQueryHandlerFactory.ALL) : Feed() {
        private val handler = ServiceList.YouTube.searchQHFactory
            .fromQuery(query, listOf(type), "")
        override val hideBlocked = true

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
        /** Tabs we show, in order: (filter id, label). Known after the first load. */
        var tabs: List<Pair<String, String>> = emptyList()
            private set
        var selected: String = ChannelTabs.VIDEOS
            private set
        private var handlers: Map<String, ListLinkHandler> = emptyMap()
        private var tab: ListLinkHandler? = null

        fun select(filter: String) { selected = filter; reset() }

        override fun first(): List<InfoItem> {
            val info = header ?: ChannelInfo.getInfo(ServiceList.YouTube, url).also { header = it }
            if (handlers.isEmpty()) {
                val wanted = listOf(
                    ChannelTabs.VIDEOS to "Videos",
                    ChannelTabs.SHORTS to "Shorts",
                    ChannelTabs.LIVESTREAMS to "Live",
                    ChannelTabs.PLAYLISTS to "Playlists",
                ).filter { !(Store.hideShorts && it.first == ChannelTabs.SHORTS) }
                val map = LinkedHashMap<String, ListLinkHandler>()
                for ((f, _) in wanted) info.tabs.firstOrNull { f in it.contentFilters }?.let { map[f] = it }
                handlers = map
                tabs = wanted.filter { it.first in map }
                if (selected !in map) selected = tabs.firstOrNull()?.first ?: selected
            }
            val h = handlers[selected] ?: info.tabs.firstOrNull() ?: return emptyList()
            tab = h
            val tabInfo = ChannelTabInfo.getInfo(ServiceList.YouTube, h)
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

    class PlaylistFeed(private val url: String) : Feed() {
        var header: PlaylistInfo? = null
            private set

        override fun first(): List<InfoItem> {
            val info = PlaylistInfo.getInfo(ServiceList.YouTube, url)
            header = info
            next = info.nextPage
            return info.relatedItems
        }

        override fun more(page: Page): List<InfoItem> {
            val p = PlaylistInfo.getMoreItems(ServiceList.YouTube, url, page)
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
        ) return cached.visible()

        val result = latestFrom(subs.map { it.url }, perChannel = 15).take(150)
        // Offline or refused: keep showing the last good list instead of remembering "nothing".
        if (result.isEmpty()) return savedFeed(subs)
        Store.saveFeed(key, result)
        feedCache = result
        feedCacheAt = System.currentTimeMillis()
        feedCacheKey = key
        return result.visible()
    }

    /** The last subscriptions feed, without asking YouTube. */
    fun savedFeed(subs: List<Card>): List<Card> {
        val key = subs.joinToString { it.url }.hashCode()
        return (feedCache?.takeIf { key == feedCacheKey } ?: Store.savedFeed(key)).visible()
    }

    private suspend fun latestFrom(channelUrls: List<String>, perChannel: Int): List<Card> {
        val gate = Semaphore(4) // limit parallel requests: kind to CPU, RAM and YouTube
        val all = coroutineScope {
            channelUrls.map { u ->
                async { gate.withPermit { runCatching { ChannelFeed(u).load().take(perChannel) }.getOrDefault(emptyList()) } }
            }.awaitAll().flatten()
        }
        return all.filter { it.type == Card.VIDEO }.distinctBy { it.url }.sortedByDescending { it.time }
    }

    // ---- "For you": built from what you watched ----

    /**
     * Recommendations from your watch history: related videos of what you watched (collected for
     * free while you watch) plus the ones found by [forYouFromSearch]. Every call gives a new mix,
     * led by videos that weren't on top before.
     */
    fun forYou(): List<Card> {
        val mine = if (accountOn()) recommendable(Store.accountRecs()).filter { !it.live } else emptyList()
        val own = mine.map { it.url }.toHashSet()
        val local = recommendable(Store.searchRecs() + Store.relatedPool()).filter { it.url !in own }
        val all = mine + local
        if (all.isEmpty()) return all
        val shown = Store.shownCounts()
        // Signed in: YouTube's own picks lead, two for every one LiteTV found.
        val mix = if (mine.isEmpty()) Recommender.mix(local, shown, max = 90) else Recommender.blend(
            Recommender.byLeastShown(mine, shown), Recommender.mix(local, shown, max = 40), 90)
        val top = mix.take(Recommender.COUNTED).map { it.url }.toHashSet()
        val known = all.map { it.url }.toHashSet()
        Store.setShownCounts((shown.keys + top).filter { it in known }
            .associateWith { (shown[it] ?: 0) + if (it in top) 1 else 0 })
        return mix
    }

    private fun accountOn() = !Store.kids && Store.accountHome && dev.litetv.net.TvAuth.signedIn

    /** Fetches the signed-in account's YouTube home page; false if there's none or it failed. */
    suspend fun loadAccountRecs(): Boolean {
        if (!accountOn()) return false
        val cards = withContext(Dispatchers.IO) {
            runCatching { dev.litetv.net.AccountFeed.home() }
                .onFailure { android.util.Log.w("Repo", "Account feed failed", it) }.getOrDefault(emptyList())
        }
        if (cards.isEmpty()) return false
        Store.saveAccountRecs(cards)
        return true
    }

    private val SHORT_TOPICS = listOf("funny", "satisfying", "science", "cooking", "football", "animals", "music",
        "travel", "tech", "art", "history", "cars", "life hacks", "nature", "magic tricks", "movies")

    /** A shuffled batch of Shorts: about things you watched, plus a few random topics. */
    suspend fun shorts(): List<Card> {
        if (Store.kids || Store.hideShorts) return emptyList()
        val topics = Store.history().filter { it.type == Card.VIDEO }.take(30).shuffled().take(3)
            .map { similarQuery(it.title, it.channelName.takeIf { kotlin.random.Random.nextBoolean() }) }
        val queries = topics + SHORT_TOPICS.shuffled().take(5 - topics.size)
        val watched = Store.watched()
        val groups = coroutineScope {
            queries.map { q ->
                async {
                    runCatching { SearchFeed("$q #shorts", YoutubeSearchQueryHandlerFactory.VIDEOS).load() }
                        .getOrDefault(emptyList())
                        .filter { it.type == Card.VIDEO && !it.live && (it.short || it.duration in 1..61) && it.url !in watched }
                        .map { it.copy(short = true) }
                }
            }.awaitAll()
        }
        return groups.flatten().distinctBy { it.videoId ?: it.url }.visible().shuffled()
    }

    /** Drops what you've watched or blocked since, keeping the order. */
    fun recommendable(cards: List<Card>): List<Card> {
        if (cards.isEmpty()) return cards
        val watched = Store.history().map { it.url }.toHashSet()
        return cards.filter { it.url !in watched }.visible().kidsSafe()
    }

    /**
     * "For you" when YouTube gives us no related videos: search for videos like the last
     * few things you watched (one search per video, in parallel) and interleave the results.
     */
    /** Search query that finds videos like this one: channel name + the title's main topic. */
    private fun similarQuery(title: String, channelName: String?): String {
        // Titles like "Race Highlights | 2026 Abu Dhabi Grand Prix": the part before
        // the first separator is usually the topic; add the channel to stay on-topic.
        val topic = title.split('|', '–', '—', '#').map { it.trim() }.firstOrNull { it.length >= 6 } ?: title
        return listOfNotNull(channelName?.takeIf { it.isNotBlank() }, topic.take(60)).joinToString(" ")
    }

    /**
     * Videos similar to one video, for "up next" and the details page when YouTube sends no
     * related videos.
     */
    suspend fun similarTo(url: String, title: String, channelName: String?): List<Card> {
        val watched = Store.history().map { it.url }.toHashSet()
        return runCatching { SearchFeed(similarQuery(title, channelName), YoutubeSearchQueryHandlerFactory.VIDEOS).load() }
            .getOrDefault(emptyList())
            .filter { it.type == Card.VIDEO && !it.live && it.url != url && it.url !in watched }
            .visible()
            .kidsSafe()
            .take(20)
    }

    suspend fun forYouFromSearch(): List<Card> {
        val history = Store.history().filter { it.type == Card.VIDEO }
        if (history.isEmpty()) return emptyList()
        val watched = history.map { it.url }.toHashSet()
        // The last two things you watched, plus a different handful from further back each time.
        val recent = history.distinctBy { it.channelUrl ?: it.url }.take(40)
        val seeds = recent.take(2) + recent.drop(2).shuffled().take(4)
        val groups = coroutineScope {
            seeds.map { seed ->
                async {
                    runCatching {
                        // Sometimes leave the channel out, to find the same topic elsewhere.
                        val query = similarQuery(seed.title, seed.channelName.takeIf { kotlin.random.Random.nextInt(3) > 0 })
                        SearchFeed(query, YoutubeSearchQueryHandlerFactory.VIDEOS).load()
                    }.getOrDefault(emptyList())
                        .filter { it.type == Card.VIDEO && !it.live && it.url !in watched }
                        .take(12)
                        .map { it.copy(note = "Because you watched ${seed.title}") }
                        .toMutableList()
                }
            }.awaitAll()
        }
        val out = ArrayList<Card>()
        val seen = HashSet<String>()
        var added = true
        while (added && out.size < 60) {
            added = false
            for (g in groups) {
                while (g.isNotEmpty()) {
                    val c = g.removeAt(0)
                    if (seen.add(c.url)) { out += c; added = true; break }
                }
            }
        }
        if (out.isNotEmpty()) Store.addSearchRecs(out)
        return out.visible().kidsSafe()
    }

    // ---- Comments ----

    class Comment(val author: String, val text: CharSequence, val likes: Int, val date: String?, val pinned: Boolean, val hearted: Boolean, val replies: Int,
        /** Where to load the replies from; null if there are none. */
        val repliesPage: Page? = null)

    /** Paged comments of a video. */
    class Comments(private val url: String) {
        private var info: org.schabi.newpipe.extractor.comments.CommentsInfo? = null
        private var next: Page? = null
        var disabled = false
            private set
        var total = -1
            private set
        val hasMore get() = info == null || Page.isValid(next)

        @Suppress("DEPRECATION")
        private fun map(items: List<org.schabi.newpipe.extractor.comments.CommentsInfoItem>) = items.map { c ->
            val d = c.commentText
            val text: CharSequence = when {
                d == null -> ""
                d.type() == org.schabi.newpipe.extractor.stream.Description.Type.HTML -> android.text.Html.fromHtml(d.content()).toString().trim()
                else -> d.content()
            }
            Comment(c.uploaderName ?: "", text, c.likeCount, c.textualUploadDate, c.isPinned, c.isHeartedByUploader, c.replyCount, c.replies)
        }

        /** One page of replies to a comment, and the page after it (null at the end). */
        suspend fun replies(page: Page): Pair<List<Comment>, Page?> = withContext(Dispatchers.IO) {
            val p = org.schabi.newpipe.extractor.comments.CommentsInfo.getMoreItems(yt, url, page)
            map(p.items) to p.nextPage.takeIf { Page.isValid(it) }
        }

        suspend fun load(): List<Comment> = withContext(Dispatchers.IO) {
            val i = info
            if (i == null) {
                val ni = org.schabi.newpipe.extractor.comments.CommentsInfo.getInfo(yt, url)
                info = ni
                next = ni.nextPage
                disabled = ni.isCommentsDisabled
                total = ni.commentsCount
                map(ni.relatedItems)
            } else {
                val p = next ?: return@withContext emptyList()
                val page = org.schabi.newpipe.extractor.comments.CommentsInfo.getMoreItems(yt, url, p)
                next = page.nextPage
                map(page.items)
            }
        }
    }

    /** Latest uploads from the (non-subscribed) channels you watch the most. */
    suspend fun fromChannelsYouWatch(): List<Card> {
        val subs = Store.subscriptions().map { it.url }.toHashSet()
        val top = Store.history().mapNotNull { it.channelUrl }
            .filter { it !in subs }
            .groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.value }
            .filter { it.value >= 2 }
            .take(4).map { it.key }
        if (top.isEmpty()) return emptyList()
        val watched = Store.history().map { it.url }.toHashSet()
        return latestFrom(top, perChannel = 8).filter { it.url !in watched }.take(30).visible().kidsSafe()
    }
}
