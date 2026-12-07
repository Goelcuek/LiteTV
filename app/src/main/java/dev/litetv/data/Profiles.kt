package dev.litetv.data

import android.content.Context
import android.content.SharedPreferences
import dev.litetv.App
import org.json.JSONArray
import org.json.JSONObject

/** A person using the TV. Each profile has its own history, subscriptions, playlists and settings. */
data class Profile(val id: String, val name: String, val kids: Boolean)

/**
 * Profiles are kept in their own small prefs file; each profile's data lives in its own
 * SharedPreferences file (the first profile keeps the original "litetv" file, so existing
 * data stays where it was).
 */
object Profiles {
    const val MAIN = "main"

    private val prefs: SharedPreferences by lazy {
        App.instance.getSharedPreferences("litetv_profiles", Context.MODE_PRIVATE)
    }

    fun all(): List<Profile> {
        val raw = prefs.getString("list", null)
        val list = runCatching {
            val a = JSONArray(raw ?: "[]")
            List(a.length()) { a.getJSONObject(it).let { o -> Profile(o.getString("id"), o.getString("name"), o.optBoolean("kids")) } }
        }.getOrDefault(emptyList())
        return list.ifEmpty { listOf(Profile(MAIN, "Me", false)) }
    }

    private fun save(list: List<Profile>) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("kids", it.kids)) }
        prefs.edit().putString("list", a.toString()).apply()
    }

    fun current(): Profile {
        val id = prefs.getString("current", MAIN)
        val all = all()
        return all.firstOrNull { it.id == id } ?: all.first()
    }

    fun prefsName(id: String = current().id) = if (id == MAIN) "litetv" else "litetv_$id"

    fun add(name: String, kids: Boolean): Profile {
        val p = Profile("p" + System.currentTimeMillis().toString(36), name.trim().ifEmpty { "Profile" }, kids)
        save(all() + p)
        return p
    }

    fun rename(id: String, name: String) = save(all().map { if (it.id == id) it.copy(name = name) else it })

    fun delete(id: String) {
        if (id == MAIN) return
        save(all().filterNot { it.id == id })
        App.instance.getSharedPreferences(prefsName(id), Context.MODE_PRIVATE).edit().clear().apply()
        if (current().id == id || prefs.getString("current", MAIN) == id) switchTo(MAIN)
    }

    fun switchTo(id: String) {
        prefs.edit().putString("current", id).commit()
        Store.reload()
        Repo.clearCaches()
    }

    /** 4-digit PIN protecting kids profiles ("" = not set yet). */
    var pin: String
        get() = prefs.getString("pin", "") ?: ""
        set(v) = prefs.edit().putString("pin", v).apply()

    /** Raw prefs for backup/restore. */
    internal fun rawPrefs() = prefs
}
