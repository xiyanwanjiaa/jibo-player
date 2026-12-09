package com.haodaer.cinema.core

import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * v0.14.3 diagnostic log — designed to be handed to an AI (or a
 * human) when something misbehaves. One rolling plain-text file in
 * the app's private directory (filesDir/diag_log.txt, ~2MB cap,
 * oldest segment truncated past the cap), never uploaded anywhere,
 * no network behavior of any kind.
 *
 * Format: each app session opens with a snapshot header block (app
 * version, device, Android, root state, key settings — conclusions
 * and parameters only, NEVER secret values: no SMB passwords, no
 * ASSRT token), then timestamped event lines
 * `[MM-dd HH:mm:ss][标签] 内容`.
 *
 * Writes are fire-and-forget: log() formats the line and hands it to
 * a single background executor with an append-mode stream, so a call
 * on the playback open path costs a string format and a queue offer,
 * never disk I/O. Every entry point is guarded — a logging failure
 * must be invisible to the feature being logged.
 */
object DiagLog {
    private const val FILE_NAME = "diag_log.txt"
    private const val CAP_BYTES = 2L * 1024 * 1024
    private const val KEEP_BYTES = 1L * 1024 * 1024
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "diaglog").apply { isDaemon = true }
    }
    private val tsFmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA)
    @Volatile private var appCtx: Context? = null
    private var writesSinceTrim = 0

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    /** Session start: snapshot header + a 启动 event. Call once from
     * the Application class.
     * [themeName] is supplied by the app (core must not depend on the
     * app's Compose theme registry); null prints "?". */
    fun start(context: Context, themeName: String? = null) {
        appCtx = context.applicationContext
        try {
            val pi = try {
                context.packageManager.getPackageInfo(context.packageName, 0)
            } catch (_: Exception) { null }
            val ver = pi?.let { "${it.versionName} (vc${it.longVersionCode})" } ?: "?"
            val kernel = try { when (Prefs.kernel(context)) { 1 -> "IJK"; 2 -> "MPV"; else -> "Exo" } } catch (_: Exception) { "?" }
            val decoder = try { Prefs.decoderMode(context) } catch (_: Exception) { -1 }
            // v0.14.5: the header used to print the raw pref code
            // （解码档=0), which reads as a riddle in a pasted log.
            // Same order as PlayerActivity's DECODER_LABELS.
            val decoderName = listOf("硬件+", "硬件", "软件+", "软件")
                .getOrElse(decoder) { "码$decoder" }
            val theme = themeName ?: "?"
            val rootOn = try { Prefs.rootPerfEnabled(context) } catch (_: Exception) { false }
            val tunnel = try { Prefs.tunnelingEnabled(context) } catch (_: Exception) { false }
            val wifi = try { Prefs.wifiLockEnabled(context) } catch (_: Exception) { false }
            val header = buildString {
                append("\n===== 会话开始 =====\n")
                append("App 版本：极播 ").append(ver).append('\n')
                append("机型：").append(Build.BRAND).append(' ').append(Build.MODEL)
                    .append("（").append(Build.DEVICE).append("）\n")
                append("安卓：Android ").append(Build.VERSION.RELEASE)
                    .append("（API ").append(Build.VERSION.SDK_INT).append("）\n")
                append("Root 状态：").append(RootReader.state.name)
                    .append("（开关 ").append(if (rootOn) "开" else "关").append("）\n")
                append("关键设置：内核=").append(kernel)
                    .append("，解码档=").append(decoderName)
                    .append("，隧道=").append(if (tunnel) "开" else "关")
                    .append("，WiFi 保活=").append(if (wifi) "开" else "关")
                    .append("，主题=").append(theme).append('\n')
            }
            enqueue(context, header)
            log("启动", "App 启动")
        } catch (_: Exception) {
        }
    }

    /** One event line. Safe to call from any thread, any state. */
    fun log(tag: String, msg: String) {
        val ctx = appCtx ?: return
        try {
            val line = "[${tsFmt.format(Date())}][$tag] $msg\n"
            enqueue(ctx, line)
        } catch (_: Exception) {
        }
    }

    /** Synchronous append — ONLY for the crash handler, where the
     * process is about to die and the async writer might not flush.
     * Writes the same line format directly. */
    fun logNow(tag: String, msg: String) {
        val ctx = appCtx ?: return
        try {
            file(ctx).appendText("[${tsFmt.format(Date())}][$tag] $msg\n")
        } catch (_: Exception) {
        }
    }

    private fun enqueue(context: Context, text: String) {
        writer.execute {
            try {
                val f = file(context)
                f.appendText(text)
                // Rolling cap: checked every ~200 writes so the check
                // itself costs nothing measurable; keeps the newest
                // ~1MB, cut at a line boundary.
                if (++writesSinceTrim >= 200) {
                    writesSinceTrim = 0
                    if (f.length() > CAP_BYTES) {
                        val bytes = f.readBytes()
                        var cut = bytes.size - KEEP_BYTES.toInt()
                        while (cut < bytes.size && bytes[cut] != '\n'.code.toByte()) cut++
                        if (cut < bytes.size) cut++
                        val tail = bytes.copyOfRange(cut.coerceIn(0, bytes.size), bytes.size)
                        val tmp = File(context.filesDir, "$FILE_NAME.tmp")
                        tmp.writeBytes("（旧日志已按 2MB 上限滚动截断）\n".toByteArray() + tail)
                        tmp.renameTo(f)
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    /** Newest [maxBytes] of the log for the viewer page (blocking IO —
     * call off the main thread). */
    fun readTail(context: Context, maxBytes: Int = 96 * 1024): String {
        return try {
            val f = file(context)
            if (!f.exists()) return ""
            val bytes = f.readBytes()
            if (bytes.size <= maxBytes) String(bytes)
            else {
                var start = bytes.size - maxBytes
                while (start < bytes.size && bytes[start] != '\n'.code.toByte()) start++
                if (start < bytes.size) start++
                "（只显示最近部分，全文请导出）\n" + String(bytes, start, bytes.size - start)
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun clear(context: Context) {
        writer.execute {
            try { file(context).delete() } catch (_: Exception) {}
        }
    }
}
