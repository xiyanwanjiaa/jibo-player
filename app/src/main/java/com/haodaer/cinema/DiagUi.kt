package com.haodaer.cinema
import com.haodaer.cinema.core.Prefs
import com.haodaer.cinema.core.DiagLog
import com.haodaer.cinema.core.CrashLog
import com.haodaer.cinema.core.RootReader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * v0.14.3 诊断日志 page (Mine tab entry). Shows the newest chunk of
 * diag_log.txt in a scrollable monospace block, exports the WHOLE
 * file, and clears the log. The file format and event discipline
 * live in DiagLog.kt.
 *
 * v0.15.33: the export destination is fixed — 下载/极播备份/
 * diag_log.txt via the MediaStore Downloads collection (the same
 * folder as backups; replaced in place on every export, verified
 * by read-back). One tap and the file is always in the same place;
 * the pre-v0.15.33 system save dialog (ACTION_CREATE_DOCUMENT)
 * remains only as the API < 29 fallback. The app itself still
 * shares/uploads nothing.
 *
 * v0.14.4: the log text is copyable (user request) — the block sits
 * in a SelectionContainer for long-press selection, and a 复制全部
 * button in the toolbar writes the WHOLE file to the clipboard so
 * the user can paste it straight into an AI chat.
 */
@Composable
fun DiagLogScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    // v0.15.33: the export rule made visible — whether a
    // diag_log.txt already sits in 下载/极播备份 decides what
    // the 导出 button will do; say so on the page instead of
    // letting the behavior surprise anyone.
    var logInFolder by remember { mutableStateOf(false) }

    LaunchedEffect(tick) {
        // v0.15.89: opening the forensic surface is the natural
        // settling moment for a pending tombstone excerpt — if
        // root is already live in this process, pull now.
        // v0.15.90: .89 field lesson — after a crash the user
        // relaunches and comes STRAIGHT here to export; nothing
        // in that path ever probed root, so the pull no-opped and
        // the excerpt never landed. When a tombstone is pending
        // and root was never probed in this process, probe from
        // here: this page is a deliberate forensic visit, the same
        // class of trigger as opening the HUD. An answered refusal
        // (state UNAVAILABLE) is respected — no re-prompt.
        if (CrashLog.pendingTombstone(context) != null &&
            RootReader.state == RootReader.State.UNKNOWN &&
            !Prefs.rootProbeDenied(context)
        ) {
            // maybeProbe, not probeNow: a remembered answered
            // refusal is never overridden from here.
            RootReader.maybeProbe(context)
        } else {
            RootReader.pullPendingTombstone(context)
        }
        val t = withContext(Dispatchers.IO) { DiagLog.readTail(context) }
        text = t
        loaded = true
        logInFolder = withContext(Dispatchers.IO) {
            Backup.folderSupported() && Backup.folderHasExportedLog(context)
        }
    }
    val exporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    try {
                        val src = DiagLog.file(context)
                        if (!src.exists()) return@withContext false
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            src.inputStream().use { it.copyTo(out) }
                        }
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
                Toast.makeText(
                    context, if (ok) "诊断日志已导出" else "导出失败",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
    // v0.15.33: fixed-folder export (下载/极播备份) — the user's
    // two-step rule: the FIRST export (no log parked in the
    // folder yet) goes straight in, no picker; exporting AGAIN
    // while one is already there opens the save dialog instead,
    // so the previous export is never silently overwritten and
    // the user can park the new one elsewhere. Exported names
    // carry the brand + timestamp — jibo-log-<yyyyMMdd-HHmmss>
    // .txt, the jibo-backup-* house pattern — so a folder full
    // of them reads at a glance and never collides into
    // "diag_log (1).txt" siblings. The direct write is read
    // back byte-counted before success is claimed (the Backup
    // export discipline). The backup list in the Mine page
    // never shows these files — listFolderBackups admits .zip
    // archives only.
    val exportLog: () -> Unit = {
        val exportName = "jibo-log-" + java.text.SimpleDateFormat(
            "yyyyMMdd-HHmmss", java.util.Locale.US
        ).format(java.util.Date()) + ".txt"
        if (!Backup.folderSupported()) {
            exporter.launch(exportName)
        } else {
            scope.launch {
                val alreadyThere = withContext(Dispatchers.IO) {
                    Backup.folderHasExportedLog(context)
                }
                if (alreadyThere) {
                    Toast.makeText(
                        context,
                        "极播备份里已有日志，这次你选个地方放",
                        Toast.LENGTH_SHORT
                    ).show()
                    exporter.launch(exportName)
                    return@launch
                }
                val ok = withContext(Dispatchers.IO) {
                    var uri: android.net.Uri? = null
                    try {
                        val src = DiagLog.file(context)
                        if (!src.exists()) return@withContext false
                        val size = src.length()
                        uri = Backup.createFolderEntry(context, exportName, "text/plain")
                            ?: return@withContext false
                        val out = context.contentResolver.openOutputStream(uri!!, "wt")
                            ?: return@withContext false
                        out.use { o ->
                            src.inputStream().use { it.copyTo(o) }
                            o.flush()
                        }
                        var back = 0L
                        context.contentResolver.openInputStream(uri!!)?.use { ins ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val r = ins.read(buf)
                                if (r < 0) break
                                back += r
                            }
                        }
                        DiagLog.log("诊断", "日志导出校验：本地 $size B · 回读 $back B")
                        if (back != size) {
                            Backup.deleteFolderEntry(context, uri!!)
                            uri = null
                            false
                        } else {
                            Backup.publishFolderEntry(context, uri!!)
                            true
                        }
                    } catch (_: Exception) {
                        uri?.let { Backup.deleteFolderEntry(context, it) }
                        false
                    }
                }
                if (ok) logInFolder = true
                Toast.makeText(
                    context,
                    if (ok) "诊断日志已导出到 下载/${Backup.FOLDER_NAME}" else "导出失败",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = pageSidePadding())) {
        Spacer(Modifier.height(16.dp))
        Row {
            Text(
                "‹ 返回", color = MaterialTheme.colorScheme.primary, fontSize = 17.sp,
                modifier = Modifier.weight(1f)
                    .clickable { onBack() }
                    .padding(vertical = 4.dp)
            )
            TextButton(onClick = {
                // v0.14.4: copy the WHOLE log file (not just the
                // displayed tail) to the system clipboard.
                scope.launch {
                    val full = withContext(Dispatchers.IO) {
                        try {
                            val f = DiagLog.file(context)
                            if (f.exists()) f.readText() else text
                        } catch (_: Exception) {
                            text
                        }
                    }
                    if (full.isBlank()) {
                        Toast.makeText(context, "暂无日志可复制", Toast.LENGTH_SHORT).show()
                    } else {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
                            as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("极播诊断日志", full))
                        Toast.makeText(context, "日志已复制到剪贴板", Toast.LENGTH_SHORT).show()
                    }
                }
            }) {
                Text("复制全部", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp)
            }
            TextButton(onClick = { exportLog() }) {
                Text("导出", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp)
            }
            TextButton(onClick = {
                DiagLog.clear(context)
                DiagLog.log("诊断", "日志已清除")
                tick++
                Toast.makeText(context, "诊断日志已清除", Toast.LENGTH_SHORT).show()
            }) {
                Text("清除", color = MaterialTheme.colorScheme.error, fontSize = 15.sp)
            }
        }
        Text(
            "诊断日志", color = MaterialTheme.colorScheme.onSurface,
            fontSize = 22.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "纯本地记录，永不上传。出问题时导出发给 AI 分析：含版本/机型快照与启动、扫描、播放、SMB、Root、崩溃事件（不含密码与令牌）。",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
        )
        Spacer(Modifier.height(4.dp))
        Text(
            when {
                !Backup.folderSupported() -> "导出时选择保存位置。"
                logInFolder -> "「下载/极播备份」里已有日志，下次导出时可选保存位置，旧日志不会被盖掉。"
                else -> "导出会直接存到「下载/极播备份」。"
            },
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
        )
        Spacer(Modifier.height(12.dp))
        // Fixed-slot state branches (v0.12.3 discipline).
        when {
            !loaded -> Text(
                "正在加载…", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp
            )
            text.isBlank() -> Text(
                "暂无日志。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp
            )
            else -> SelectionContainer {
                Text(
                    text,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                )
            }
        }
    }
}
