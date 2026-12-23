package dev.litetv.net

import android.content.Context
import dev.litetv.App
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/**
 * Google sign-in the way YouTube's TV app (and SmartTube) does it: the
 * "device code" flow. The TV shows a short code; you enter it at
 * youtube.com/activate on a phone or computer. LiteTV then keeps a refresh
 * token on the device and uses it for the TV client's video requests.
 *
 * The OAuth client id/secret are the TV app's own, read from YouTube's TV page
 * script, so nothing is baked into LiteTV.
 */
object TvAuth {
    class Unauthorized : IOException("Sign-in expired")

    class Code(val deviceCode: String, val userCode: String, val verifyUrl: String, val intervalSec: Int, val expiresAt: Long)

    private const val SCOPE = "http://gdata.youtube.com https://www.googleapis.com/auth/youtube-paid-content"
    private const val GRANT_DEVICE = "http://oauth.net/grant_type/device/1.0"
    private val JSON = "application/json".toMediaType()

    // Account is shared by all profiles on the device (kids profiles never use it).
    private val prefs get() = App.instance.getSharedPreferences("account", Context.MODE_PRIVATE)

    @Volatile private var access: String? = null
    @Volatile private var accessUntil = 0L

    val signedIn: Boolean get() = prefs.getString("refresh", null) != null
    val accountName: String? get() = prefs.getString("name", null)

