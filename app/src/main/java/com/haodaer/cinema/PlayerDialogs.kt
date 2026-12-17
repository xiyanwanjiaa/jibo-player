package com.haodaer.cinema
import com.haodaer.cinema.core.Prefs

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.GridView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView

/**
 * v0.15.26: the player pages' own dialog skin. The stock AlertDialog
 * face (system grey, system buttons) clashed with the app's flat dark
 * panels; these builders render the same dialogs — same titles, same
 * items, same callbacks — in the app's own panel language: dark
 * rounded sheet, theme-accent highlight for the current choice,
 * generous flat rows. Behaviour parity with the AlertDialog originals:
 * picking a row dismisses first, then runs the callback; dialogs stay
 * cancelable.
 */
/**
 * v0.16.6: implemented by the three player pages. While any modal
 * sheet floats above the player, the page holds its performance
 * HUD (and fps window) down — the windows used to shine through
 * beside the sheet (user field report, 2026-12-10). PlayerDialogs
 * reports every show/dismiss to the host; pages also report their
 * own hand-built dialogs through the same pair.
 */
/**
 * v0.16.8: HUD Y clamp that cannot throw. coerceIn(min, max)
 * raises IllegalArgumentException on an EMPTY range, and the
 * v0.16.6 top-bar floor (min = 62dp) can exceed the computed max
 * while a layout is unsettled (rotation / first frame, where max
 * comes out 0) — that crashed updateHudVisibility in the field
 * on 2026-12-10 ("Cannot coerce value to an empty range: maximum
 * 0.0 is less than minimum 201.0"). An empty range parks the
 * panel AT the floor; the next settled pass re-clamps properly.
 */
internal fun clampHudY(value: Float, floor: Float, max: Float): Float =
    if (max >= floor) value.coerceIn(floor, max) else floor

interface ModalHudHost {
    fun onModalShown()
    fun onModalHidden()
}

object PlayerDialogs {

    private const val PANEL = 0xF21B1E24.toInt()

    /** v0.16.6: pair a dialog with the host page's modal hold —
     * shown now, released on dismiss (any path: pick, button,
     * back, outside touch). Nested sheets nest the count. */
    private fun trackModal(a: Activity, dlg: Dialog) {
        val host = a as? ModalHudHost ?: return
        host.onModalShown()
        dlg.setOnDismissListener { host.onModalHidden() }
    }
    private const val TEXT = 0xFFF2F4F8.toInt()
    private const val SUB = 0xFFB9C0CC.toInt()

    private fun dp(a: Activity, v: Int): Int = (v * a.resources.displayMetrics.density).toInt()

    private fun accent(a: Activity): Int =
        runCatching { CinemaThemes.byId(Prefs.themeId(a)).primaryArgb }.getOrDefault(0xFFF85A0C.toInt())

