package dev.litetv.net

import dev.litetv.data.Store
import dev.litetv.data.Sub
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import java.io.IOException
import java.net.URLDecoder
import java.security.SecureRandom

/**
 * Asks YouTube for a video as its TV app (the "TVHTML5" client on an old Cobalt
 * browser), the same request SmartTube makes. YouTube's bot check ("confirm
 * you're not a bot") rarely applies to this client, and it accepts a signed-in
 * TV account (see [TvAuth]).
 *
 * Returns the same [KidsFallback.Result] the player already knows how to play,
 * plus separate video-only and audio-only streams for HD.
 */
object TvClient {
    private const val CLIENT_NAME = "TVHTML5"
    private const val CLIENT_ID = "7"
    private const val CLIENT_VERSION = "5.20260901"
    const val USER_AGENT =
        "Mozilla/5.0 (DirectFB; Linux x86_64) Cobalt/4.13031-qa (unlike Gecko) Starboard/1"
    private const val API = "https://www.youtube.com/youtubei/v1/"
    private val JSON = "application/json".toMediaType()
    private val rnd = SecureRandom()

    fun isTvStreamingUrl(url: String) = url.contains("&c=TVHTML5")

    @Volatile private var visitor: String? = null

    private fun hl() = NewPipe.getPreferredLocalization().localizationCode
    private fun gl() = NewPipe.getPreferredContentCountry().countryCode.ifEmpty { "US" }

