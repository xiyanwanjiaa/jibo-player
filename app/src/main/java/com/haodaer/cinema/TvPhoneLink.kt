package com.haodaer.cinema

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.haodaer.cinema.core.Prefs
import fi.iki.elonen.NanoHTTPD
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TV 专属（2026-12-16 用户定，独立产品线不回同步手机版）：
 * 手机联动填 Key。TV 起一次性局域网页面（随机端口＋随机令牌
 * 路径），手机扫码打开填 TMDB Key / ASSRT Token（顺带
 * OpenSubtitles Key），提交即保存并关服务；离开本卡也关。
 * 只在 isTv 时露出入口，手机版恒不显示、行为零变化。
 * 二维码生成在 :tv 模块（ZXing 只进 TV 包），此处反射取图，
 * 取不到就只显示地址文字。
 */
/** 一次性表单字段：name 提交键、label 手机页标签、password 密码框。 */
private data class TvLinkField(val name: String, val label: String, val password: Boolean = false)

private class TvPhoneLinkServer(
    private val token: String,
    private val title: String,
    private val hint: String,
    private val fields: List<TvLinkField>,
    // Returns an error message to show on the phone WITHOUT closing
    // the session, or null when the submission was accepted.
    private val onSaved: (Map<String, String>) -> String?
) : NanoHTTPD(0) {
    private val claimed = AtomicBoolean(false)
    @Volatile var done = false
    private val deadlineMs = System.currentTimeMillis() + SESSION_TTL_MS
    val expired: Boolean get() = System.currentTimeMillis() > deadlineMs

    private fun page(status: Response.Status, body: String): Response {
        val r = newFixedLengthResponse(status, "text/html; charset=utf-8", body)
        r.addHeader("Cache-Control", "no-store")
        r.addHeader("Pragma", "no-cache")
        return r
    }

    override fun serve(session: IHTTPSession): Response {
        // Exact token segment only (no prefix match), session expires.
        val path = session.uri.trimEnd('/')
        if (done || expired || path != "/$token") {
            return page(
                Response.Status.NOT_FOUND,
                "<meta name=viewport content='width=device-width,initial-scale=1'>" +
                    "<body style='font-family:sans-serif;padding:24px'>" +
                    "<h2>这个页面已过期</h2><p>回到电视上重新打开扫码页再扫一次。</p></body>"
            )
        }
        if (session.method == Method.POST) {
            // One submission at a time; a concurrent double-tap loses.
            if (!claimed.compareAndSet(false, true)) {
                return page(
                    Response.Status.CONFLICT,
                    "<meta name=viewport content='width=device-width,initial-scale=1'>" +
                        "<body style='font-family:sans-serif;padding:24px'>" +
                        "<h2>正在保存…</h2><p>不要重复提交。</p></body>"
                )
            }
            val files = HashMap<String, String>()
            try {
                session.parseBody(files)
            } catch (_: Exception) {
                claimed.set(false)
                return page(
                    Response.Status.BAD_REQUEST,
                    formHtml("提交没读完整，请重新点保存。")
                )
            }
            val form = fields.associate { it.name to (session.parms[it.name] ?: "") }
            val error = try {
                onSaved(form)
            } catch (_: Exception) {
                "保存失败，请重试。"
            }
            if (error != null) {
                // Validation failure: session stays alive for a fix-up.
                claimed.set(false)
                return page(Response.Status.BAD_REQUEST, formHtml(error))
            }
            done = true
            Thread { try { stop() } catch (_: Exception) {} }.start()
            return page(
                Response.Status.OK,
                "<meta name=viewport content='width=device-width,initial-scale=1'>" +
                    "<body style='font-family:sans-serif;padding:24px'>" +
                    "<h2>已保存到电视</h2><p>可以关掉这个页面了。</p></body>"
            )
        }
        return page(Response.Status.OK, formHtml(null))
    }

    private fun formHtml(error: String?): String {
        val inputs = fields.joinToString("") { f ->
            val type = if (f.password) "password" else "text"
            "<p>${f.label}<br><input name=${f.name} type=$type " +
                "style='width:100%;padding:10px' autocomplete=off " +
                "autocapitalize=off autocorrect=off spellcheck=false></p>"
        }
        val err = if (error.isNullOrBlank()) ""
            else "<p style='color:#c62828'><b>$error</b></p>"
        return "<meta name=viewport content='width=device-width,initial-scale=1'>" +
            "<body style='font-family:sans-serif;padding:20px;max-width:560px;margin:auto'>" +
            "<h2>$title</h2><p>$hint</p>$err<form method=post>$inputs" +
            "<p><button style='width:100%;padding:14px;font-size:17px'>保存到电视</button></p>" +
            "</form></body>"
    }

    companion object {
        const val SESSION_TTL_MS = 3 * 60 * 1000L
    }
}

