package com.haodaer.cinema.cast

import android.content.Context
import android.net.wifi.WifiManager
import com.haodaer.cinema.core.DiagLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.util.concurrent.TimeUnit

/**
 * DLNA renderer discovery (v0.16): hand-rolled SSDP — the casting
 * design deliberately avoids a full UPnP stack (jUPnP is CDDL-1.0,
 * which conflicts with the planned GPLv3 open-sourcing; Cling is
 * EOL). Casting needs only a subset of UPnP: M-SEARCH discovery,
 * the device description document, and three services' control
 * URLs. See research_notes/casting-dlna-20261112/report.md.
 *
 * Android specifics that make or break discovery:
 *  - a WifiManager.MulticastLock must be held while listening, or
 *    many chipsets silently drop the multicast responses (the #1
 *    cause of "no devices found");
 *  - one M-SEARCH round is not enough — TVs announce late after
 *    boot, so several rounds run over a ~10s window;
 *  - responses are deduplicated by UDN and each unique LOCATION is
 *    fetched once for its description.
 */
data class CastDevice(
    val name: String,
    val udn: String,
    /** Absolute control URLs from the device description. */
    val avTransportControl: String,
    val renderingControl: String?,
    val connectionManagerControl: String?,
    /** Filled lazily by CastControl.getSinkProtocols ("" = unknown). */
    var sinkProtocols: String = ""
)

object CastDiscovery {

    private const val SSDP_HOST = "239.255.255.250"
    private const val SSDP_PORT = 1900

