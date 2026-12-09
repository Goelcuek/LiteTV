package dev.litetv.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import dev.litetv.net.Http
import dev.litetv.net.KidsFallback
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException

/**
 * Minimal OkHttp data source that speaks to googlevideo.com the way YouTube's own clients do:
 *  - requests are POSTs with a tiny body,
 *  - an incrementing `rn` (request number) query parameter,
 *  - optional `range=` query parameter instead of the Range header (used for DASH chunks),
 *  - client-specific User-Agent / Origin headers.
 * Without this, YouTube throttles or rejects requests (HTTP 403).
 */
@OptIn(UnstableApi::class)
class YtDataSource private constructor(
    private val client: OkHttpClient,
    private val useRangeParam: Boolean,
) : BaseDataSource(/* isNetwork = */ true) {

    class Factory(
        private val client: OkHttpClient = Http.client,
        private val useRangeParam: Boolean = true,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = YtDataSource(client, useRangeParam)
    }

    private var spec: DataSpec? = null
    private var response: Response? = null
    private var input: InputStream? = null
    private var opened = false
    private var bytesToRead = 0L
    private var bytesRead = 0L
    private var requestNumber = 0L

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        bytesRead = 0
        transferInitializing(dataSpec)

        val uri = dataSpec.uri
        var url = uri.toString()
        val isPlayback = uri.path?.startsWith("/videoplayback") == true
        val position = dataSpec.position
        val length = dataSpec.length
        val ranged = position != 0L || length != C.LENGTH_UNSET.toLong()

        val rb = Request.Builder()
        var usedRangeParam = false
        if (isPlayback) {
            if (!url.contains("&rn=")) url += "&rn=" + requestNumber++
            if (useRangeParam && ranged) {
                url += "&range=$position-" +
                    (if (length != C.LENGTH_UNSET.toLong()) (position + length - 1).toString() else "")
                usedRangeParam = true
            }
            // The TV app fetches its streams with plain GET + Range, like a browser.
            if (dev.litetv.net.TvClient.isTvStreamingUrl(url)) rb.get() else rb.post(POST_BODY.toRequestBody())
        } else {
            rb.get()
        }
        if (ranged && !usedRangeParam) {
            rb.header(
                "Range",
                "bytes=$position-" +
                    (if (length != C.LENGTH_UNSET.toLong()) (position + length - 1).toString() else "")
            )
        }

        val ua = when {
            YoutubeParsingHelper.isVisionOsStreamingUrl(url) -> YoutubeParsingHelper.getVisionOsUserAgent(null)
            KidsFallback.isAndroidStreamingUrl(url) -> KidsFallback.userAgent()
            dev.litetv.net.TvClient.isTvStreamingUrl(url) -> dev.litetv.net.TvClient.USER_AGENT
            else -> Http.USER_AGENT
        }
        rb.header("User-Agent", ua)
        if (YoutubeParsingHelper.isWebStreamingUrl(url)) {
            rb.header("Origin", "https://www.youtube.com")
            rb.header("Referer", "https://www.youtube.com/")
            rb.header("Sec-Fetch-Dest", "empty")
            rb.header("Sec-Fetch-Mode", "cors")
            rb.header("Sec-Fetch-Site", "cross-site")
        }
        dataSpec.httpRequestHeaders.forEach { (k, v) -> rb.header(k, v) }
        rb.url(url)

        val call: Call = client.newCall(rb.build())
        val resp = try {
            call.execute()
        } catch (e: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                e, dataSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN
            )
        }
        response = resp

        if (!resp.isSuccessful) {
            val headers = resp.headers.toMultimap()
            val code = resp.code
            val msg = resp.message
            closeQuietly()
            throw HttpDataSource.InvalidResponseCodeException(
                code, msg, null, headers, dataSpec, ByteArray(0)
            )
        }

        val body = resp.body ?: run {
            closeQuietly()
            throw HttpDataSource.HttpDataSourceException(
                dataSpec, PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN
            )
        }
        input = body.byteStream()

        // If we asked with a Range header and the server ignored it (HTTP 200), skip manually.
        val skip = if (resp.code == 200 && !usedRangeParam && position > 0) position else 0L

        bytesToRead = when {
            length != C.LENGTH_UNSET.toLong() -> length
            body.contentLength() >= 0 -> body.contentLength() - skip
            else -> C.LENGTH_UNSET.toLong()
        }

        opened = true
        transferStarted(dataSpec)

        if (skip > 0) skipFully(skip, dataSpec)
        return bytesToRead
    }

    private fun skipFully(n: Long, dataSpec: DataSpec) {
        var left = n
        val buf = ByteArray(8192)
        val s = input ?: return
        while (left > 0) {
            val r = s.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            if (r < 0) throw HttpDataSource.HttpDataSourceException(
                dataSpec, PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN
            )
            left -= r
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        var toRead = length
        if (bytesToRead != C.LENGTH_UNSET.toLong()) {
            val remaining = bytesToRead - bytesRead
            if (remaining <= 0) return C.RESULT_END_OF_INPUT
            toRead = minOf(toRead.toLong(), remaining).toInt()
        }
        val n = try {
            input!!.read(buffer, offset, toRead)
        } catch (e: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                e, spec!!, HttpDataSource.HttpDataSourceException.TYPE_READ
            )
        }
        if (n == -1) return C.RESULT_END_OF_INPUT
        bytesRead += n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = response?.request?.url?.toString()?.let(Uri::parse) ?: spec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        response?.headers?.toMultimap() ?: emptyMap()

    override fun close() {
        if (opened) {
            opened = false
            transferEnded()
        }
        closeQuietly()
    }

    private fun closeQuietly() {
        runCatching { input?.close() }
        runCatching { response?.close() }
        input = null
        response = null
    }

    private companion object {
        val POST_BODY = byteArrayOf(0x78, 0)
    }
}