    private fun get(url: String): String {
        val req = Request.Builder().url(url).header("User-Agent", TvClient.USER_AGENT).build()
        Http.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code} from YouTube")
            return r.body?.string().orEmpty()
        }
    }

    /** How requests go out; tests put a pretend YouTube here. */
    internal var send: (String, JSONObject, String?) -> Pair<Int, JSONObject> = { u, b, t -> postJson(u, b, t) }

    private fun postJson(url: String, body: JSONObject, bearer: String? = null): Pair<Int, JSONObject> {
        val rb = Request.Builder().url(url)
            .header("User-Agent", TvClient.USER_AGENT)
            .post(body.toString().toRequestBody(JSON))
        if (bearer != null) rb.header("Authorization", "Bearer $bearer")
        Http.client.newCall(rb.build()).execute().use { r ->
            val text = r.body?.string().orEmpty()
            return r.code to (runCatching { JSONObject(text) }.getOrNull() ?: JSONObject())
        }
    }

    /** The TV app's OAuth client, scraped from its base script (cached). */
    private fun client(): Pair<String, String> {
        val id = prefs.getString("client_id", null)
        val secret = prefs.getString("client_secret", null)
        if (id != null && secret != null) return id to secret
        val page = get("https://www.youtube.com/tv")
        val src = listOf(
            Regex("""id="base-js" src="(.*?)""""),
            Regex("""\.src = '(.*?m=base)'"""),
            Regex("""\.src = '(.*?)'; .\.id = 'base-js'"""),
        ).firstNotNullOfOrNull { it.find(page)?.groupValues?.get(1) }
            ?: throw IOException("Couldn't find YouTube's TV sign-in script")
        val url = if (src.startsWith("http")) src else "https://www.youtube.com$src"
        val js = get(url)
        val m = Regex("""clientId:"([-\w]+\.apps\.googleusercontent\.com)",\n?[$\w]+:"(\w+)"""").find(js)
            ?: throw IOException("Couldn't read YouTube's TV sign-in details")
        prefs.edit().putString("client_id", m.groupValues[1]).putString("client_secret", m.groupValues[2]).apply()
        return m.groupValues[1] to m.groupValues[2]
    }

    private fun deviceId(): String =
        prefs.getString("device_id", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("device_id", it).apply() }

    /** Step 1: get a code to show. Blocking. */
    fun start(): Code {
        val (id, _) = client()
        val (code, j) = send(
            "https://www.youtube.com/o/oauth2/device/code",
            JSONObject().put("client_id", id).put("device_id", deviceId())
                .put("model_name", "ytlr::").put("scope", SCOPE), null,
        )
        if (code !in 200..299 || !j.has("device_code")) {
            // A stale cached client id gives 401: forget it so the next try re-reads it.
            prefs.edit().remove("client_id").remove("client_secret").apply()
            throw IOException("YouTube didn't give a sign-in code (HTTP $code)")
        }
        return Code(
            deviceCode = j.getString("device_code"),
            userCode = j.getString("user_code"),
            verifyUrl = j.optString("verification_url", "https://www.youtube.com/activate"),
            intervalSec = j.optInt("interval", 5).coerceIn(2, 30),
            expiresAt = System.currentTimeMillis() + j.optLong("expires_in", 1800) * 1000,
        )
    }

    /** Step 2: ask once whether the code was entered. true = signed in; false = keep waiting. Blocking. */
    fun poll(c: Code): Boolean {
        val (id, secret) = client()
        // A dropped connection while waiting is no reason to give up: the next try asks again.
        val (code, j) = try { send(
            "https://www.youtube.com/o/oauth2/token",
            JSONObject().put("code", c.deviceCode).put("client_id", id)
                .put("client_secret", secret).put("grant_type", GRANT_DEVICE), null,
        ) } catch (e: IOException) { return false }
        val refresh = j.optString("refresh_token")
        if (refresh.isNotEmpty()) {
            prefs.edit().putString("refresh", refresh).apply()
            access = j.optString("access_token").ifEmpty { null }
            accessUntil = System.currentTimeMillis() + (j.optLong("expires_in", 3600) - 120) * 1000
            runCatching { fetchName() }
            return true
        }
        when (val err = j.optString("error")) {
            "authorization_pending", "slow_down" -> return false
            // No token and no reason: YouTube is busy (5xx, 429) or refused in a way worth showing.
            "" -> if (code in 400..499 && code != 429 && code != 428) throw IOException("Sign-in failed (HTTP $code)") else return false
            "expired_token" -> throw IOException("The code expired. Try again.")
            "access_denied" -> throw IOException("Sign-in was declined.")
            else -> throw IOException("Sign-in failed: $err")
        }
    }

    /** A current access token, refreshed when needed; null when signed out. Blocking. */
    @Synchronized
    fun accessToken(force: Boolean = false): String? {
        val refresh = prefs.getString("refresh", null) ?: return null
        if (!force) access?.let { if (System.currentTimeMillis() < accessUntil) return it }
        val (id, secret) = client()
        val (code, j) = send(
            "https://www.youtube.com/o/oauth2/token",
            JSONObject().put("refresh_token", refresh).put("client_id", id)
                .put("client_secret", secret).put("grant_type", "refresh_token"), null,
        )
        val tok = j.optString("access_token")
        if (tok.isEmpty()) {
            if (j.optString("error") == "invalid_grant") signOut() // revoked from the Google account
            throw IOException("Couldn't refresh sign-in (HTTP $code)")
        }
        access = tok
        accessUntil = System.currentTimeMillis() + (j.optLong("expires_in", 3600) - 120) * 1000
        return tok
    }

    fun forgetAccessToken() { access = null; accessUntil = 0 }

    fun signOut() {
        prefs.edit().remove("refresh").remove("name").apply()
        forgetAccessToken()
    }

    /** Reads the account's display name for Settings. */
    private fun fetchName() {
        val tok = access ?: return
        val ctx = JSONObject().put("client", JSONObject()
            .put("clientName", "TVHTML5").put("clientVersion", "5.20260901")
            .put("userAgent", TvClient.USER_AGENT))
        val (_, j) = send(
            "https://www.youtube.com/youtubei/v1/account/accounts_list?prettyPrint=false",
            JSONObject().put("context", ctx).put("accountReadMask",
                JSONObject().put("returnOwner", true).put("returnBrandAccounts", false)),
            tok,
        )
        val name = Regex(""""accountName":\{[^}]*?"(?:simpleText|text)":"([^"]+)"""").find(j.toString())?.groupValues?.get(1)
        if (name != null) prefs.edit().putString("name", name).apply()
    }
}
