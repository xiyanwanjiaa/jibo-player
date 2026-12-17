package com.haodaer.cinema
import com.haodaer.cinema.core.VideoItem
import com.haodaer.cinema.core.Kind

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

// ============================================================================
// v0.14 (B/C/E): nPlayer-style hierarchical browsing + add-to-list.
//
// The library pages are a classified VIEW of the sources; browsing is
// the ground truth underneath — device → share → folder, level by
// level, exactly what's on disk. Classification can misfile or miss a
// file, but browsing always finds it, and anything found here can be
// pinned into the library with 「添加到列表」 (see ManualPins).
// ============================================================================

/** One listed folder: subfolder names + the raw video files inside. */
data class FolderListing(
    val dirs: List<String>,
    val raws: List<RawVideo>,
    val davDirUrls: Map<String, String> = emptyMap(),
    val localDirs: List<DocumentFile> = emptyList()
)

object Browser {

    fun rootName(source: MediaSource, localName: String? = null): String = when (source.type) {
        SourceType.SMB -> parseSmbRoot(source.root)?.let { r ->
            r.path.substringAfterLast('/').ifEmpty { r.share }
        } ?: source.name
        SourceType.WEBDAV -> Uri.decode(source.root.trimEnd('/')).substringAfterLast('/')
            .ifEmpty { source.name }
        SourceType.LOCAL -> localName ?: source.name
        SourceType.DEVICE -> source.name
    }

    // ---------- SMB ----------

    private fun smbFull(root: SmbRoot, relPath: String): String = when {
        root.path.isEmpty() -> relPath
        relPath.isEmpty() -> root.path
        else -> "${root.path}/$relPath"
    }

    fun listSmb(source: MediaSource, relPath: String): FolderListing {
        val root = parseSmbRoot(normalizeSmbRoot(source.root)) ?: throw IOException("SMB 地址不完整")
        val dirs = mutableListOf<String>()
        val raws = mutableListOf<RawVideo>()
        SmbNet.openShare(source).use { ses ->
            val full = smbFull(root, relPath)
            for (e in ses.share.list(full.replace('/', '\\'))) {
                val name = e.fileName ?: continue
                if (name == "." || name == "..") continue
                val child = if (full.isEmpty()) name else "$full/$name"
                if ((e.fileAttributes and 0x10L) != 0L) {
                    dirs += name
                } else if (Scanner.isVideoName(name)) {
                    raws += RawVideo(name, relPath, smbItemUri(source.id, root.share, child),
                        e.lastWriteTime.toDate().time, e.endOfFile)
                }
            }
        }
        return FolderListing(dirs.distinct().sorted(), raws.distinctBy { it.uri })
    }

    /** Recursive enumeration for folder pinning; relParents come out
     * relative to [relBase] and unreadable subfolders are skipped. */
    fun enumerateSmb(source: MediaSource, relBase: String): List<RawVideo> {
        val root = parseSmbRoot(normalizeSmbRoot(source.root)) ?: throw IOException("SMB 地址不完整")
        val out = mutableListOf<RawVideo>()
        val visited = HashSet<String>()
        SmbNet.openShare(source).use { ses ->
            fun walk(rel: String, depth: Int) {
                if (depth > 16 || out.size >= Scanner.MAX_RAW_ITEMS) return
                if (!visited.add(rel.lowercase()) || visited.size > Scanner.MAX_DIRS) return
                val full = smbFull(root, if (relBase.isEmpty()) rel else if (rel.isEmpty()) relBase else "$relBase/$rel")
                val entries = try { ses.share.list(full.replace('/', '\\')) } catch (_: Exception) { return }
                for (e in entries) {
                    val name = e.fileName ?: continue
                    if (name == "." || name == "..") continue
                    val childRel = if (rel.isEmpty()) name else "$rel/$name"
                    val childFull = if (full.isEmpty()) name else "$full/$name"
                    if ((e.fileAttributes and 0x10L) != 0L) {
                        walk(childRel, depth + 1)
                    } else if (Scanner.isVideoName(name)) {
                        out += RawVideo(name, rel, smbItemUri(source.id, root.share, childFull),
                            e.lastWriteTime.toDate().time, e.endOfFile)
                    }
                }
            }
            walk("", 0)
        }
        return out
    }

    // ---------- WebDAV ----------