private fun tvLanIps(): List<String> = try {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && !it.isVirtual }
        .sortedByDescending { it.name.startsWith("eth") }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>()
        .filter { it.isSiteLocalAddress }
        .mapNotNull { it.hostAddress }
        .distinct()
} catch (_: Exception) { emptyList() }

private fun tvLanIp(): String? = tvLanIps().firstOrNull()

/** Longer source id for scan-created sources (bug-hunt F23: the
 * shared 8-hex newId is 32-bit; Sources.kt is another owner's file,
 * so scan-created sources mint 16 hex here). */
private fun newLongSourceId(): String =
    java.util.UUID.randomUUID().toString().replace("-", "").take(16)

private fun tvQrBitmap(text: String): Bitmap? = try {
    val cls = Class.forName("com.haodaer.cinema.tv.TvQrImpl")
    cls.getMethod("bitmap", String::class.java).invoke(null, text) as? Bitmap
} catch (_: Exception) { null }

@Composable
fun TvPhoneLinkCard(onSavedReload: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    var status by remember { mutableStateOf("等待手机填写…（3 分钟内有效）") }
    var url by remember { mutableStateOf<String?>(null) }
    var altUrls by remember { mutableStateOf<List<String>>(emptyList()) }
    var finished by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    // Bug-hunt E1: QR bitmap generated off the UI thread.
    val qr by produceState<Bitmap?>(null, url) {
        value = url?.let { u -> withContext(Dispatchers.IO) { tvQrBitmap(u) } }
    }
    DisposableEffect(attempt) {
        finished = false
        status = "等待手机填写…（3 分钟内有效，仅在可信家庭网络使用）"
        url = null
        altUrls = emptyList()
        val token = ByteArray(16).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        val server = TvPhoneLinkServer(
            token, "极播 TV 版 · 手机联动填 Key",
            "填好点保存就传到电视，只在本局域网内传一次。留空的项不改动。",
            listOf(
                // Bug-hunt D10: keys are password fields on the phone.
                TvLinkField("tmdb", "TMDB API Key", password = true),
                TvLinkField("assrt", "ASSRT Token", password = true),
                TvLinkField("opensub", "OpenSubtitles Key（可选）", password = true)
            )
        ) { form ->
            val values = listOf(form["tmdb"] ?: "", form["assrt"] ?: "", form["opensub"] ?: "")
                .map { it.trim() }
            if (values.all { it.isEmpty() }) {
                "三项都是空的，至少填一项再保存。"
            } else if (values.any { it.length > 512 || it.any { c -> c.isWhitespace() } }) {
                "Key 里不能有空格，请检查后重新保存。"
            } else {
                val names = listOf("TMDB Key", "ASSRT Token", "OpenSubtitles Key")
                val saved = mutableListOf<String>()
                values.forEachIndexed { i, v ->
                    if (v.isNotEmpty()) {
                        when (i) {
                            0 -> Prefs.setTmdbApiKey(context, v)
                            1 -> Prefs.setAssrtToken(context, v)
                            else -> Prefs.setOpenSubtitlesKey(context, v)
                        }
                        saved += names[i]
                    }
                }
                finished = true
                status = "已保存：${saved.joinToString("、")}。服务已关闭"
                onSavedReload()
                null
            }
        }
        try {
            server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            val ips = tvLanIps()
            if (ips.isEmpty()) {
                status = "没找到局域网地址，先确认电视连的是家里 Wi-Fi/网线"
                server.stop()
            } else {
                val urls = ips.map { "http://$it:${server.listeningPort}/$token/" }
                url = urls.first()
                altUrls = urls.drop(1)
            }
        } catch (_: Exception) {
            status = "联动服务没起来，关掉重试"
        }
        onDispose { try { server.stop() } catch (_: Exception) {} }
    }
    // Session expiry mirrors the server TTL (D2/E2).
    LaunchedEffect(attempt) {
        delay(TvPhoneLinkServer.SESSION_TTL_MS)
        if (!finished) {
            url = null
            altUrls = emptyList()
            status = "二维码已过期，点「刷新二维码」重新生成"
        }
    }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("手机联动填 Key", color = MaterialTheme.colorScheme.onSurface,
            fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text("手机连同一个 Wi-Fi，扫码打开页面填 TMDB Key / ASSRT Token，保存即传到电视。一次性页面，3 分钟过期，填完自动关。仅在可信家庭网络使用。",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.5.sp)
        Spacer(Modifier.height(12.dp))
        if (!finished) {
            qr?.let {
                Image(it.asImageBitmap(), contentDescription = "联动二维码",
                    modifier = Modifier.size(220.dp).clip(RoundedCornerShape(8.dp))
                        .background(androidx.compose.ui.graphics.Color.White).padding(8.dp))
                Spacer(Modifier.height(10.dp))
            }
            url?.let {
                Text(it, color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
                Spacer(Modifier.height(6.dp))
            }
            // Multi-NIC boxes: other candidate addresses (F14).
            altUrls.forEach { alt ->
                TextButton(onClick = { url = alt }) {
                    Text("扫不开？换这个地址：$alt",
                        color = MaterialTheme.colorScheme.primary, fontSize = 13.sp)
                }
            }
        }
        Text(status, color = MaterialTheme.colorScheme.primary, fontSize = 13.5.sp)
        Spacer(Modifier.height(8.dp))
        if (!finished && url == null) {
            TextButton(onClick = { attempt++ }) {
                Text("刷新二维码", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp)
            }
        }
        TextButton(onClick = onClose) {
            Text(if (finished) "关闭" else "关闭联动",
                color = MaterialTheme.colorScheme.primary, fontSize = 15.sp)
        }
    }
}

/**
 * TV 专属（0.1.7-tv 用户定）：手机扫码填 SMB/WebDAV 源，与 TV
 * 本地填写入口并存、两种都行。一次性会话随机端口＋随机令牌，
 * 提交即关，密码不进日志，同填 Key 的安全口径。归属默认自动。
 */
@Composable
fun TvPhoneSourceCard(type: SourceType, onAdd: (MediaSource) -> Unit, onClose: () -> Unit) {
    var status by remember { mutableStateOf("等待手机填写…（3 分钟内有效）") }
    var url by remember { mutableStateOf<String?>(null) }
    var altUrls by remember { mutableStateOf<List<String>>(emptyList()) }
    var finished by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    val isSmb = type == SourceType.SMB
    val qr by produceState<Bitmap?>(null, url) {
        value = url?.let { u -> withContext(Dispatchers.IO) { tvQrBitmap(u) } }
    }
    DisposableEffect(type, attempt) {
        finished = false
        status = "等待手机填写…（3 分钟内有效，仅在可信家庭网络使用）"
        url = null
        altUrls = emptyList()
        val token = ByteArray(16).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        val fields = if (isSmb) listOf(
            TvLinkField("name", "名称（可不填）"),
            TvLinkField("host", "服务器地址，如 192.168.2.10"),
            TvLinkField("share", "共享名，如 Movies"),
            TvLinkField("path", "子路径（可不填）"),
            TvLinkField("user", "用户名（匿名可不填）"),
            TvLinkField("pass", "密码（可不填）", password = true)
        ) else listOf(
            TvLinkField("name", "名称（可不填）"),
            TvLinkField("url", "地址，如 https://192.168.2.10:8443/dav"),
            TvLinkField("user", "用户名（可不填）"),
            TvLinkField("pass", "密码（可不填）", password = true)
        )
        val server = TvPhoneLinkServer(
            token,
            if (isSmb) "极播 TV 版 · 手机填 SMB 源" else "极播 TV 版 · 手机填 WebDAV 源",
            "填好点保存就传到电视，只在本局域网内传一次。",
            fields
        ) { form ->
            // Bug-hunt D3: validate BEFORE accepting; a bad form
            // returns an error to the phone and the session lives.
            // Address building reuses SourceUi's buildSmbRoot /
            // normalizeDavUrl so scan-filled and hand-filled sources
            // encode identically.
            val src: MediaSource?
            val error: String?
            if (isSmb) {
                val host = (form["host"] ?: "").trim()
                val share = (form["share"] ?: "").trim().trim('/')
                when {
                    host.isEmpty() || share.isEmpty() -> {
                        src = null; error = "服务器地址和共享名必填，请补好再保存。"
                    }
                    !smbHostValid(cleanSmbHost(host)) -> {
                        src = null; error = "服务器地址格式不对（不要带空格、?、#），请改好再保存。"
                    }
                    share.any { it == '\\' } -> {
                        src = null; error = "共享名里不要用反斜杠，请改好再保存。"
                    }
                    else -> {
                        val root = buildSmbRoot(host, share, form["path"] ?: "")
                        val label = (form["name"] ?: "").trim()
                            .ifBlank { "${cleanSmbHost(host)} / $share" }
                        src = MediaSource(newLongSourceId(), SourceType.SMB, label, root,
                            (form["user"] ?: "").trim(), form["pass"] ?: "", SourceKind.AUTO)
                        error = null
                    }
                }
            } else {
                val root = normalizeDavUrl(form["url"] ?: "")
                if (root == null) {
                    src = null
                    error = "地址不对：要以 http:// 或 https:// 开头并带主机地址，请改好再保存。"
                } else {
                    val label = (form["name"] ?: "").trim().ifBlank {
                        android.net.Uri.parse(root).host ?: root
                    }
                    src = MediaSource(newLongSourceId(), SourceType.WEBDAV, label, root,
                        (form["user"] ?: "").trim(), form["pass"] ?: "", SourceKind.AUTO)
                    error = null
                }
            }
            if (src == null) {
                error ?: "填写有误，请改好再保存。"
            } else {
                finished = true
                status = "已添加：${src.name}。服务已关闭"
                onAdd(src)
                null
            }
        }
        try {
            server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            val ips = tvLanIps()
            if (ips.isEmpty()) {
                status = "没找到局域网地址，先确认电视连的是家里 Wi-Fi/网线"
                server.stop()
            } else {
                val urls = ips.map { "http://$it:${server.listeningPort}/$token/" }
                url = urls.first()
                altUrls = urls.drop(1)
            }
        } catch (_: Exception) {
            status = "联动服务没起来，关掉重试"
        }
        onDispose { try { server.stop() } catch (_: Exception) {} }
    }
    LaunchedEffect(type, attempt) {
        delay(TvPhoneLinkServer.SESSION_TTL_MS)
        if (!finished) {
            url = null
            altUrls = emptyList()
            status = "二维码已过期，点「刷新二维码」重新生成"
        }
    }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(if (isSmb) "手机扫码填 SMB 源" else "手机扫码填 WebDAV 源",
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text("手机连同一个 Wi-Fi，扫码在手机上填地址和账号，保存即传到电视建源。一次性页面，3 分钟过期，填完自动关。仅在可信家庭网络使用。",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.5.sp)
        Spacer(Modifier.height(12.dp))
        if (!finished) {
            qr?.let {
                Image(it.asImageBitmap(), contentDescription = "联动二维码",
                    modifier = Modifier.size(220.dp).clip(RoundedCornerShape(8.dp))
                        .background(androidx.compose.ui.graphics.Color.White).padding(8.dp))
                Spacer(Modifier.height(10.dp))
            }
            url?.let {
                Text(it, color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
                Spacer(Modifier.height(6.dp))
            }
            altUrls.forEach { alt ->
                TextButton(onClick = { url = alt }) {
                    Text("扫不开？换这个地址：$alt",
                        color = MaterialTheme.colorScheme.primary, fontSize = 13.sp)
                }
            }
        }
        Text(status, color = MaterialTheme.colorScheme.primary, fontSize = 13.5.sp)
        Spacer(Modifier.height(8.dp))
        if (!finished && url == null) {
            TextButton(onClick = { attempt++ }) {
                Text("刷新二维码", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp)
            }
        }
        TextButton(onClick = onClose) {
            Text(if (finished) "关闭" else "关闭联动",
                color = MaterialTheme.colorScheme.primary, fontSize = 15.sp)
        }
    }
}
