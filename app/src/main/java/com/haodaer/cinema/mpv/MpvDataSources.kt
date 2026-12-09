package com.haodaer.cinema.mpv

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import com.haodaer.cinema.MediaSource
import com.haodaer.cinema.SmbBufferedReader
import com.haodaer.cinema.SmbNet
import com.haodaer.cinema.SmbSession
import com.haodaer.cinema.openSmbFile
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer

/**
 * v0.15 data bridges that feed the mpv kernel.
 *
 * mpv's stream_cb protocol wants exactly the [PositionalSource]
 * triple (size / readAt / close), and this app already maintains
 * positional readers for the other two kernels — so SMB rides the
 * same [SmbBufferedReader] (block cache + prefetch) the Exo
 * SmbDataSource and the IJK IMediaDataSource both use, and local
 * SAF files ride the same ParcelFileDescriptor channel reads as
 * the IJK ContentMediaDataSource. No local HTTP proxy anywhere.
 *
 * Contract conversion: the shared readers speak MediaPlayer
 * conventions (-1 = EOF, IOException = error); [PositionalSource]
 * wants >0 = bytes, 0 = EOF, <0 = error, and must never throw
 * across the JNI boundary — both classes convert at the seam.
 */

/** SMB item → PositionalSource over the shared buffered reader. */
class SmbPositionalSource(
    private val source: MediaSource,
    private val share: String,
    private val path: String
) : PositionalSource {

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
        val r = SmbBufferedReader(f, fileSize)
        reader = r
        return r
    }

    @Synchronized
    override fun size(): Long = try {
        ensureOpen()
        fileSize
    } catch (_: Exception) {
        -1L
    }

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, length: Int): Int {
        if (length == 0) return 0
        return try {
            val n = ensureOpen().readAt(position, buffer, 0, length)
            if (n < 0) 0 else n // shared reader's -1 is EOF here
        } catch (_: Exception) {
            -1 // error: stream_cb aborts the read, mpv reports it
        }
    }

    @Synchronized
    override fun close() {
        reader = null
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
    }
}

/** Local SAF item (content:// document URI) → PositionalSource. */
class ContentPositionalSource(
    context: Context,
    private val uri: Uri
) : PositionalSource {

    private val pfd: ParcelFileDescriptor =
        context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("无法打开本地文件")
    private val channel = FileInputStream(pfd.fileDescriptor).channel
    private val appContext = context.applicationContext
    private var cachedSize: Long = Long.MIN_VALUE

    @Synchronized
    override fun size(): Long {
        if (cachedSize != Long.MIN_VALUE) return cachedSize
        var sz = -1L
        try {
            val st = Os.fstat(pfd.fileDescriptor)
            if (st.st_size > 0) sz = st.st_size
        } catch (_: Exception) {
        }
        if (sz < 0) {
            try {
                appContext.contentResolver.query(
                    uri, arrayOf(OpenableColumns.SIZE), null, null, null
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val idx = c.getColumnIndex(OpenableColumns.SIZE)
                        if (idx >= 0 && !c.isNull(idx)) sz = c.getLong(idx)
                    }
                }
            } catch (_: Exception) {
            }
        }
        cachedSize = sz
        return sz
    }

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, length: Int): Int {
        if (length == 0) return 0
        return try {
            val sz = size()
            if (sz >= 0 && position >= sz) return 0
            val want = if (sz >= 0) minOf(length.toLong(), sz - position).toInt() else length
            val bb = ByteBuffer.wrap(buffer, 0, want)
            var total = 0
            while (bb.hasRemaining()) {
                val n = channel.read(bb, position + total)
                if (n < 0) break
                total += n
            }
            total // 0 at EOF, per PositionalSource contract
        } catch (_: Exception) {
            -1
        }
    }

    @Synchronized
    override fun close() {
        try {
            channel.close()
        } catch (_: Exception) {
        }
        try {
            pfd.close()
        } catch (_: Exception) {
        }
    }
}
