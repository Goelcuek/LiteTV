package dev.litetv.net

import dev.litetv.data.Card
import org.json.JSONArray
import org.json.JSONObject

/**
 * The signed-in account's own YouTube home feed, read the way YouTube's TV app does. Blocking.
 *
 * YouTube reshuffles the layout around the videos often, so this looks for video tiles anywhere in
 * the answer instead of following one fixed path.
 */
object AccountFeed {
    fun home(pages: Int = 2): List<Card> {
        if (!TvAuth.signedIn) return emptyList()
        val out = LinkedHashMap<String, Card>()
        var resp = TvClient.browse("FEwhat_to_watch", null)
        for (page in 1..pages) {
            parse(resp).forEach { out.putIfAbsent(it.url, it) }
            if (page == pages) break
            val next = continuation(resp) ?: break
            resp = runCatching { TvClient.browse(null, next) }.getOrNull() ?: break
        }
        return out.values.toList()
    }

    internal fun parse(o: JSONObject): List<Card> {
        val out = LinkedHashMap<String, Card>()
        walk(o) { key, v -> if (key == "tileRenderer") tile(v)?.let { out.putIfAbsent(it.url, it) } }
        return out.values.toList()
    }

    /** The page's own "load more" token (each row also has one; the page's sits outside the rows). */
    internal fun continuation(o: JSONObject): String? {
        var found: String? = null
        fun list(c: JSONArray?) {
            for (i in 0 until (c?.length() ?: 0)) {
                c?.optJSONObject(i)?.optJSONObject("nextContinuationData")?.optString("continuation")
                    ?.takeIf { it.isNotEmpty() }?.let { if (found == null) found = it }
            }
        }
        walk(o) { key, v ->
            if (key == "sectionListRenderer" || key == "sectionListContinuation") list(v.optJSONArray("continuations"))
        }
        return found
    }

    private fun walk(any: Any?, visit: (String, JSONObject) -> Unit) {
        when (any) {
            is JSONObject -> for (k in any.keys()) {
                val v = any.opt(k)
                if (v is JSONObject) visit(k, v)
                walk(v, visit)
            }
            is JSONArray -> for (i in 0 until any.length()) walk(any.opt(i), visit)
        }
    }

    private fun text(o: JSONObject?): String {
        if (o == null) return ""
        o.optString("simpleText").takeIf { it.isNotEmpty() }?.let { return it }
        val runs = o.optJSONArray("runs") ?: return ""
        return (0 until runs.length()).joinToString("") { runs.optJSONObject(it)?.optString("text").orEmpty() }
    }

    private val ID = Regex("[\\w-]{11}")
    private val CHANNEL = Regex("\"browseId\":\"(UC[\\w-]{22})\"")

    private fun tile(t: JSONObject): Card? {
        val id = t.optString("contentId")
        if (!ID.matches(id) || t.toString().contains("\"adSlotRenderer\"")) return null
        val type = t.optString("contentType")
        if (type.isNotEmpty() && !type.contains("VIDEO") && !type.contains("SHORT")) return null
        val meta = t.optJSONObject("metadata")?.optJSONObject("tileMetadataRenderer") ?: return null
        val title = text(meta.optJSONObject("title")).ifEmpty { return null }

        // Lines under the title: the channel, then "views • age".
        val lines = ArrayList<List<String>>()
        val la = meta.optJSONArray("lines") ?: JSONArray()
        for (i in 0 until la.length()) {
            val items = la.optJSONObject(i)?.optJSONObject("lineRenderer")?.optJSONArray("items") ?: continue
            lines += (0 until items.length())
                .map { text(items.optJSONObject(it)?.optJSONObject("lineItemRenderer")?.optJSONObject("text")).trim() }
                .filter { it.isNotEmpty() && it != "•" && it != "·" }
        }
        val channel = lines.firstOrNull()?.firstOrNull().orEmpty()
        val rest = lines.drop(1).flatten()

        var duration = -1L
        var live = false
        val header = t.optJSONObject("header")?.optJSONObject("tileHeaderRenderer")
        walk(header?.optJSONArray("thumbnailOverlays")) { key, v ->
            if (key == "thumbnailOverlayTimeStatusRenderer") {
                if (v.optString("style") == "LIVE") live = true
                seconds(text(v.optJSONObject("text")))?.let { duration = it }
            }
        }
        val short = type.contains("SHORT") || t.optJSONObject("onSelectCommand")?.has("reelWatchEndpoint") == true
        return Card(
            type = Card.VIDEO,
            url = "https://www.youtube.com/watch?v=$id",
            title = title,
            subtitle = (listOf(channel) + rest).filter { it.isNotEmpty() }.joinToString(" • "),
            thumb = "https://i.ytimg.com/vi/$id/mqdefault.jpg",
            duration = duration,
            channelUrl = CHANNEL.find(t.toString())?.groupValues?.get(1)?.let { "https://www.youtube.com/channel/$it" },
            channelName = channel.ifEmpty { null },
            live = live,
            short = short,
        )
    }

    /** "1:02:03" → 3723 */
    internal fun seconds(s: String): Long? {
        val p = s.trim().split(':').map { it.toLongOrNull() ?: return null }
        return if (p.size in 2..3) p.fold(0L) { a, b -> a * 60 + b } else null
    }
}
