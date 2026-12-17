package com.haodaer.cinema

import androidx.compose.foundation.border
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.draw.shadow
import com.haodaer.cinema.core.Prefs
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

/**
 * 遥控焦点可见样式（TV 版第一阶段）：D-pad 焦点落到卡片/按钮
 * 上时描一圈品牌橙边框并微放大 4%，离开即恢复。Compose 的
 * clickable/combinedClickable 本就可聚焦，缺的只是「看得见
 * 焦点在哪」——本 modifier 只补这一层。
 *
 * 手机版触摸行为不变：触摸不移动 Compose 焦点（点按走
 * clickable 本身），边框只在真焦点（遥控/键盘）时出现；
 * border 是纯绘制、不占布局，放大走 graphicsLayer 也不挤
 * 邻居。挂在 clickable 之前（链上靠外）即可。
 */
@Composable
fun Modifier.tvFocusRing(shape: Shape): Modifier {
    var focused by remember { mutableStateOf(false) }
    return this
        .onFocusChanged { focused = it.isFocused }
        .graphicsLayer {
            val s = if (focused) 1.06f else 1f
            scaleX = s
            scaleY = s
        }
        .then(
            if (focused) Modifier.border(3.dp, Color(0xFFF85A0C), shape)
            else Modifier
        )
}

/**
 * TV 玻璃卡（UI 笔记玻璃配方）：主题色柔和阴影（不用纯黑影）
 * ＋顶部高光边近似（1dp 白边 alpha 0.18 全周，Compose 无单边
 * border，低 alpha 全周在深底上等效高光轮廓）。只叠一层，
 * 卡内不套玻璃；无实时模糊。手机版原样返回。
 */
@Composable
fun Modifier.tvGlassCard(shape: Shape): Modifier {
    if (!Prefs.isTv) return this
    val primary = MaterialTheme.colorScheme.primary
    return this
        .shadow(8.dp, shape, ambientColor = primary.copy(alpha = 0.35f), spotColor = primary.copy(alpha = 0.45f))
        .border(1.dp, Color.White.copy(alpha = 0.18f), shape)
}
