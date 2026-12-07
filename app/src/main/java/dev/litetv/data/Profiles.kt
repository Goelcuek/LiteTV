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

    // ---- Kids PIN: only a salted hash is stored, and it's never part of a backup ----

    private fun hash(pin: String, salt: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        var h = (salt + pin).toByteArray()
        repeat(10_000) { h = md.digest(h) } // slows down guessing a little
        return h.joinToString("") { "%02x".format(it) }
    }

    private fun randomHex(bytes: Int): String {
        val b = ByteArray(bytes); java.security.SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    val hasPin: Boolean
        get() {
            // Older versions stored the PIN in plain text: convert it.
            prefs.getString("pin", null)?.let { old -> prefs.edit().remove("pin").apply(); if (old.isNotEmpty()) setPin(old) }
            return !prefs.getString("pin_hash", null).isNullOrEmpty()
        }

    fun setPin(pin: String) {
        val salt = randomHex(16)
        prefs.edit().putString("pin_salt", salt).putString("pin_hash", hash(pin, salt)).remove("pin").apply()
    }

    fun checkPin(pin: String): Boolean {
        if (!hasPin) return true
        val salt = prefs.getString("pin_salt", "") ?: ""
        return hash(pin, salt) == prefs.getString("pin_hash", null)
    }

    // ---- Pairing code for the phone page ----

    /** 6-digit code the phone page asks for, so others on the Wi-Fi can't use it. */
    val phoneCode: String
        get() = prefs.getString("phone_code", null) ?: newPhoneCode()

    fun newPhoneCode(): String {
        val c = String.format(java.util.Locale.US, "%06d", java.security.SecureRandom().nextInt(1_000_000))
        prefs.edit().putString("phone_code", c).commit()
        return c
    }

    /** Keys that stay on this TV: never exported, kept as they are on restore. */
    val PRIVATE_KEYS = setOf("pin", "pin_hash", "pin_salt", "phone_code")

    /** Raw prefs for backup/restore. */
    internal fun rawPrefs() = prefs
}
