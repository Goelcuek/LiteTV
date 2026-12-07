package dev.litetv.data

import android.content.Context
import android.content.SharedPreferences
import dev.litetv.App
import org.json.JSONArray
import org.json.JSONObject

/** Tiny local persistence (SharedPreferences + JSON). No database = no extra RAM or startup cost. */
object Store {
    private val prefs: SharedPreferences by lazy {
        App.instance.getSharedPreferences("litetv", Context.MODE_PRIVATE)
    }

    private fun readList(key: String): MutableList<Card> {
        val raw = prefs.getString(key, null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            MutableList(arr.length()) { Card.fromJson(arr.getJSONObject(it)) }
        }.getOrDefault(mutableListOf())
    }

    private fun writeList(key: String, list: List<Card>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(key, arr.toString()).apply()
    }

    // ---- Subscriptions ----
    fun subscriptions(): List<Card> = readList("subs")

    fun isSubscribed(channelUrl: String) = subscriptions().any { it.url == channelUrl }

    fun setSubscribed(channel: Card, on: Boolean) {
        val list = readList("subs").filterNot { it.url == channel.url }.toMutableList()
        if (on) list.add(channel)
        list.sortBy { it.title.lowercase() }
        writeList("subs", list)
    }

    /** Adds many channels at once (import). Returns how many were new. */
    fun addSubscriptions(channels: List<Card>): Int {
        val list = readList("subs")
        val known = list.map { it.url }.toHashSet()
        val fresh = channels.filter { known.add(it.url) }
        list.addAll(fresh)
        list.sortBy { it.title.lowercase() }
        writeList("subs", list)
        return fresh.size
    }

    // ---- Watch history (with resume position) ----
    fun history(): List<Card> = readList("history")

    fun resumePosition(url: String): Long = history().firstOrNull { it.url == url }?.positionMs ?: 0

    fun addHistory(card: Card) {
        val list = readList("history").filterNot { it.url == card.url }.toMutableList()
        list.add(0, card)
        writeList("history", list.take(200))
    }

    fun removeHistory(url: String) = writeList("history", readList("history").filterNot { it.url == url })

    fun clearHistory() = prefs.edit().remove("history").remove("pool").apply()

    // ---- Watch later ----
    fun watchLater(): List<Card> = readList("later")

    fun isLater(url: String) = watchLater().any { it.url == url }

    fun setLater(card: Card, on: Boolean) {
        val list = readList("later").filterNot { it.url == card.url }.toMutableList()
        if (on) list.add(0, card.copy(positionMs = 0, note = ""))
        writeList("later", list.take(300))
    }

    // ---- Recommendation pool: related videos of what you watched ----
    /** Remembers the related videos of something you watched; feeds the "For you" rows. */
    fun addRelated(seedTitle: String, related: List<Card>) {
        if (related.isEmpty()) return
        val note = "Because you watched $seedTitle"
        val tagged = related.filter { it.type == Card.VIDEO && !it.live }.take(12).map { it.copy(note = note) }
        val urls = tagged.map { it.url }.toHashSet()
        val list = readList("pool").filterNot { it.url in urls || it.note == note }.toMutableList()
        list.addAll(0, tagged)
        writeList("pool", list.take(144)) // ~12 seed videos worth
    }

    fun relatedPool(): List<Card> = readList("pool")

    // ---- Recent searches ----
    fun recentSearches(): List<String> {
        val raw = prefs.getString("searches", null) ?: return emptyList()
        return runCatching { JSONArray(raw).let { a -> List(a.length()) { a.getString(it) } } }.getOrDefault(emptyList())
    }

    fun addSearch(q: String) {
        val list = (listOf(q) + recentSearches().filterNot { it.equals(q, ignoreCase = true) }).take(15)
        prefs.edit().putString("searches", JSONArray(list).toString()).apply()
    }

    fun clearSearches() = prefs.edit().remove("searches").apply()

    // ---- Small key/value helpers (used by the TV launcher integration) ----
    fun getLong(key: String, def: Long = 0) = prefs.getLong(key, def)
    fun putLong(key: String, v: Long) = prefs.edit().putLong(key, v).apply()
    fun getJson(key: String): JSONObject =
        runCatching { JSONObject(prefs.getString(key, "{}") ?: "{}") }.getOrDefault(JSONObject())
    fun putJson(key: String, o: JSONObject) = prefs.edit().putString(key, o.toString()).apply()

    // ---- Settings ----
    var maxHeight: Int
        get() = prefs.getInt("max_height", 1080)
        set(v) = prefs.edit().putInt("max_height", v).apply()

    /** "avc1" (H.264, hardware-decoded everywhere), "vp9" or "av01". */
    var codec: String
        get() = prefs.getString("codec", "avc1") ?: "avc1"
        set(v) = prefs.edit().putString("codec", v).apply()

    var autoplay: Boolean
        get() = prefs.getBoolean("autoplay", true)
        set(v) = prefs.edit().putBoolean("autoplay", v).apply()

    var sponsorBlock: Boolean
        get() = prefs.getBoolean("sponsorblock", true)
        set(v) = prefs.edit().putBoolean("sponsorblock", v).apply()

    var hideShorts: Boolean
        get() = prefs.getBoolean("hide_shorts", false)
        set(v) = prefs.edit().putBoolean("hide_shorts", v).apply()

    /** How far left/right jump while watching, in seconds. */
    var seekStep: Int
        get() = prefs.getInt("seek_step", 10)
        set(v) = prefs.edit().putInt("seek_step", v).apply()

    var showDetails: Boolean
        get() = prefs.getBoolean("show_details", true)
        set(v) = prefs.edit().putBoolean("show_details", v).apply()

    /** Last chosen caption language tag ("" = captions off). */
    var captionLang: String
        get() = prefs.getString("caption_lang", "") ?: ""
        set(v) = prefs.edit().putString("caption_lang", v).apply()

    var lastUpdateCheck: Long
        get() = prefs.getLong("update_check", 0)
        set(v) = prefs.edit().putLong("update_check", v).apply()
}
