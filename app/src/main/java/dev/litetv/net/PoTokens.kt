package dev.litetv.net

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.services.youtube.InnertubeClientRequestInfo
import org.schabi.newpipe.extractor.services.youtube.PoTokenProvider
import org.schabi.newpipe.extractor.services.youtube.PoTokenResult
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper

/**
 * Answers YouTube's "confirm you're not a bot" check the way youtube.com does in a browser: an
 * invisible WebView runs Google's BotGuard to get an integrity token, which then signs a proof
 * ("poToken") for the visitor and for each video. With these, YouTube serves videos normally.
 *
 * Ported from NewPipe (GPL-3.0, TeamNewPipe/NewPipe, util/potoken) to coroutines; the BotGuard
 * page `assets/po_token.html` is NewPipe's. The WebView never loads anything from the network itself:
 * the two BotGuard requests go through LiteTV's own HTTP client.
 */
object PoTokens : PoTokenProvider {
    private const val TAG = "PoTokens"
    private const val TIMEOUT_MS = 25_000L

    private lateinit var app: Context
    private var broken = false // the system WebView can't run BotGuard: stop trying

    private val lock = Any()
    private var generator: Generator? = null
    private var visitorData: String? = null
    private var streamingPot: String? = null

    fun install(context: Context) {
        app = context.applicationContext
        val hasWebView = runCatching { app.packageManager.hasSystemFeature("android.software.webview") }.getOrDefault(false)
        if (hasWebView) org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamExtractor.setPoTokenProvider(this)
    }

    override fun getWebClientPoToken(videoId: String): PoTokenResult? {
        if (broken || !::app.isInitialized) return null
        if (Looper.myLooper() == Looper.getMainLooper()) return null // would deadlock waiting on the WebView
        return try {
            obtain(videoId, forceNew = false)
        } catch (e: BadWebView) {
            Log.e(TAG, "WebView can't run BotGuard", e)
            broken = true
            null
        } catch (e: Throwable) {
            Log.w(TAG, "No poToken for $videoId", e)
            null // the extractor falls back to its other clients
        }
    }

    private fun obtain(videoId: String, forceNew: Boolean): PoTokenResult {
        val fresh: Boolean
        val gen: Generator
        val visitor: String
        val streaming: String
        synchronized(lock) {
            fresh = generator == null || forceNew || generator!!.expired()
            if (fresh) {
                val info = InnertubeClientRequestInfo.ofWebClient()
                info.clientInfo.clientVersion = YoutubeParsingHelper.getClientVersion()
                visitorData = YoutubeParsingHelper.getVisitorDataFromInnertube(
                    info, NewPipe.getPreferredLocalization(), NewPipe.getPreferredContentCountry(),
                    YoutubeParsingHelper.getYouTubeHeaders(), YoutubeParsingHelper.YOUTUBEI_V1_URL, null, false,
                )
                generator?.let { old -> main.post { old.close() } }
                generator = await<Generator> { Generator.create(app, it) }
                // The streaming token must be made exactly once, before any per-video token.
                streamingPot = await<String> { d -> generator!!.token(visitorData!!, d) }
            }
            gen = generator!!; visitor = visitorData!!; streaming = streamingPot!!
        }
        val playerPot = try {
            await<String> { d -> gen.token(videoId, d) }
        } catch (t: Throwable) {
            if (fresh || t is BadWebView) throw t
            // The WebView may have lost its state (app was in the background): start over once.
            return obtain(videoId, forceNew = true)
        }
        return PoTokenResult(visitor, playerPot, streaming)
    }

    private val main = Handler(Looper.getMainLooper())

    private fun <T> await(start: (CompletableDeferred<T>) -> Unit): T = runBlocking {
        val d = CompletableDeferred<T>()
        if (!main.post { runCatching { start(d) }.onFailure { d.completeExceptionally(it) } }) {
            throw PoTokenError("Could not run on the main thread")
        }
        withTimeout(TIMEOUT_MS) { d.await() }
    }

    class PoTokenError(message: String) : Exception(message)
    class BadWebView(message: String) : Exception(message)

