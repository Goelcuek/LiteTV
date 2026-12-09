package dev.litetv.net

import dev.litetv.data.Sub
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager
import java.io.IOException
import java.security.SecureRandom

/**
 * Fallback for videos YouTube refuses to give to NewPipeExtractor's client
 * (mainly "made for kids" videos, which fail with "UNPLAYABLE").
 *
 * It asks YouTube's player API as the official Android app instead. Without a
 * PO token, YouTube only serves the legacy combined audio+video formats this way
 * (usually 360p), which is what NewPipe itself used for these videos until
 * August 2026.
 */
object KidsFallback {
    private const val CLIENT_NAME = "ANDROID"
    private const val CLIENT_ID = "3"
    private const val CLIENT_VERSION = "21.03.36"
    private const val API = "https://youtubei.googleapis.com/youtubei/v1/"
    private val JSON = "application/json".toMediaType()
    private val rnd = SecureRandom()

    fun userAgent(country: String = gl()) =
        "com.google.android.youtube/$CLIENT_VERSION (Linux; U; Android 15; $country) gzip"

    fun isAndroidStreamingUrl(url: String) = url.contains("&c=ANDROID")

    class Format(val url: String, val height: Int, val mime: String, val bitrate: Int)

    class Result(
        val title: String,
        val author: String,
        val channelId: String?,
        val lengthSeconds: Long,
        val viewCount: Long,
        val description: String,
        val isLive: Boolean,
        val thumb: String?,
        val muxed: List<Format>,
        val hlsUrl: String?,
        val subtitles: List<Sub>,
        /** Separate video-only / audio-only streams (TV client), best first. */
        val videoOnly: List<Format> = emptyList(),
        val audioOnly: List<Format> = emptyList(),
    )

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
            .put("platform", "MOBILE")
            .put("osName", "Android")
            .put("osVersion", "16")
            .put("androidSdkVersion", 36)
            .put("hl", hl())
            .put("gl", gl())
            .put("utcOffsetMinutes", 0)
        if (visitorData != null) client.put("visitorData", visitorData)
        return JSONObject()
            .put("client", client)
            .put("request", JSONObject().put("internalExperimentFlags", JSONArray()).put("useSsl", true))
            .put("user", JSONObject().put("lockedSafetyMode", false))
    }

    private fun post(url: String, body: JSONObject): JSONObject {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent())
            .header("X-Goog-Api-Format-Version", "2")
            .header("X-YouTube-Client-Name", CLIENT_ID)
            .header("X-YouTube-Client-Version", CLIENT_VERSION)
            .post(body.toString().toRequestBody(JSON))
            .build()
        Http.client.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw IOException("HTTP ${r.code} from YouTube")
            return JSONObject(text)
        }
    }

    private fun visitorData(): String? = runCatching {
        post("${API}visitor_id?prettyPrint=false", JSONObject().put("context", context(null)))
            .optJSONObject("responseContext")?.optString("visitorData")?.ifEmpty { null }
    }.getOrNull()

    /** Blocking; call from Dispatchers.IO. */
    fun fetch(videoId: String): Result {
        val cpn = randomString(16)
        val body = JSONObject()
            .put("context", context(visitorData()))
            .put("videoId", videoId)
            .put("cpn", cpn)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
        val resp = post("${API}player?prettyPrint=false&t=${randomString(12)}&id=$videoId", body)

        val ps = resp.optJSONObject("playabilityStatus")
        val status = ps?.optString("status").orEmpty()
        if (status.isNotEmpty() && !status.equals("OK", ignoreCase = true)) {
            throw IOException("$status: ${ps?.optString("reason").orEmpty()}")
        }

        val sd = resp.optJSONObject("streamingData") ?: throw IOException("No streams in fallback response")
        val muxed = mutableListOf<Format>()
        val formats = sd.optJSONArray("formats") ?: JSONArray()
        for (i in 0 until formats.length()) {
            val f = formats.getJSONObject(i)
            var url = f.optString("url")
            if (url.isEmpty()) {
                // Ciphered URL: rebuild it with the deobfuscated signature.
                val cipher = f.optString("signatureCipher").ifEmpty { f.optString("cipher") }
                if (cipher.isEmpty()) continue
                val params = cipher.split("&").associate {
                    val kv = it.split("=", limit = 2)
                    kv[0] to java.net.URLDecoder.decode(kv.getOrElse(1) { "" }, "UTF-8")
                }
                val base = params["url"] ?: continue
                val s = params["s"] ?: continue
                val sp = params["sp"] ?: "signature"
                url = base + "&" + sp + "=" + YoutubeJavaScriptPlayerManager.deobfuscateSignature(videoId, s)
            }
            url = runCatching {
                YoutubeJavaScriptPlayerManager.getUrlWithThrottlingParameterDeobfuscated(videoId, url)
            }.getOrDefault(url)
            if (!url.contains("&cpn=")) url += "&cpn=$cpn"
            muxed += Format(url, f.optInt("height"), f.optString("mimeType"), f.optInt("bitrate"))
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

        return Result(
            title = vd.optString("title"),
            author = vd.optString("author"),
            channelId = vd.optString("channelId").ifEmpty { null },
            lengthSeconds = vd.optString("lengthSeconds").toLongOrNull() ?: 0,
            viewCount = vd.optString("viewCount").toLongOrNull() ?: -1,
            description = vd.optString("shortDescription"),
            isLive = vd.optBoolean("isLiveContent") && sd.has("hlsManifestUrl"),
            thumb = thumb,
            muxed = muxed.sortedByDescending { it.height },
            hlsUrl = sd.optString("hlsManifestUrl").ifEmpty { null },
            subtitles = subs,
        ).also {
            if (it.muxed.isEmpty() && it.hlsUrl == null) throw IOException("Fallback found no playable formats")
        }
    }
}
