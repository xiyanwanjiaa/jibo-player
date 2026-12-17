package com.haodaer.cinema.cast

import android.content.Context
import android.net.Uri
import com.haodaer.cinema.core.DiagLog
import com.haodaer.cinema.MediaSource
import com.haodaer.cinema.SmbBufferedReader
import com.haodaer.cinema.SmbNet
import com.haodaer.cinema.openSmbFile
import fi.iki.elonen.NanoHTTPD
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/**
 * A random-access byte source the cast proxy serves from. One
 * instance per HTTP request (TVs open several connections: tail
 * probes, the main stream, sometimes a prefetch), so opening must
 * be self-contained and close() must release everything.
 */
interface CastRangeSource {
    /** Total bytes, or -1 when the backend cannot know. */
    val size: Long

    /** A stream over [start, start+length); length -1 = to EOF. */
    @Throws(IOException::class)
    fun openAt(start: Long, length: Long): InputStream

    fun close()
}

/** Sequential InputStream over a positional readAt function. */
class PositionalInputStream(
    private val readAt: (Long, ByteArray, Int, Int) -> Int,
    private var pos: Long,
    private var remaining: Long
) : InputStream() {
    override fun read(): Int {
        val b = ByteArray(1)
        val n = read(b, 0, 1)
        return if (n <= 0) -1 else b[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining == 0L) return -1
        val want = if (remaining < 0) len
            else minOf(len.toLong(), remaining).toInt()
        val n = readAt(pos, b, off, want)
        if (n <= 0) return -1
        pos += n
        if (remaining > 0) remaining -= n
        return n
    }
}

/** Caps a stream at [limit] bytes (limit < 0 = unbounded) and runs
 * [onClose] when closed — the proxy's per-request cleanup hook. */
class BoundedInputStream(
    private val inner: InputStream,
    private var limit: Long,
    private val onClose: () -> Unit
) : InputStream() {
    private var closed = false
    override fun read(): Int {
        if (limit == 0L) return -1
        val r = inner.read()
        if (r >= 0 && limit > 0) limit--
        return r
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (limit == 0L) return -1
        val want = if (limit < 0) len else minOf(len.toLong(), limit).toInt()
        val n = inner.read(b, off, want)
        if (n > 0 && limit > 0) limit -= n
        return n
    }

    override fun close() {
        if (closed) return
        closed = true
        try { inner.close() } catch (_: Exception) { }
        onClose()
    }
}

/** Discards [skip] bytes from the head of a stream (the WebDAV
 * 200-fallback path: the upstream ignored our Range header). */
class SkippingInputStream(
    private val inner: InputStream,
    skip: Long
) : InputStream() {
    private var toSkip = skip
    private fun ensureSkipped() {
        while (toSkip > 0) {
            val n = inner.skip(toSkip)
            if (n > 0) {
                toSkip -= n
                continue
            }
            if (inner.read() < 0) break
            toSkip--
        }
    }

    override fun read(): Int {
        ensureSkipped()
        return inner.read()
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        ensureSkipped()
        return inner.read(b, off, len)
    }

    override fun close() = inner.close()
}

// ---------------- backends ----------------

/** SMB backend: one session + buffered reader per request. */
class SmbRangeSource(
    private val source: MediaSource,
    private val share: String,
    private val winPath: String
) : CastRangeSource {
    private var session: com.haodaer.cinema.SmbSession? = null
    private var reader: SmbBufferedReader? = null
    override val size: Long

    init {
        val ses = SmbNet.openShare(source, share)
        session = ses
        size = ses.share.getFileInformation(winPath).standardInformation.endOfFile
        reader = SmbBufferedReader(openSmbFile(ses, winPath), size)
    }

    override fun openAt(start: Long, length: Long): InputStream {
        val r = reader ?: throw IOException("SMB reader gone")
        return PositionalInputStream(
            { p, b, o, l -> r.readAt(p, b, o, l) }, start, length
        )
    }

    override fun close() {
        reader = null
        try { session?.close() } catch (_: Exception) { }
        session = null
    }
}

/** WebDAV / plain-HTTP backend: Range is forwarded upstream; a
 * server that answers 200 to a ranged request is detected and
 * degraded to skip-forwarding (small offsets) — beyond the skip
 * cap the request fails loudly instead of pretending to seek. */
