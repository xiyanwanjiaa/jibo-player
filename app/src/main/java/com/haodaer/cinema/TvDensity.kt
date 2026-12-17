package com.haodaer.cinema

import android.content.Context
import android.content.res.Configuration
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * TV 版密度归一（0.1.1-tv，见 TV-DESIGN.md）：电视/盒子的
 * density 各说各话——4K 电视界面层多为 1920×1080@320dpi
 * （960×540dp），盒子与模拟器有手机密度的（约 623dp 宽，
 * 元素显大），也有 4K 原生 1920dp 的（元素显小）。共享
 * 源码的 dp 字面量是按一个画布写的，所以 TV 包在
 * attachBaseContext 把 density 缩放到逻辑宽恒为 1280dp：
 * 960dp 的电视整体降一档（×0.75），623dp 的 ×0.49，
 * 1920dp 的 ×1.5 放大回正。一处归一，Compose、播放页
 * Views、WideForm 断点、海报列数全跟随；逐处改 TV 专属
 * 尺寸等于把共享源码分叉两遍，不做。
 *
 * 手机版零影响：包名不带 .tv 后缀直接原样返回。
 * fontScale 保留系统值（用户字号偏好不没收），sp 随
 * density 同比缩放，比例不变。
 */
object TvDensity {
    /** TV 逻辑画布宽（dp）。16:9 时高 720dp。 */
    const val TARGET_WIDTH_DP = 1280f

    fun wrap(base: Context): Context {
        if (!base.packageName.endsWith(".tv")) return base
        val metrics = base.resources.displayMetrics
        if (metrics.density <= 0f || metrics.widthPixels <= 0) return base
        // TV 恒横屏；个别盒子 attach 时仍报竖屏尺寸，取长边。
        val widthPx = max(metrics.widthPixels, metrics.heightPixels)
        val widthDp = widthPx / metrics.density
        if (widthDp <= 0f) return base
        val scale = widthDp / TARGET_WIDTH_DP
        if (scale in 0.98f..1.02f) return base
        val config = Configuration(base.resources.configuration)
        config.densityDpi = (metrics.densityDpi * scale).roundToInt()
            .coerceIn(120, 640)
        return base.createConfigurationContext(config)
    }
}
