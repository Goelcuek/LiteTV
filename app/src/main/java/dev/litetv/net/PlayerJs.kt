package dev.litetv.net

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import dev.litetv.App
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * YouTube's TV player script and the challenges in it.
 *
 * Stream links from the TV client come scrambled: a signature ("s") and a throttling
 * parameter ("n") that only YouTube's own player script can unscramble. LiteTV runs yt-dlp's
 * open-source challenge solver (assets/solver, see NOTICE.txt) on that script, in the system
 * WebView, so no JavaScript engine has to ship with the app.
 *
 * The solver and YouTube's script run in a Web Worker on a blank page that can't reach the
 * network (content security policy + blockNetworkLoads) or the app.
 */
object PlayerJs {
    private const val TAG = "PlayerJs"

    /** Runs `ltvSolve(requests, player, preprocessed)` and returns its JSON. */
    fun interface Engine { fun solve(requests: String, player: String, preprocessed: String?): String }

    /** Replaced in tests (Node); the WebView on devices. */
    @Volatile var engine: Engine = WebViewEngine

    class Info(val playerUrl: String, val visitorData: String?, val baseJsUrl: String?, val at: Long)

    @Volatile private var info: Info? = null
    @Volatile private var playerCode: Pair<String, String>? = null // url to code
    @Volatile private var stsCache: Pair<String, Int>? = null

