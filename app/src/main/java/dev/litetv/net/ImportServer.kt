package dev.litetv.net

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

/**
 * A tiny one-page web server on the TV, so you can upload a subscriptions file from your
 * phone or computer (TVs rarely have a usable file picker). Runs only while the import
 * dialog is open.
 */
class ImportServer(private val onFile: (ByteArray) -> String) {
    private var server: ServerSocket? = null
    @Volatile private var running = false

    /** Starts the server; returns the address to open, e.g. http://192.168.1.20:8090 */
    fun start(): String? {
        val s = (8090..8099).firstNotNullOfOrNull { p -> runCatching { ServerSocket(p) }.getOrNull() } ?: return null
        server = s
        running = true
        Thread({
            while (running) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                Thread { runCatching { handle(c) }; runCatching { c.close() } }.start()
            }
        }, "import-server").start()
        val ip = localIp() ?: return null
        return "http://$ip:${s.localPort}"
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
    }

    private fun handle(c: Socket) {
        c.soTimeout = 30_000
        val input = BufferedInputStream(c.getInputStream())
        val requestLine = readLine(input) ?: return
        var length = 0
        while (true) {
            val h = readLine(input) ?: break
            if (h.isEmpty()) break
            if (h.startsWith("Content-Length:", ignoreCase = true)) length = h.substringAfter(':').trim().toIntOrNull() ?: 0
        }
        val out = c.getOutputStream()
        fun respond(type: String, body: String) {
            val bytes = body.toByteArray()
            out.write("HTTP/1.1 200 OK\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(bytes)
            out.flush()
        }
        if (requestLine.startsWith("POST")) {
            if (length <= 0 || length > 30 * 1024 * 1024) return respond("text/plain", "File missing or too large")
            val buf = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(buf, read, length - read)
                if (n < 0) break
                read += n
            }
            respond("text/plain", runCatching { onFile(buf) }.getOrElse { "Import failed: ${it.message}" })
        } else {
            respond("text/html", PAGE)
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

    companion object {
        fun localIp(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }?.hostAddress
        }.getOrNull()

        private const val PAGE = """<!doctype html><html><head><meta name=viewport content="width=device-width,initial-scale=1">
<title>LiteTV import</title><style>body{font-family:sans-serif;background:#0f0f0f;color:#eee;max-width:560px;margin:40px auto;padding:0 16px}
button{background:#ff3d3d;color:#fff;border:0;padding:12px 20px;border-radius:20px;font-size:16px}input{margin:16px 0;color:#eee}
#r{margin-top:16px;font-size:18px}small{color:#aaa}</style></head><body>
<h2>Import subscriptions to LiteTV</h2>
<p>Choose one of:<br><small>• Google Takeout: <b>subscriptions.csv</b> (or the whole Takeout .zip)<br>• NewPipe: Subscriptions → ⋮ → Export → <b>.json</b></small></p>
<input type=file id=f><br><button onclick="up()">Send to TV</button><div id=r></div>
<script>function up(){var f=document.getElementById('f').files[0];if(!f){return}document.getElementById('r').textContent='Sending…';
fetch('/upload',{method:'POST',body:f}).then(r=>r.text()).then(t=>document.getElementById('r').textContent=t)
.catch(e=>document.getElementById('r').textContent='Error: '+e)}</script></body></html>"""
    }
}
