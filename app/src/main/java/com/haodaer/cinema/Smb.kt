package com.haodaer.cinema
import com.haodaer.cinema.core.DiagLog

import android.net.Uri
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import java.io.Closeable
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext


/**
 * Bug-hunt F12 / TV F24 (parse side): a stored root may carry an
 * unencoded share/path (space, #, ?, %, CJK) from hand-typed or
 * backup-restored sources; Uri.parse would truncate at #/? and
 * mis-split segments. Encode each path segment, preserving
 * existing %XX escapes. Host/port/userinfo are left untouched.
 */
private fun encodePathSegment(seg: String, encodeQuestion: Boolean): String {
    val sb = StringBuilder(seg.length)
    var i = 0
    while (i < seg.length) {
        val c = seg[i]
        when {
            // Preserve an existing %XX escape verbatim.
            c == '%' && i + 2 < seg.length &&
                seg[i + 1].isDigitOrHex() && seg[i + 2].isDigitOrHex() -> {
                sb.append(seg, i, i + 3); i += 3
            }
            c == ' ' || c == '#' || c == '%' || c.code > 127 || c.code < 32 ||
                (encodeQuestion && c == '?') -> {
                sb.append(Uri.encode(c.toString())); i++
            }
            else -> { sb.append(c); i++ }
        }
    }
    return sb.toString()
}

private fun Char.isDigitOrHex(): Boolean =
    this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

internal fun normalizeSmbRoot(root: String): String {
    val t = root.trim()
    val schemeEnd = t.indexOf("://")
    if (schemeEnd < 0) return t
    val rest = t.substring(schemeEnd + 3)
    val slash = rest.indexOf('/')
    if (slash < 0) return t
    val authority = rest.substring(0, slash)
    val path = rest.substring(slash + 1)
    if (path.isEmpty()) return t
    val enc = path.split('/').joinToString("/") { encodePathSegment(it, true) }
    return t.substring(0, schemeEnd + 3) + authority + "/" + enc
}

/** Same idea for WebDAV URLs: encode spaces/CJK/# in the path so
 * OkHttp does not reject or truncate a hand-typed address. Query
 * strings (rare on a DAV root) are preserved verbatim. */
internal fun normalizeDavUrlForRequest(url: String): String {
    val t = url.trim()
    val schemeEnd = t.indexOf("://")
    if (schemeEnd < 0) return t
    val rest = t.substring(schemeEnd + 3)
    val slash = rest.indexOf('/')
    if (slash < 0) return t
    val authority = rest.substring(0, slash)
    var path = rest.substring(slash)
    var query = ""
    val q = path.indexOf('?')
    if (q >= 0) { query = path.substring(q); path = path.substring(0, q) }
    val enc = path.split('/').joinToString("/") { encodePathSegment(it, false) }
    return t.substring(0, schemeEnd + 3) + authority + enc + query
}

/** One authenticated SMB session bound to a single share. Close when done. */
class SmbSession(
    val client: SMBClient,
    val connection: Connection,
    val session: Session,
    val share: DiskShare
) : Closeable {
    override fun close() {
        try { share.close() } catch (_: Exception) {}
        try { session.close() } catch (_: Exception) {}
        try { connection.close() } catch (_: Exception) {}
        try { client.close() } catch (_: Exception) {}
    }
}

object SmbNet {
    /**
     * v0.14.5: 「连接成功」 is logged ONCE per (host, share) per
     * process. Browsing and poster prefetch reconnect constantly
     * (hundreds of successes in the field log), and with the 2MB
     * rolling cap they drowned every real event within minutes.
     * Failures are NOT deduped — every failure and stage failure
     * (TCP/AUTH/SHARE, NTSTATUS) still logs, every time.
     */
    private val loggedSuccessKeys =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun openShare(source: MediaSource, shareOverride: String? = null): SmbSession {
        val root = parseSmbRoot(normalizeSmbRoot(source.root)) ?: throw IOException("SMB 地址不完整")
        return openShareParams(root.host, root.port, shareOverride ?: root.share, source.user, source.pass)
    }

