package com.haodaer.cinema.core

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * v0.12.1 hotfix diagnostic: record the previous run's uncaught exception
 * to filesDir/last_crash.txt so a crash that leaves no other trace can be
 * identified on the NEXT launch (MainActivity surfaces it in a dialog the
 * user can screenshot). The handler always chains to the previously
 * installed handler, so system/MIUI crash reporting is unaffected.
 */
object CrashLog {
    private const val FILE_NAME = "last_crash.txt"
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val sw = StringWriter()
                error.printStackTrace(PrintWriter(sw))
                val text = buildString {
                    append("thread=").append(thread.name).append('\n')
                    append("time=").append(System.currentTimeMillis()).append('\n')
                    append(sw.toString())
                }
                File(appContext.filesDir, FILE_NAME).writeText(text)
                // v0.14.3: mirror a one-line summary into the
                // diagnostic log — synchronously, the process is
                // about to die and the async writer may not flush.
                DiagLog.logNow(
                    "崩溃",
                    "未捕获异常 ${error.javaClass.name}: ${error.message ?: ""} @ " +
                        (error.stackTrace.firstOrNull()?.toString() ?: "")
                )
            } catch (_: Throwable) {
                // Never let the crash reporter crash the crash.
            }
            prev?.uncaughtException(thread, error)
        }
    }

    /**
     * v0.14: native crashes (e.g. inside a decoder or libmpv-style
     * native stack) never reach the Java uncaught-exception handler —
     * the process just dies. ApplicationExitInfo (API 30+) keeps a
     * system-side record; on each launch we fold any NEW native-crash
     * exits into the same last_crash.txt pipeline so the existing
     * next-launch dialog surfaces them too. A watermark preference
     * remembers the newest exit already reported, so an old crash is
     * never re-reported on every launch. Runs on a background thread;
     * never blocks startup.
     */
    fun checkNativeExits(context: Context) {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        val appContext = context.applicationContext
        Thread {
            try {
                val am = appContext.getSystemService(Context.ACTIVITY_SERVICE)
                    as? android.app.ActivityManager ?: return@Thread
                val prefs = appContext.getSharedPreferences("crashlog", Context.MODE_PRIVATE)
                val seen = prefs.getLong("native_exit_seen", 0L)
                val exits = am.getHistoricalProcessExitReasons(appContext.packageName, 0, 5)
                var newest = seen
                for (info in exits) {
                    if (info.timestamp > newest) newest = info.timestamp
                    if (info.timestamp <= seen) continue
                    if (info.reason != android.app.ApplicationExitInfo.REASON_CRASH_NATIVE &&
                        info.reason != android.app.ApplicationExitInfo.REASON_CRASH
                    ) continue
                    // Don't overwrite an unreported Java crash — append.
                    val existing = peek(appContext)
                    if (existing != null && existing.contains("time=${info.timestamp}")) continue
                    // v0.15.87 black box: capture the fields that
                    // actually identify a native teardown crash —
                    // status carries the killing signal for
                    // CRASH_NATIVE (its trace stream is null on
                    // most builds, so the .85-era Edge S exits left
                    // only "reason=5" and no way to tell SIGSEGV
                    // from SIGABRT after the fact).
                    val signalName = when (info.status) {
                        6 -> "SIGABRT"
                        7 -> "SIGBUS"
                        9 -> "SIGKILL"
                        11 -> "SIGSEGV"
                        else -> if (info.status != 0) "signal ${info.status}" else ""
                    }
                    var traceText: String? = null
                    try {
                        traceText = info.traceInputStream?.bufferedReader()?.readText()
                    } catch (_: Exception) {
                    }
                    val text = buildString {
                        append("native-exit=").append(
                            if (info.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE)
                                "REASON_CRASH_NATIVE" else "REASON_CRASH"
                        ).append('\n')
                        append("time=").append(info.timestamp).append('\n')
                        append("process=").append(info.processName).append('\n')
                        append("pid=").append(info.pid).append('\n')
                        append("status=").append(info.status)
                        if (signalName.isNotEmpty()) append(" (").append(signalName).append(')')
                        append('\n')
                        append("importance=").append(info.importance).append('\n')
                        append("description=").append(info.description ?: "").append('\n')
                        if (!traceText.isNullOrBlank()) {
                            append("--- tombstone (truncated) ---\n")
                            append(traceText.take(16000))
                        }
                    }
                    val f = File(appContext.filesDir, FILE_NAME)
                    if (existing.isNullOrBlank()) {
                        f.writeText(text)
                    } else {
                        f.writeText((existing + "\n=====\n" + text).takeLast(65536))
                    }
                    // v0.14.3: mirror into the diagnostic log too.
                    // v0.15.87: the mirror now carries the signal
                    // and, when the system provides one, a bounded
                    // trace excerpt — the exported diag log is what
                    // actually reaches analysis, last_crash.txt only
                    // shows in the launch dialog.
                    DiagLog.log(
                        "崩溃",
                        "系统记录的异常退出 reason=${info.reason}" +
                            (if (signalName.isNotEmpty()) " status=${info.status}($signalName)" else "") +
                            " desc=${info.description ?: ""}"
                    )
                    if (!traceText.isNullOrBlank()) {
                        DiagLog.log("崩溃", "退出堆栈（节选）：\n" + traceText.take(16000))
                    }
                    // v0.15.89: the ExitInfo trace never contains
                    // the native crashing thread (field-proven on
                    // .87/.88: managed bystanders only). The real
                    // tombstone lives in /data/tombstones, root-only.
                    // Register a pending pull; RootReader settles it
                    // the moment root becomes available (it is
                    // essentially never available at this launch).
                    if (info.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE) {
                        prefs.edit()
                            .putInt("tombstone_pending_pid", info.pid)
                            .putLong("tombstone_pending_time", info.timestamp)
                            .apply()
                        DiagLog.log("崩溃", "已登记 tombstone 待摘录 pid=${info.pid}（root 可用时自动读取）")
                        if (RootReader.state == RootReader.State.AVAILABLE) {
                            RootReader.pullPendingTombstone(appContext)
                        }
                    }
                }
                if (newest != seen) {
                    prefs.edit().putLong("native_exit_seen", newest).apply()
                }
            } catch (_: Throwable) {
                // Diagnostics must never break the app.
            }
        }.start()
    }

    /** v0.15.89: (pid, timestamp) of a native crash whose system
     * tombstone excerpt is still owed, or null. RootReader reads
     * this once root is available. */
    fun pendingTombstone(context: Context): Pair<Int, Long>? {
        val prefs = context.applicationContext
            .getSharedPreferences("crashlog", Context.MODE_PRIVATE)
        val t = prefs.getLong("tombstone_pending_time", 0L)
        if (t <= 0L) return null
        return prefs.getInt("tombstone_pending_pid", 0) to t
    }

    /** v0.15.89: settle a pending tombstone pull. A non-empty
     * [fileLabel] + [excerpt] means the real native backtrace was
     * captured: it joins last_crash.txt and mirrors (bounded) into
     * the diagnostic log. A null excerpt records the miss (file
     * rotated away or never written) so the trail stays honest. */
    fun storeTombstoneExcerpt(context: Context, fileLabel: String, excerpt: String?) {
        val appContext = context.applicationContext
        try {
            val prefs = appContext.getSharedPreferences("crashlog", Context.MODE_PRIVATE)
            prefs.edit()
                .remove("tombstone_pending_pid")
                .remove("tombstone_pending_time")
                .apply()
            if (!excerpt.isNullOrBlank()) {
                // One-line verdict first: the signal line, the
                // recorded cause and the top three backtrace
                // frames, so the culprit .so is visible even in a
                // quick skim of the exported log.
                val lines = excerpt.lineSequence().map { it.trim() }.toList()
                val sigLine = lines.firstOrNull { it.startsWith("signal ") } ?: ""
                val causeLine = lines.firstOrNull { it.startsWith("Cause:") } ?: ""
                val frames = lines.filter { it.startsWith("#0") || it.startsWith("#1") }
                    .take(3)
                    .map { it.replace(Regex("\\s+"), " ") }
                val summary = buildString {
                    append("tombstone 摘要：")
                    if (sigLine.isNotEmpty()) append(sigLine).append(' ')
                    if (causeLine.isNotEmpty()) append(causeLine).append(' ')
                    if (frames.isNotEmpty()) append(frames.joinToString(" | "))
                }
                DiagLog.log("崩溃", summary)
                val section = "tombstone-file=$fileLabel\n" + excerpt.take(14000)
                val f = File(appContext.filesDir, FILE_NAME)
                val existing = peek(appContext)
                if (existing.isNullOrBlank()) {
                    f.writeText(section)
                } else {
                    f.writeText((existing + "\n=====\n" + section).takeLast(65536))
                }
                DiagLog.log("崩溃", "tombstone 摘录（$fileLabel）：\n" + excerpt.take(14000))
            } else {
                DiagLog.log("崩溃", "tombstone 摘录：未找到匹配的系统 tombstone（可能已轮转）")
            }
        } catch (_: Throwable) {
            // Diagnostics must never break the app.
        }
    }

    /** The recorded crash report, or null when the previous run exited cleanly. */
    fun peek(context: Context): String? {
        val f = File(context.filesDir, FILE_NAME)
        if (!f.isFile) return null
        return try {
            f.inputStream().use { String(it.readBytes().takeLast(65536).toByteArray(), Charsets.UTF_8) }.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    fun clear(context: Context) {
        try {
            File(context.filesDir, FILE_NAME).delete()
        } catch (_: Exception) {
        }
    }

    // v0.12.2: the launch dialog shows the recorded text verbatim (full
    // stack, scrollable). The v0.12.1 summarize() helper was removed: its
    // app-frame filter produced a two-line dialog for the 0.12.1 incident
    // (exception header + one JDK frame) and hid whether the trace even
    // contained app frames — the full text is the evidence, unfiltered.
}
