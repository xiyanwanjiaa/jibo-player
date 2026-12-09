package com.haodaer.cinema

import android.content.Context
import android.net.wifi.WifiManager

/**
 * Network-playback helpers.
 *
 * v0.13.1 note: this file also carried v0.13's NextPreloader
 * (next-item head warming). That batch is rolled back — the object
 * and its PlayerActivity trigger points are removed; only the
 * Wi-Fi keep-alive below survives, since it never touches the read
 * path and the user can switch it off.
 */

/**
 * v0.13 Wi-Fi keep-alive for network playback.
 *
 * While a network item is playing, PlayerActivity holds a
 * WIFI_MODE_FULL_HIGH_PERF WifiLock (keeps the radio in its high
 * performance state instead of dozing between bursts — the classic
 * cause of LAN stalls when the screen is off or the player sits in
 * the background) plus a MulticastLock (SMB/NAS discovery and some
 * NAS wake/announce traffic is multicast; Android drops multicast
 * packets without it).
 *
 * Both locks are non-reference-counted and every acquire/release is
 * funnelled through [update], which is idempotent: calling it with
 * the same want-state twice never double-acquires or double-releases.
 * Release points (all wired in PlayerActivity): pause, timeline end
 * (STATE_ENDED), switching to a local item, and onDestroy. The stats
 * loop re-evaluates every second while playing, so a resume after
 * pause re-acquires without extra plumbing.
 */
class WifiKeepAlive(context: Context) {
    private val appContext = context.applicationContext
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    /** Idempotent: [want] = true ensures both locks are held, false releases both. */
    @Synchronized
    fun update(want: Boolean) {
        if (want) acquire() else release()
    }

    @Suppress("DEPRECATION") // WIFI_MODE_FULL_HIGH_PERF: deprecated in API 29 only
    // because WifiLock itself is legacy; it remains the documented way to keep
    // a high-performance Wi-Fi connection for streaming, and works on the
    // target device (API 34).
    private fun acquire() {
        try {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            if (wifiLock == null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "cinema:playback")
                    .apply { setReferenceCounted(false) }
            }
            if (wifiLock?.isHeld != true) wifiLock?.acquire()
            if (multicastLock == null) {
                multicastLock = wm.createMulticastLock("cinema:lan")
                    .apply { setReferenceCounted(false) }
            }
            if (multicastLock?.isHeld != true) multicastLock?.acquire()
        } catch (_: Exception) {
            // A denied/failed lock must never break playback itself.
        }
    }

    private fun release() {
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
        try { if (multicastLock?.isHeld == true) multicastLock?.release() } catch (_: Exception) {}
        wifiLock = null
        multicastLock = null
    }
}
