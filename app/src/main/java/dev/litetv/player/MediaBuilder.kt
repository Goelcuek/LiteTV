package dev.litetv.player

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeOtfDashManifestCreator
import org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeProgressiveDashManifestCreator
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream

/**
 * Turns a [StreamInfo] into a single ExoPlayer [MediaSource].
 *
 * For normal videos, every video-only quality of one codec family plus the best audio track are
 * merged into ONE DASH manifest. ExoPlayer's adaptive track selection then starts at a low
 * bitrate (fast start) and climbs to the best quality the connection and decoder can handle.
 */
@OptIn(UnstableApi::class)
object MediaBuilder {
    private const val TAG = "MediaBuilder"

    private val ytDash by lazy { YtDataSource.Factory(useRangeParam = true) }
    private val ytProgressive by lazy { YtDataSource.Factory(useRangeParam = false) }

    init {
        // Generated manifests are cached by the extractor; keep that cache small.
        YoutubeProgressiveDashManifestCreator.getCache().setMaximumSize(40)
        YoutubeOtfDashManifestCreator.getCache().setMaximumSize(10)
    }

    fun build(info: StreamInfo, maxHeight: Int, preferredCodec: String): MediaSource {
        val item = MediaItem.Builder().setUri(Uri.parse(info.url)).setMediaId(info.url).build()

        if (info.streamType == StreamType.LIVE_STREAM || info.streamType == StreamType.AUDIO_LIVE_STREAM) {
            val hls = info.hlsUrl
            if (!hls.isNullOrEmpty()) {
                return HlsMediaSource.Factory(LiveDataSource.Factory())
                    .setAllowChunklessPreparation(true)
                    .createMediaSource(item.buildUpon().setUri(hls).setMimeType(MimeTypes.APPLICATION_M3U8).build())
            }
            val dash = info.dashMpdUrl
            if (!dash.isNullOrEmpty()) {
                return DashMediaSource.Factory(LiveDataSource.Factory())
                    .createMediaSource(item.buildUpon().setUri(dash).setMimeType(MimeTypes.APPLICATION_MPD).build())
            }
        }

        runCatching { buildAdaptive(info, item, maxHeight, preferredCodec) }
            .onFailure { Log.w(TAG, "Adaptive DASH failed, falling back", it) }
            .getOrNull()?.let { return it }

        // Fallback: legacy muxed (audio+video) progressive stream, usually 360p.
        val muxed = info.videoStreams
            .filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.isUrl }
            .sortedByDescending { it.height }
            .let { list -> list.firstOrNull { it.height in 1..maxHeight } ?: list.lastOrNull() }
        if (muxed != null) {
            return ProgressiveMediaSource.Factory(ytProgressive)
                .createMediaSource(item.buildUpon().setUri(muxed.content).build())
        }

        // Last resort: audio only.
        val audio = pickAudio(info.audioStreams, preferMp4 = true)
            ?: throw IllegalStateException("No playable stream found")
        return ProgressiveMediaSource.Factory(ytProgressive)
            .createMediaSource(item.buildUpon().setUri(audio.content).build())
    }

    private fun family(codec: String?): String? {
        val c = codec?.lowercase() ?: return null
        return when {
            c.startsWith("avc1") -> "avc1"
            c.startsWith("vp9") || c.startsWith("vp09") -> if (c.startsWith("vp09.02")) null /* HDR */ else "vp9"
            c.startsWith("av01") -> if (c.contains(".10.")) null /* 10-bit/HDR */ else "av01"
            else -> null
        }
    }

    private fun buildAdaptive(
        info: StreamInfo,
        item: MediaItem,
        maxHeight: Int,
        preferredCodec: String,
    ): MediaSource? {
        val duration = info.duration
        val usable = info.videoOnlyStreams.filter {
            it.itagItem != null && it.height in 1..maxHeight && family(it.codec) != null
        }
        val progressive = usable.filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
        val byFamily = progressive.groupBy { family(it.codec)!! }
        val order = listOf(preferredCodec, "avc1", "vp9", "av01").distinct()
        val videos: List<VideoStream> = order.firstNotNullOfOrNull { byFamily[it]?.takeIf { l -> l.isNotEmpty() } }
            ?.distinctBy { it.itag }
            ?.sortedBy { it.height }
            ?: emptyList()

        val audio = pickAudio(info.audioStreams, preferMp4 = videos.firstOrNull()?.let { family(it.codec) != "vp9" } ?: true)

        val videoMpds = videos.mapNotNull { v ->
            runCatching {
                YoutubeProgressiveDashManifestCreator.fromProgressiveStreamingUrl(v.content, v.itagItem!!, duration)
            }.getOrNull()
        }

        val audioMpd = audio?.let { a ->
            runCatching {
                if (a.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP)
                    YoutubeProgressiveDashManifestCreator.fromProgressiveStreamingUrl(a.content, a.itagItem!!, duration)
                else YoutubeOtfDashManifestCreator.fromOtfStreamingUrl(a.content, a.itagItem!!, duration)
            }.getOrNull()
        }

        val mpd: String = when {
            videoMpds.isNotEmpty() -> merge(videoMpds, audioMpd)
            else -> {
                // Some videos only expose OTF (segmented) streams: use the best one directly.
                val otf = usable.filter { it.deliveryMethod == DeliveryMethod.DASH }
                    .maxByOrNull { it.height } ?: return null
                val v = YoutubeOtfDashManifestCreator.fromOtfStreamingUrl(otf.content, otf.itagItem!!, duration)
                merge(listOf(v), audioMpd)
            }
        }

        val manifest = DashManifestParser().parse(Uri.parse(info.url), mpd.byteInputStream())
        return DashMediaSource.Factory(ytDash).createMediaSource(manifest, item)
    }

    private fun pickAudio(list: List<AudioStream>, preferMp4: Boolean): AudioStream? {
        val candidates = list.filter { it.itagItem != null }
            .filter { it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL }
            .ifEmpty { list.filter { it.itagItem != null } }
        if (candidates.isEmpty()) return null
        val mp4 = candidates.filter { it.codec?.startsWith("mp4a") == true }
        val pool = if (preferMp4 && mp4.isNotEmpty()) mp4 else candidates
        return pool.sortedWith(
            compareBy<AudioStream> { if (it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP) 0 else 1 }
                .thenByDescending { maxOf(it.averageBitrate, it.bitrate) }
        ).first()
    }

    private val REPRESENTATION = Regex("<Representation[\\s\\S]*?</Representation>")
    private val ADAPTATION_SET = Regex("<AdaptationSet[\\s\\S]*?</AdaptationSet>")
    private val FIRST_ID_ZERO = Regex("\\bid=\"0\"")

    /**
     * Merges single-representation manifests (as generated by the extractor) into one:
     * all video representations go into the first manifest's adaptation set, and the audio
     * adaptation set is appended to its period.
     */
    internal fun merge(videoMpds: List<String>, audioMpd: String?): String {
        var out = videoMpds.first()
        val extraReps = videoMpds.drop(1).mapNotNull { REPRESENTATION.find(it)?.value }.joinToString("")
        if (extraReps.isNotEmpty()) out = out.replaceFirst("</AdaptationSet>", "$extraReps</AdaptationSet>")
        if (audioMpd != null) {
            val set = ADAPTATION_SET.find(audioMpd)?.value
            if (set != null) {
                val renumbered = FIRST_ID_ZERO.replaceFirst(set, "id=\"1\"")
                out = out.replaceFirst("</Period>", "$renumbered</Period>")
            }
        }
        return out
    }
}
