package com.haodaer.cinema.mpv

import android.view.Surface
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Spike-only Kotlin facade over libjibompv.so (thin JNI bridge -> libmpv).
 * Lifecycle: create() -> setOption()* -> setStreamProvider() (optional)
 *            -> attachSurface() -> init() -> commands/properties -> destroy()
 *
 * v0.15.91 HANDLE-RACE SEAL (the switch-crash conviction): the
 * native handle used to be a bare Long that destroy() zeroed on
 * the release thread with no synchronisation, while other threads
 * (main-thread sampler / SR feedforward reading "container-fps"
 * and friends) fetched the bridge and called getters whenever
 * they liked. A getter landing after the zeroing — or in the
 * birth window before create() — passed handle 0 into JNI, whose
 * from() cast it to a NULL bridge_t* and dereferenced it:
 * SIGSEGV, fault addr 0x0, in nativeGetPropertyDouble (system
 * tombstone, 2026-11-07). Every native call now funnels through
 * a ReadWriteLock: calls run under the read lock; destroy() takes
 * the write lock ONLY to flip [dead] and detach the handle, then
 * runs nativeDestroy AFTER unlocking — so no native call can ever
 * overlap the destroy, yet the destroy never holds a lock across
 * mpv_terminate_destroy's thread joins (no lock-order deadlock
 * with the native event thread, which may itself call back into
 * getters). Calls on a dead/uncreated bridge are safe no-ops
 * returning defaults.
 */
class MpvBridge {

    private var handle: Long = 0
    private val gate = ReentrantReadWriteLock()

    /** Set under the write lock the moment teardown begins; every
     * funnelled call checks it under the read lock. */
    @Volatile
    private var dead = false

    /** Event sink; invoked from the native event thread. Format: see jibompv.c. */
    @Volatile
    var onEvent: ((String) -> Unit)? = null

    /** Called from native code (event thread). Do not rename: JNI looks it up. */
    fun onNativeEvent(text: String) {
        onEvent?.invoke(text)
    }

    fun create() {
        gate.write {
            check(!dead) { "bridge already destroyed" }
            check(handle == 0L) { "already created" }
            handle = nativeCreate()
            check(handle != 0L) { "mpv_create failed" }
        }
    }

    /** Round 7 probe A: pure libmpv call, must return instantly. */
    fun apiVersion(): Long = nativeApiVersion()

    /** Round 7 probe B: mpv_create on a raw pthread instead of this
     *  Java thread. False = the native-thread create ALSO blocked
     *  past the probe window (20 s). */
    fun createNativeThread(): Boolean {
        gate.write {
            check(!dead) { "bridge already destroyed" }
            check(handle == 0L) { "already created" }
            val h = nativeCreateNativeThread()
            if (h == -1L) return false
            check(h != 0L) { "mpv_create (native thread) failed" }
            handle = h
            return true
        }
    }

    /** Run [block] with the live native handle under the read
     * lock, or return [fallback] when the bridge is uncreated or
     * teardown has begun. This is the single funnel every native
     * call goes through. */
    private inline fun <T> withHandle(fallback: T, block: (Long) -> T): T {
        gate.read {
            val h = handle
            if (dead || h == 0L) return fallback
            return block(h)
        }
    }

    fun setOption(key: String, value: String): Int =
        withHandle(-1) { nativeSetOption(it, key, value) }

    fun setStreamProvider(provider: MpvStreamProvider) {
        withHandle(Unit) { nativeSetStreamProvider(it, provider) }
    }

    fun init(): Int = withHandle(-1) { nativeInit(it) }

    fun attachSurface(surface: Surface): Int =
        withHandle(-1) { nativeAttachSurface(it, surface) }

    fun detachSurface() {
        withHandle(Unit) { nativeDetachSurface(it) }
    }

    fun command(vararg args: String): Int =
        withHandle(-1) { nativeCommand(it, arrayOf(*args)) }

    fun loadFile(url: String): Int = command("loadfile", url)

    fun setPropertyString(key: String, value: String): Int =
        withHandle(-1) { nativeSetPropertyString(it, key, value) }

    fun setPropertyDouble(key: String, value: Double): Int =
        withHandle(-1) { nativeSetPropertyDouble(it, key, value) }

    fun getPropertyDouble(key: String): Double =
        withHandle(0.0) { nativeGetPropertyDouble(it, key) }

    fun getPropertyString(key: String): String? =
        withHandle(null) { nativeGetPropertyString(it, key) }

    fun observe(name: String, format: Int) {
        withHandle(Unit) { nativeObserve(it, name, format) }
    }

    fun observeDefaults() {
        observe("time-pos", FORMAT_DOUBLE)
        observe("duration", FORMAT_DOUBLE)
        observe("percent-pos", FORMAT_DOUBLE)
        observe("pause", FORMAT_FLAG)
        observe("eof-reached", FORMAT_FLAG)
        observe("speed", FORMAT_DOUBLE)
    }

    fun destroy() {
        val h: Long
        gate.write {
            if (dead) return
            dead = true
            h = handle
            handle = 0
        }
        // Outside the lock on purpose (see class doc): in-flight
        // calls have drained (the write lock waited for them), new
        // calls see dead and no-op, and the native teardown's own
        // thread joins can never deadlock against this lock.
        if (h != 0L) nativeDestroy(h)
    }

    private external fun nativeCreate(): Long
    private external fun nativeApiVersion(): Long
    private external fun nativeCreateNativeThread(): Long
    private external fun nativeSetOption(h: Long, key: String, value: String): Int
    private external fun nativeSetStreamProvider(h: Long, provider: MpvStreamProvider)
    private external fun nativeInit(h: Long): Int
    private external fun nativeAttachSurface(h: Long, surface: Surface): Int
    private external fun nativeDetachSurface(h: Long)
    private external fun nativeCommand(h: Long, args: Array<String>): Int
    private external fun nativeSetPropertyString(h: Long, key: String, value: String): Int
    private external fun nativeSetPropertyDouble(h: Long, key: String, value: Double): Int
    private external fun nativeObserve(h: Long, name: String, format: Int)
    private external fun nativeGetPropertyDouble(h: Long, name: String): Double
    private external fun nativeGetPropertyString(h: Long, name: String): String?
    private external fun nativeDestroy(h: Long)

    companion object {
        const val FORMAT_STRING = 1
        const val FORMAT_FLAG = 3
        const val FORMAT_INT64 = 4
        const val FORMAT_DOUBLE = 5

        /**
         * Round 3: loading moved OUT of the class initializer so the
         * harness can log between the two loads — round 2 showed the
         * startup chain stopping somewhere inside the old combined
         * "loadLibrary + mpv_create" step. libmpv first: libjibompv
         * has DT_NEEDED on it.
         */
        fun loadNative(log: (String) -> Unit) {
            log("S2a: loadLibrary(mpv)…")
            System.loadLibrary("mpv")
            log("S2b: libmpv loaded; loadLibrary(jibompv)…")
            System.loadLibrary("jibompv")
            log("S2c: libjibompv loaded")
        }
    }
}

/**
 * Byte source for the "jibo://" stream_cb protocol. Method signatures are
 * looked up from native code by name — do not rename or change them.
 * All methods are called from mpv's demuxer thread; implementations must be
 * thread-safe. streamOpen returns 0 on failure.
 */
interface MpvStreamProvider {
    fun streamOpen(uri: String): Long
    fun streamRead(handle: Long, buffer: ByteArray, length: Int): Int
    fun streamSeek(handle: Long, offset: Long): Long
    fun streamSize(handle: Long): Long
    fun streamClose(handle: Long)
}
