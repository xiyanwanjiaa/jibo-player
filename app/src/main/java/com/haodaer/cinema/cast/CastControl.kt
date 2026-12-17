package com.haodaer.cinema.cast

import com.haodaer.cinema.core.DiagLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

/** The phone's LAN IPv4 (for the URLs the TV must call back). */
object CastNet {
    fun localIpv4(): java.net.InetAddress? {
        var fallback: java.net.InetAddress? = null
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && a.isSiteLocalAddress) {
                        if (iface.name.startsWith("wlan") ||
                            iface.name.startsWith("ap") ||
                            iface.name.startsWith("eth")
                        ) return a
                        if (fallback == null) fallback = a
                    }
                }
            }
        } catch (_: Exception) {
        }
        return fallback
    }
}

/**
 * The hand-rolled UPnP SOAP client for casting: AVTransport
 * transport control, RenderingControl volume, ConnectionManager
 * capability reads. No eventing (GENA) — renderer state is polled
 * via GetPositionInfo/GetTransportInfo, which doubles as the
 * link-liveness probe (see the casting research report §3.3).
 */
object CastControl {

    private const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"
    private const val RC = "urn:schemas-upnp-org:service:RenderingControl:1"
    private const val CM = "urn:schemas-upnp-org:service:ConnectionManager:1"

    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val xmlMedia = "text/xml; charset=\"utf-8\"".toMediaType()

