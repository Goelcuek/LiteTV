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
}
