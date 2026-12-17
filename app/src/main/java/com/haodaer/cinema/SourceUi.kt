package com.haodaer.cinema

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Article
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext



/**
 * Bug-hunt F24 (TV) / F12: address hygiene for hand-typed sources.
 * Users paste a full smb:// address into the host box, and share /
 * sub-path names routinely carry spaces, '#', '?' or '%' — splicing
 * them raw into the root string makes Uri.parse truncate or shift
 * the path segments, so the scan silently walks the wrong folder.
 * Hosts get their scheme/authority noise stripped; every path
 * segment is Uri.encode'd (parseSmbRoot's pathSegments decodes).
 */
internal fun cleanSmbHost(raw: String): String {
    var h = raw.trim()
    val scheme = h.indexOf("://")
    if (scheme >= 0) h = h.substring(scheme + 3)
    h = h.substringBefore('/').substringAfterLast('@').trim()
    // Bare IPv6 literal (no brackets, several colons): bracket it so
    // Uri.parse can tell host from port. host:port stays as typed.
    if (!h.startsWith("[") && h.count { it == ':' } >= 2) h = "[$h]"
    return h
}

internal fun smbHostValid(host: String): Boolean =
    host.isNotEmpty() && host.none { it.isWhitespace() || it == '?' || it == '#' || it == '\\' }

internal fun buildSmbRoot(host: String, share: String, subPath: String): String = buildString {
    append("smb://").append(cleanSmbHost(host)).append('/').append(Uri.encode(share.trim().trim('/')))
    subPath.trim().trim('/').split('/').filter { it.isNotEmpty() }
        .forEach { append('/').append(Uri.encode(it)) }
}

/**
 * WebDAV address hygiene: require http/https + a real host, and
 * percent-encode spaces / non-ASCII (Chinese folder names) that
 * OkHttp would otherwise reject with a bare IllegalArgumentException.
 * Existing %XX escapes pass through untouched (no double-encoding).
 * Returns null when the address is not a usable WebDAV root.
 */
internal fun normalizeDavUrl(raw: String): String? {
    val t = raw.trim()
    if (t.isEmpty()) return null
    val u = Uri.parse(t)
    val scheme = u.scheme?.lowercase()
    if (scheme != "http" && scheme != "https") return null
    if (u.host.isNullOrEmpty()) return null
    val sb = StringBuilder()
    for (ch in t) {
        if (ch.code in 33..126 && ch !in "\"<>\\^`{|}") sb.append(ch)
        else for (b in ch.toString().toByteArray(Charsets.UTF_8)) {
            sb.append('%').append(String.format("%02X", b.toInt() and 0xFF))
        }
    }
    return sb.toString()
}

/**
 * v0.14 (F/E): the add chooser every page's 「添加」 opens. Routes:
 * pick a local folder, browse the LAN for SMB, hand-fill an SMB share
 * or a WebDAV root, type a raw address — or browse an EXISTING source
 * folder by folder and pin what you find (the nPlayer route).
 */
