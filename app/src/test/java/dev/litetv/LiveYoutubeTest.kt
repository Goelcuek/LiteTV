package dev.litetv

import dev.litetv.net.Http
import dev.litetv.net.PlayerJs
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
    @Before fun live() {
        assumeTrue(System.getenv("LIVE_YT") == "1")
        // No WebView here: run the same solver script in Node.
        PlayerJs.engine = PlayerJs.Engine { requests, player, pre ->
            val dir = java.nio.file.Files.createTempDirectory("solver").toFile()
            fun put(name: String, text: String) = java.io.File(dir, name).apply { writeText(text) }
            put("solver.js", PlayerJs.scripts()); put("req.json", requests); put("player.js", player); put("pre.js", pre.orEmpty())
            val run = put("run.js", """
                const fs = require('fs'), vm = require('vm'), r = f => fs.readFileSync(__dirname + '/' + f, 'utf8');
                vm.runInThisContext(r('solver.js'));
                fs.writeFileSync(__dirname + '/out.json', vm.runInThisContext('ltvSolve')(JSON.parse(r('req.json')), r('player.js'), r('pre.js')));
            """.trimIndent())
            val at = System.currentTimeMillis()
            val proc = ProcessBuilder("node", run.absolutePath).redirectErrorStream(true).start()
            val log = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            println("TV client: solver took ${System.currentTimeMillis() - at} ms (preprocessed=${pre != null})")
            val out = java.io.File(dir, "out.json")
            if (out.exists()) out.readText() else error("node: ${log.take(1500)}")
        }
    }

    /** The solver against YouTube's current player script, even when YouTube refuses to serve videos here. */
    @Test fun solverReadsPlayer() {
        val info = PlayerJs.info()
        val sig = "AOq0QJ8wRgIhAK" + "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_".repeat(2)
        for (i in 1..2) {
            val (s, n) = PlayerJs.solve(listOf(sig), listOf("ZdZIqFPQK-Ty8wId"))
            println("TV client: solver on ${info.playerUrl}: n=${n.values} sig length ${s.values.firstOrNull()?.length}")
            assertTrue(n.isNotEmpty() && s.isNotEmpty())
        }
    }

    private fun reachable(url: String, ua: String): Int {
        val req = Request.Builder().url(url).header("User-Agent", ua).header("Range", "bytes=0-1023").get().build()
        return Http.client.newCall(req).execute().use { it.code }
    }

    @Test fun tvClientPlays() {
        val info = PlayerJs.info()
        println("TV client: player ${info.playerUrl} sts=${PlayerJs.signatureTimestamp()} visitor=${info.visitorData != null}")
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