    /**
     * Staged connect: (a) TCP 445 reachability, (b) negotiate + authenticate,
     * (c) tree-connect to the share. Any failure is thrown as a
     * [SmbConnectException] carrying the stage and a Chinese diagnosis
     * (see SmbErrors), so the UI can say exactly which step failed — e.g.
     * when (b) passed but (c) reports STATUS_BAD_NETWORK_NAME, the user is
     * told the credentials are fine and only the share name is wrong.
     */
    /**
     * v0.14.6: one connect handshake per host at a time. Poster
     * prefetch, the network browser and playback used to run the
     * full staged connect (probe + negotiate + auth + tree connect)
     * concurrently against the same server; the handshakes starved
     * each other on smbj session credits and connects died with
     * InterruptedException — which the diagnosis then misreported
     * as AUTH failures (0.14.4 field log). Serializing HANDSHAKES
     * per host removes the contention at the source. Established
     * sessions and the whole read path (SmbBufferedReader) are
     * untouched — v0.13's lesson: never retune the read chain.
     */
    private val connectLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    fun openShareParams(host: String, port: Int, shareName: String, user: String, pass: String): SmbSession {
        val hostLock = connectLocks.computeIfAbsent(host) { Any() }
        return synchronized(hostLock) {
            openShareParamsLocked(host, port, shareName, user, pass)
        }
    }

    private fun openShareParamsLocked(host: String, port: Int, shareName: String, user: String, pass: String): SmbSession {
        // (a) TCP reachability probe (short timeout; the SMB timeouts below are longer).
        try {
            java.net.Socket().use { s ->
                s.connect(java.net.InetSocketAddress(host, port), 6000)
            }
        } catch (e: Exception) {
            // v0.14.3: stage + diagnosis only — never credentials.
            DiagLog.log("SMB", "连接失败 $host/$shareName 阶段=TCP ${SmbErrors.info(e, shareName, SmbStage.TCP)}")
            throw SmbConnectException(SmbStage.TCP, SmbErrors.info(e, shareName, SmbStage.TCP), e)
        }
        // v0.13.1 rollback: v0.13 pinned the dialect set (SMB 3.1.1
        // first), withSigningRequired(false) and a 1 MB buffer size
        // here; the whole v0.13 SMB batch is rolled back after it
        // broke playback on the user's device, so this is again the
        // plain v0.12.3 construction — smbj defaults negotiate.
        val config = SmbConfig.builder()
            .withTimeout(20, TimeUnit.SECONDS)
            .withSoTimeout(60, TimeUnit.SECONDS)
            .build()
        val client = SMBClient(config)
        fun fail(stage: SmbStage, e: Exception): SmbConnectException {
            try { client.close() } catch (_: Exception) {}
            // v0.14.3: stage + NTSTATUS-class diagnosis, no secrets.
            // v0.14.6: an interrupted / credit-starved connect is
            // CONTENTION, not a stage failure — file it under 争用 in
            // the log so it stops crying AUTH wolf.
            val info = SmbErrors.info(e, shareName, stage, userName = user)
            val stageLabel = if (SmbErrors.isContention(e)) "争用" else stage.toString()
            DiagLog.log("SMB", "连接失败 $host/$shareName 阶段=$stageLabel $info")
            return SmbConnectException(stage, info, e)
        }
        // (b) Protocol negotiation + session authentication.
        val connection = try {
            client.connect(host, port)
        } catch (e: Exception) {
            throw fail(SmbStage.AUTH, e)
        }
        val session = try {
            connection.authenticate(
                AuthenticationContext(user.ifEmpty { "GUEST" }, pass.toCharArray(), null)
            )
        } catch (e: Exception) {
            try { connection.close() } catch (_: Exception) {}
            throw fail(SmbStage.AUTH, e)
        }
        // (c) Tree connect to the requested share.
        val share = try {
            session.connectShare(shareName) as? DiskShare
                ?: throw IOException("无法打开共享 $shareName")
        } catch (e: Exception) {
            try { session.close() } catch (_: Exception) {}
            try { connection.close() } catch (_: Exception) {}
            throw fail(SmbStage.SHARE, e)
        }
        if (loggedSuccessKeys.add("$host/$shareName")) {
            DiagLog.log("SMB", "连接成功 $host/$shareName")
        }
        return SmbSession(client, connection, session, share)
    }

    /** Directory names directly under [winPath] ("" = share root), for the network browser. */
    fun listDirectories(host: String, share: String, user: String, pass: String, winPath: String): List<String> {
        openShareParams(host, 445, share, user, pass).use { ses ->
            return ses.share.list(winPath)
                .filter { (it.fileAttributes and 0x10L) != 0L }
                .map { it.fileName }
                .filter { it != "." && it != ".." }
                .sorted()
        }
    }
}

