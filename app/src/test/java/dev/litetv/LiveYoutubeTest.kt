package dev.litetv

import dev.litetv.net.Http
import dev.litetv.net.TvAuth
import dev.litetv.net.TvClient
import okhttp3.Request
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Talks to the real YouTube. Only runs when LIVE_YT=1 (a separate, non-blocking CI step),
 * so a YouTube hiccup never stops a release.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
class LiveYoutubeTest {
    @Before fun live() = assumeTrue(System.getenv("LIVE_YT") == "1")

    private fun reachable(url: String, ua: String): Int {
        val req = Request.Builder().url(url).header("User-Agent", ua).header("Range", "bytes=0-1023").get().build()
        return Http.client.newCall(req).execute().use { it.code }
    }

    @Test fun tvClientPlays() {
        val r = TvClient.fetch("dQw4w9WgXcQ")
        println("TV client: '${r.title}' muxed=${r.muxed.size} video=${r.videoOnly.size} audio=${r.audioOnly.size} " +
            "best=${r.videoOnly.firstOrNull()?.height}p ${r.videoOnly.firstOrNull()?.mime}")
        assertTrue("no adaptive streams", r.videoOnly.isNotEmpty() && r.audioOnly.isNotEmpty())
        val v = r.videoOnly.first { it.height <= 1080 }
        val vc = reachable(v.url, TvClient.USER_AGENT)
        val ac = reachable(r.audioOnly.first().url, TvClient.USER_AGENT)
        println("TV stream HTTP: video=$vc audio=$ac")
        assertTrue("stream refused: $vc/$ac", vc in 200..299 && ac in 200..299)
    }

    @Test fun signInCode() {
        val c = TvAuth.start()
        println("Sign-in: got a ${c.userCode.length}-char code for ${c.verifyUrl}, interval ${c.intervalSec}s")
        assertTrue(c.userCode.isNotBlank())
    }

    @Test fun newPipeStatus() {
        // Informational: does NewPipe's own client hit the bot check from this network?
        val msg = runCatching {
            org.schabi.newpipe.extractor.stream.StreamInfo.getInfo(
                org.schabi.newpipe.extractor.ServiceList.YouTube, "https://www.youtube.com/watch?v=dQw4w9WgXcQ").name
        }.fold({ "OK: $it" }, { "${it.javaClass.simpleName}: ${it.message}" })
        println("NewPipe: $msg")
    }

    /** Reads up to [max] bytes the way the player does; returns "HTTP-ish status, KB/s". */
    private fun pull(url: String, max: Int = 2_000_000): String = runCatching {
        val ds = dev.litetv.player.YtDataSource.Factory(useRangeParam = false).createDataSource()
        val t0 = System.nanoTime()
        ds.open(androidx.media3.datasource.DataSpec.Builder().setUri(url).setPosition(0).setLength(max.toLong()).build())
        val buf = ByteArray(64 * 1024); var n = 0L
        val deadline = t0 + 20_000_000_000L
        while (n < max && System.nanoTime() < deadline) {
            val r = ds.read(buf, 0, buf.size); if (r < 0) break; n += r
        }
        ds.close()
        val sec = (System.nanoTime() - t0) / 1e9
        "read ${n / 1024} KB in ${"%.1f".format(sec)} s = ${(n / 1024 / sec).toInt()} KB/s"
    }.getOrElse { "FAILED ${it.javaClass.simpleName}: ${it.message}" }

    @Test fun kidsVideos() {
        val yt = org.schabi.newpipe.extractor.ServiceList.YouTube
        val ids = linkedSetOf<String>()
        for (q in listOf("cocomelon nursery rhymes", "kids songs baby shark", "peppa pig full episodes")) {
            runCatching {
                val s = org.schabi.newpipe.extractor.search.SearchInfo.getInfo(yt, yt.searchQHFactory.fromQuery(q))
                s.relatedItems.filterIsInstance<org.schabi.newpipe.extractor.stream.StreamInfoItem>()
                    .take(2).forEach { ids += yt.streamLHFactory.getId(it.url) }
            }.onFailure { println("Kids: search '$q' failed: ${it.message}") }
        }
        println("Kids: testing ${ids.size} videos")
        for (id in ids.take(5)) {
            val url = "https://www.youtube.com/watch?v=$id"
            val np = runCatching { org.schabi.newpipe.extractor.stream.StreamInfo.getInfo(yt, url) }
            np.onSuccess { info ->
                val v = info.videoOnlyStreams.firstOrNull { it.height in 1..1080 }
                val m = info.videoStreams.firstOrNull()
                println("Kids $id: NewPipe OK, videoOnly=${info.videoOnlyStreams.size} muxed=${info.videoStreams.size}" +
                    " best=${info.videoOnlyStreams.maxOfOrNull { it.height }}p")
                if (v != null) println("Kids $id: NewPipe ${v.height}p video ${pull(v.content)}")
                if (m != null) println("Kids $id: NewPipe muxed ${pull(m.content)}")
            }.onFailure { e ->
                println("Kids $id: NewPipe ${e.javaClass.simpleName}: ${e.message?.take(120)}")
                runCatching { dev.litetv.net.KidsFallback.fetch(id) }.fold({ r ->
                    val f = r.muxed.firstOrNull()
                    println("Kids $id: Android client muxed=${r.muxed.size} ${f?.height}p n=${f?.url?.substringAfter("&n=", "")?.substringBefore("&")}")
                    if (f != null) println("Kids $id: Android client stream ${pull(f.url)}")
                }, { println("Kids $id: Android client FAILED ${it.javaClass.simpleName}: ${it.message?.take(160)}") })
                runCatching { TvClient.fetch(id) }.fold({ r -> println("Kids $id: TV client video=${r.videoOnly.size}") },
                    { println("Kids $id: TV client FAILED ${it.message?.take(160)}") })
            }
        }
    }
}