    private fun get(url: String): String {
        val req = Request.Builder().url(url).header("User-Agent", TvClient.USER_AGENT).build()
        Http.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code} from YouTube")
            return r.body?.string().orEmpty()
        }
    }

    private fun absolute(u: String): String {
        val t = u.replace("\\/", "/")
        return when {
            t.startsWith("http") -> t
            t.startsWith("//") -> "https:$t"
            else -> "https://www.youtube.com$t"
        }
    }

    /** What YouTube's TV page says: which player script it uses, and a visitor id. Cached for 6 hours. */
    @Synchronized
    fun info(): Info {
        info?.let { if (System.currentTimeMillis() - it.at < 6 * 3600_000L) return it }
        val page = get("https://www.youtube.com/tv")
        val player = Regex(""""player_url":"(.*?)"""").find(page)?.groupValues?.get(1)
            ?: throw IOException("Couldn't find YouTube's TV player")
        val base = listOf(
            Regex("""id="base-js" src="(.*?)""""),
            Regex("""\.src = '(.*?m=base)'"""),
            Regex("""\.src = '(.*?)'; .\.id = 'base-js'"""),
        ).firstNotNullOfOrNull { it.find(page)?.groupValues?.get(1) }
        val visitor = Regex(""""visitorData":"(.*?)"""").find(page)?.groupValues?.get(1)?.ifEmpty { null }
        // The "-tcl" build has an incompatible n function (SmartTube / yt-dlp issue 12398).
        return Info(absolute(player).replace("-tcl", ""), visitor, base?.let { absolute(it) }, System.currentTimeMillis())
            .also { info = it }
    }

    private fun cacheFile(url: String) = File(App.instance.cacheDir, "player_" + url.hashCode().toUInt().toString(16) + ".js")

    @Synchronized
    private fun code(url: String): String {
        playerCode?.let { (u, c) -> if (u == url) return c }
        val f = cacheFile(url)
        val c = if (f.exists() && f.length() > 100_000) f.readText() else get(url).also { js ->
            File(App.instance.cacheDir).listFiles { x -> x.name.startsWith("player_") }?.forEach { it.delete() }
            runCatching { f.writeText(js) }
        }
        playerCode = url to c
        return c
    }

    /** The player's signature timestamp, which the player request has to send. */
    fun signatureTimestamp(): Int? {
        val url = info().playerUrl
        stsCache?.let { (u, s) -> if (u == url) return s }
        val s = Regex("""(?:signatureTimestamp|sts):(\d+)""").find(code(url))?.groupValues?.get(1)?.toIntOrNull()
        if (s != null) stsCache = url to s
        return s
    }

    /** The solver's scripts in loading order. */
    fun scripts(): String =
        listOf("lib.min.js", "shim.js", "core.min.js", "litetv.js").joinToString("\n;\n") { asset(it) }

    private fun asset(name: String) = App.instance.assets.open("solver/$name").bufferedReader().use { it.readText() }

    // The solver first boils the 2 MB player down to a "preprocessed" form; keeping that makes
    // every later video (and app start) much quicker, until YouTube changes its player.
    private fun preFile(url: String) = File(App.instance.cacheDir, cacheFile(url).name + ".pre")

    /**
     * Unscrambles signatures and n values with the current TV player. Blocking.
     * Returns challenge -> answer for each; missing entries could not be solved.
     */
    @Synchronized
    fun solve(sigs: Collection<String>, ns: Collection<String>): Pair<Map<String, String>, Map<String, String>> {
        if (sigs.isEmpty() && ns.isEmpty()) return emptyMap<String, String>() to emptyMap()
        val url = info().playerUrl
        val requests = JSONArray()
        if (ns.isNotEmpty()) requests.put(JSONObject().put("type", "n").put("challenges", JSONArray(ns.distinct())))
        if (sigs.isNotEmpty()) requests.put(JSONObject().put("type", "sig").put("challenges", JSONArray(sigs.distinct())))
        val pre = preFile(url)
        if (pre.exists()) {
            runCatching { return read(engine.solve(requests.toString(), "", pre.readText()), sigs, ns, null) }
                .onFailure { Log.w(TAG, "Cached player didn't work, starting over", it); pre.delete() }
        }
        return read(engine.solve(requests.toString(), code(url), null), sigs, ns, pre)
    }

    private fun read(
        raw: String, sigs: Collection<String>, ns: Collection<String>, keep: File?,
    ): Pair<Map<String, String>, Map<String, String>> {
        val out = JSONObject(raw)
        if (out.optString("type") == "error") throw IOException("Solver: " + out.optString("error").take(300))
        val s = mutableMapOf<String, String>()
        val n = mutableMapOf<String, String>()
        val responses = out.optJSONArray("responses") ?: JSONArray()
        var i = 0
        if (ns.isNotEmpty()) collect(responses.optJSONObject(i++), n)
        if (sigs.isNotEmpty()) collect(responses.optJSONObject(i), s)
        // The player gives an n back with the input at the end when its own code failed.
        n.entries.removeAll { (k, v) -> v.endsWith(k) }
        if ((ns.isNotEmpty() && n.isEmpty()) || (sigs.isNotEmpty() && s.isEmpty())) {
            throw IOException("Solver couldn't read YouTube's current player")
        }
        if (keep != null) out.optString("preprocessed_player").takeIf { it.isNotEmpty() }?.let { p ->
            runCatching { keep.writeText(p) }.onFailure { keep.delete() }
        }
        return s to n
    }

    private fun collect(r: JSONObject?, into: MutableMap<String, String>) {
        if (r == null) return
        if (r.optString("type") == "error") { Log.w(TAG, "Solver: " + r.optString("error").take(300)); return }
        val data = r.optJSONObject("data") ?: return
        data.keys().forEach { k -> data.optString(k).takeIf { it.isNotEmpty() }?.let { into[k] = it } }
    }

    /** The solver in a hidden WebView, closed again after a few idle minutes to free its memory. */
    private object WebViewEngine : Engine {
        private const val TIMEOUT_MS = 45_000L
        private const val IDLE_MS = 3 * 60_000L
        private val main = Handler(Looper.getMainLooper())
        private var web: WebView? = null
        private val close = Runnable { web?.destroy(); web = null }

        private var job = 0
        @Volatile private var requests = ""
        @Volatile private var player = ""
        @Volatile private var preprocessed = ""
        @Volatile private var pending: Pair<Int, CompletableDeferred<String>>? = null

        /** All the page can reach: the inputs, and a place to put the answer. */
        private class Bridge {
            @JavascriptInterface fun scripts(): String = PlayerJs.scripts()
            @JavascriptInterface fun requests(): String = WebViewEngine.requests
            @JavascriptInterface fun player(): String = WebViewEngine.player
            @JavascriptInterface fun preprocessed(): String = WebViewEngine.preprocessed
            @JavascriptInterface fun result(id: Int, ok: String, err: String) {
                val (want, d) = pending ?: return
                if (id != want) return
                if (ok.isNotEmpty()) d.complete(ok) else d.completeExceptionally(IOException("Solver: " + err.take(300)))
            }
        }

        @SuppressLint("SetJavaScriptEnabled")
        private fun open(ready: CompletableDeferred<WebView>) {
            main.removeCallbacks(close)
            web?.let { ready.complete(it); return }
            val html = asset("page.html")
            val w = WebView(App.instance)
            w.settings.javaScriptEnabled = true
            w.settings.blockNetworkLoads = true
            w.settings.allowFileAccess = false
            w.settings.allowContentAccess = false
            w.addJavascriptInterface(Bridge(), "LiteTVSolver")
            w.webViewClient = object : android.webkit.WebViewClient() {
                override fun onPageFinished(view: WebView, url: String?) { web = view; ready.complete(view) }
                override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest) = true
                @android.annotation.TargetApi(26)
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    // Out of memory on a small TV: give up on this run instead of taking the app down.
                    view.destroy()
                    if (web === view) web = null
                    val gone = IOException("The solver ran out of memory")
                    ready.completeExceptionally(gone)
                    pending?.second?.completeExceptionally(gone)
                    return true
                }
            }
            w.loadDataWithBaseURL("https://localhost/", html, "text/html", "utf-8", null)
        }

        @Synchronized
        override fun solve(requests: String, player: String, preprocessed: String?): String {
            if (Looper.myLooper() == Looper.getMainLooper()) throw IOException("Solver called on the main thread")
            this.requests = requests
            this.player = player
            this.preprocessed = preprocessed.orEmpty()
            val id = ++job
            val answer = CompletableDeferred<String>()
            pending = id to answer
            var ok = false
            try {
                return runBlocking {
                    withTimeout(TIMEOUT_MS) {
                        val ready = CompletableDeferred<WebView>()
                        main.post { runCatching { open(ready) }.onFailure { ready.completeExceptionally(it) } }
                        val view = ready.await()
                        main.post { view.evaluateJavascript("run($id)", null) }
                        answer.await()
                    }
                }.also { ok = true }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                throw IOException("The solver took too long")
            } finally {
                pending = null
                this.player = ""
                this.preprocessed = ""
                if (ok) main.postDelayed(close, IDLE_MS) else main.post(close)
            }
        }
    }
}