    /** One SOAP action; returns the response body, or null on any
     * failure (faults included — the fault string is logged). */
    suspend fun action(
        controlUrl: String,
        serviceUrn: String,
        action: String,
        args: List<Pair<String, String>> = emptyList()
    ): String? = withContext(Dispatchers.IO) {
        val inner = buildString {
            for ((k, v) in args) {
                append('<').append(k).append('>')
                append(escapeXml(v))
                append("</").append(k).append('>')
            }
        }
        val envelope = """<?xml version="1.0" encoding="utf-8"?>""" +
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" """ +
            """s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""" +
            """<s:Body><u:$action xmlns:u="$serviceUrn">$inner</u:$action></s:Body></s:Envelope>"""
        // S11 (defense in depth; discovery already pins control
        // URLs to the SSDP sender): SOAP only ever goes to an
        // http(s) URL without userinfo, and an IP-literal host
        // must be private/loopback/link-local — never a public
        // or arbitrary internal address a description invented.
        if (!isAllowedControlUrl(controlUrl)) {
            DiagLog.log("投屏", "SOAP $action 目标地址不合规，已拒绝")
            return@withContext null
        }
        try {
            val req = Request.Builder()
                .url(controlUrl)
                .header("SOAPACTION", "\"$serviceUrn#$action\"")
                .header("Content-Type", "text/xml; charset=\"utf-8\"")
                .post(envelope.toRequestBody(xmlMedia))
                .build()
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string()
                if (!resp.isSuccessful) {
                    val fault = body?.let { tagText(it, "faultstring") } ?: "HTTP ${resp.code}"
                    DiagLog.log("投屏", "SOAP $action 失败：${redactUrlSecrets(fault)}")
                    return@withContext null
                }
                body
            }
        } catch (e: Exception) {
            DiagLog.log("投屏", "SOAP $action 异常：${redactUrlSecrets(e.message)}")
            null
        }
    }

    // ---------------- AVTransport ----------------

    suspend fun setUri(device: CastDevice, uri: String, didl: String): Boolean =
        action(
            device.avTransportControl, AVT, "SetAVTransportURI",
            listOf(
                "InstanceID" to "0",
                "CurrentURI" to uri,
                "CurrentURIMetaData" to didl
            )
        ) != null

    suspend fun play(device: CastDevice): Boolean =
        action(device.avTransportControl, AVT, "Play",
            listOf("InstanceID" to "0", "Speed" to "1")) != null

    suspend fun pause(device: CastDevice): Boolean =
        action(device.avTransportControl, AVT, "Pause",
            listOf("InstanceID" to "0")) != null

    suspend fun stop(device: CastDevice): Boolean =
        action(device.avTransportControl, AVT, "Stop",
            listOf("InstanceID" to "0")) != null

    suspend fun seekRelTime(device: CastDevice, positionMs: Long): Boolean =
        action(
            device.avTransportControl, AVT, "Seek",
            listOf(
                "InstanceID" to "0",
                "Unit" to "REL_TIME",
                "Target" to formatHms(positionMs)
            )
        ) != null

    /** (positionMs, durationMs) from GetPositionInfo; either may be
     * null when the renderer reports NOT_IMPLEMENTED. */
    suspend fun positionInfo(device: CastDevice): Pair<Long?, Long?> {
        val body = action(device.avTransportControl, AVT, "GetPositionInfo",
            listOf("InstanceID" to "0")) ?: return null to null
        return parseHms(tagText(body, "RelTime")) to parseHms(tagText(body, "TrackDuration"))
    }

    suspend fun transportState(device: CastDevice): String? {
        val body = action(device.avTransportControl, AVT, "GetTransportInfo",
            listOf("InstanceID" to "0")) ?: return null
        return tagText(body, "CurrentTransportState")
    }

    // ---------------- RenderingControl ----------------

    suspend fun getVolume(device: CastDevice): Int? {
        val url = device.renderingControl ?: return null
        val body = action(url, RC, "GetVolume",
            listOf("InstanceID" to "0", "Channel" to "Master")) ?: return null
        return tagText(body, "CurrentVolume")?.toIntOrNull()
    }

    suspend fun setVolume(device: CastDevice, volume: Int): Boolean {
        val url = device.renderingControl ?: return false
        return action(url, RC, "SetVolume",
            listOf(
                "InstanceID" to "0", "Channel" to "Master",
                "DesiredVolume" to volume.coerceIn(0, 100).toString()
            )) != null
    }

    // ---------------- ConnectionManager ----------------

    /** The renderer's Sink protocol list (verbatim, for capability
     * checks and for picking the DIDL protocolInfo). */
    suspend fun sinkProtocols(device: CastDevice): String {
        val url = device.connectionManagerControl ?: return ""
        val body = action(url, CM, "GetProtocolInfo") ?: return ""
        return tagText(body, "Sink") ?: ""
    }

    // ---------------- DIDL-Lite ----------------

    /** Container MIME by file extension — the value TVs match
     * against their sink list. */
    fun mimeForName(name: String): String = when (
        name.substringAfterLast('.', "").lowercase()
    ) {
        "mkv" -> "video/x-matroska"
        "mp4", "m4v" -> "video/mp4"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "ts" -> "video/MP2T"
        "m2ts", "mts" -> "video/MP2T"
        "webm" -> "video/webm"
        "flv" -> "video/x-flv"
        "wmv" -> "video/x-ms-wmv"
        "mpg", "mpeg" -> "video/mpeg"
        "rmvb" -> "application/vnd.rn-realmedia-vbr"
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "m4a" -> "audio/mp4"
        "wav" -> "audio/x-wav"
        else -> "video/*"
    }

    /**
     * Picks the protocolInfo to declare in DIDL: prefer a verbatim
     * sink entry the TV itself advertised for this container (or a
     * wildcard sink), else the plain http-get form for our MIME.
     * DLNA.ORG_PN is never invented (a wrong profile name makes
     * TVs refuse the stream outright).
     */
    fun protocolInfoFor(sinks: String, fileName: String): String {
        val mime = mimeForName(fileName)
        if (sinks.isNotBlank()) {
            val entries = sinks.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            val variants = listOf(mime, "video/x-mkv", "video/x-matroska")
                .distinct()
            for (e in entries) {
                val parts = e.split(":")
                if (parts.size >= 3 && parts[0] == "http-get" &&
                    (parts[2] in variants || parts[2] == mime)
                ) return e
            }
            for (e in entries) {
                if (e.startsWith("http-get:*:*:*")) return "http-get:*:$mime:*"
            }
        }
        return "http-get:*:$mime:*"
    }

    /**
     * Builds the DIDL-Lite metadata for SetAVTransportURI. When a
     * subtitle URL is present, the vendor extension fields ride
     * along (Samsung sec:CaptionInfoEx, Gerbera-style
     * pv:subtitleFileUri): DLNA has no standard external-subtitle
     * channel, so these land where they land and are harmless
     * elsewhere — the pre-cast remux route is the brand-proof fix
     * and is a later phase.
     */
    fun buildDidl(
        title: String,
        resUrl: String,
        protocolInfo: String,
        subtitleUrl: String?
    ): String {
        val subFields = if (subtitleUrl != null) {
            """<sec:CaptionInfoEx sec:type="srt">${escapeXml(subtitleUrl)}</sec:CaptionInfoEx>""" +
                """<pv:subtitleFileUri>${escapeXml(subtitleUrl)}</pv:subtitleFileUri>"""
        } else ""
        return """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" """ +
            """xmlns:dc="http://purl.org/dc/elements/1.1/" """ +
            """xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" """ +
            """xmlns:sec="http://www.sec.co.kr/" """ +
            """xmlns:pv="http://www.pv.com/pvns/">""" +
            """<item id="0" parentID="-1" restricted="1">""" +
            """<dc:title>${escapeXml(title)}</dc:title>""" +
            """<upnp:class>object.item.videoItem</upnp:class>""" +
            """<res protocolInfo="${escapeXml(protocolInfo)}">${escapeXml(resUrl)}</res>""" +
            subFields +
            """</item></DIDL-Lite>"""
    }

    // ---------------- small helpers ----------------

    fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    /** Extracts a tag's text from a SOAP body (namespace-tolerant). */
    fun tagText(xml: String, tag: String): String? {
        val re = Regex(
            "<(?:[A-Za-z0-9_]+:)?" + Regex.escape(tag) + ">([^<]*)</(?:[A-Za-z0-9_]+:)?" +
                Regex.escape(tag) + ">"
        )
        val raw = re.find(xml)?.groupValues?.get(1)?.trim() ?: return null
        return raw
            .replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&apos;", "'")
            .replace("&amp;", "&")
            .ifBlank { null }
    }

    /** "1:02:03" (+ optional fraction) — the UPnP time format. */
    fun formatHms(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return String.format("%d:%02d:%02d", h, m, s)
    }

    fun parseHms(text: String?): Long? {
        if (text.isNullOrBlank()) return null
        val t = text.trim()
        if (t.equals("NOT_IMPLEMENTED", ignoreCase = true)) return null
        val parts = t.split(":")
        if (parts.size != 3) return null
        val h = parts[0].toLongOrNull() ?: return null
        val m = parts[1].toLongOrNull() ?: return null
        val secParts = parts[2].split(".")
        val s = secParts[0].toLongOrNull() ?: return null
        var fracMs = 0L
        if (secParts.size > 1) {
            val frac = (secParts[1] + "000").take(3)
            fracMs = frac.toLongOrNull() ?: 0L
        }
        return ((h * 60 + m) * 60 + s) * 1000 + fracMs
    }
}

/** Control-URL scope check (S11): http(s), no userinfo, and an
 * IPv4-literal host must be site-local / loopback / link-local.
 * Hostnames are allowed (LAN mDNS names resolve locally; the
 * discovery layer already pinned them to the SSDP sender). */
internal fun isAllowedControlUrl(url: String): Boolean {
    val u = try { java.net.URL(url) } catch (_: Exception) { return false }
    if (u.protocol != "http" && u.protocol != "https") return false
    if (!u.userInfo.isNullOrEmpty()) return false
    val host = u.host ?: return false
    if (host.isEmpty()) return false
    val parts = host.split('.')
    if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
        val a = parts[0].toInt(); val b = parts[1].toInt()
        return a == 10 || a == 127 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254)
    }
    return true
}
