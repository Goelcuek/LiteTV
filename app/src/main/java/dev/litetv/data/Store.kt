package dev.litetv.data

import android.content.Context
import android.content.SharedPreferences
import dev.litetv.App
import org.json.JSONArray
import org.json.JSONObject

/** Tiny local persistence (SharedPreferences + JSON). No database = no extra RAM or startup cost. */
object Store {
    @Volatile private var cached: SharedPreferences? = null

    /** The current profile's data. */
    private val prefs: SharedPreferences
        get() = cached ?: App.instance.getSharedPreferences(Profiles.prefsName(), Context.MODE_PRIVATE).also { cached = it }

    /** Call after switching profile or restoring a backup. */
    fun reload() {
        cached = null
        watchedCache = null
        blockedCache = null
    }

    val kids: Boolean get() = Profiles.current().kids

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

    fun clearHistory() {
        prefs.edit().remove("history").remove("pool").remove("recs").remove("shown").remove("watched").apply()
        watchedCache = null
    }

    // ---- Watched (finished) videos, for "Hide watched videos" ----
    @Volatile private var watchedCache: Set<String>? = null

    private fun readStrings(key: String): MutableList<String> {
        val raw = prefs.getString(key, null) ?: return mutableListOf()
        return runCatching { JSONArray(raw).let { a -> MutableList(a.length()) { a.getString(it) } } }.getOrDefault(mutableListOf())
    }

    fun watched(): Set<String> = watchedCache ?: readStrings("watched").toHashSet().also { watchedCache = it }

    fun setWatched(url: String, on: Boolean) {
        val list = readStrings("watched").filterNot { it == url }.toMutableList()
        if (on) list.add(0, url)
        prefs.edit().putString("watched", JSONArray(list.take(2000)).toString()).apply()
        watchedCache = null
    }

    // ---- Channels you never want recommended ----
    @Volatile private var blockedCache: Set<String>? = null

    fun blockedChannels(): List<Card> = readList("blocked")

    fun blockedUrls(): Set<String> = blockedCache ?: blockedChannels().map { it.url }.toHashSet().also { blockedCache = it }

    fun setBlocked(channel: Card, on: Boolean) {
        val list = readList("blocked").filterNot { it.url == channel.url }.toMutableList()
        if (on) list.add(0, channel)
        writeList("blocked", list)
        blockedCache = null
    }

    // ---- Your own playlists (stored on the TV) ----
    private fun playlistsJson(): JSONObject =
        runCatching { JSONObject(prefs.getString("playlists", "{}") ?: "{}") }.getOrDefault(JSONObject())

    fun playlistNames(): List<String> {
        val o = playlistsJson()
        return o.keys().asSequence().toList().sortedBy { it.lowercase() }
    }

    fun playlist(name: String): List<Card> {
        val a = playlistsJson().optJSONArray(name) ?: return emptyList()
        return List(a.length()) { Card.fromJson(a.getJSONObject(it)) }
    }

    private fun writePlaylist(name: String, cards: List<Card>?) {
        val o = playlistsJson()
        if (cards == null) o.remove(name)
        else o.put(name, JSONArray().also { a -> cards.forEach { a.put(it.toJson()) } })
        prefs.edit().putString("playlists", o.toString()).apply()
    }

    fun createPlaylist(name: String) { if (playlistsJson().optJSONArray(name) == null) writePlaylist(name, emptyList()) }

    /** Returns false if the video was already in the playlist. */
    fun addToPlaylist(name: String, card: Card): Boolean {
        val list = playlist(name)
        if (list.any { it.url == card.url }) return false
        writePlaylist(name, list + card.copy(positionMs = 0, note = ""))
        return true
    }

    fun removeFromPlaylist(name: String, url: String) = writePlaylist(name, playlist(name).filterNot { it.url == url })

    fun deletePlaylist(name: String) = writePlaylist(name, null)

    fun renamePlaylist(from: String, to: String) {
        val cards = playlist(from)
        writePlaylist(from, null)
        writePlaylist(to, cards)
    }

