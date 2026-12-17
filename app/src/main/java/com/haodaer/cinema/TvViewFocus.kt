package com.haodaer.cinema

import android.graphics.drawable.GradientDrawable
import android.view.View
import com.haodaer.cinema.core.Prefs

/**
 * TV 遥控焦点（View 侧播放页，0.1.7-tv）：芯片/格子默认
 * TextView 不可聚焦，D-pad 根本落不上去——这里统一补
 * focusable＋橙色焦点环（foreground 描边，不与背景的
 * 选中态填充打架）。只在 isTv 时生效，手机版触摸行为
 * 零变化。形态参考 TVBox 的焦点遍历：方向键移动、确认键
 * 触发（clickable 本就响应 DPAD_CENTER/ENTER）、返回逐层关。
 */
fun View.tvFocusable(radiusDp: Float = 16f): View {
    if (!Prefs.isTv) return this
    isFocusable = true
    isFocusableInTouchMode = false
    setOnFocusChangeListener { v, hasFocus ->
        v.foreground = if (hasFocus) GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * v.resources.displayMetrics.density
            setColor(0x00000000)
            setStroke((3 * v.resources.displayMetrics.density).toInt(), 0xFFF85A0C.toInt())
        } else null
    }
    return this
}