    fun listDav(source: MediaSource, dirUrl: String, relPath: String): FolderListing {
        val client = Scanner.davClient()
        val dirs = mutableListOf<String>()
        val urls = mutableMapOf<String, String>()
        val raws = mutableListOf<RawVideo>()
        val entries = Scanner.propfind(client, source, if (dirUrl.endsWith('/')) dirUrl else "$dirUrl/")
        val selfNorm = dirUrl.trimEnd('/')
        for (e in entries) {
            if (e.url.trimEnd('/') == selfNorm) continue
            if (e.isDir) {
                dirs += e.name
                urls[e.name] = e.url
            } else if (Scanner.isVideoName(e.name)) {
                raws += RawVideo(e.name, relPath, e.url, e.modified, e.size)
            }
        }
        return FolderListing(dirs.distinct().sorted(), raws.distinctBy { it.uri }, davDirUrls = urls)
    }

    fun enumerateDav(source: MediaSource, baseUrl: String): List<RawVideo> {
        val client = Scanner.davClient()
        val out = mutableListOf<RawVideo>()
        val visited = HashSet<String>()
        fun walk(url: String, rel: String, depth: Int) {
            if (depth > 16 || out.size >= Scanner.MAX_RAW_ITEMS) return
            if (!visited.add(Uri.decode(url.trimEnd('/'))) || visited.size > Scanner.MAX_DIRS) return
            val entries = try {
                Scanner.propfind(client, source, if (url.endsWith('/')) url else "$url/")
            } catch (_: Exception) { return }
            val selfNorm = url.trimEnd('/')
            for (e in entries) {
                if (e.url.trimEnd('/') == selfNorm) continue
                if (e.isDir) {
                    walk(e.url, if (rel.isEmpty()) e.name else "$rel/${e.name}", depth + 1)
                } else if (Scanner.isVideoName(e.name)) {
                    out += RawVideo(e.name, rel, e.url, e.modified, e.size)
                }
            }
        }
        walk(baseUrl, "", 0)
        return out
    }

    // ---------- Local (SAF) ----------

    fun listLocal(dir: DocumentFile, relPath: String): FolderListing {
        val files = try { dir.listFiles() } catch (_: Exception) { emptyArray() }
        val dirs = files.filter { it.isDirectory }.sortedBy { it.name ?: "" }
        val raws = mutableListOf<RawVideo>()
        for (f in files) {
            if (f.isDirectory) continue
            val name = f.name ?: continue
            if (Scanner.isVideoName(name)) {
                raws += RawVideo(name, relPath, f.uri.toString(), f.lastModified(), f.length())
            }
        }
        return FolderListing(dirs.mapNotNull { it.name }, raws, localDirs = dirs)
    }

    fun enumerateLocal(root: DocumentFile): List<RawVideo> {
        val out = mutableListOf<RawVideo>()
        val visited = HashSet<String>()
        fun walk(dir: DocumentFile, rel: String, depth: Int) {
            if (depth > 16 || out.size >= Scanner.MAX_RAW_ITEMS) return
            if (!visited.add(dir.uri.toString()) || visited.size > Scanner.MAX_DIRS) return
            val files = try { dir.listFiles() } catch (_: Exception) { return }
            for (f in files) {
                val name = f.name ?: continue
                if (f.isDirectory) {
                    walk(f, if (rel.isEmpty()) name else "$rel/$name", depth + 1)
                } else if (Scanner.isVideoName(name)) {
                    out += RawVideo(name, rel, f.uri.toString(), f.lastModified(), f.length())
                }
            }
        }
        walk(root, "", 0)
        return out
    }
}

// ============================================================================
// Shared add-flow UI pieces
// ============================================================================

