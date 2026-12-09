package com.haodaer.cinema

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import tv.danmaku.ijk.media.player.misc.IMediaDataSource
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer

/**
 * v0.14 data bridges that feed the IJK kernel.
 *
 * IJKPlayer's Java layer accepts a custom [IMediaDataSource] — a
 * positional readAt(position, buffer, offset, size) / getSize() /
 * close() triple that maps 1:1 onto this app's existing random-access
 * readers. That is the whole SMB bridge: no local HTTP proxy, no extra
 * socket layer; IJK's FFmpeg pulls bytes through the same
 * [SmbBufferedReader] (block cache + prefetch) the Exo kernel's
 * SmbDataSource already uses. Local SAF
 * (content://) items ride the same interface over a ParcelFileDescriptor.
 *
 * WebDAV / plain http(s) items do NOT use this bridge — IJK opens those
 * URLs natively (with the source's Authorization header), which also
 * keeps ffmpeg's own redirect handling in play.
 */

/**
 * SMB item → IMediaDataSource. Owns one SMB session (opened lazily on
 * first access); reads go through the plain [SmbBufferedReader], so a
 * dead transport surfaces as an IOException to IJK's native layer.
 */
class IjkSmbMediaDataSource(
    private val source: MediaSource,
    private val share: String,
    private val path: String
) : IMediaDataSource {

    private var session: SmbSession? = null
    private var reader: SmbBufferedReader? = null
    private var fileSize: Long = -1L

    @Synchronized
    private fun ensureOpen(): SmbBufferedReader {
        reader?.let { return it }
        val wp = path.replace('/', '\\')
        val ses = SmbNet.openShare(source, share)
        session = ses
        fileSize = ses.share.getFileInformation(wp).standardInformation.endOfFile
        val f = openSmbFile(ses, wp)
        // v0.13.1: v0.14's WIP passed a reopen callback here for
        // reconnect self-healing; that batch is rolled back and the
        // reader no longer accepts one — a dead transport surfaces
        // as an IOException from readAt, as with the Exo kernel.
        val r = SmbBufferedReader(f, fileSize)
        reader = r
        return r
    }

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        // SMB errors surface to IJK as IOException — exactly what its
        // native layer expects from a failing data source.
        return ensureOpen().readAt(position, buffer, offset, size)
    }

    @Synchronized
    override fun getSize(): Long {
        ensureOpen()
        return fileSize
    }

    @Synchronized
    override fun close() {
        reader = null
        try { session?.close() } catch (_: Exception) {}
        session = null
    }
}

/**
 * Local SAF item (content:// document URI) → IMediaDataSource over the
 * provider's file descriptor with positional FileChannel reads. Providers
 * that hand out a regular file (the normal DocumentsProvider behaviour)
 * seek perfectly; a pipe-like descriptor would just read as a stream
 * (getSize may then be -1 and IJK treats the input as unseekable — the
 * file still plays, only seeking degrades).
 */
class ContentMediaDataSource(
    context: Context,
    private val uri: Uri
) : IMediaDataSource {

    private val pfd: ParcelFileDescriptor =
        context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("无法打开本地文件")
    private val channel = FileInputStream(pfd.fileDescriptor).channel
    private val appContext = context.applicationContext
    private var cachedSize: Long = Long.MIN_VALUE

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        val sz = getSize()
        if (sz >= 0 && position >= sz) return -1
        val want = if (sz >= 0) minOf(size.toLong(), sz - position).toInt() else size
        val bb = ByteBuffer.wrap(buffer, offset, want)
        var total = 0
        while (bb.hasRemaining()) {
            val n = channel.read(bb, position + total)
            if (n < 0) break
            total += n
        }
        return if (total == 0) -1 else total
    }

    @Synchronized
    override fun getSize(): Long {
        if (cachedSize != Long.MIN_VALUE) return cachedSize
        var sz = -1L
        try {
            val st = Os.fstat(pfd.fileDescriptor)
            if (st.st_size > 0) sz = st.st_size
        } catch (_: Exception) {}
        if (sz < 0) {
            try {
                appContext.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                    ?.use { c ->
                        if (c.moveToFirst()) {
                            val idx = c.getColumnIndex(OpenableColumns.SIZE)
                            if (idx >= 0 && !c.isNull(idx)) sz = c.getLong(idx)
                        }
                    }
            } catch (_: Exception) {}
        }
        cachedSize = sz
        return sz
    }

    @Synchronized
    override fun close() {
        try { channel.close() } catch (_: Exception) {}
        try { pfd.close() } catch (_: Exception) {}
    }
}