/** One-tap LAN discovery: find hosts on the phone's own subnet with SMB (445) open. */
object SmbDiscovery {
    /** "192.168.2." style prefix of the phone's WiFi/LAN IPv4, or null when not on a LAN. */
    fun localSubnetPrefix(): String? {
        try {
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return null
            var fallback: String? = null
            for (iface in ifaces.toList()) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is java.net.Inet4Address && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        val prefix = ip.substringBeforeLast('.') + "."
                        if (iface.name.startsWith("wlan") || iface.name.startsWith("ap")) return prefix
                        if (fallback == null) fallback = prefix
                    }
                }
            }
            return fallback
        } catch (_: Exception) {
            return null
        }
    }

    suspend fun scanHosts(prefix: String): List<String> = withContext(Dispatchers.IO) {
        val found = java.util.Collections.synchronizedList(mutableListOf<String>())
        val sem = Semaphore(48)
        coroutineScope {
            (1..254).map { i ->
                async {
                    sem.withPermit {
                        val ip = "$prefix$i"
                        if (isPortOpen(ip, 445)) found += ip
                    }
                }
            }.awaitAll()
        }
        found.sortedBy { it.substringAfterLast('.').toIntOrNull() ?: 0 }
    }

    private fun isPortOpen(ip: String, port: Int): Boolean =
        try {
            java.net.Socket().use { s -> s.connect(java.net.InetSocketAddress(ip, port), 400) }
            true
        } catch (_: Exception) {
            false
        }
}

/** One LAN service found by [DavDiscovery]: a ready-to-use base
 * URL plus a short human label for the pick list. */
data class DavCandidate(val url: String, val label: String)

/**
 * LAN discovery for WebDAV (v0.15.64, owner's request). The DAV
 * protocol has no discovery mechanism of its own, and mDNS
 * advertisement is spotty (many NAS units never broadcast
 * _webdav._tcp), so this mirrors [SmbDiscovery]'s proven sweep
 * instead: walk the phone's own /24, TCP-prefilter the common
 * WebDAV ports, then ask each open port for its identity with an
 * HTTP OPTIONS request — a real WebDAV service answers with a
 * `DAV` response header, which nothing else sends. The /dav path
 * is probed as well (Alist/OpenList-style servers mount DAV
 * there). Identification only: the permissive TLS trust below is
 * used solely to read that one header from self-signed home
 * servers during the probe; the actual source connection later
 * goes through the app's normal stack, unchanged.
 */
object DavDiscovery {
    // Common WebDAV ports, each with its primary scheme (the
    // probe also retries the other scheme on failure, so a port
    // whose scheme is ambiguous still gets identified):
    //   5005/5006 — Synology, UGREEN, ZSpace, fnOS (the CN-NAS pair)
    //   5000/5001 — QNAP WebDAV (dufs also defaults to 5000)
    //   8800/447  — TerraMaster TOS (official defaults)
    //   5244      — Alist / OpenList (DAV mounted at /dav)
    //   6086      — iStoreOS-class router firmware storage service
    //   8080/8081/8443 — generic alternates (rclone, SFTPGo…)
    //   3923      — copyparty
    //   80/443    — generic web (Apache/IIS/Nextcloud on standard ports)
    private val PORTS = listOf(
        5005, 5006, 5000, 5001, 8800, 447, 5244, 6086,
        8080, 8081, 8443, 3923, 80, 443
    )
    private val HTTPS_PORTS = setOf(5006, 5001, 447, 8443, 443)

    // v0.15.67: probe observability — the cleartext case hid for
    // three versions inside catch-all swallows (every http probe
    // died at the connection layer and the scan log looked clean).
    // From now on a scan records how many ports were TCP-open and
    // the first probe exception it saw.
    private val probeOpenCount = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    private var probeFirstError: String? = null

    private fun noteProbeError(e: Exception) {
        if (probeFirstError == null) {
            probeFirstError = "${e.javaClass.simpleName}: ${e.message?.take(90) ?: ""}"
        }
    }

