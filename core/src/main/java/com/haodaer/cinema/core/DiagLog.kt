package com.haodaer.cinema.core

import android.content.Context
import android.os.Build
import java.io.File
import java.io.RandomAccessFile
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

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
    // Bug-hunt C12 / TV F21: bounded queue (a log storm drops lines
    // instead of eating memory; the drop count is written into the
    // log itself) and an immutable formatter (SimpleDateFormat is
    // not thread-safe and log() formats on the calling thread).
    private val dropped = AtomicLong(0)
    private val writer = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(512)
    ) { r -> Thread(r, "diaglog").apply { isDaemon = true } }.apply {
        setRejectedExecutionHandler { _, _ -> dropped.incrementAndGet() }
    }
    private val tsFmt = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.CHINA)
    private fun now(): String = tsFmt.format(LocalDateTime.now())
    /** One line is capped so a single huge message cannot blow the
     * file far past its rolling cap between trims. */
    private fun capMsg(msg: String): String =
        if (msg.length <= 8192) msg else msg.take(8192) + "…（截断）"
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
            val line = "[${now()}][$tag] ${capMsg(msg)}\n"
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
            file(ctx).appendText("[${now()}][$tag] ${capMsg(msg)}\n")
        } catch (_: Exception) {
        }
    }

    private fun enqueue(context: Context, text: String) {
        writer.execute {
            try {
                val f = file(context)
                val d = dropped.getAndSet(0)
                if (d > 0) f.appendText("[${now()}][日志] 队列满，已丢弃 $d 行\n")
                f.appendText(text)
                // Rolling cap: checked every ~200 writes so the check
                // itself costs nothing measurable; keeps the newest
                // ~1MB, cut at a line boundary.
                if (++writesSinceTrim >= 200) {
                    writesSinceTrim = 0
                    if (f.length() > CAP_BYTES) trimToTail(context, f)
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
            // Tail read only: never load the whole file (it can be
            // far past cap if a writer ran away before a trim).
            RandomAccessFile(f, "r").use { raf ->
                val len = raf.length()
                val want = minOf(len, maxBytes.toLong()).toInt()
                val bytes = ByteArray(want)
                raf.seek(len - want)
                raf.readFully(bytes)
                if (len <= maxBytes) String(bytes, Charsets.UTF_8)
                else {
                    var start = 0
                    while (start < bytes.size && bytes[start] != '\n'.code.toByte()) start++
                    if (start < bytes.size) start++
                    "（只显示最近部分，全文请导出）\n" +
                        String(bytes, start, bytes.size - start, Charsets.UTF_8)
                }
            }
        } catch (_: Exception) {
            ""
        }
    }

    /** Streaming rolling trim: copy only the newest [KEEP_BYTES]
     * (cut at a line boundary) to a temp file and rename over. */
    private fun trimToTail(context: Context, f: File) {
        val tmp = File(context.filesDir, "$FILE_NAME.tmp")
        RandomAccessFile(f, "r").use { raf ->
            val len = raf.length()
            var start = (len - KEEP_BYTES).coerceAtLeast(0)
            raf.seek(start)
            // Advance to just past the next newline.
            var b = raf.read()
            while (b != -1 && b != '\n'.code) { start++; b = raf.read() }
            if (b == '\n'.code) start++
            raf.seek(start)
            tmp.outputStream().use { out ->
                out.write("（旧日志已按 2MB 上限滚动截断）\n".toByteArray(Charsets.UTF_8))
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = raf.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
        }
        if (!tmp.renameTo(f)) {
            try { tmp.delete() } catch (_: Exception) {}
        }
    }

    fun clear(context: Context) {
        writer.execute {
            try { file(context).delete() } catch (_: Exception) {}
        }
    }
}