class DavRangeSource(
    private val url: String,
    private val basicAuth: String?,
    private val client: OkHttpClient = sharedClient
) : CastRangeSource {

    @Volatile private var probedSize: Long = Long.MIN_VALUE
    @Volatile private var rangeOk: Boolean = true

    override val size: Long
        get() {
            if (probedSize == Long.MIN_VALUE) probedSize = probe()
            return probedSize
        }

    private fun probe(): Long {
        // A one-byte ranged GET reveals both range support and the
        // total via Content-Range; HEAD is the fallback.
        try {
            val req = Request.Builder().url(url)
                .header("Range", "bytes=0-0")
                .apply { if (basicAuth != null) header("Authorization", basicAuth) }
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 206) {
                    val cr = resp.header("Content-Range") ?: ""
                    val total = cr.substringAfterLast('/').toLongOrNull()
                    if (total != null) return total
                }
                if (resp.code == 200) {
                    rangeOk = false
                    return resp.body?.contentLength() ?: -1L
                }
            }
        } catch (e: Exception) {
            DiagLog.log("投屏", "WebDAV 探测失败：${redactUrlSecrets(e.message)}")
        }
        return -1L
    }

    override fun openAt(start: Long, length: Long): InputStream {
        val end = if (length < 0) "" else (start + length - 1).toString()
        val req = Request.Builder().url(url)
            .header("Range", "bytes=$start-$end")
            .apply { if (basicAuth != null) header("Authorization", basicAuth) }
            .build()
        val resp = client.newCall(req).execute()
        val body = resp.body
        if (resp.code == 206 && body != null) return body.byteStream()
        if (resp.code == 200 && body != null) {
            rangeOk = false
            if (start == 0L) return body.byteStream()
            if (start > MAX_SKIP) {
                resp.close()
                throw IOException("上游 WebDAV 不支持 Range，偏移过大无法投屏 seek")
            }
            DiagLog.log("投屏", "WebDAV 上游忽略 Range（200），跳过 $start 字节转发")
            return SkippingInputStream(body.byteStream(), start)
        }
        resp.close()
        throw IOException("WebDAV 上游返回 ${resp.code}")
    }

    override fun close() { }

    companion object {
        private const val MAX_SKIP = 128L * 1024 * 1024
        val sharedClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

/** Local backend: SAF content:// or a plain file path, read
 * positionally through a FileChannel (the ContentMediaDataSource
 * recipe). */
class LocalRangeSource(context: Context, private val uri: Uri) : CastRangeSource {
    private val pfd = context.contentResolver.openFileDescriptor(uri, "r")
        ?: throw IOException("无法打开本地文件")
    private val channel = FileInputStream(pfd.fileDescriptor).channel
    override val size: Long = try { pfd.statSize } catch (_: Exception) { -1L }

    override fun openAt(start: Long, length: Long): InputStream {
        return PositionalInputStream(
            { p, b, o, l ->
                val bb = ByteBuffer.wrap(b, o, l)
                var total = 0
                while (bb.hasRemaining()) {
                    val n = channel.read(bb, p + total)
                    if (n < 0) break
                    total += n
                }
                if (total == 0) -1 else total
            },
            start, length
        )
    }

    override fun close() {
        try { channel.close() } catch (_: Exception) { }
        try { pfd.close() } catch (_: Exception) { }
    }
}

// ---------------- the server ----------------

/**
 * The cast media proxy (v0.16): serves ONE video (plus its
 * optional external subtitle) to the TV over HTTP with correct
 * byte-range semantics. Design rules from the research report:
 *  - all three Range forms + 206/Content-Range, HEAD supported;
 *  - contentFeatures claims byte-range ONLY (OP=01) — promising
 *    time-seek (OP=11) without implementing TimeSeekRange makes
 *    TVs spin forever after a seek;
 *  - DLNA.ORG_PN is never sent (a wrong profile name = refusal);
 *  - paths are short pure-ASCII with a one-time token.
 */
class CastServer(
    private val token: String,
    videoFileName: String,
    private val videoFactory: () -> CastRangeSource?,
    private val subtitleFile: () -> File?,
    private val subtitleUrl: () -> String?
) : NanoHTTPD(0) {

    private val ext = videoFileName.substringAfterLast('.', "")
        .lowercase().filter { it.isLetterOrDigit() }.take(5)
    val videoPath: String = "/m/$token/movie" + if (ext.isNotEmpty()) ".$ext" else ""
    val subtitlePath: String = "/s/$token/sub.srt"
    private val videoMime: String = CastControl.mimeForName(videoFileName)

    fun startServer() {
        start(SOCKET_READ_TIMEOUT, true)
        // S8/D4: the token is a bearer credential for this
        // session and the diag log is exportable — log the port
        // and path shape only, never the token itself.
        DiagLog.log("投屏", "代理服务已启动 :$listeningPort/m/***/movie")
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri ?: return notFound()
        return try {
            when {
                uri == videoPath &&
                    (session.method == Method.GET || session.method == Method.HEAD) ->
                    serveVideo(session)
                uri == subtitlePath &&
                    (session.method == Method.GET || session.method == Method.HEAD) ->
                    serveSubtitle(session)
                else -> notFound()
            }
        } catch (e: Exception) {
            DiagLog.log(
                "投屏",
                "代理请求异常 ${session.method} ${redactCastUri(uri)}：" +
                    redactUrlSecrets(e.message)
            )
            newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR, "text/plain", "error"
            )
        }
    }

    private fun notFound(): Response =
        newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "not found")

    private fun serveVideo(session: IHTTPSession): Response {
        val src = videoFactory() ?: return notFound()
        val size = src.size
        val rangeHeader = session.headers["range"]
        var start = 0L
        var end = if (size >= 0) size - 1 else -1L
        var partial = false
        if (rangeHeader != null && size >= 0) {
            val parsed = parseRange(rangeHeader, size)
            if (parsed == null) {
                src.close()
                val resp = newFixedLengthResponse(
                    Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", ""
                )
                resp.addHeader("Content-Range", "bytes */$size")
                return resp
            }
            start = parsed[0]
            end = parsed[1]
            partial = true
        }
        val length = if (size >= 0) (end - start + 1).coerceAtLeast(0) else -1L
        val status = if (partial) Response.Status.PARTIAL_CONTENT else Response.Status.OK
        val isHead = session.method == Method.HEAD
        val stream: InputStream = if (isHead) {
            // NanoHTTPD suppresses the body for HEAD itself; the
            // empty stream just keeps the backend untouched while
            // the Content-Length below carries the real size.
            src.close()
            java.io.ByteArrayInputStream(ByteArray(0))
        } else if (size >= 0) {
            BoundedInputStream(src.openAt(start, length), length) { src.close() }
        } else {
            // Unknown length: sequential full stream only.
            BoundedInputStream(src.openAt(0, -1), -1) { src.close() }
        }
        val resp = if (size >= 0) {
            newFixedLengthResponse(status, videoMime, stream, length)
        } else {
            newChunkedResponse(status, videoMime, stream)
        }
        resp.addHeader("Accept-Ranges", "bytes")
        resp.addHeader("transferMode.dlna.org", "Streaming")
        resp.addHeader(
            "contentFeatures.dlna.org",
            "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        )
        if (partial && size >= 0) {
            resp.addHeader("Content-Range", "bytes $start-$end/$size")
        }
        subtitleUrl()?.let { resp.addHeader("CaptionInfo.sec", it) }
        DiagLog.log(
            "投屏",
            "代理 ${session.method} ${if (partial) "$start-$end" else "full"}" +
                "（共 $size）"
        )
        return resp
    }

    private fun serveSubtitle(session: IHTTPSession): Response {
        val f = subtitleFile()
        if (f == null || !f.isFile) return notFound()
        val isHead = session.method == Method.HEAD
        val stream: InputStream = if (isHead) {
            java.io.ByteArrayInputStream(ByteArray(0))
        } else {
            FileInputStream(f)
        }
        val resp = newFixedLengthResponse(
            Response.Status.OK, "text/plain", stream, f.length()
        )
        resp.addHeader("Accept-Ranges", "bytes")
        return resp
    }

    /** Parses "bytes=a-b" / "bytes=a-" / "bytes=-n" against [size];
     * returns [start, endInclusive], or null when unsatisfiable. */
    private fun parseRange(header: String, size: Long): LongArray? {
        val h = header.trim()
        if (!h.startsWith("bytes=")) return null
        val spec = h.substring(6).split(",").first().trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val a = spec.substring(0, dash).trim()
        val b = spec.substring(dash + 1).trim()
        if (a.isEmpty()) {
            val suffix = b.toLongOrNull() ?: return null
            if (suffix <= 0) return null
            val start = (size - suffix).coerceAtLeast(0)
            return longArrayOf(start, size - 1)
        }
        val start = a.toLongOrNull() ?: return null
        if (start < 0 || start >= size) return null
        val end = if (b.isEmpty()) size - 1
            else (b.toLongOrNull() ?: return null).coerceAtMost(size - 1)
        if (end < start) return null
        return longArrayOf(start, end)
    }
}

/** S8/D4 log hygiene: cast proxy paths carry the session token
 * (/m/<token>/..., /s/<token>/...) and upstream URLs may carry
 * userinfo passwords. Neither may reach the exportable diag log. */
internal fun redactCastUri(uri: String): String {
    val path = uri.substringBefore('?')
    val segs = path.split('/')
    return if (segs.size >= 3 && (segs[1] == "m" || segs[1] == "s")) {
        "/" + segs[1] + "/***/" + segs.drop(3).joinToString("/")
    } else {
        redactUrlSecrets(path).take(120)
    }
}

internal fun redactUrlSecrets(text: String?): String =
    (text ?: "").replace(Regex("://[^/@\\s]+@"), "://***@").take(300)
