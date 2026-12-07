package dev.litetv.net

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

/**
 * A tiny web page served by the TV while LiteTV is open, for your phone or computer on the
 * same Wi-Fi: send a video to the TV, import subscriptions, and back up / restore your data.
 */
object PhoneServer {
    /** Set by the app: each returns the message shown on the phone. Called on a server thread. */
    var onPlay: (String) -> String = { "Not ready" }
    var onImport: (ByteArray) -> String = { "Not ready" }
    var onRestore: (ByteArray) -> String = { "Not ready" }
    var backup: () -> String = { "{}" }
    /** The pairing code shown on the TV; every action needs it. */
    var code: () -> String = { "" }

    // Guessing protection: after 5 wrong codes, everything is refused for a minute.
    private var wrongCodes = 0
    private var lockedUntil = 0L

    private var server: ServerSocket? = null
    @Volatile private var running = false

    @Synchronized
    fun start() {
        if (running) return
        val s = (8090..8099).firstNotNullOfOrNull { p -> runCatching { ServerSocket(p) }.getOrNull() } ?: return
        server = s
        running = true
        Thread({
            while (running) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                Thread { runCatching { handle(c) }; runCatching { c.close() } }.start()
            }
        }, "phone-server").start()
    }

    @Synchronized
    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
    }

    /** e.g. http://192.168.1.20:8090, or null if not running / no network. */
    fun address(): String? {
        val s = server ?: return null
        val ip = localIp() ?: return null
        return "http://$ip:${s.localPort}"
    }

    private fun handle(c: Socket) {
        c.soTimeout = 30_000
        val input = BufferedInputStream(c.getInputStream())
        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(' ')
        val method = parts.getOrNull(0) ?: return
        val target = parts.getOrNull(1) ?: "/"
        val path = target.substringBefore('?')
        var given = Regex("[?&]code=(\\d+)").find(target)?.groupValues?.get(1)
        var length = 0
        while (true) {
            val h = readLine(input) ?: break
            if (h.isEmpty()) break
            if (h.startsWith("Content-Length:", ignoreCase = true)) length = h.substringAfter(':').trim().toIntOrNull() ?: 0
            if (h.startsWith("X-LiteTV-Code:", ignoreCase = true)) given = h.substringAfter(':').trim()
        }
        val out = c.getOutputStream()
        fun respond(type: String, body: String, extra: String = "") {
            val bytes = body.toByteArray()
            out.write(
                ("HTTP/1.1 200 OK\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n" +
                    "Cache-Control: no-store\r\n${extra}Connection: close\r\n\r\n").toByteArray()
            )
            out.write(bytes)
            out.flush()
        }
        fun body(): ByteArray? {
            if (length <= 0 || length > 30 * 1024 * 1024) return null
            val buf = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(buf, read, length - read)
                if (n < 0) break
                read += n
            }
            return buf
        }
        fun run(f: () -> String) = runCatching(f).getOrElse { "Failed: ${it.message}" }
        fun deny(msg: String) {
            val bytes = msg.toByteArray()
            out.write("HTTP/1.1 403 Forbidden\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(bytes); out.flush()
        }
        val action = path != "/" && path != "/index.html"
        if (action) {
            val ok = synchronized(this) {
                val now = System.currentTimeMillis()
                when {
                    now < lockedUntil -> null
                    given != null && given == code() -> { wrongCodes = 0; true }
                    else -> { if (++wrongCodes >= 5) { wrongCodes = 0; lockedUntil = now + 60_000 }; false }
                }
            }
            when (ok) {
                null -> return deny("Too many wrong codes. Wait a minute and try again.")
                false -> return deny("Wrong code. On the TV: Settings → Phone shows the code.")
                else -> {}
            }
        }
        when {
            method == "POST" && path == "/play" -> {
                val b = body() ?: return respond("text/plain", "Paste a YouTube link first")
                respond("text/plain", run { onPlay(String(b).trim()) })
            }
            method == "POST" && path == "/upload" -> {
                val b = body() ?: return respond("text/plain", "File missing or too large")
                respond("text/plain", run { onImport(b) })
            }
            method == "POST" && path == "/restore" -> {
                val b = body() ?: return respond("text/plain", "File missing or too large")
                respond("text/plain", run { onRestore(b) })
            }
            method == "GET" && path == "/backup" -> {
                val name = "litetv-backup-" + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date()) + ".json"
                respond("application/json", backup(), "Content-Disposition: attachment; filename=\"$name\"\r\n")
            }
            else -> respond("text/html", PAGE)
        }
    }

    private fun readLine(i: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val x = i.read()
            if (x < 0) return if (b.size() == 0) null else b.toString()
            if (x == '\n'.code) return b.toString().trimEnd('\r')
            b.write(x)
            if (b.size() > 8192) return b.toString()
        }
    }

    fun localIp(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }?.hostAddress
    }.getOrNull()

    private const val PAGE = """<!doctype html><html><head><meta name=viewport content="width=device-width,initial-scale=1">
<title>LiteTV</title><style>body{font-family:sans-serif;background:#0f0f0f;color:#eee;max-width:560px;margin:24px auto;padding:0 16px}
h1{color:#ff3d3d;font-size:24px}h2{font-size:18px;margin-top:32px}button,a.b{display:inline-block;background:#ff3d3d;color:#fff;border:0;padding:12px 20px;border-radius:20px;font-size:16px;text-decoration:none}
input[type=text]{width:100%;box-sizing:border-box;padding:12px;border-radius:12px;border:1px solid #444;background:#222;color:#eee;font-size:16px;margin:8px 0}
input[type=file]{margin:8px 0;color:#eee}.r{margin-top:10px;color:#9f9}small{color:#aaa}</style></head><body>
<h1>LiteTV</h1>
<small>Code shown on the TV (Settings → Phone):</small>
<input type=text id=code inputmode=numeric maxlength=6 placeholder="6-digit code" style="width:10em">
<h2>▶ Play on the TV</h2><small>Paste a YouTube video or playlist link (Share → Copy link in the YouTube app).</small>
<input type=text id=u placeholder="https://youtu.be/…"><button onclick="play()">Play on TV</button><div class=r id=pr></div>
<h2>Import subscriptions</h2><small>Google Takeout <b>subscriptions.csv</b> (or the whole .zip), or a NewPipe export <b>.json</b>.</small><br>
<input type=file id=f><br><button onclick="send('f','/upload','ir')">Send to TV</button><div class=r id=ir></div>
<h2>Backup</h2><small>History, subscriptions, playlists, profiles and settings.</small><br><br>
<a class=b href="#" onclick="this.href='/backup?code='+code();return true">Download backup</a>
<h2>Restore</h2><small>Replaces everything on the TV with the backup. You'll confirm on the TV.</small><br>
<input type=file id=rf><br><button onclick="send('rf','/restore','rr')">Restore to TV</button><div class=r id=rr></div>
<script>
var ce=document.getElementById('code');ce.value=localStorage.getItem('code')||'';
ce.addEventListener('input',function(){localStorage.setItem('code',ce.value.trim())});
function code(){return ce.value.trim()}
function hdr(){return {'X-LiteTV-Code':code()}}
function show(id,t){document.getElementById(id).textContent=t}
function play(){var u=document.getElementById('u').value;if(!u)return;show('pr','Sending…');
fetch('/play',{method:'POST',body:u,headers:hdr()}).then(r=>r.text()).then(t=>show('pr',t)).catch(e=>show('pr','Error: '+e))}
function send(i,p,o){var f=document.getElementById(i).files[0];if(!f)return;show(o,'Sending…');
fetch(p,{method:'POST',body:f,headers:hdr()}).then(r=>r.text()).then(t=>show(o,t)).catch(e=>show(o,'Error: '+e))}
navigator.clipboard&&navigator.clipboard.readText&&document.getElementById('u').addEventListener('focus',function(){
navigator.clipboard.readText().then(t=>{if(!this.value&&/youtu/.test(t))this.value=t}).catch(()=>{})});
</script></body></html>"""
}