    private val SEARCH_TARGETS = listOf(
        "urn:schemas-upnp-org:device:MediaRenderer:1",
        "urn:schemas-upnp-org:service:AVTransport:1",
        "ssdp:all"
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

    /**
     * Runs discovery rounds until [rounds] are done or [onFound]
     * reports enough. Returns every renderer found. Runs on IO;
     * the multicast lock is released before returning.
     */
    suspend fun discover(
        context: Context,
        rounds: Int = 3,
        onFound: (CastDevice) -> Unit = {}
    ): List<CastDevice> = withContext(Dispatchers.IO) {
        val wifi = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = wifi?.createMulticastLock("jibo-cast-ssdp")?.apply {
            setReferenceCounted(false)
            try { acquire() } catch (_: Exception) { }
        }
        val byUdn = LinkedHashMap<String, CastDevice>()
        val describedLocations = HashSet<String>()
        try {
            MulticastSocket().use { socket ->
                socket.soTimeout = 1100
                val group = InetAddress.getByName(SSDP_HOST)
                val local = CastNet.localIpv4()
                if (local != null) {
                    try { socket.networkInterface =
                        java.net.NetworkInterface.getByInetAddress(local) } catch (_: Exception) { }
                }
                for (round in 0 until rounds) {
                    for (st in SEARCH_TARGETS) {
                        val body = buildString {
                            append("M-SEARCH * HTTP/1.1\r\n")
                            append("HOST: $SSDP_HOST:$SSDP_PORT\r\n")
                            append("MAN: \"ssdp:discover\"\r\n")
                            append("MX: 2\r\n")
                            append("ST: $st\r\n")
                            append("\r\n")
                        }
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        try {
                            socket.send(
                                DatagramPacket(bytes, bytes.size, group, SSDP_PORT)
                            )
                        } catch (e: Exception) {
                            DiagLog.log("投屏", "SSDP 发送失败：${e.message}")
                        }
                    }
                    val deadline = System.currentTimeMillis() + 2400
                    val buf = ByteArray(4096)
                    while (System.currentTimeMillis() < deadline) {
                        val pkt = DatagramPacket(buf, buf.size)
                        try {
                            socket.receive(pkt)
                        } catch (_: Exception) {
                            break // soTimeout: this round's window is over
                        }
                        val text = String(
                            pkt.data, pkt.offset, pkt.length, Charsets.UTF_8
                        )
                        val location = headerValue(text, "LOCATION") ?: continue
                        if (!describedLocations.add(location)) continue
                        // S11: only fetch a description from the
                        // very host that answered SSDP, over plain
                        // http with no userinfo — a LOCATION
                        // pointing elsewhere is an SSRF lure at
                        // other LAN services.
                        val sender = pkt.address?.hostAddress ?: continue
                        if (!isSameHostHttp(location, sender)) continue
                        val device = describe(location, sender) ?: continue
                        if (byUdn.put(device.udn, device) == null) {
                            DiagLog.log("投屏", "发现设备：${device.name}（${device.udn.take(24)}…）")
                            onFound(device)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            DiagLog.log("投屏", "SSDP 发现异常：${e.message}")
        } finally {
            try { lock?.release() } catch (_: Exception) { }
        }
        byUdn.values.toList()
    }

    private fun headerValue(text: String, name: String): String? {
        for (line in text.split("\r\n", "\n")) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            if (line.substring(0, idx).trim().equals(name, ignoreCase = true)) {
                return line.substring(idx + 1).trim().ifBlank { null }
            }
        }
        return null
    }

    /** True when [url] is http(s), carries no userinfo, and its
     * host is exactly [expectedHost] (the SSDP sender). */
    private fun isSameHostHttp(url: String, expectedHost: String): Boolean {
        return try {
            val u = java.net.URL(url)
            (u.protocol == "http" || u.protocol == "https") &&
                u.userInfo.isNullOrEmpty() &&
                u.host.equals(expectedHost, ignoreCase = true) &&
                (u.port == -1 || u.port in 1..65535)
        } catch (_: Exception) { false }
    }

    /** Fetches and parses one device description; null when the
     * device is not a renderer or lacks AVTransport. The body is
     * size-capped: a description document is a few KB, anything
     * huge is not a TV. */
    private fun describe(location: String, senderHost: String): CastDevice? {
        val body = try {
            http.newCall(Request.Builder().url(location).build())
                .execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    val stream = resp.body?.byteStream() ?: return null
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = stream.read(chunk)
                        if (n < 0) break
                        total += n
                        if (total > 512 * 1024) return null
                        buf.write(chunk, 0, n)
                    }
                    String(buf.toByteArray(), Charsets.UTF_8)
                }
        } catch (_: Exception) {
            null
        } ?: return null
        return parseDescription(location, body, senderHost)
    }

    internal fun parseDescription(
        location: String, xml: String, senderHost: String? = null
    ): CastDevice? {
        var urlBase: String? = null
        var friendlyName: String? = null
        var udn: String? = null
        var deviceType: String? = null
        var inTargetDevice = false
        var sawDevice = false
        // serviceType -> controlURL (relative), for the target device
        val services = HashMap<String, String>()
        var curServiceType: String? = null
        var curControlUrl: String? = null
        var inService = false
        try {
            val parser = android.util.Xml.newPullParser().apply {
                setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                setInput(StringReader(xml))
            }
            var event = parser.eventType
            var text = ""
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        when (parser.name) {
                            "device" -> {
                                if (!sawDevice) {
                                    sawDevice = true
                                    inTargetDevice = true
                                }
                            }
                            "service" -> if (inTargetDevice) {
                                inService = true
                                curServiceType = null
                                curControlUrl = null
                            }
                        }
                        text = ""
                    }
                    XmlPullParser.TEXT -> text += parser.text ?: ""
                    XmlPullParser.END_TAG -> {
                        val v = text.trim()
                        when (parser.name) {
                            "URLBase" -> if (urlBase == null) urlBase = v
                            "deviceType" -> if (inTargetDevice) deviceType = v
                            "friendlyName" -> if (inTargetDevice && friendlyName == null) friendlyName = v
                            "UDN" -> if (inTargetDevice && udn == null) udn = v
                            "serviceType" -> if (inService) curServiceType = v
                            "controlURL" -> if (inService) curControlUrl = v
                            "service" -> {
                                if (inService && curServiceType != null && curControlUrl != null) {
                                    services[curServiceType!!] = curControlUrl!!
                                }
                                inService = false
                            }
                            "device" -> inTargetDevice = false
                        }
                    }
                }
                event = parser.next()
            }
        } catch (e: Exception) {
            DiagLog.log("投屏", "设备描述解析失败：${e.message}")
            return null
        }
        if (deviceType?.contains("MediaRenderer") != true) return null
        // S11: URLBase and every controlURL must stay on the
        // description's own host (== the SSDP sender when known).
        // A description that redirects SOAP control to another
        // LAN address is rejected, not followed.
        val locationHost = try {
            java.net.URL(location).host
        } catch (_: Exception) { null } ?: return null
        val expectedHost = senderHost ?: locationHost
        if (!locationHost.equals(expectedHost, ignoreCase = true)) return null
        val base = urlBase?.takeIf { isSameHostHttp(it, expectedHost) } ?: location
        fun resolve(rel: String?): String? {
            if (rel.isNullOrBlank()) return null
            val abs = try {
                java.net.URL(java.net.URL(base), rel).toString()
            } catch (_: Exception) {
                return null
            }
            return abs.takeIf { isSameHostHttp(it, expectedHost) }
        }
        val avt = resolve(
            services.entries.firstOrNull { it.key.contains("AVTransport") }?.value
        ) ?: return null
        return CastDevice(
            name = friendlyName?.ifBlank { null } ?: "电视",
            udn = udn ?: location,
            avTransportControl = avt,
            renderingControl = resolve(
                services.entries.firstOrNull { it.key.contains("RenderingControl") }?.value
            ),
            connectionManagerControl = resolve(
                services.entries.firstOrNull { it.key.contains("ConnectionManager") }?.value
            )
        )
    }
}
