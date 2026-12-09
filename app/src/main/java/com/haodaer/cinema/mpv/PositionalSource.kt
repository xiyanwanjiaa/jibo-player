package com.haodaer.cinema.mpv

import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Minimal positional byte source. This is the seam where, in the real
 * integration, SmbBufferedReader (Smb.kt) gets adapted: it already performs
 * block-cached positional reads for Exo/IJK, so an SMB implementation of
 * this interface is a thin wrapper. The spike backs it with a local file.
 *
 * readAt returns bytes read (>0), 0 at EOF, <0 on error.
 */
interface PositionalSource {
    fun size(): Long
    fun readAt(position: Long, buffer: ByteArray, length: Int): Int
    fun close()
}

class FilePositionalSource(file: File) : PositionalSource {
    private val raf = RandomAccessFile(file, "r")
    private val len = raf.length()

    @Synchronized
    override fun size(): Long = len

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, length: Int): Int {
        if (position >= len) return 0
        raf.seek(position)
        val want = minOf(length.toLong(), len - position).toInt()
        return raf.read(buffer, 0, want)
    }

    @Synchronized
    override fun close() = raf.close()
}

/** Adapts a PositionalSource factory to the stream_cb provider contract. */
class SourceStreamProvider(
    private val factory: () -> PositionalSource?
) : MpvStreamProvider {

    private class Stream(val source: PositionalSource) {
        @Volatile var pos: Long = 0
    }

    private val ids = AtomicLong(1)
    private val streams = ConcurrentHashMap<Long, Stream>()

    override fun streamOpen(uri: String): Long {
        val src = factory() ?: return 0
        val id = ids.getAndIncrement()
        streams[id] = Stream(src)
        return id
    }

    override fun streamRead(handle: Long, buffer: ByteArray, length: Int): Int {
        val st = streams[handle] ?: return -1
        val n = st.source.readAt(st.pos, buffer, length)
        if (n > 0) st.pos += n
        return n
    }

    override fun streamSeek(handle: Long, offset: Long): Long {
        val st = streams[handle] ?: return -1
        st.pos = offset
        return st.pos
    }

    override fun streamSize(handle: Long): Long = streams[handle]?.source?.size() ?: -1

    override fun streamClose(handle: Long) {
        streams.remove(handle)?.source?.close()
    }
}
