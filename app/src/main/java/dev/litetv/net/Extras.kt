package dev.litetv.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject

private fun getJson(url: String): JSONObject? {
    val req = Request.Builder().url(url).header("User-Agent", "LiteTV").build()
    return Http.client.newCall(req).execute().use { r ->
        if (!r.isSuccessful) null else JSONObject(r.body?.string() ?: return@use null)
    }
}

/** Like/dislike estimates from the Return YouTube Dislike project. */
object Dislikes {
    class Votes(val likes: Long, val dislikes: Long)

    suspend fun get(videoId: String): Votes? = withContext(Dispatchers.IO) {
        runCatching {
            val o = getJson("https://returnyoutubedislikeapi.com/votes?videoId=$videoId") ?: return@runCatching null
            Votes(o.optLong("likes", -1), o.optLong("dislikes", -1)).takeIf { it.dislikes >= 0 }
        }.getOrNull()
    }
}

/**
 * DeArrow: community-submitted titles and thumbnails that replace clickbait.
 * Results are cached in memory; lookups are limited to a few at a time.
 */
object DeArrow {
    /** [title] / [thumb] are null when the community hasn't replaced the original. */
    class Branding(val title: String?, val thumb: String?)

    private val NONE = Branding(null, null)
    private val cache = object : LinkedHashMap<String, Branding>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Branding>) = size > 400
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val gate = Semaphore(3)

    fun cached(videoId: String): Branding? = synchronized(cache) { cache[videoId] }

    /** Calls [onResult] on the main thread (only if something was replaced). */
    fun lookup(videoId: String, onResult: (Branding) -> Unit) {
        cached(videoId)?.let { if (it !== NONE) onResult(it); return }
        scope.launch {
            val b = gate.withPermit { withContext(Dispatchers.IO) { fetch(videoId) } }
            synchronized(cache) { cache[videoId] = b }
            if (b !== NONE) onResult(b)
        }
    }

    suspend fun get(videoId: String): Branding? {
        cached(videoId)?.let { return it.takeIf { b -> b !== NONE } }
        val b = withContext(Dispatchers.IO) { fetch(videoId) }
        synchronized(cache) { cache[videoId] = b }
        return b.takeIf { it !== NONE }
    }

    private fun fetch(videoId: String): Branding = runCatching {
        val o = getJson("https://sponsor.ajay.app/api/branding?videoID=$videoId") ?: return@runCatching NONE
        val t = o.optJSONArray("titles")?.optJSONObject(0)
        val title = t?.takeIf { !it.optBoolean("original") && (it.optBoolean("locked") || it.optInt("votes") >= 0) }
            ?.optString("title")?.takeIf { it.isNotBlank() }
            // ">" marks words that must not be auto-capitalised; it isn't shown.
            ?.replace(Regex("(^|\\s)>(?=\\S)"), "$1")
        val th = o.optJSONArray("thumbnails")?.optJSONObject(0)
        val thumb = th?.takeIf { !it.optBoolean("original") && (it.optBoolean("locked") || it.optInt("votes") >= 0) }
            ?.optDouble("timestamp", Double.NaN)?.takeIf { !it.isNaN() }
            ?.let { "https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=$videoId&time=$it" }
        if (title == null && thumb == null) NONE else Branding(title, thumb)
    }.getOrDefault(NONE)
}
