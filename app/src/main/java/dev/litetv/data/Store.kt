package dev.litetv.data

import android.content.Context
import android.content.SharedPreferences
import dev.litetv.App
import org.json.JSONArray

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

    // ---- Watch history (with resume position) ----
    fun history(): List<Card> = readList("history")

    fun resumePosition(url: String): Long = history().firstOrNull { it.url == url }?.positionMs ?: 0

    fun addHistory(card: Card) {
        val list = readList("history").filterNot { it.url == card.url }.toMutableList()
        list.add(0, card)
        writeList("history", list.take(200))
    }

    fun clearHistory() = prefs.edit().remove("history").apply()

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
}