@Composable
fun AddSourceChooser(
    defaultKind: SourceKind,
    sources: List<MediaSource>,
    onDismiss: () -> Unit,
    onLocal: () -> Unit,
    onNetwork: () -> Unit,
    onSmb: () -> Unit,
    onDav: () -> Unit,
    onManual: () -> Unit,
    onBrowseSource: (MediaSource) -> Unit
) {
    val kindText = when (defaultKind) {
        SourceKind.AUTO -> "自动"
        SourceKind.MOVIE -> "电影"
        SourceKind.SHOW -> "剧集"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("添加视频", color = MaterialTheme.colorScheme.onSurface) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "默认归属：$kindText（添加时还能改）。浏览已有源按文件夹找文件、长按即可整夹加入列表，分类错了也永远找得到。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp
                )
                if (sources.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text("浏览已有源添加", color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    sources.forEach { s ->
                        TextButton(onClick = { onBrowseSource(s) }) {
                            Icon(Icons.Filled.FolderOpen, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(8.dp))
                            Text(s.name, color = MaterialTheme.colorScheme.primary, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text("添加新来源", color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
                TextButton(onClick = onLocal) { Text("本地文件夹", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp) }
                TextButton(onClick = onNetwork) { Text("浏览本地网络（SMB）", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp) }
                TextButton(onClick = onSmb) { Text("手填 SMB 共享", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp) }
                TextButton(onClick = onDav) { Text("WebDAV", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp) }
                TextButton(onClick = onManual) { Text("手动输入地址（单文件/文件夹）", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp) }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    )
}


@Composable
fun EmptyState(onLocal: () -> Unit, onSmb: () -> Unit, onDav: () -> Unit, onNetwork: () -> Unit, onManual: () -> Unit = {}) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("还没有媒体库", color = MaterialTheme.colorScheme.onSurface, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text("添加本地文件夹，或连家里的 SMB / WebDAV，\n海报墙和继续观看会自动生成。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 15.sp)
        Spacer(Modifier.height(10.dp))
        Text("先加一个片源就能用，测试文件夹一点就加上；加完点底部「我的」，设置、主题、备份都在里面。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
        Spacer(Modifier.height(24.dp))
        Button(onClick = onLocal, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary), modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Filled.FolderOpen, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("添加本地文件夹（推荐）", fontSize = 16.sp)
        }
        Spacer(Modifier.height(10.dp))
        TonalButton(onClick = onSmb, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Filled.Storage, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("添加 SMB 共享", fontSize = 16.sp, maxLines = 1, softWrap = false)
        }
        Spacer(Modifier.height(10.dp))
        TonalButton(onClick = onNetwork, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Filled.Wifi, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("浏览本地网络", fontSize = 16.sp, maxLines = 1, softWrap = false)
        }
        Spacer(Modifier.height(10.dp))
        TonalButton(onClick = onDav, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Filled.Cloud, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("添加 WebDAV", fontSize = 16.sp, maxLines = 1, softWrap = false)
        }
        Spacer(Modifier.height(10.dp))
        TonalButton(onClick = onManual, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Filled.Link, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("手动输入地址", fontSize = 16.sp, maxLines = 1, softWrap = false)
        }
    }
}


@Composable
fun SmbSourceDialog(onDismiss: () -> Unit, onAdd: (MediaSource) -> Unit, defaultKind: SourceKind = SourceKind.AUTO) {
    var name by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("") }
    var share by remember { mutableStateOf("") }
    var path by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    // v0.14 (C): the source's kind is chosen HERE, at add time.
    var kind by remember { mutableStateOf(defaultKind) }
    // v0.14.1: per-host credential reuse (SmbCreds), same rule as
    // the network browser's form — a known host fills its saved
    // account in; typing a different user means "another account"
    // and the form is left alone.
    val context = LocalContext.current
    var passAuto by remember { mutableStateOf(false) }
    var formNote by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(host, share) {
        val found = SmbCreds.lookup(context, cleanSmbHost(host), share.trim().ifEmpty { null })
        if (found != null) {
            if ((pass.isEmpty() || passAuto) && (user.isBlank() || user == found.first)) {
                user = found.first
                pass = found.second
                passAuto = true
                formNote = "已自动填入这台服务器保存的账号，直接添加即可；要换账号直接改。"
            }
        } else if (passAuto) {
            pass = ""
            passAuto = false
            formNote = null
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("添加 SMB 共享", color = MaterialTheme.colorScheme.onSurface) },
        text = {
            Column {
                Field("名称（可不填）", name) { name = it }
                Field("服务器地址，如 192.168.2.10", host) { host = it }
                Field("共享名，如 Movies", share) { share = it }
                Field("子路径（可不填）", path) { path = it }
                Field("用户名（匿名可不填）", user) { user = it }
                Field("密码（可不填）", pass, password = true) { pass = it; passAuto = false }
                formNote?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                }
                if (host.isNotBlank() && !smbHostValid(cleanSmbHost(host))) {
                    Spacer(Modifier.height(6.dp))
                    Text("服务器地址格式不对：只填 IP 或主机名（可带 :端口），不要带路径。", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                }
                Spacer(Modifier.height(10.dp))
                Text("归属（这个源里的视频算电影还是剧集）", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                Spacer(Modifier.height(6.dp))
                KindSelector(kind) { kind = it }
            }
        },
        confirmButton = {
            TextButton(
                enabled = smbHostValid(cleanSmbHost(host)) && share.isNotBlank(),
                onClick = {
                    val root = buildSmbRoot(host, share, path)
                    val label = name.ifBlank { "${cleanSmbHost(host)} / ${share.trim()}" }
                    onAdd(MediaSource(Sources.newId(), SourceType.SMB, label, root, user.trim(), pass, kind))
                }
            ) { Text("添加", color = MaterialTheme.colorScheme.primary) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant) } }
    )
}


@Composable
fun DavSourceDialog(onDismiss: () -> Unit, onAdd: (MediaSource) -> Unit, defaultKind: SourceKind = SourceKind.AUTO) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    // v0.14 (C): kind chosen at add time, like the SMB dialog.
    var kind by remember { mutableStateOf(defaultKind) }
    // v0.15.64: LAN auto-discovery (DavDiscovery) — sweeps the
    // phone's own subnet on open, tap a candidate to fill the URL.
    val scope = rememberCoroutineScope()
    var scanning by remember { mutableStateOf(true) }
    var candidates by remember { mutableStateOf<List<DavCandidate>>(emptyList()) }
    var scanNote by remember { mutableStateOf<String?>(null) }
    // Bug-hunt E4: request generations — a slow earlier scan/browse
    // must never land after a newer one and overwrite its state.
    var scanGen by remember { mutableIntStateOf(0) }
    fun startDavScan() {
        val gen = ++scanGen
        scanning = true
        scanNote = null
        scope.launch {
            val prefix = SmbDiscovery.localSubnetPrefix()
            if (gen != scanGen) return@launch
            if (prefix == null) {
                scanNote = "没检测到局域网，请先连上家里的 WiFi"
                scanning = false
                return@launch
            }
            val found = DavDiscovery.scan(prefix)
            if (gen != scanGen) return@launch
            candidates = found
            if (found.isEmpty()) scanNote = "没发现 WebDAV 服务，也可以手动输入地址"
            scanning = false
        }
    }
    LaunchedEffect(Unit) { startDavScan() }
    // v0.15.71: folder-pick browse, mirroring the SMB flow. Before
    // this the dialog took the typed URL as the source root
    // verbatim — and auto-discovery fills a server ROOT, so one
    // tap indexed the whole disk (user-hit bug, 2026-11-04). The
    // listing machinery is Browser.listDav, the same one the
    // browse-an-existing-source flow uses.
    var browsing by remember { mutableStateOf(false) }
    var browseSource by remember { mutableStateOf<MediaSource?>(null) }
    var browseRoot by remember { mutableStateOf("") }
    var browseUrl by remember { mutableStateOf("") }
    var browseDirs by remember { mutableStateOf<List<String>>(emptyList()) }
    var browseDirUrls by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var browseBusy by remember { mutableStateOf(false) }
    var browseError by remember { mutableStateOf<String?>(null) }
    var davUrlError by remember { mutableStateOf<String?>(null) }
    var browseGen by remember { mutableIntStateOf(0) }
    fun loadBrowse(dirUrl: String) {
        val src = browseSource ?: return
        val gen = ++browseGen
        browseBusy = true
        browseError = null
        scope.launch {
            try {
                val listing = withContext(Dispatchers.IO) { Browser.listDav(src, dirUrl, "") }
                if (gen != browseGen) return@launch
                browseDirs = listing.dirs
                browseDirUrls = listing.davDirUrls
                browseUrl = dirUrl
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (gen != browseGen) return@launch
                browseError = e.message ?: "连不上这个地址"
            }
            if (gen == browseGen) browseBusy = false
        }
    }
    fun startBrowse() {
        val root = normalizeDavUrl(url)
        if (root == null) {
            davUrlError = "地址格式不对：要以 http:// 或 https:// 开头并带主机名，如 https://192.168.2.10:8443/dav"
            return
        }
        davUrlError = null
        val label = name.ifBlank { Uri.parse(root).host ?: root }
        browseSource = MediaSource(Sources.newId(), SourceType.WEBDAV, label, root, user.trim(), pass, kind)
        browseRoot = root
        browsing = true
        loadBrowse(root)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("添加 WebDAV", color = MaterialTheme.colorScheme.onSurface) },
        text = {
            if (browsing) {
                Column {
                    Text("选择要添加的文件夹", color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Text(browseUrl, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(vertical = 4.dp))
                    if (browseUrl.trimEnd('/') != browseRoot.trimEnd('/')) {
                        Text("⬆ 上一级", color = MaterialTheme.colorScheme.primary, fontSize = 13.sp,
                            modifier = Modifier.fillMaxWidth().clickable {
                                loadBrowse(browseUrl.trimEnd('/').substringBeforeLast('/'))
                            }.padding(vertical = 5.dp))
                    }
                    when {
                        browseBusy -> Text("加载中…", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, modifier = Modifier.padding(vertical = 6.dp))
                        browseError != null -> Text("打开失败：$browseError", color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.padding(vertical = 6.dp))
                        else -> Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                            if (browseDirs.isEmpty()) {
                                Text("（这个文件夹里没有子文件夹，可以直接添加它）", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp))
                            }
                            browseDirs.forEach { d ->
                                Text("📁 $d", color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp,
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        browseDirUrls[d]?.let { loadBrowse(it) }
                                    }.padding(vertical = 7.dp))
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row {
                        TextButton(onClick = { browseGen++; browseBusy = false; browsing = false }) { Text("返回", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            enabled = !browseBusy,
                            onClick = {
                                val src = browseSource ?: return@TextButton
                                val isRoot = browseUrl.trimEnd('/') == browseRoot.trimEnd('/')
                                val label = if (isRoot) src.name
                                    else name.ifBlank { Uri.decode(browseUrl.trimEnd('/')).substringAfterLast('/') }
                                onAdd(src.copy(name = label.ifEmpty { src.name }, root = browseUrl))
                            }
                        ) {
                            Text(
                                if (browseUrl.trimEnd('/') == browseRoot.trimEnd('/')) "就加根目录（整个服务器）" else "添加此文件夹",
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            } else {
            Column {
                Field("名称（可不填）", name) { name = it }
                Field("地址，如 https://192.168.2.10:8443/dav", url) { url = it; davUrlError = null }
                davUrlError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(vertical = 2.dp))
                }
                if (scanning) {
                    Text("正在扫描局域网里的 WebDAV…", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, modifier = Modifier.padding(vertical = 2.dp))
                } else if (candidates.isNotEmpty()) {
                    Text("发现这些 WebDAV，点一下填入地址：", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, modifier = Modifier.padding(top = 2.dp, bottom = 2.dp))
                    candidates.take(5).forEach { c ->
                        Text(
                            "· ${c.label}  ${c.url}",
                            color = MaterialTheme.colorScheme.primary, fontSize = 13.sp,
                            modifier = Modifier.fillMaxWidth().clickable { url = c.url }.padding(vertical = 3.dp)
                        )
                    }
                }
                scanNote?.let {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                        if (!scanning) {
                            Text("  重新扫描", color = MaterialTheme.colorScheme.primary, fontSize = 12.sp, modifier = Modifier.clickable { startDavScan() }.padding(4.dp))
                        }
                    }
                }
                Field("用户名（可不填）", user) { user = it }
                Field("密码（可不填）", pass, password = true) { pass = it }
                Spacer(Modifier.height(10.dp))
                Text("归属（这个源里的视频算电影还是剧集）", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                Spacer(Modifier.height(6.dp))
                KindSelector(kind) { kind = it }
                Spacer(Modifier.height(10.dp))
                Text("建议先浏览、选好文件夹再添加——直接「添加」会以该地址为根，全量入库。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                TextButton(
                    enabled = normalizeDavUrl(url) != null,
                    onClick = { startBrowse() }
                ) { Text("浏览选文件夹…", color = MaterialTheme.colorScheme.primary, fontSize = 14.sp) }
            }
            }
        },
        confirmButton = {
            if (!browsing) {
            TextButton(
                enabled = normalizeDavUrl(url) != null,
                onClick = {
                    val root = normalizeDavUrl(url) ?: return@TextButton
                    val label = name.ifBlank { Uri.parse(root).host ?: root }
                    onAdd(MediaSource(Sources.newId(), SourceType.WEBDAV, label, root, user.trim(), pass, kind))
                }
            ) { Text("添加", color = MaterialTheme.colorScheme.primary) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant) } }
    )
}


@Composable
fun Field(label: String, value: String, password: Boolean = false, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, fontSize = 13.sp) },
        singleLine = true,
        visualTransformation = if (password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
    )
}


@Composable
fun SmbBrowser(onDone: (MediaSource) -> Unit, onCancel: () -> Unit, defaultKind: SourceKind = SourceKind.AUTO) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Remember the last host/share/user and prefill next time. (The
    // password is not kept HERE — reusable credentials live in the
    // per-host SmbCreds store and are filled in by applyCredsLookup.)
    val browserPrefs = remember { context.getSharedPreferences("smb_browser", android.content.Context.MODE_PRIVATE) }
    var stage by remember { mutableIntStateOf(0) } // 0 hosts, 1 share+creds, 2 folders
    var scanning by remember { mutableStateOf(true) }
    var hosts by remember { mutableStateOf<List<String>>(emptyList()) }
    var scanNote by remember { mutableStateOf<String?>(null) }
    var host by remember { mutableStateOf(browserPrefs.getString("host", "") ?: "") }
    var shareName by remember { mutableStateOf(browserPrefs.getString("share", "") ?: "") }
    var user by remember { mutableStateOf(browserPrefs.getString("user", "") ?: "") }
    var pass by remember { mutableStateOf("") }
    // v0.14.1: per-host credential reuse (SmbCreds). The password
    // field is prefilled from the store when this host was connected
    // before; passAuto marks "the value on screen came from the
    // store" so a server rejection can forget it (and only it).
    var passAuto by remember { mutableStateOf(false) }
    var formNote by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var errorRaw by remember { mutableStateOf<String?>(null) }
    var curPath by remember { mutableStateOf("") } // windows-style path inside the share, "" = root
    var dirs by remember { mutableStateOf<List<String>>(emptyList()) }
    // v0.14 (C): kind chosen on the folder stage, before adding.
    var kind by remember { mutableStateOf(defaultKind) }

    var scanGen by remember { mutableIntStateOf(0) }
    fun startScan() {
        val gen = ++scanGen
        scanning = true
        scanNote = null
        scope.launch {
            val prefix = SmbDiscovery.localSubnetPrefix()
            if (gen != scanGen) return@launch
            if (prefix == null) {
                scanNote = "没检测到局域网，请先连上家里的 WiFi"
                scanning = false
                return@launch
            }
            val found = SmbDiscovery.scanHosts(prefix)
            if (gen != scanGen) return@launch
            hosts = found
            if (found.isEmpty()) scanNote = "没扫到开着 SMB 的设备（也可以手动输入地址）"
            scanning = false
        }
    }
    LaunchedEffect(Unit) { startScan() }

    // v0.14.1: fill the form from the per-host store whenever the
    // host/share pair settles. Only the password is ever auto-filled
    // (plus the user when the field is empty or already shows the
    // stored account) — a deliberately different typed user means
    // "another account", and the form is left alone.
    fun applyCredsLookup() {
        val found = SmbCreds.lookup(context, cleanSmbHost(host), shareName.trim().ifEmpty { null })
        if (found != null) {
            if ((pass.isEmpty() || passAuto) && (user.isBlank() || user == found.first)) {
                user = found.first
                pass = found.second
                passAuto = true
                formNote = "已自动填入这台服务器保存的账号，直接连接即可；要换账号直接改。"
            }
        } else if (passAuto) {
            pass = ""
            passAuto = false
            formNote = null
        }
    }
    LaunchedEffect(stage, host, shareName) {
        if (stage == 1) applyCredsLookup()
    }

    // Bug-hunt E4: generation + captured arguments. Rapid folder
    // taps / back navigation used to let a slow earlier listing land
    // last and overwrite the current directory (and curPath was read
    // inside the IO lambda, so it could name a different folder than
    // the one the request was issued for).
    var loadGen by remember { mutableIntStateOf(0) }
    fun loadDirs() {
        val gen = ++loadGen
        val reqHost = cleanSmbHost(host)
        val reqShare = shareName.trim()
        val reqUser = user.trim()
        val reqPass = pass
        val reqPath = curPath
        val reqPassAuto = passAuto
        busy = true
        error = null
        errorRaw = null
        // Persist the form (host/share/user only — never the password) for next time.
        browserPrefs.edit()
            .putString("host", reqHost)
            .putString("share", reqShare)
            .putString("user", reqUser)
            .apply()
        scope.launch {
            try {
                // listDirectories always dials 445; a typed :port only
                // rides along in the saved root (pre-existing limit).
                val dialHost = if (reqHost.startsWith("[")) {
                    reqHost.substringBefore(']') + "]"
                } else reqHost.substringBefore(':')
                val found = withContext(Dispatchers.IO) {
                    SmbNet.listDirectories(dialHost.removeSurrounding("[", "]"), reqShare, reqUser, reqPass, reqPath)
                }
                if (gen != loadGen) return@launch
                dirs = found
                // v0.14.1: these credentials just worked — remember
                // them per host so the next share/folder on this
                // server does not ask again (SmbCreds).
                if (reqUser.isNotBlank()) {
                    SmbCreds.remember(context, reqHost, reqShare, reqUser, reqPass)
                }
                passAuto = false
                stage = 2
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (gen != loadGen) return@launch
                val info = SmbErrors.info(e, reqShare, userName = reqUser)
                error = info.main
                errorRaw = info.raw
                // v0.14.1: if the REUSED credentials were the ones
                // rejected, forget them and ask again — otherwise
                // every retry would fail with the same stored
                // password and no explanation.
                if (reqPassAuto && SmbErrors.isAuthRejection(e)) {
                    SmbCreds.forget(context, reqHost, reqShare)
                    pass = ""
                    passAuto = false
                    formNote = "保存的账号被服务器拒绝，已清除，请重新输入。"
                }
            } finally {
                if (gen == loadGen) busy = false
            }
        }
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(horizontal = pageSidePadding())) {
        Spacer(Modifier.height(20.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "‹", color = MaterialTheme.colorScheme.primary, fontSize = 30.sp,
                modifier = Modifier.clickable {
                    when {
                        stage == 2 && curPath.isNotEmpty() -> {
                            curPath = if (curPath.contains('\\')) curPath.substringBeforeLast('\\') else ""
                            loadDirs()
                        }
                        stage == 2 -> stage = 1
                        stage == 1 -> stage = 0
                        else -> onCancel()
                    }
                }.padding(end = 14.dp)
            )
            Text("本地网络", color = MaterialTheme.colorScheme.onSurface, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(16.dp))

        when (stage) {
            0 -> {
                if (scanning) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(12.dp))
                    Text("正在扫描局域网里的 SMB 设备...", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                } else {
                    scanNote?.let {
                        Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                        Spacer(Modifier.height(12.dp))
                    }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                        items(hosts, key = { it }) { h ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface)
                                    .clickable { host = h; stage = 1; error = null; errorRaw = null }
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Filled.Computer, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(12.dp))
                                Column {
                                    Text(h, color = MaterialTheme.colorScheme.onSurface, fontSize = 16.sp)
                                    Text("SMB 文件共享", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                    TonalButton(onClick = { startScan() }, modifier = Modifier.fillMaxWidth()) {
                        Text("重新扫描", maxLines = 1, softWrap = false)
                    }
                    Spacer(Modifier.height(10.dp))
                    TonalButton(onClick = { stage = 1; error = null; errorRaw = null }, modifier = Modifier.fillMaxWidth()) {
                        Text("手动输入服务器地址", maxLines = 1, softWrap = false)
                    }
                    Spacer(Modifier.height(16.dp))
                }
            }
            1 -> {
                Text("填共享名和账号（没有账号可留空走匿名），连上后选要添加的文件夹。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))
                Field("服务器地址，如 192.168.2.10", host) { host = it }
                Field("共享名，如 Movies", shareName) { shareName = it }
                Field("用户名（匿名可不填）", user) { user = it }
                Field("密码（可不填）", pass, password = true) { pass = it; passAuto = false }
                formNote?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                }
                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                    errorRaw?.let { raw ->
                        Spacer(Modifier.height(4.dp))
                        Text("原始信息：$raw", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                    }
                }
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = { curPath = ""; loadDirs() },
                    enabled = smbHostValid(cleanSmbHost(host)) && shareName.isNotBlank() && !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (busy) "连接中..." else "连接并浏览", fontSize = 16.sp)
                }
            }
            else -> {
                val shown = buildSmbRoot(host, shareName, curPath.replace('\\', '/'))
                Text(Uri.decode(shown), color = MaterialTheme.colorScheme.primary, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(12.dp))
                Text("归属（这个文件夹里的视频算电影还是剧集）", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                Spacer(Modifier.height(6.dp))
                KindSelector(kind) { kind = it }
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = {
                        val label = "${cleanSmbHost(host)} / ${shareName.trim()}" +
                            if (curPath.isEmpty()) "" else " / " + curPath.replace('\\', '/')
                        onDone(MediaSource(Sources.newId(), SourceType.SMB, label, shown, user.trim(), pass, kind))
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("添加当前文件夹", fontSize = 16.sp)
                }
                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                    errorRaw?.let { raw ->
                        Spacer(Modifier.height(4.dp))
                        Text("原始信息：$raw", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                    }
                }
                Spacer(Modifier.height(12.dp))
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary)
                } else if (dirs.isEmpty()) {
                    Text("当前文件夹下没有子文件夹。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(dirs, key = { it }) { d ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface)
                                    .clickable {
                                        curPath = if (curPath.isEmpty()) d else "$curPath\\$d"
                                        loadDirs()
                                    }
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Filled.FolderOpen, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(12.dp))
                                Text(d, color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ============================================================================
// v0.10 shared UI pieces (flat design language, item G)
// ============================================================================