    private fun randomString(len: Int): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        return String(CharArray(len) { chars[rnd.nextInt(chars.length)] })
    }

    private fun context(visitorData: String?): JSONObject {
        val client = JSONObject()
            .put("clientName", CLIENT_NAME)
            .put("clientVersion", CLIENT_VERSION)
            .put("clientScreen", "WATCH")
            .put("userAgent", USER_AGENT)
            .put("hl", hl())
            .put("gl", gl())
            .put("utcOffsetMinutes", 0)
        if (visitorData != null) client.put("visitorData", visitorData)
        return JSONObject()
            .put("client", client)
            .put("user", JSONObject().put("enableSafetyMode", false).put("lockedSafetyMode", false))
    }

    private fun post(path: String, body: JSONObject, bearer: String?, visitorData: String?): JSONObject {
        val rb = Request.Builder()
            .url("$API$path")
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://www.youtube.com/tv")
            .header("Origin", "https://www.youtube.com")
            .header("X-Youtube-Client-Name", CLIENT_ID)
            .header("X-Youtube-Client-Version", CLIENT_VERSION)
            .post(body.toString().toRequestBody(JSON))
        if (visitorData != null) rb.header("X-Goog-Visitor-Id", visitorData)
        if (bearer != null) rb.header("Authorization", "Bearer $bearer")
        Http.client.newCall(rb.build()).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (r.code == 401 && bearer != null) throw TvAuth.Unauthorized()
            if (!r.isSuccessful) throw IOException("HTTP ${r.code} from YouTube (TV)")
            return JSONObject(text)
        }
    }

    private fun visitorData(): String? {
        visitor?.let { return it }
        return runCatching {
            post("visitor_id?prettyPrint=false", JSONObject().put("context", context(null)), null, null)
                .optJSONObject("responseContext")?.optString("visitorData")?.ifEmpty { null }
        }.getOrNull()?.also { visitor = it }
    }

    /** One page of the signed-in account's YouTube ([id], or the next part of one). Blocking. */
    fun browse(id: String?, continuation: String?): JSONObject {
        fun ask(token: String?): JSONObject {
            val vd = visitorData()
            val body = JSONObject().put("context", context(vd))
            if (id != null) body.put("browseId", id)
            if (continuation != null) body.put("continuation", continuation)
            return post("browse?prettyPrint=false", body, token, vd)
        }
        return try {
            ask(TvAuth.accessToken())
        } catch (e: TvAuth.Unauthorized) {
            TvAuth.forgetAccessToken()
            ask(TvAuth.accessToken(force = true))
        }
    }

    /** Blocking; call from Dispatchers.IO. Uses the signed-in account when there is one. */
    fun fetch(videoId: String): KidsFallback.Result {
        val token = runCatching { TvAuth.accessToken() }.getOrNull()
        return try {
            fetch(videoId, token)
        } catch (e: TvAuth.Unauthorized) {
            TvAuth.forgetAccessToken()
            fetch(videoId, runCatching { TvAuth.accessToken(force = true) }.getOrNull())
        }
    }

    private fun fetch(videoId: String, bearer: String?): KidsFallback.Result {
        val cpn = randomString(16)
        val vd0 = runCatching { PlayerJs.info().visitorData }.getOrNull() ?: visitorData()
        val sts = runCatching { PlayerJs.signatureTimestamp() }.getOrNull()
        val playback = JSONObject().put("html5Preference", "HTML5_PREF_WANTS")
        if (sts != null) playback.put("signatureTimestamp", sts)
        val body = JSONObject()
            .put("context", context(vd0))
            .put("videoId", videoId)
            .put("cpn", cpn)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
            .put("playbackContext", JSONObject().put("contentPlaybackContext", playback))
        val resp = post("player?prettyPrint=false", body, bearer, vd0)

        val ps = resp.optJSONObject("playabilityStatus")
        val status = ps?.optString("status").orEmpty()
        if (status.isNotEmpty() && !status.equals("OK", ignoreCase = true)) {
            throw IOException("$status: ${ps?.optString("reason").orEmpty()}")
        }
        val sd = resp.optJSONObject("streamingData") ?: throw IOException("No streams in TV response")

        // Collect every stream, then unscramble all signatures and n values in one solver run.
        dev.litetv.data.Repo.stage = "Unlocking the video…"
        class Raw(val f: JSONObject, val base: String, val s: String?, val sp: String, val n: String?)
        fun raw(f: JSONObject): Raw? {
            var base = f.optString("url")
            var sig: String? = null
            var sp = "signature"
            if (base.isEmpty()) {
                val cipher = f.optString("signatureCipher").ifEmpty { f.optString("cipher") }
                if (cipher.isEmpty()) return null
                val params = cipher.split("&").associate {
                    val kv = it.split("=", limit = 2)
                    kv[0] to URLDecoder.decode(kv.getOrElse(1) { "" }, "UTF-8")
                }
                base = params["url"] ?: return null
                sig = params["s"] ?: return null
                sp = params["sp"] ?: "signature"
            }
            val n = Regex("[?&]n=([^&]+)").find(base)?.groupValues?.get(1)?.let { URLDecoder.decode(it, "UTF-8") }
            return Raw(f, base, sig, sp, n)
        }
        val muxedRaw = (sd.optJSONArray("formats") ?: JSONArray()).let { a -> (0 until a.length()).mapNotNull { raw(a.getJSONObject(it)) } }
        val adaptiveRaw = (sd.optJSONArray("adaptiveFormats") ?: JSONArray()).let { a ->
            (0 until a.length()).map { a.getJSONObject(it) }.filter { f ->
                // Skip extra dubbed audio tracks and live-only (OTF) streams.
                val track = f.optJSONObject("audioTrack")
                (track == null || track.optBoolean("audioIsDefault", true)) && f.optString("type") != "FORMAT_STREAM_TYPE_OTF"
            }.mapNotNull { raw(it) }
        }
        val all = muxedRaw + adaptiveRaw
        var solveErr: Throwable? = null
        val (sigMap, nMap) = runCatching {
            PlayerJs.solve(all.mapNotNull { it.s }, all.mapNotNull { it.n })
        }.onFailure { solveErr = it; android.util.Log.w("TvClient", "Solver failed", it) }
            .getOrDefault(emptyMap<String, String>() to emptyMap())

        fun urlOf(r: Raw): String? {
            var url = r.base
            if (r.s != null) url += "&" + r.sp + "=" + java.net.URLEncoder.encode(sigMap[r.s] ?: return null, "UTF-8")
            if (r.n != null) {
                // Without a solved n, YouTube throttles the stream to a crawl, so it's unusable.
                val solved = nMap[r.n] ?: return null
                url = url.replace(Regex("([?&])n=[^&]+"), "$1n=" + java.net.URLEncoder.encode(solved, "UTF-8"))
            }
            if (!url.contains("&cpn=")) url += "&cpn=$cpn"
            return url
        }

        val muxed = muxedRaw.mapNotNull { r ->
            urlOf(r)?.let { KidsFallback.Format(it, r.f.optInt("height"), r.f.optString("mimeType"), r.f.optInt("bitrate")) }
        }.toMutableList()
        val video = mutableListOf<KidsFallback.Format>()
        val audio = mutableListOf<KidsFallback.Format>()
        for (r in adaptiveRaw) {
            val u = urlOf(r) ?: continue
            val mime = r.f.optString("mimeType")
            val fmt = KidsFallback.Format(u, r.f.optInt("height"), mime, r.f.optInt("bitrate"))
            when {
                mime.startsWith("video/") -> video += fmt
                mime.startsWith("audio/") -> audio += fmt
            }
        }

        val vd = resp.optJSONObject("videoDetails") ?: JSONObject()
        val thumbs = vd.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        val thumb = thumbs?.let { t ->
            (0 until t.length()).map { t.getJSONObject(it) }
                .sortedBy { it.optInt("height") }
                .let { l -> l.firstOrNull { it.optInt("height") >= 180 } ?: l.lastOrNull() }
                ?.optString("url")
        }

        val subs = mutableListOf<Sub>()
        val tracks = resp.optJSONObject("captions")
            ?.optJSONObject("playerCaptionsTracklistRenderer")?.optJSONArray("captionTracks")
        if (tracks != null) for (i in 0 until tracks.length()) {
            val t = tracks.getJSONObject(i)
            val base = t.optString("baseUrl")
            if (base.isEmpty()) continue
            val name = t.optJSONObject("name")?.let { n ->
                n.optString("simpleText").ifEmpty {
                    n.optJSONArray("runs")?.optJSONObject(0)?.optString("text").orEmpty()
                }
            }.orEmpty()
            val lang = t.optString("languageCode")
            val vtt = base.replace(Regex("&fmt=[^&]*"), "") + "&fmt=vtt"
            subs += Sub(vtt, lang, name.ifEmpty { lang }, t.optString("kind") == "asr")
        }

        return KidsFallback.Result(
            title = vd.optString("title"),
            author = vd.optString("author"),
            channelId = vd.optString("channelId").ifEmpty { null },
            lengthSeconds = vd.optString("lengthSeconds").toLongOrNull() ?: 0,
            viewCount = vd.optString("viewCount").toLongOrNull() ?: -1,
            description = vd.optString("shortDescription"),
            isLive = vd.optBoolean("isLive") || (vd.optBoolean("isLiveContent") && sd.has("hlsManifestUrl")),
            thumb = thumb,
            muxed = muxed.sortedByDescending { it.height },
            hlsUrl = sd.optString("hlsManifestUrl").ifEmpty { null },
            subtitles = subs,
            videoOnly = video.sortedByDescending { it.height * 10_000_000L + it.bitrate },
            audioOnly = audio.sortedByDescending { it.bitrate },
        ).also {
            if (it.muxed.isEmpty() && it.hlsUrl == null && (it.videoOnly.isEmpty() || it.audioOnly.isEmpty()))
                throw IOException("TV client found no playable formats (${all.size} streams, sts=$sts, " +
                    "solved s=${sigMap.size} n=${nMap.size}${solveErr?.let { ", solver: " + it.message } ?: ""})")
            checkPlays(it)
        }
    }

    /** YouTube sometimes hands out links and then refuses them; find out now, while there's another way to try. */
    private fun checkPlays(r: KidsFallback.Result) {
        val url = (r.videoOnly.firstOrNull() ?: r.muxed.firstOrNull())?.url ?: return
        val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).header("Range", "bytes=0-1").build()
        val code = Http.client.newCall(req).execute().use { it.code }
        if (code == 403) throw IOException("$REFUSED (HTTP $code)")
    }

    const val REFUSED = "YouTube refused to send this video's stream"
}