    // ---- Playback speed remembered per channel ----
    fun speedFor(channelUrl: String?): Float? {
        if (channelUrl.isNullOrEmpty()) return null
        return getJson("speeds").optDouble(channelUrl, Double.NaN).takeIf { !it.isNaN() }?.toFloat()
    }

    fun setSpeedFor(channelUrl: String, speed: Float) {
        val o = getJson("speeds")
        if (speed == 1f) o.remove(channelUrl) else o.put(channelUrl, speed.toDouble())
        putJson("speeds", o)
    }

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
        val tagged = related.filter { it.type == Card.VIDEO && !it.live }.take(16).map { it.copy(note = note) }
        val urls = tagged.map { it.url }.toHashSet()
        val list = readList("pool").filterNot { it.url in urls || it.note == note }.toMutableList()
        list.addAll(0, tagged)
        writeList("pool", list.take(240)) // ~15 seed videos worth
    }

    fun relatedPool(): List<Card> = readList("pool")

    /** Recommendations found by searching, kept so the next visit to Home starts with them. */
    fun searchRecs(): List<Card> = readList("recs")

    /** Videos from the signed-in account's YouTube home page. */
    fun accountRecs(): List<Card> = readList("acct")

    fun saveAccountRecs(cards: List<Card>) = writeList("acct", cards.take(120))

    fun addSearchRecs(cards: List<Card>) =
        writeList("recs", (cards + readList("recs")).distinctBy { it.url }.take(150))

    /** How often each recommendation was already shown at the top of Home. */
    fun shownCounts(): Map<String, Int> = getJson("shown").let { o -> o.keys().asSequence().associateWith { o.optInt(it) } }

    fun setShownCounts(m: Map<String, Int>) =
        putJson("shown", JSONObject().also { o -> m.forEach { (k, v) -> o.put(k, v) } })

    // ---- Last subscriptions feed, shown at once while a new one loads ----
    fun savedFeed(key: Int): List<Card> = if (prefs.getInt("feed_key", 0) == key) readList("feed") else emptyList()

    fun saveFeed(key: Int, cards: List<Card>) {
        writeList("feed", cards)
        prefs.edit().putInt("feed_key", key).apply()
    }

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
    /**
     * Video quality: videos open (and stay) at this height when they have it, else the nearest
     * lower one. 0 = Auto, which adapts to the connection. Was a maximum ("max_height") before.
     */
    var quality: Int
        get() = prefs.getInt("quality", prefs.getInt("max_height", 1080))
        set(v) = prefs.edit().putInt("quality", v).apply()

    /** Height used to pick a single stream (fallbacks, muxed): the chosen quality, or 1080p for Auto. */
    val streamHeight: Int get() = quality.takeIf { it > 0 } ?: 1080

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

    /** Size of video cards on home and in lists: 0 small (more per row), 1 medium, 2 large. */
    var cardSize: Int
        get() = prefs.getInt("card_size", 1)
        set(v) = prefs.edit().putInt("card_size", v).apply()

    /** Size of the player's own buttons: 0 small, 1 medium, 2 large. */
    var playerButtons: Int
        get() = prefs.getInt("player_buttons", 1)
        set(v) = prefs.edit().putInt("player_buttons", v).apply()

    /** Phones: run at the screen's highest refresh rate (e.g. 120 Hz). */
    var highRefresh: Boolean
        get() = prefs.getBoolean("high_refresh", true)
        set(v) = prefs.edit().putBoolean("high_refresh", v).apply()

    /** Shows the screen's rate and LiteTV's own frame rate in a corner. */
    var showFps: Boolean
        get() = prefs.getBoolean("show_fps", false)
        set(v) = prefs.edit().putBoolean("show_fps", v).apply()

    /** Phones: a playing video shrinks into a floating window when you leave LiteTV. */
    var pip: Boolean
        get() = prefs.getBoolean("pip", true)
        set(v) = prefs.edit().putBoolean("pip", v).apply()

    /** Phones: the sound keeps playing with the screen off or another app in front. */
    var background: Boolean
        get() = prefs.getBoolean("background", true)
        set(v) = prefs.edit().putBoolean("background", v).apply()

    /** Signed in: Home leads with the account's own YouTube recommendations. */
    var accountHome: Boolean
        get() = prefs.getBoolean("account_home", true)
        set(v) = prefs.edit().putBoolean("account_home", v).apply()

    /** Look of the app: 0 classic (dark), 1 liquid glass. */
    var theme: Int
        get() = prefs.getInt("theme", 0)
        set(v) = prefs.edit().putInt("theme", v).apply()

    /** How far left/right jump while watching, in seconds. */
    var seekStep: Int
        get() = prefs.getInt("seek_step", 10)
        set(v) = prefs.edit().putInt("seek_step", v).apply()

    var hideWatched: Boolean
        get() = prefs.getBoolean("hide_watched", false)
        set(v) = prefs.edit().putBoolean("hide_watched", v).apply()

    /** Community titles/thumbnails from DeArrow instead of clickbait ones. */
    var deArrow: Boolean
        get() = prefs.getBoolean("dearrow", false)
        set(v) = prefs.edit().putBoolean("dearrow", v).apply()

    var audioOnly: Boolean
        get() = prefs.getBoolean("audio_only", false)
        set(v) = prefs.edit().putBoolean("audio_only", v).apply()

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

