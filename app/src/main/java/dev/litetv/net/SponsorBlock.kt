package dev.litetv.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import java.security.MessageDigest

/**
 * SponsorBlock (https://sponsor.ajay.app): community-submitted segments to skip.
 * Uses the privacy-preserving hash-prefix API: only the first 4 hex chars of the
 * video id's SHA-256 leave the device.
 */
object SponsorBlock {
    class Segment(val startMs: Long, val endMs: Long, val category: String)

    private val CATEGORIES = listOf(
        "sponsor", "selfpromo", "interaction", "intro", "outro", "preview", "music_offtopic"
    )

    fun label(category: String) = when (category) {
        "sponsor" -> "sponsor"
        "selfpromo" -> "self-promotion"
        "interaction" -> "subscribe reminder"
        "intro" -> "intro"
        "outro" -> "outro"
        "preview" -> "preview"
        "music_offtopic" -> "non-music part"
        else -> category
    }

    suspend fun segments(videoId: String): List<Segment> = withContext(Dispatchers.IO) {
        runCatching {
            val hash = MessageDigest.getInstance("SHA-256").digest(videoId.toByteArray())
                .joinToString("") { "%02x".format(it) }
            val url = "https://sponsor.ajay.app/api/skipSegments/${hash.take(4)}".toHttpUrl().newBuilder()
                .addQueryParameter("categories", JSONArray(CATEGORIES).toString())
                .addQueryParameter("actionTypes", JSONArray(listOf("skip")).toString())
                .build()
            Http.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) return@use emptyList()
                val arr = JSONArray(r.body?.string() ?: "[]")
                val out = ArrayList<Segment>()
                for (i in 0 until arr.length()) {
                    val v = arr.getJSONObject(i)
                    if (v.optString("videoID") != videoId) continue
                    val segs = v.optJSONArray("segments") ?: continue
                    for (j in 0 until segs.length()) {
                        val s = segs.getJSONObject(j)
                        if (s.optString("actionType", "skip") != "skip") continue
                        val range = s.optJSONArray("segment") ?: continue
                        val start = (range.optDouble(0) * 1000).toLong()
                        val end = (range.optDouble(1) * 1000).toLong()
                        if (end - start >= 1000) out += Segment(start, end, s.optString("category"))
                    }
                }
                out.sortedBy { it.startMs }
            }
        }.getOrDefault(emptyList())
    }
}
