package dev.litetv.player

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleExtractor
import dev.litetv.data.Sub
import dev.litetv.data.Video
import org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeOtfDashManifestCreator
import org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeProgressiveDashManifestCreator
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.VideoStream

/**
 * Turns a [Video] into a single ExoPlayer [MediaSource].
 *
 * For normal videos, every video-only quality of one codec family plus the chosen audio track
 * are merged into ONE DASH manifest. ExoPlayer's adaptive track selection then starts at a low
 * bitrate (fast start) and climbs to the best quality the connection and decoder can handle.
 */
@OptIn(UnstableApi::class)
object MediaBuilder {
    private const val TAG = "MediaBuilder"

    /** How hard to try: each retry after a playback error moves one step down. */
    enum class Mode { ADAPTIVE, ADAPTIVE_OTHER_CODEC, MUXED }

    data class Options(
        val maxHeight: Int,
        val codec: String,
        val audioTrackId: String? = null,
        val subtitle: Sub? = null,
        val mode: Mode = Mode.ADAPTIVE,
    )

    private val ytDash by lazy { YtDataSource.Factory(useRangeParam = true) }
    private val ytProgressive by lazy { YtDataSource.Factory(useRangeParam = false) }

    init {
        // Generated manifests are cached by the extractor; keep that cache small.
        YoutubeProgressiveDashManifestCreator.getCache().setMaximumSize(40)
        YoutubeOtfDashManifestCreator.getCache().setMaximumSize(10)
    }

    fun build(v: Video, o: Options): MediaSource {
        val main = buildMain(v, o)
        val sub = o.subtitle ?: return Titled(main, v)
        return Titled(MergingMediaSource(main, subtitleSource(sub)), v)
    }

    /** Tells the system's media controls (lock screen, notification) what is playing. */
    private class Titled(source: MediaSource, v: Video) : androidx.media3.exoplayer.source.WrappingMediaSource(source) {
        private val item = source.mediaItem.buildUpon().setMediaMetadata(
            androidx.media3.common.MediaMetadata.Builder().setTitle(v.title).setArtist(v.uploader)
                .setArtworkUri((v.thumb ?: v.bigThumb)?.let { Uri.parse(it) }).build()
        ).build()

        override fun getMediaItem() = item

        override fun onChildSourceInfoRefreshed(newTimeline: androidx.media3.common.Timeline) =
            refreshSourceInfo(androidx.media3.exoplayer.source.TimelineWithUpdatedMediaItem(newTimeline, item))
    }

    private fun subtitleSource(s: Sub): MediaSource {
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.TEXT_VTT)
            .setLanguage(s.lang)
            .setLabel(s.label)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        val parsers = DefaultSubtitleParserFactory()
        val extractors = ExtractorsFactory {
            arrayOf<Extractor>(SubtitleExtractor(parsers.create(format), format))
        }
        return ProgressiveMediaSource.Factory(LiveDataSource.Factory(), extractors)
            .createMediaSource(MediaItem.fromUri(s.url))
    }

    private fun buildMain(v: Video, o: Options): MediaSource {
        val item = MediaItem.Builder().setUri(Uri.parse(v.url)).setMediaId(v.url).build()

        // ---- Kids fallback (Android client): HLS for live, else muxed progressive ----
        v.fallback?.let { fb ->
            if (fb.isLive && fb.hlsUrl != null) {
                return HlsMediaSource.Factory(LiveDataSource.Factory())
                    .createMediaSource(item.buildUpon().setUri(fb.hlsUrl).setMimeType(MimeTypes.APPLICATION_M3U8).build())
            }
            // TV client: separate video + audio streams give HD.
            if (o.mode != Mode.MUXED && fb.videoOnly.isNotEmpty() && fb.audioOnly.isNotEmpty()) {
                fun codecOf(m: String) = when {
                    m.contains("avc1") -> "avc1"
                    m.contains("vp09") || m.contains("vp9") -> "vp9"
                    m.contains("av01") -> "av1"
                    else -> "other"
                }
                val want = if (o.mode == Mode.ADAPTIVE_OTHER_CODEC) {
                    if (o.codec == "avc1") "vp9" else "avc1"
                } else o.codec
                val fit = fb.videoOnly.filter { it.height in 1..o.maxHeight }.ifEmpty { listOf(fb.videoOnly.last()) }
                val vf = fit.firstOrNull { codecOf(it.mime) == want }
                    ?: fit.firstOrNull { codecOf(it.mime) == "avc1" } ?: fit.first()
                val af = fb.audioOnly.firstOrNull { it.mime.contains("mp4a") } ?: fb.audioOnly.first()
                val factory = ProgressiveMediaSource.Factory(ytProgressive)
                return MergingMediaSource(
                    true,
                    factory.createMediaSource(item.buildUpon().setUri(vf.url).build()),
                    factory.createMediaSource(MediaItem.Builder().setUri(Uri.parse(af.url)).setMediaId(v.url + "#audio").build()),
                )
            }
            val f = fb.muxed.firstOrNull { it.height in 1..o.maxHeight } ?: fb.muxed.lastOrNull()
            if (f != null) {
                return ProgressiveMediaSource.Factory(ytProgressive)
                    .createMediaSource(item.buildUpon().setUri(f.url).build())
            }
            val hls = fb.hlsUrl ?: throw IllegalStateException("No playable stream found")
            return HlsMediaSource.Factory(LiveDataSource.Factory())
                .createMediaSource(item.buildUpon().setUri(hls).setMimeType(MimeTypes.APPLICATION_M3U8).build())
        }

        val info = v.info ?: throw IllegalStateException("No stream info")

        if (v.live) {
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

        if (o.mode != Mode.MUXED) {
            val codec = if (o.mode == Mode.ADAPTIVE_OTHER_CODEC) {
                if (o.codec == "avc1") "vp9" else "avc1"
            } else o.codec
            // Every height goes in the manifest; the player picks the chosen quality from it,
            // and the in-player Quality menu can switch to any of them.
            runCatching { buildAdaptive(info, item, 4320, codec, o.audioTrackId) }
                .onFailure { Log.w(TAG, "Adaptive DASH failed, falling back", it) }
                .getOrNull()?.let { return it }
        }

        // Legacy muxed (audio+video) progressive stream, usually 360p.
        val muxed = info.videoStreams
            .filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.isUrl }
            .sortedByDescending { it.height }
            .let { list -> list.firstOrNull { it.height in 1..o.maxHeight } ?: list.lastOrNull() }
        if (muxed != null) {
            return ProgressiveMediaSource.Factory(ytProgressive)
                .createMediaSource(item.buildUpon().setUri(muxed.content).build())
        }

        // Last resort: audio only.
        val audio = pickAudio(info.audioStreams, preferMp4 = true, trackId = o.audioTrackId)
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
        audioTrackId: String?,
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

        val preferMp4 = videos.firstOrNull()?.let { family(it.codec) != "vp9" } ?: true
        val audio = pickAudio(info.audioStreams, preferMp4, audioTrackId)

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

    private fun pickAudio(list: List<AudioStream>, preferMp4: Boolean, trackId: String?): AudioStream? {
        val all = list.filter { it.itagItem != null }
        val chosen = trackId?.let { id -> all.filter { it.audioTrackId == id } }.orEmpty()
        val candidates = chosen.ifEmpty {
            all.filter { it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL }
        }.ifEmpty { all }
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