/** Backup / restore of every profile's data (history, subscriptions, playlists, settings). */
object Backup {
    private fun dump(p: SharedPreferences, skip: Set<String> = emptySet()): JSONObject {
        val o = JSONObject()
        for ((k, v) in p.all) {
            if (k in skip) continue
            val t = when (v) {
                is String -> "s"; is Int -> "i"; is Long -> "l"; is Boolean -> "b"; is Float -> "f"
                else -> continue
            }
            o.put(k, JSONObject().put("t", t).put("v", v))
        }
        return o
    }

    private fun load(p: SharedPreferences, o: JSONObject, keep: Set<String> = emptySet()) {
        val kept = p.all.filterKeys { it in keep }
        val e = p.edit().clear()
        for ((k, v) in kept) if (v is String) e.putString(k, v)
        for (k in o.keys()) {
            val x = o.getJSONObject(k)
            when (x.getString("t")) {
                "s" -> e.putString(k, x.getString("v"))
                "i" -> e.putInt(k, x.getInt("v"))
                "l" -> e.putLong(k, x.getLong("v"))
                "b" -> e.putBoolean(k, x.getBoolean("v"))
                "f" -> e.putFloat(k, x.getDouble("v").toFloat())
            }
        }
        e.commit()
    }

    fun export(): String {
        val ctx = App.instance
        val data = JSONObject()
        for (pr in Profiles.all()) {
            val name = Profiles.prefsName(pr.id)
            data.put(name, dump(ctx.getSharedPreferences(name, Context.MODE_PRIVATE)))
        }
        return JSONObject()
            .put("litetv_backup", 1)
            .put("created", System.currentTimeMillis())
            .put("profiles", dump(Profiles.rawPrefs(), Profiles.PRIVATE_KEYS))
            .put("data", data)
            .toString()
    }

    fun isBackup(bytes: ByteArray): Boolean =
        runCatching { JSONObject(String(bytes)).has("litetv_backup") }.getOrDefault(false)

    /** Replaces all LiteTV data with the backup. */
    fun restore(bytes: ByteArray) {
        val root = JSONObject(String(bytes))
        require(root.has("litetv_backup")) { "Not a LiteTV backup file" }
        val ctx = App.instance
        val profiles = root.getJSONObject("profiles")
        Profiles.PRIVATE_KEYS.forEach { profiles.remove(it) }
        load(Profiles.rawPrefs(), profiles, keep = Profiles.PRIVATE_KEYS)
        val data = root.getJSONObject("data")
        for (name in data.keys()) {
            if (name != "litetv" && !name.startsWith("litetv_p")) continue // only our own files
            load(ctx.getSharedPreferences(name, Context.MODE_PRIVATE), data.getJSONObject(name))
        }
        Store.reload()
        Repo.clearCaches()
    }
}
