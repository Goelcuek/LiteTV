package dev.litetv.data

import org.json.JSONObject
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.channel.ChannelInfoItem
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import java.util.Locale

/** A single tile on screen: a video or a channel. Deliberately flat & tiny. */
data class Card(
    val type: Int,
    val url: String,
    val title: String,
    val subtitle: String = "",
    val thumb: String? = null,
    val duration: Long = -1,
    val channelUrl: String? = null,
    val channelName: String? = null,
    val time: Long = 0,
    val live: Boolean = false,
    val positionMs: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("type", type).put("url", url).put("title", title).put("sub", subtitle)
        .put("thumb", thumb ?: "").put("dur", duration).put("curl", channelUrl ?: "")
        .put("cname", channelName ?: "").put("time", time).put("live", live)
        .put("pos", positionMs)

    companion object {
        const val VIDEO = 0
        const val CHANNEL = 1

        fun fromJson(o: JSONObject) = Card(
            type = o.optInt("type"),
            url = o.optString("url"),
            title = o.optString("title"),
            subtitle = o.optString("sub"),
            thumb = o.optString("thumb").ifEmpty { null },
            duration = o.optLong("dur", -1),
            channelUrl = o.optString("curl").ifEmpty { null },
            channelName = o.optString("cname").ifEmpty { null },
            time = o.optLong("time"),
            live = o.optBoolean("live"),
            positionMs = o.optLong("pos"),
        )
    }
}

/** Picks the smallest image that is still sharp enough for a TV card (decoding less = less RAM). */
fun List<Image>.pick(minHeight: Int = 180): String? {
    if (isEmpty()) return null
    val known = filter { it.height > 0 }.sortedBy { it.height }
    return (known.firstOrNull { it.height >= minHeight } ?: known.lastOrNull() ?: last()).url
}

fun InfoItem.toCard(): Card? = when (this) {
    is StreamInfoItem -> {
        val live = streamType == StreamType.LIVE_STREAM || streamType == StreamType.AUDIO_LIVE_STREAM
        Card(
            type = Card.VIDEO,
            url = url,
            title = name ?: "",
            subtitle = listOfNotNull(
                uploaderName,
                viewCount.takeIf { it >= 0 }?.let { Fmt.views(it, live) },
                if (live) null else textualUploadDate,
            ).joinToString(" • "),
            thumb = thumbnails.pick(),
            duration = duration,
            channelUrl = uploaderUrl,
            channelName = uploaderName,
            time = runCatching { uploadDate?.instant?.toEpochMilli() ?: 0L }.getOrDefault(0L),
            live = live,
        )
    }
    is ChannelInfoItem -> Card(
        type = Card.CHANNEL,
        url = url,
        title = name ?: "",
        subtitle = subscriberCount.takeIf { it >= 0 }?.let { Fmt.count(it) + " subscribers" } ?: "Channel",
        thumb = thumbnails.pick(88),
        channelUrl = url,
        channelName = name,
    )
    else -> null
}

object Fmt {
    fun duration(sec: Long): String {
        if (sec <= 0) return ""
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    fun count(n: Long): String = when {
        n >= 1_000_000_000 -> String.format(Locale.US, "%.1fB", n / 1e9)
        n >= 1_000_000 -> String.format(Locale.US, "%.1fM", n / 1e6)
        n >= 1_000 -> String.format(Locale.US, "%.1fK", n / 1e3)
        else -> n.toString()
    }.replace(".0", "")

    fun views(n: Long, live: Boolean) = count(n) + if (live) " watching" else " views"
}
