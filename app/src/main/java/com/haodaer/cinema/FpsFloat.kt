package com.haodaer.cinema

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.haodaer.cinema.core.Prefs

/**
 * v0.16.3: the standalone frame-rate window — a small draggable
 * panel, separate from the performance HUD, showing the REAL
 * measured output frame rate of the running kernel:
 *  - Exo: the per-frame metadata-listener counter the page already
 *    integrates (PlayerActivity.updateFps), analytics offset as
 *    backup — frames the renderer actually presented;
 *  - MPV: mpv's own estimated-vf-fps (the video filter/output
 *    chain's measured rate);
 *  - IJK: the native pipeline's video-output frames per second.
 * The stream's nominal/container rate is NEVER shown here — when
 * a kernel exposes no live figure the window says 「不可读」, and
 * while paused it says 「已暂停」 instead of freezing a stale
 * number. Toggle + dragged position persist via Prefs (one slot
 * shared by all three player pages, like the HUD's position).
 *
 * The window owns no timers: each player page calls [tick] from
 * its existing 1 s sampler, so nothing leaks past onDestroy.
 */
class FpsFloatWindow(
    private val activity: Activity,
    private val root: FrameLayout,
    /** Live measured output fps, or null when unreadable right now. */
    private val fpsProvider: () -> Float?,
    /** True while frames are actually being presented. */
    private val playingProvider: () -> Boolean
) {
    var on: Boolean = Prefs.fpsHudOn(activity)
        private set

    /** v0.16.6: modal hold — while a panel/dialog floats above the
     * player page, the host suppresses this window too (same rule
     * as the performance HUD); applyVisibility and tick honour it. */
    var suppressed: Boolean = false

    private fun dp(v: Int): Int =
        (v * activity.resources.displayMetrics.density).toInt()

    private val valueText = TextView(activity).apply {
        setTextColor(Color.WHITE)
        textSize = 19f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        text = "—"
    }

    val box: LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        isClickable = false
        isFocusable = false
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(0x7A000000)
        }
        setPadding(dp(12), dp(7), dp(12), dp(8))
        addView(TextView(activity).apply {
            setTextColor(0xFFB9C2CC.toInt())
            textSize = 10.5f
            text = "实际帧率"
            isClickable = false
            isFocusable = false
        })
        addView(valueText)
        minimumWidth = dp(86)
    }

    init {
        root.addView(box, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply { topMargin = dp(14); rightMargin = dp(14) })
        // Default spot: top-right below the top bar (the HUD owns
        // the top-left); a dragged position restores from Prefs.
        val pos = Prefs.fpsHudPos(activity)
        box.translationX = pos?.first ?: 0f
        box.translationY = pos?.second ?: dp(110).toFloat()
        installDrag()
        applyVisibility()
    }

    fun toggle() {
        on = !on
        Prefs.setFpsHudOn(activity, on)
        applyVisibility()
    }

    fun applyVisibility() {
        box.visibility =
            if (on && !suppressed && !activity.isInPictureInPictureMode)
                View.VISIBLE else View.GONE
    }

    /** One sampler beat: re-clamp into the root (rotation can strand
     * a restored position off-screen) and repaint the value. */
    fun tick() {
        if (!on) return
        if (suppressed) {
            box.visibility = View.GONE
            return
        }
        if (activity.isInPictureInPictureMode) {
            box.visibility = View.GONE
            return
        }
        box.visibility = View.VISIBLE
        clampIntoRoot()
        valueText.text = when {
            !playingProvider() -> "已暂停"
            else -> fpsProvider()?.let {
                if (it > 0f) String.format("%.1f fps", it) else "不可读"
            } ?: "不可读"
        }
    }

    private fun clampIntoRoot() {
        if (box.width <= 0 || root.width <= 0) return
        val minX = -box.left + dp(6)
        val maxX = root.width - box.width - box.left - dp(6)
        val minY = -box.top + dp(6)
        val maxY = root.height - box.height - box.top - dp(6)
        if (maxX >= minX) box.translationX = box.translationX.coerceIn(minX.toFloat(), maxX.toFloat())
        if (maxY >= minY) box.translationY = box.translationY.coerceIn(minY.toFloat(), maxY.toFloat())
    }

    /** Same drag contract as the performance HUD: the window eats
     * its own touches, clamps to the root on every move and
     * persists the position on release. */
    private fun installDrag() {
        var downRawX = 0f
        var downRawY = 0f
        var startTX = 0f
        var startTY = 0f
        box.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX
                    downRawY = e.rawY
                    startTX = v.translationX
                    startTY = v.translationY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    v.translationX = startTX + e.rawX - downRawX
                    v.translationY = startTY + e.rawY - downRawY
                    clampIntoRoot()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    Prefs.setFpsHudPos(activity, v.translationX, v.translationY)
                    true
                }
                else -> false
            }
        }
    }
}