    // TV F19 (Smb side): opening the add-WebDAV dialog used to
    // re-sweep the whole /24 every time, uncancellable. Results
    // are cached briefly and concurrent scans single-flight;
    // cancellation is checked between probes.
    private val scanMutex = kotlinx.coroutines.sync.Mutex()
    @Volatile private var cachedScan: Triple<String, Long, List<DavCandidate>>? = null
    private const val SCAN_CACHE_MS = 120_000L

    suspend fun scan(prefix: String): List<DavCandidate> {
        cachedScan?.let { (p, at, r) ->
            if (p == prefix && System.currentTimeMillis() - at < SCAN_CACHE_MS) return r
        }
        return scanMutex.withLock {
            cachedScan?.let { (p, at, r) ->
                if (p == prefix && System.currentTimeMillis() - at < SCAN_CACHE_MS) return r
            }
            val out = scanUncached(prefix)
            cachedScan = Triple(prefix, System.currentTimeMillis(), out)
            out
        }
    }

    private suspend fun scanUncached(prefix: String): List<DavCandidate> = withContext(Dispatchers.IO) {
        // v0.15.66: the scan is fully logged — v0.15.64/65 shipped
        // it silent, which left the first field verdict (user's
        // router on :6086 not found) undiagnosable from the log.
        DiagLog.log("WebDAV", "发现扫描开始：网段 ${prefix}0/24，${PORTS.size} 个端口")
        probeOpenCount.set(0)
        probeFirstError = null
        val found = java.util.Collections.synchronizedList(mutableListOf<DavCandidate>())
        val sem = Semaphore(64)
        coroutineScope {
            (1..254).map { i ->
                async {
                    sem.withPermit {
                        val ip = "$prefix$i"
                        for (port in PORTS) {
                            if (!currentCoroutineContext().isActive) return@withPermit
                            if (!tcpOpen(ip, port)) continue
                            probeOpenCount.incrementAndGet()
                            val hit = probeDav(ip, port)
                            if (hit != null) {
                                found += hit
                                DiagLog.log("WebDAV", "发现命中：${hit.url}")
                                break // one WebDAV endpoint per host is enough
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        val out = found.sortedBy { it.url }
        DiagLog.log(
            "WebDAV",
            "发现扫描结束：命中 ${out.size} 个（开放端口 ${probeOpenCount.get()} 个" +
                (probeFirstError?.let { "，探测异常样本：$it" } ?: "") + "）"
        )
        out
    }

    private fun tcpOpen(ip: String, port: Int): Boolean =
        try {
            java.net.Socket().use { s -> s.connect(java.net.InetSocketAddress(ip, port), 250) }
            true
        } catch (_: Exception) {
            false
        }

    /** Probe of one open port; returns the candidate when the
     * service identifies as WebDAV. Runs on OkHttp (v0.15.69):
     * HttpURLConnection's method whitelist rejects PROPFIND
     * outright (ProtocolException), so the v0.15.66 PROPFIND
     * fallback never actually executed — every call died in the
     * catch. Identity rules, in order: OPTIONS with a DAV header
     * (or MS-Author-Via: DAV); PROPFIND answered 207, or with a
     * DAV header, or 401 WITH a WWW-Authenticate challenge — a
     * PROPFIND 401 is DAV-specific evidence (non-DAV servers
     * answer 405/404 to the method). Paths: /, /dav, /webdav.
     * Both schemes per port. Every open port's outcome is logged
     * (open ports are rare, so the volume stays tiny). */
    private fun probeDav(ip: String, port: Int): DavCandidate? {
        val primary = if (port in HTTPS_PORTS) "https" else "http"
        val schemes = listOf(primary, if (primary == "https") "http" else "https")
        val paths = listOf("/", "/dav", "/webdav")
        val shape = StringBuilder()
        for (scheme in schemes) {
            for (path in paths) {
                val base = "$scheme://$ip:$port"
                val url = "$base$path"
                // OPTIONS pass.
                try {
                    val req = okhttp3.Request.Builder().url(url)
                        .method("OPTIONS", null)
                        .header("User-Agent", "JiboDiscovery/1.0")
                        .build()
                    probeClient.newCall(req).execute().use { resp ->
                        val dav = resp.header("DAV")
                            ?: resp.header("MS-Author-Via")?.takeIf { it.contains("DAV") }
                        shape.append("OPT $scheme$path=${resp.code}${if (dav != null) "+DAV" else ""} ")
                        if (dav != null) {
                            DiagLog.log("WebDAV", "探测 $ip:$port → 命中 $base${pathSuffix(path)}（OPTIONS）")
                            return candidate(base, path, ip, port, scheme)
                        }
                    }
                } catch (e: Exception) {
                    noteProbeError(e)
                    shape.append("OPT $scheme$path=${e.javaClass.simpleName} ")
                }
                // PROPFIND pass.
                try {
                    val body = "".toRequestBody("text/xml".toMediaType())
                    val req = okhttp3.Request.Builder().url(url)
                        .method("PROPFIND", body)
                        .header("User-Agent", "JiboDiscovery/1.0")
                        .header("Depth", "0")
                        .build()
                    probeClient.newCall(req).execute().use { resp ->
                        val dav = resp.header("DAV")
                        val auth = resp.header("WWW-Authenticate")
                        shape.append("PF $scheme$path=${resp.code}${if (dav != null) "+DAV" else ""}${if (auth != null) "+AUTH" else ""} ")
                        if (resp.code == 207 || dav != null || (resp.code == 401 && auth != null)) {
                            DiagLog.log("WebDAV", "探测 $ip:$port → 命中 $base${pathSuffix(path)}（PROPFIND ${resp.code}）")
                            return candidate(base, path, ip, port, scheme)
                        }
                    }
                } catch (e: Exception) {
                    noteProbeError(e)
                    shape.append("PF $scheme$path=${e.javaClass.simpleName} ")
                }
            }
        }
        DiagLog.log("WebDAV", "探测 $ip:$port → 未命中（$shape）")
        return null
    }

    /**
     * Bug-hunt F13: the probe trusts any cert, the real connection
     * does not. An https hit whose cert fails strict validation is
     * labelled self-signed so the user is not promised a source
     * that then refuses to connect.
     */
    private fun candidate(base: String, path: String, ip: String, port: Int, scheme: String): DavCandidate {
        var label = "$ip:$port" + pathLabel(path)
        if (scheme == "https" && !strictTlsOk(base)) {
            label += "（自签证书，添加后可能连不上；可改用 http 或给 NAS 换正式证书）"
            DiagLog.log("WebDAV", "探测 $ip:$port 为自签证书，正式连接可能被证书校验拒绝")
        }
        return DavCandidate(base + pathSuffix(path), label)
    }

    private fun strictTlsOk(base: String): Boolean = try {
        val req = okhttp3.Request.Builder().url(base)
            .method("OPTIONS", null).build()
        strictClient.newCall(req).execute().use { true }
    } catch (_: Exception) { false }

    private val strictClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(900, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(900, java.util.concurrent.TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .build()
    }

    private fun pathSuffix(path: String): String = if (path == "/") "" else path

    private fun pathLabel(path: String): String = if (path == "/") "" else "（$path）"

    /** Probe-only OkHttp client. HTTPS probes use a permissive
     * trust (identification only, nothing is stored from these
     * connections): home NAS WebDAV is usually a self-signed cert. */
    private val probeClient: okhttp3.OkHttpClient by lazy {
        val tm = object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(c: Array<java.security.cert.X509Certificate>, a: String) {}
            override fun checkServerTrusted(c: Array<java.security.cert.X509Certificate>, a: String) {}
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
        }
        val ctx = javax.net.ssl.SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<javax.net.ssl.TrustManager>(tm), java.security.SecureRandom())
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(900, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(900, java.util.concurrent.TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .sslSocketFactory(ctx.socketFactory, tm)
            .hostnameVerifier { _, _ -> true }
            .build()
    }

}

/**
 * Block-caching random-access reader over one open SMB file (v0.7
 * sizing, restored in v0.13.1).
 *
 * Media3 extractors probe containers with many small random reads; issuing
 * one SMB round-trip per read is what used to stall playback before it even
 * started. This reader serves reads from cached blocks kept in a small LRU;
 * on a miss it sequentially prefetches ahead, so sequential playback is
 * almost all cache hits and a seek costs one refill burst.
 *
 * Sizing (the v0.12.3 values, device-verified): 256 KB blocks, an LRU
 * of 24 blocks (~6 MB ceiling per reader), and a demanded miss
 * prefetches the next 8 blocks — a ~2 MB forward window. v0.13 tried
 * 1 MB blocks / 16-block LRU / 12-block prefetch (~13 MB window) plus
 * reconnect self-healing in fetchBlock; that batch broke SMB playback
 * on the user's device (open stalls at a ~3 KB/s trickle, extractor
 * starved), so v0.13.1 rolls the reader back to exactly this form:
 * a fetch failure propagates straight to the caller (the player's
 * Chinese diagnosis / 20 s watchdog handles it from there). Prefetch
 * of FUTURE blocks stays best-effort: a prefetch failure never fails
 * the demanded read.
 *
 * Not thread-safe by itself — each caller owns its reader and synchronizes
 * externally (ExoPlayer's loader thread, or @Synchronized readAt here for
 * the MediaDataSource used by cover frame-grabbing).
 */
class SmbBufferedReader(
    private var file: com.hierynomus.smbj.share.File,
    val size: Long
) {
    private val blockSize = 256 * 1024
    private val maxBlocks = 24
    private val prefetchBlocks = 8

    private val cache = object : LinkedHashMap<Long, ByteArray>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean =
            size > maxBlocks
    }

    /** Returns bytes copied into [buffer], or -1 when [position] is at/past EOF. */
    @Synchronized
    fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position < 0) throw IOException("负偏移读取")
        if (position >= size) return -1
        var done = 0
        try {
            while (done < length) {
                val pos = position + done
                if (pos >= size) break
                val idx = pos / blockSize
                val block = loadBlock(idx, prefetch = done == 0) ?: break
                val inBlock = (pos - idx * blockSize).toInt()
                val avail = block.size - inBlock
                if (avail <= 0) break
                val n = minOf(avail, length - done)
                System.arraycopy(block, inBlock, buffer, offset + done, n)
                done += n
            }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            // smbj throws unchecked SMBRuntimeException in several paths; the
            // player can only handle IOException, anything else used to vanish
            // into a silent endless-buffering stall.
            throw IOException(e)
        }
        return if (done == 0) -1 else done
    }

    private fun loadBlock(idx: Long, prefetch: Boolean): ByteArray? {
        cache[idx]?.let { return it }
        val first = fetchBlock(idx) ?: return null
        if (prefetch) {
            for (i in 1..prefetchBlocks) {
                val next = idx + i
                if (next * blockSize >= size) break
                if (cache.containsKey(next)) continue
                // Best-effort only: a future block that cannot be fetched
                // must not fail the read that demanded THIS block — it
                // will be retried as the demanded block when playback
                // reaches it.
                try {
                    fetchBlock(next) ?: break
                } catch (_: Exception) {
                    break
                }
            }
        }
        return first
    }

    private fun fetchBlock(idx: Long): ByteArray? {
        val start = idx * blockSize
        if (start >= size) return null
        val want = minOf(blockSize.toLong(), size - start).toInt()
        val data = ByteArray(want)
        var off = 0
        while (off < want) {
            val n = file.read(data, start + off, off, want - off)
            if (n <= 0) break
            off += n
        }
        if (off == 0) return null
        val block = if (off == want) data else data.copyOf(off)
        // Bug-hunt F16 / TV F10: a short block (transient NAS
        // hiccup, still-growing file) must not be cached as if
        // complete — later reads in its tail would hit avail<=0
        // and report EOF forever. Serve it once, refetch next time.
        // The true final block (start+off == size) is complete.
        if (off == want || start + off >= size) cache[idx] = block
        return block
    }
}

/** Media3 DataSource that streams a file from an SMB share via [SmbBufferedReader]. */
class SmbDataSource(
    private val source: MediaSource,
    private val factory: SmbDataSourceFactory? = null
) : BaseDataSource(false) {

    private var session: SmbSession? = null
    private var ownSession = false
    private var shareName: String? = null
    private var file: com.hierynomus.smbj.share.File? = null
    private var reader: SmbBufferedReader? = null
    private var uri: Uri? = null
    private var fileSize = 0L
    private var position = 0L
    private var remaining = 0L

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        try {
            val parsed = parseSmbItemUri(dataSpec.uri.toString())
                ?: throw IOException("SMB 地址解析失败")
            val (_, share, path) = parsed
            shareName = share
            val ses = if (factory != null) factory.acquire(share)
                      else SmbNet.openShare(source, share)
            session = ses
            ownSession = factory == null
            val wp = path.replace('/', '\\')
            fileSize = ses.share.getFileInformation(wp).standardInformation.endOfFile
            val f = openSmbFile(ses, wp)
            file = f
            // v0.13.1 rollback: v0.13 wired a reopen callback here so
            // the reader could heal a dead transport mid-playback; the
            // whole self-healing batch is disabled again — a dead
            // transport surfaces as a read error, as in v0.12.3.
            reader = SmbBufferedReader(f, fileSize)
            uri = dataSpec.uri
            position = dataSpec.position
            remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length
                        else fileSize - position
            if (remaining < 0) remaining = 0
            transferStarted(dataSpec)
            return remaining
        } catch (e: IOException) {
            closeQuietly()
            throw e
        } catch (e: Exception) {
            closeQuietly()
            throw IOException(e)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0L) return C.RESULT_END_OF_INPUT
        val r = reader ?: throw IOException("SMB 文件未打开")
        val want = minOf(length.toLong(), remaining).toInt()
        val n = r.readAt(position, buffer, offset, want)
        if (n <= 0) return C.RESULT_END_OF_INPUT
        position += n
        remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        closeQuietly()
        transferEnded()
    }

    /** Close the file handle; release the session ref (shared) or close it (owned). Idempotent. */
    private fun closeQuietly() {
        try { file?.close() } catch (_: Exception) {}
        file = null
        reader = null
        val ses = session
        session = null
        if (ses != null) {
            if (ownSession) {
                try { ses.close() } catch (_: Exception) {}
            } else {
                shareName?.let { factory?.release(it) }
            }
        }
        shareName = null
        uri = null
    }
}

/** Open [winPath] on [ses]'s share for sequential/random reading. */
internal fun openSmbFile(
    ses: SmbSession, winPath: String
): com.hierynomus.smbj.share.File = ses.share.openFile(
    winPath,
    EnumSet.of(AccessMask.GENERIC_READ),
    null,
    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
    SMB2CreateDisposition.FILE_OPEN,
    EnumSet.noneOf(SMB2CreateOptions::class.java)
)

/**
 * Creates SMB DataSources that share ONE authenticated session per share
 * (v0.7). ExoPlayer opens/closes DataSources repeatedly (probing, seeking,
 * track switches); doing the full staged connect (TCP probe + negotiate +
 * auth + tree connect) on every open was a major part of the playback stall.
 * The session is reference-counted and closed when the last DataSource
 * using it closes.
 */
class SmbDataSourceFactory(private val source: MediaSource) : DataSource.Factory {

    private class Shared {
        val future = java.util.concurrent.CompletableFuture<SmbSession>()
        var refs = 0
        var connecting = false
    }

    private val lock = Any()
    private val shared = HashMap<String, Shared>()

    internal fun acquire(shareName: String): SmbSession {
        val (sh, creator) = synchronized(lock) {
            val e = shared.getOrPut(shareName) { Shared() }
            e.refs++
            val c = !e.connecting && !e.future.isDone
            if (c) e.connecting = true
            e to c
        }
        if (creator) {
            // Bug-hunt F16 / TV F10: the staged SMB handshake runs
            // OUTSIDE the lock — it can take tens of seconds and
            // used to block every release/acquire behind it.
            try {
                sh.future.complete(SmbNet.openShare(source, shareName))
            } catch (e: Exception) {
                synchronized(lock) {
                    if (shared[shareName] === sh) shared.remove(shareName)
                }
                sh.future.completeExceptionally(e)
            }
        }
        return try {
            sh.future.get()
        } catch (e: Exception) {
            // Failed connect: drop this caller's ref so a later
            // acquire retries cleanly instead of joining a corpse.
            synchronized(lock) {
                sh.refs--
                if (sh.refs <= 0 && shared[shareName] === sh) shared.remove(shareName)
            }
            val cause = (e as? java.util.concurrent.ExecutionException)?.cause ?: e
            throw if (cause is IOException) cause else IOException(cause)
        }
    }

    internal fun release(shareName: String) {
        var toClose: SmbSession? = null
        synchronized(lock) {
            val sh = shared[shareName] ?: return
            sh.refs--
            if (sh.refs <= 0) {
                shared.remove(shareName)
                if (sh.future.isDone && !sh.future.isCompletedExceptionally) {
                    toClose = try { sh.future.get() } catch (_: Exception) { null }
                }
            }
        }
        // Close outside the lock: session teardown talks to the NAS.
        try { toClose?.close() } catch (_: Exception) {}
    }

    override fun createDataSource(): DataSource = SmbDataSource(source, this)
}