/** 自动 / 电影 / 剧集 three-way selector used by every add flow. */
@Composable
fun KindSelector(selected: SourceKind, onSelect: (SourceKind) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            SourceKind.AUTO to "自动",
            SourceKind.MOVIE to "电影",
            SourceKind.SHOW to "剧集"
        ).forEach { (kind, label) ->
            Box(
                Modifier.clip(RoundedCornerShape(50))
                    .background(
                        if (selected == kind) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant
                    )
                    .clickable { onSelect(kind) }
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Text(
                    label, fontSize = 14.sp,
                    color = if (selected == kind) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

/** Pick a kind for something being added to the library list. */
@Composable
fun KindChoiceDialog(
    title: String,
    initial: SourceKind,
    onPick: (SourceKind) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(title, color = MaterialTheme.colorScheme.onSurface) },
        text = {
            Column {
                Text(
                    "归属决定它出现在电影页还是剧集页，之后也能在列表长按或详情页改。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp
                )
                Spacer(Modifier.height(14.dp))
                KindSelector(initial) { onPick(it) }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    )
}

/**
 * v0.14 (E): hand-typed address add — an smb:// or http(s):// URL of
 * a single file or a folder. Credentials can be left blank to borrow
 * a same-host source's, or typed once here.
 */
@Composable
fun ManualUrlDialog(
    defaultKind: SourceKind,
    onDismiss: () -> Unit,
    onConfirm: (url: String, user: String, pass: String, kind: SourceKind) -> Unit
) {
    var url by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(defaultKind) }
    val valid = url.trim().let {
        it.startsWith("smb://", true) || it.startsWith("http://", true) || it.startsWith("https://", true)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("手动输入地址添加", color = MaterialTheme.colorScheme.onSurface) },
        text = {
            Column {
                Text(
                    "粘贴 smb:// 或 http(s):// 地址，可指向单个视频文件或文件夹。账号留空时会借用同主机已有源的账号。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp
                )
                Spacer(Modifier.height(8.dp))
                ManualField("地址，如 smb://192.168.2.10/share/电影.mp4", url) { url = it }
                ManualField("用户名（可不填）", user) { user = it }
                ManualField("密码（可不填）", pass, password = true) { pass = it }
                Spacer(Modifier.height(10.dp))
                Text("添加到", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                Spacer(Modifier.height(6.dp))
                KindSelector(kind) { kind = it }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = { onConfirm(url.trim(), user.trim(), pass, kind) }) {
                Text("添加", color = MaterialTheme.colorScheme.primary)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    )
}

@Composable
private fun ManualField(label: String, value: String, password: Boolean = false, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, fontSize = 13.sp) },
        singleLine = true,
        visualTransformation = if (password) PasswordVisualTransformation()
        else androidx.compose.ui.text.input.VisualTransformation.None,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
    )
}

// ============================================================================
// Browse screen
// ============================================================================

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BrowseScreen(
    source: MediaSource,
    onBack: () -> Unit,
    onPlay: (VideoItem, List<VideoItem>) -> Unit,
    onPinned: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val localRoot = remember(source.id) {
        if (source.type == SourceType.LOCAL) {
            try {
                // Plain-path roots (the preset test folder) walk via
                // fromFile; SAF tree grants keep fromTreeUri.
                if (source.root.startsWith("/")) DocumentFile.fromFile(java.io.File(source.root))
                else DocumentFile.fromTreeUri(context, Uri.parse(source.root))
            } catch (_: Exception) { null }
        } else null
    }
    val rootName = remember(source.id, localRoot) { Browser.rootName(source, localRoot?.name) }

    // Per-transport navigation state.
    var smbRel by remember(source.id) { mutableStateOf("") }
    var davUrls by remember(source.id) { mutableStateOf(listOf(source.root)) }
    var davRels by remember(source.id) { mutableStateOf(listOf("")) }
    var localDirs by remember(source.id) { mutableStateOf(listOfNotNull(localRoot)) }
    var davDirUrls by remember(source.id) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var localChildDirs by remember(source.id) { mutableStateOf<List<DocumentFile>>(emptyList()) }

    var loading by remember(source.id) { mutableStateOf(true) }
    var error by remember(source.id) { mutableStateOf<String?>(null) }
    var dirNames by remember(source.id) { mutableStateOf<List<String>>(emptyList()) }
    var folderItems by remember(source.id) { mutableStateOf<List<VideoItem>>(emptyList()) }

    fun currentRel(): String = when (source.type) {
        SourceType.SMB -> smbRel
        SourceType.WEBDAV -> davRels.last()
        SourceType.LOCAL -> localDirs.drop(1).mapNotNull { it.name }.joinToString("/")
        SourceType.DEVICE -> ""
    }
    fun currentFolderName(): String = currentRel().substringAfterLast('/').ifEmpty { rootName }

    // Request generation: fast descend/ascend used to let a slow
    // earlier listing overwrite the current folder (E4).
    var loadGen by remember(source.id) { mutableIntStateOf(0) }
    fun load() {
        val gen = ++loadGen
        // Capture navigation state NOW, not inside the IO lambda.
        val capSmbRel = smbRel
        val capDavUrl = davUrls.last()
        val capDavRel = davRels.last()
        val capLocalDir = localDirs.lastOrNull()
        val capRel = currentRel()
        loading = true
        error = null
        scope.launch {
            try {
                val listing = withContext(Dispatchers.IO) {
                    when (source.type) {
                        SourceType.SMB -> Browser.listSmb(source, capSmbRel)
                        SourceType.WEBDAV -> Browser.listDav(source, capDavUrl, capDavRel)
                        SourceType.LOCAL -> Browser.listLocal(
                            capLocalDir ?: error("本地文件夹不可用"), capRel)
                        // The device index is flat (MediaStore) —
                        // it is never opened in the browser.
                        SourceType.DEVICE -> error("本机视频不支持文件夹浏览")
                    }
                }
                if (gen != loadGen) return@launch
                dirNames = listing.dirs
                davDirUrls = listing.davDirUrls
                localChildDirs = listing.localDirs
                folderItems = Scanner.buildItems(source, listing.raws, rootName)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (gen != loadGen) return@launch
                error = if (source.type == SourceType.SMB) SmbErrors.display(e, userName = source.user) else (e.message ?: "读取失败")
                dirNames = emptyList()
                folderItems = emptyList()
            } finally {
                if (gen == loadGen) loading = false
            }
        }
    }
    LaunchedEffect(source.id) { load() }

    fun descend(name: String) {
        when (source.type) {
            SourceType.SMB -> {
                smbRel = if (smbRel.isEmpty()) name else "$smbRel/$name"
                load()
            }
            SourceType.WEBDAV -> {
                val u = davDirUrls[name] ?: return
                davUrls = davUrls + u
                davRels = davRels + (if (davRels.last().isEmpty()) name else "${davRels.last()}/$name")
                load()
            }
            SourceType.LOCAL -> {
                val d = localChildDirs.firstOrNull { it.name == name } ?: return
                localDirs = localDirs + d
                load()
            }
            SourceType.DEVICE -> Unit
        }
    }

    /** true = went up one level; false = already at the root. */
    fun ascend(): Boolean {
        when (source.type) {
            SourceType.SMB -> if (smbRel.isNotEmpty()) {
                smbRel = smbRel.substringBeforeLast('/', "")
                load()
                return true
            }
            SourceType.WEBDAV -> if (davUrls.size > 1) {
                davUrls = davUrls.dropLast(1)
                davRels = davRels.dropLast(1)
                load()
                return true
            }
            SourceType.LOCAL -> if (localDirs.size > 1) {
                localDirs = localDirs.dropLast(1)
                load()
                return true
            }
            SourceType.DEVICE -> Unit
        }
        return false
    }
    BackHandler { if (!ascend()) onBack() }

    // ----- pin-to-list state -----
    var pinFolderLabel by remember { mutableStateOf<String?>(null) }
    var pinFolderRoot by remember { mutableStateOf("") }
    var pinLoader by remember { mutableStateOf<(suspend () -> List<RawVideo>)?>(null) }
    var pinFile by remember { mutableStateOf<VideoItem?>(null) }
    var fileMenu by remember { mutableStateOf<VideoItem?>(null) }

    fun askPinFolder(label: String, folderRootName: String, loader: suspend () -> List<RawVideo>) {
        pinFolderLabel = label
        pinFolderRoot = folderRootName
        pinLoader = loader
    }

    fun pinFolderWith(kind: SourceKind) {
        val loader = pinLoader ?: return
        val folderRoot = pinFolderRoot
        pinFolderLabel = null
        pinLoader = null
        scope.launch {
            try {
                val raws = withContext(Dispatchers.IO) { loader() }
                val built = Scanner.buildItems(source.copy(kind = SourceKind.AUTO), raws, folderRoot)
                val pinned = LibraryRules.withKind(built, kind, folderRoot)
                if (pinned.isEmpty()) {
                    Toast.makeText(context, "这个文件夹里没找到视频文件", Toast.LENGTH_SHORT).show()
                } else {
                    withContext(Dispatchers.IO) { ManualPins.pin(context, pinned) }
                    onPinned()
                    Toast.makeText(context, "已添加 ${pinned.size} 个视频到列表", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Toast.makeText(context, "添加失败：${e.message ?: "读取失败"}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun pinFileWith(kind: SourceKind) {
        val item = pinFile ?: return
        pinFile = null
        val pinned = LibraryRules.withKind(listOf(item), kind, currentFolderName())
        scope.launch {
            withContext(Dispatchers.IO) { ManualPins.pin(context, pinned) }
            onPinned()
            Toast.makeText(context, "已添加到列表：${item.title}", Toast.LENGTH_SHORT).show()
        }
    }

    val breadcrumb = buildString {
        append(rootName)
        val rel = currentRel()
        if (rel.isNotEmpty()) append(" / ").append(rel.replace('/', ' ').replace(" ", " / "))
    }

    // v0.16.7: WideContent — tablet mode caps the column.
    val tablet = LocalTabletMode.current
    val form = LocalWideForm.current
    Column(Modifier.wideContentMax(tablet, form).padding(horizontal = pageSidePadding())) {
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "‹", color = MaterialTheme.colorScheme.primary, fontSize = 30.sp,
                modifier = Modifier.clickable { if (!ascend()) onBack() }.padding(end = 14.dp)
            )
            Column(Modifier.weight(1f)) {
                Text(source.name, color = MaterialTheme.colorScheme.onSurface, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(breadcrumb, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.height(14.dp))
        TonalButton(
            onClick = {
                val rel = currentRel()
                val folderName = currentFolderName()
                when (source.type) {
                    SourceType.SMB -> askPinFolder("把「$folderName」添加到列表", folderName) { Browser.enumerateSmb(source, rel) }
                    SourceType.WEBDAV -> askPinFolder("把「$folderName」添加到列表", folderName) { Browser.enumerateDav(source, davUrls.last()) }
                    SourceType.LOCAL -> askPinFolder("把「$folderName」添加到列表", folderName) { Browser.enumerateLocal(localDirs.last()) }
                    SourceType.DEVICE -> Unit
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Filled.Add, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("把当前文件夹添加到列表", maxLines = 1, softWrap = false)
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "按文件夹原样浏览。点文件夹进入，长按文件夹整夹添加；点视频播放，长按视频单独添加。",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
        )
        Spacer(Modifier.height(10.dp))
        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(10.dp))
        }
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
            Spacer(Modifier.height(10.dp))
        }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            itemsIndexed(dirNames, key = { i, name -> "d:$i:$name" }) { _, name ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .combinedClickable(
                            onClick = { descend(name) },
                            onLongClick = {
                                when (source.type) {
                                    SourceType.SMB -> {
                                        val childRel = if (smbRel.isEmpty()) name else "$smbRel/$name"
                                        askPinFolder("把「$name」添加到列表", name) { Browser.enumerateSmb(source, childRel) }
                                    }
                                    SourceType.WEBDAV -> {
                                        val u = davDirUrls[name]
                                        if (u != null) askPinFolder("把「$name」添加到列表", name) { Browser.enumerateDav(source, u) }
                                    }
                                    SourceType.LOCAL -> {
                                        val d = localChildDirs.firstOrNull { it.name == name }
                                        if (d != null) askPinFolder("把「$name」添加到列表", name) { Browser.enumerateLocal(d) }
                                    }
                                    SourceType.DEVICE -> Unit
                                }
                            }
                        )
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Filled.FolderOpen, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                    Text(name, color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 18.sp)
                }
            }
            itemsIndexed(folderItems, key = { i, item -> "v:$i:${item.sourceId}|${item.uri}" }) { _, item ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .combinedClickable(
                            onClick = { onPlay(item, PlayQueue.queueFor(folderItems, item)) },
                            onLongClick = { fileMenu = item }
                        )
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PosterImage(item, listOf(source), Modifier.width(44.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp)))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(item.title, color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (item.kind == Kind.EPISODE) "剧集 · ${item.showName ?: ""}" else "电影",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
                        )
                    }
                }
            }
            if (!loading && error == null && dirNames.isEmpty() && folderItems.isEmpty()) {
                item {
                    Text("这个文件夹里没有子文件夹和视频。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    pinFolderLabel?.let { label ->
        KindChoiceDialog(
            title = label,
            initial = source.kind,
            onPick = { pinFolderWith(it) },
            onDismiss = { pinFolderLabel = null; pinLoader = null }
        )
    }
    pinFile?.let { item ->
        KindChoiceDialog(
            title = "把「${item.title}」添加到列表",
            initial = source.kind,
            onPick = { pinFileWith(it) },
            onDismiss = { pinFile = null }
        )
    }
    fileMenu?.let { item ->
        AlertDialog(
            onDismissRequest = { fileMenu = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(item.title, color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    TextButton(onClick = {
                        fileMenu = null
                        onPlay(item, PlayQueue.queueFor(folderItems, item))
                    }) { Text("播放", color = MaterialTheme.colorScheme.primary, fontSize = 16.sp) }
                    TextButton(onClick = {
                        fileMenu = null
                        pinFile = item
                    }) { Text("添加到列表", color = MaterialTheme.colorScheme.primary, fontSize = 16.sp) }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { fileMenu = null }) { Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        )
    }
}