    private fun jsError(e: String): Exception = if ("SyntaxError" in e) BadWebView(e) else PoTokenError(e)

    /** One WebView with BotGuard loaded and an integrity token; makes poTokens until it expires. */
    @SuppressLint("SetJavaScriptEnabled")
    private class Generator private constructor(ctx: Context, private val ready: CompletableDeferred<Generator>) {
        private val web = WebView(ctx)
        private val pending = mutableListOf<Pair<String, CompletableDeferred<String>>>()
        private var expiresAt = 0L
        @Volatile private var closed = false

        init {
            web.settings.javaScriptEnabled = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) web.settings.safeBrowsingEnabled = false
            web.settings.userAgentString = USER_AGENT
            web.settings.blockNetworkLoads = true // BotGuard requests go through our own client
            web.addJavascriptInterface(this, JS)
            web.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                    if ("Uncaught" in m.message()) {
                        // Everything that can fail is guarded, so this means the WebView's JS is too old.
                        val e = BadWebView("\"${m.message()}\", ${m.sourceId()} (${m.lineNumber()})")
                        fail(e)
                        popAll().forEach { it.second.completeExceptionally(e) }
                    }
                    return super.onConsoleMessage(m)
                }
            }
        }

        private fun load(ctx: Context) {
            Thread {
                val html = runCatching { ctx.assets.open("po_token.html").bufferedReader().use { it.readText() } }
                main.post {
                    html.onSuccess {
                        web.loadDataWithBaseURL(
                            "https://www.youtube.com",
                            it.replaceFirst("</script>", "\n$JS.downloadAndRunBotguard()</script>"),
                            "text/html", "utf-8", null,
                        )
                    }.onFailure { fail(it) }
                }
            }.start()
        }

        @JavascriptInterface
        fun downloadAndRunBotguard() {
            post("https://www.youtube.com/api/jnn/v1/Create", "[ \"$REQUEST_KEY\" ]") { body ->
                val challenge = parseChallenge(body)
                web.evaluateJavascript(
                    """try {
                        data = $challenge
                        runBotGuard(data).then(function (result) {
                            this.webPoSignalOutput = result.webPoSignalOutput
                            $JS.onRunBotguardResult(result.botguardResponse)
                        }, function (error) {
                            $JS.onJsInitializationError(error + "\n" + error.stack)
                        })
                    } catch (error) {
                        $JS.onJsInitializationError(error + "\n" + error.stack)
                    }""", null,
                )
            }
        }

        @JavascriptInterface
        fun onJsInitializationError(error: String) = fail(jsError(error))

        @JavascriptInterface
        fun onRunBotguardResult(botguardResponse: String) {
            post("https://www.youtube.com/api/jnn/v1/GenerateIT", "[ \"$REQUEST_KEY\", \"$botguardResponse\" ]") { body ->
                val arr = JSONArray(body)
                val token = base64ToU8(arr.getString(0))
                // Leave 10 minutes of margin.
                expiresAt = System.currentTimeMillis() + (arr.getLong(1) - 600) * 1000
                web.evaluateJavascript("this.integrityToken = $token") { ready.complete(this) }
            }
        }

        fun token(identifier: String, out: CompletableDeferred<String>) {
            synchronized(pending) { pending += identifier to out }
            web.evaluateJavascript(
                """try {
                    identifier = "$identifier"
                    u8Identifier = ${u8(identifier.toByteArray())}
                    poTokenU8 = obtainPoToken(webPoSignalOutput, integrityToken, u8Identifier)
                    poTokenU8String = ""
                    for (i = 0; i < poTokenU8.length; i++) {
                        if (i != 0) poTokenU8String += ","
                        poTokenU8String += poTokenU8[i]
                    }
                    $JS.onObtainPoTokenResult(identifier, poTokenU8String)
                } catch (error) {
                    $JS.onObtainPoTokenError(identifier, error + "\n" + error.stack)
                }""", null,
            )
        }

        @JavascriptInterface
        fun onObtainPoTokenError(identifier: String, error: String) {
            pop(identifier)?.completeExceptionally(jsError(error))
        }

        @JavascriptInterface
        fun onObtainPoTokenResult(identifier: String, poTokenU8: String) {
            val d = pop(identifier) ?: return
            runCatching {
                val bytes = poTokenU8.split(",").map { it.trim().toInt().toByte() }.toByteArray()
                Base64.encodeToString(bytes, Base64.NO_WRAP).replace('+', '-').replace('/', '_')
            }.onSuccess { d.complete(it) }.onFailure { d.completeExceptionally(it) }
        }

        fun expired() = System.currentTimeMillis() > expiresAt

        private fun pop(id: String) = synchronized(pending) {
            pending.indexOfFirst { it.first == id }.takeIf { it >= 0 }?.let { pending.removeAt(it).second }
        }

        private fun popAll() = synchronized(pending) { pending.toList().also { pending.clear() } }

        /** POSTs a BotGuard request off the main thread and hands the body back on the main thread. */
        private fun post(url: String, data: String, then: (String) -> Unit) {
            Thread {
                try {
                    val req = Request.Builder().url(url)
                        .header("User-Agent", USER_AGENT)
                        .header("Accept", "application/json")
                        .header("x-goog-api-key", GOOGLE_API_KEY)
                        .header("x-user-agent", "grpc-web-javascript/0.1")
                        .post(data.toByteArray().toRequestBody("application/json+protobuf".toMediaType()))
                        .build()
                    Http.client.newCall(req).execute().use { r ->
                        val body = r.body?.string().orEmpty()
                        if (r.code != 200) throw PoTokenError("BotGuard HTTP ${r.code}")
                        main.post { if (!closed) runCatching { then(body) }.onFailure { fail(it) } }
                    }
                } catch (t: Throwable) {
                    main.post { fail(t) }
                }
            }.start()
        }

        private fun fail(t: Throwable) {
            main.post {
                close()
                ready.completeExceptionally(t)
            }
        }

        fun close() {
            if (closed) return
            closed = true
            runCatching {
                web.clearHistory()
                web.loadUrl("about:blank")
                web.onPause()
                web.removeAllViews()
                web.destroy()
            }
        }

        companion object {
            /** Call on the main thread; completes [ready] once BotGuard has produced an integrity token. */
            fun create(ctx: Context, ready: CompletableDeferred<Generator>) {
                Generator(ctx, ready).load(ctx)
            }
        }
    }

    // ---- data helpers (BotGuard's formats)

    private fun parseChallenge(raw: String): String {
        val scrambled = JSONArray(raw)
        val data = if (scrambled.length() > 1 && scrambled.opt(1) is String) {
            JSONArray(String(fromYtBase64(scrambled.getString(1)).map { (it + 97).toByte() }.toByteArray()))
        } else {
            scrambled.getJSONArray(0)
        }
        fun firstString(i: Int): String? = data.optJSONArray(i)?.let { a ->
            (0 until a.length()).map { a.opt(it) }.firstOrNull { it is String } as String?
        }
        return JSONObject()
            .put("messageId", data.getString(0))
            .put("interpreterJavascript", JSONObject()
                .put("privateDoNotAccessOrElseSafeScriptWrappedValue", firstString(1) ?: JSONObject.NULL)
                .put("privateDoNotAccessOrElseTrustedResourceUrlWrappedValue", firstString(2) ?: JSONObject.NULL))
            .put("interpreterHash", data.getString(3))
            .put("program", data.getString(4))
            .put("globalName", data.getString(5))
            .put("clientExperimentsStateBlob", data.getString(7))
            .toString()
    }

    private fun fromYtBase64(s: String): ByteArray =
        Base64.decode(s.replace('-', '+').replace('_', '/').replace('.', '='), Base64.DEFAULT)

    private fun base64ToU8(s: String) = u8(fromYtBase64(s))

    private fun u8(bytes: ByteArray) = "new Uint8Array([" + bytes.joinToString(",") { (it.toInt() and 0xFF).toString() } + "])"

    // Public values BotGuard itself uses on youtube.com.
    private const val GOOGLE_API_KEY = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw" // NOSONAR
    private const val REQUEST_KEY = "O43z0dpjhgX20SCx4KAo"
    private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.3"
    private const val JS = "PoTokenWebView"
}