    private fun sheet(a: Activity, title: String): Pair<Dialog, LinearLayout> {
        val dlg = Dialog(a)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(a, 16).toFloat()
                setColor(PANEL)
                setStroke(dp(a, 1), 0x2EFFFFFF)
            }
            setPadding(dp(a, 18), dp(a, 16), dp(a, 18), dp(a, 14))
        }
        root.addView(TextView(a).apply {
            text = title
            setTextColor(TEXT)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(a, 10))
        })
        dlg.setContentView(root)
        val w = (a.resources.displayMetrics.widthPixels * 0.88f).toInt()
        val cap = dp(a, 560)
        dlg.window?.setLayout(minOf(w, cap), ViewGroup.LayoutParams.WRAP_CONTENT)
        return dlg to root
    }

    /**
     * Single-choice list (the setItems / setSingleChoiceItems family).
     * Episode-style short labels in bulk become a number grid; long
     * lists get the fast-scroll thumb and open already positioned on
     * the current entry.
     */
    fun showChoice(
        a: Activity, title: String, items: List<String>, checked: Int,
        onPick: (Int) -> Unit
    ) {
        val (dlg, root) = sheet(a, title)
        val acc = accent(a)
        val screenH = a.resources.displayMetrics.heightPixels
        val maxListH = (screenH * 0.58f).toInt()
        val gridMode = items.size >= 12 && items.all { it.length <= 12 }
        if (gridMode) {
            val grid = GridView(a).apply {
                numColumns = 4
                horizontalSpacing = dp(a, 8)
                verticalSpacing = dp(a, 8)
                isFastScrollEnabled = items.size > 60
                adapter = object : ArrayAdapter<String>(a, 0, items) {
                    override fun getView(pos: Int, cv: View?, parent: ViewGroup): View {
                        val tv = (cv as? TextView) ?: TextView(a).apply {
                            gravity = Gravity.CENTER
                            textSize = 14f
                            layoutParams = AbsListView.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 44)
                            )
                        }
                        tv.text = getItem(pos)
                        val on = pos == checked
                        tv.setTextColor(if (on) Color.WHITE else TEXT)
                        if (on) tv.setTypeface(tv.typeface, Typeface.BOLD)
                        else tv.setTypeface(tv.typeface, Typeface.NORMAL)
                        tv.background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(a, 10).toFloat()
                            setColor(if (on) acc else 0x1FFFFFFF)
                        }
                        return tv
                    }
                }
                setOnItemClickListener { _, _, pos, _ ->
                    dlg.dismiss()
                    onPick(pos)
                }
            }
            val rows = (items.size + 3) / 4
            val h = minOf(rows * dp(a, 52), maxListH)
            root.addView(grid, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, h
            ))
            if (com.haodaer.cinema.core.Prefs.isTv) grid.selector = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(a, 10).toFloat()
                setColor(0x33F85A0C)
                setStroke(dp(a, 3), 0xFFF85A0C.toInt())
            }
            dlg.setOnShowListener {
                grid.setSelection(if (checked in items.indices) checked else 0)
                if (com.haodaer.cinema.core.Prefs.isTv) grid.requestFocus()
            }
        } else {
            val list = ListView(a).apply {
                divider = null
                dividerHeight = 0
                isFastScrollEnabled = items.size > 30
                adapter = object : ArrayAdapter<String>(a, 0, items) {
                    override fun getView(pos: Int, cv: View?, parent: ViewGroup): View {
                        val tv = (cv as? TextView) ?: TextView(a).apply {
                            textSize = 15f
                            gravity = Gravity.CENTER_VERTICAL
                            layoutParams = AbsListView.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            )
                            minHeight = dp(a, 46)
                            setPadding(dp(a, 10), dp(a, 6), dp(a, 10), dp(a, 6))
                        }
                        tv.text = getItem(pos)
                        val on = pos == checked
                        tv.setTextColor(if (on) acc else TEXT)
                        if (on) tv.setTypeface(tv.typeface, Typeface.BOLD)
                        else tv.setTypeface(tv.typeface, Typeface.NORMAL)
                        tv.background = if (on) GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(a, 10).toFloat()
                            setColor(0x1FFFFFFF)
                        } else null
                        return tv
                    }
                }
                setOnItemClickListener { _, _, pos, _ ->
                    dlg.dismiss()
                    onPick(pos)
                }
            }
            val h = minOf(items.size * dp(a, 52), maxListH)
            root.addView(list, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, h
            ))
            if (com.haodaer.cinema.core.Prefs.isTv) list.selector = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(a, 10).toFloat()
                setColor(0x33F85A0C)
                setStroke(dp(a, 3), 0xFFF85A0C.toInt())
            }
            dlg.setOnShowListener {
                list.setSelection(if (checked in items.indices) checked else 0)
                if (com.haodaer.cinema.core.Prefs.isTv) list.requestFocus()
            }
        }
        trackModal(a, dlg)
        dlg.show()
    }

    // ---- v0.15.29: custom-content sheets + shared panel colors ----

    fun accentOf(a: Activity): Int = accent(a)
    fun textOf(): Int = TEXT
    fun subOf(): Int = SUB
    fun dpOf(a: Activity, v: Int): Int = dp(a, v)

    /**
     * A sheet whose body the caller builds (sliders, switches, chip
     * rows — the shapes showChoice/showMessage do not fit). [build]
     * receives the sheet's root column and the dialog; a flat 关闭
     * row is appended underneath. The body is scroll-wrapped when it
     * grows past ~62% of the screen.
     */
    fun showCustom(a: Activity, title: String, build: (LinearLayout, Dialog) -> Unit) {
        val (dlg, root) = sheet(a, title)
        val body = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        build(body, dlg)
        val maxH = (a.resources.displayMetrics.heightPixels * 0.62f).toInt()
        val scroll = ScrollView(a).apply { addView(body) }
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        scroll.viewTreeObserver.addOnGlobalLayoutListener(object :
            android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (body.height > maxH && scroll.layoutParams.height != maxH) {
                    scroll.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, maxH
                    )
                }
                scroll.viewTreeObserver.removeOnGlobalLayoutListener(this)
            }
        })
        val acc = accent(a)
        val row = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(a, 12), 0, 0)
        }
        row.addView(TextView(a).apply {
            text = "关闭"
            textSize = 14.5f
            setTextColor(acc)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(a, 14), dp(a, 8), dp(a, 4), dp(a, 4))
            setOnClickListener { dlg.dismiss() }
            tvFocusable(10f)
        })
        root.addView(row)
        trackModal(a, dlg)
        dlg.show()
        // v0.15.32: tall panels could open scrolled partway down (a
        // focusable child pulled the ScrollView); pin to the top.
        scroll.post { scroll.scrollTo(0, 0) }
        scroll.postDelayed({ scroll.scrollTo(0, 0) }, 150)
    }

    /** Message / confirm family: title, scrollable body, flat buttons. */
    fun showMessage(
        a: Activity, title: String, body: String,
        buttons: List<Pair<String, () -> Unit>>,
        cancelable: Boolean = true
    ) {
        val (dlg, root) = sheet(a, title)
        dlg.setCancelable(cancelable)
        val acc = accent(a)
        val tv = TextView(a).apply {
            text = body
            setTextColor(SUB)
            textSize = 13.5f
            setLineSpacing(0f, 1.3f)
        }
        val scroll = ScrollView(a).apply { addView(tv) }
        val maxH = (a.resources.displayMetrics.heightPixels * 0.5f).toInt()
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            if (body.length > 420) maxH else ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        if (buttons.isNotEmpty()) {
            val row = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(a, 12), 0, 0)
            }
            buttons.forEachIndexed { i, (label, action) ->
                row.addView(TextView(a).apply {
                    text = label
                    textSize = 14.5f
                    setTextColor(if (i == buttons.lastIndex) acc else TEXT)
                    if (i == buttons.lastIndex) setTypeface(typeface, Typeface.BOLD)
                    setPadding(dp(a, 14), dp(a, 8), dp(a, 4), dp(a, 4))
                    setOnClickListener {
                        dlg.dismiss()
                        action()
                    }
                    tvFocusable(10f)
                })
            }
            root.addView(row)
        }
        trackModal(a, dlg)
        dlg.show()
    }
}
