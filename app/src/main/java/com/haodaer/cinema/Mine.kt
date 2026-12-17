package com.haodaer.cinema
import com.haodaer.cinema.core.PowerRecords
import com.haodaer.cinema.core.DiagLog
import com.haodaer.cinema.core.PowerRecord
import com.haodaer.cinema.core.VideoItem
import com.haodaer.cinema.core.Kind
import com.haodaer.cinema.core.GpuBoost
import com.haodaer.cinema.core.Prefs
import com.haodaer.cinema.core.RootReader

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.ui.graphics.compositeOver
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Article
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext


/** v0.15.94: shared fold animation + the 极帧 brand colour.
 * Folds animate height + fade only (~220ms, interaction-time
 * cost, zero at rest); list-backed folds （媒体源/已移除条目）
 * deliberately keep the instant swap — animating lazy-list
 * height is the jank risk the user ruled out. The brand orange
 * is the app icon's colour (#F85A0C): theme-independent, so the
 * 极帧画质引擎 group reads as its own territory in all 7 themes. */
private val FoldEnter = expandVertically(tween(220)) + fadeIn(tween(220))
private val FoldExit = shrinkVertically(tween(200)) + fadeOut(tween(200))
private val JizhenOrange = Color(0xFFF85A0C)

/** v0.15.23: decode a bundled theme avatar (assets/theme_avatars)
 * off the main thread; null until loaded — the picker circle shows
 * the theme's dot colour underneath meanwhile, so there is never a
 * blank hole. */
@Composable
private fun rememberAssetBitmap(path: String): ImageBitmap? {
    val context = LocalContext.current
    val state = produceState<ImageBitmap?>(null, path) {
        value = withContext(Dispatchers.IO) {
            try {
                context.assets.open(path).use { input ->
                    BitmapFactory.decodeStream(input)?.asImageBitmap()
                }
            } catch (_: Exception) {
                null
            }
        }
    }
    return state.value
}

@Composable
private fun SkipChipsSection(title: String, sub: String, current: Int, onPick: (Int) -> Unit) {
    // v0.15.68: formerly its own card (SkipChipsCard) — 片头/片尾
    // now share one card as two sections (user: 「片头片尾可以合在
    // 一个卡片里」), so this is the chromeless inner block.
    Column {
        Text(title, color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
        Text(sub, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)

        Spacer(Modifier.height(10.dp))
        Row {
            listOf(0, 60, 90, 120).forEach { sec ->
                Box(
                    Modifier.clip(RoundedCornerShape(50)).background(if (current == sec) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { onPick(sec) }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(if (sec == 0) "关" else "${sec}秒", color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
                }
                Spacer(Modifier.width(6.dp))
            }

        }
    }
}

@Composable
private fun MineThemeSection(
    themeId: Int,
    onThemePicked: (Int) -> Unit,
    hasWallpaper: Boolean,
    onPickWallpaper: () -> Unit,
    onClearWallpaper: () -> Unit,
    wallpaperBlur: Int,
    onBlurPicked: (Int) -> Unit
) {
    // v0.15.84: extracted verbatim from MineScreen's giant item
    // lambda (progressive split after the 0.15.29/.30 VerifyError
    // lesson — the compiler chokes on giant composable lambdas).
    // Presentational only: every state write stays in the caller.
    val context = LocalContext.current
            // TV 专属（2026-12-16 用户定）：TV 版只留原色青绿一套，
            // 主题选择入口隐藏；自定义壁纸与雾化保留。
            if (!Prefs.isTv) {
            Text("主题", color = MaterialTheme.colorScheme.onSurface, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                CinemaThemes.all.forEach { t ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            Modifier.size(42.dp).clip(CircleShape).background(t.dot)
                                .border(
                                    if (themeId == t.id) 3.dp else 1.dp,
                                    if (themeId == t.id) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    CircleShape
                                )
                                .clickable { onThemePicked(t.id) },
                            contentAlignment = Alignment.Center
                        ) {
                            // v0.15.23: each theme wears its singer's
                            // avatar (CinemaThemes.avatarAsset); the
                            // dot colour stays as the loading fallback.
                            CinemaThemes.avatarAsset(t.id)?.let { path ->
                                rememberAssetBitmap(path)?.let { bmp ->
                                    Image(
                                        bmp, contentDescription = t.name,
                                        Modifier.fillMaxSize(),
                                        contentScale = ContentScale.Crop
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(t.name, color = if (themeId == t.id) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            } // if (!Prefs.isTv) — TV 版主题选择到此为止
            // v0.14.3: custom wallpaper row — 选择 / 更换 / 清除，
            // all three states in one card under the theme picker.
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("自定义壁纸", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
                    Text(
                        if (hasWallpaper) "已设置 · 显示在主页、电影、剧集、我的背景"
                        else "未设置时跟随主题壁纸；选一张图片可换成自己的（播放页不受影响）",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
                    )
                }
                if (hasWallpaper) {
                    TextButton(onClick = {
                        onPickWallpaper()
                    }) { Text("更换", color = MaterialTheme.colorScheme.primary, fontSize = 14.sp) }
                    TextButton(onClick = onClearWallpaper) { Text("清除", color = MaterialTheme.colorScheme.error, fontSize = 14.sp) }
                } else {
                    TextButton(onClick = {
                        onPickWallpaper()
                    }) { Text("选择图片", color = MaterialTheme.colorScheme.primary, fontSize = 14.sp) }
                }
            }
            // v0.14.5: 雾化 level card — the wallpaper picture was
            // fighting the page text; blur (under the scrim) pushes
            // it back. v0.15.28: every theme ships a bundled
            // wallpaper, so some wallpaper is always in effect and
            // the card always shows.
            if (hasWallpaper || CinemaThemes.wallpaperAsset(Prefs.themeId(context)) != null) {
                Spacer(Modifier.height(10.dp))
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp)
                ) {
                    Text("雾化", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
                    Text("壁纸虚化程度，文字更清楚", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                    
                    Spacer(Modifier.height(10.dp))
                    Row {
                        listOf(0 to "关", 1 to "轻", 2 to "中", 3 to "强").forEach { (lv, label) ->
                            val sel = wallpaperBlur == lv
                            Box(
                                Modifier.clip(RoundedCornerShape(50))
                                    .background(
                                        if (sel) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.surfaceVariant
                                    )
                                    .clickable { onBlurPicked(lv) }
                                    .padding(horizontal = 12.dp, vertical = 7.dp)
                            ) {
                                Text(
                                    label,
                                    color = if (sel) MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurface,
                                    fontSize = 13.sp
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                        }
                
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
}

@Composable
private fun MinePlaybackBasicsSection(
    landscape: Boolean,
    onLandscape: (Boolean) -> Unit,
    seekSec: Int,
    onSeekSec: (Int) -> Unit,
    gestures: Boolean,
    onGestures: (Boolean) -> Unit,
    subtitleZh: Boolean,
    onSubtitleZh: (Boolean) -> Unit,
    tunnelPref: Boolean,
    onTunnel: (Boolean) -> Unit,
    decoder: Int,
    onDecoder: (Int) -> Unit,
    kernel: Int,
    onKernel: (Int) -> Unit
) {
    // v0.15.84: same extraction as MineThemeSection — the
    // playback-settings basics (横屏/快进/手势/字幕/隧道/解码/
    // 内核/高刷). State writes stay in the caller lambdas.
    // v0.15.93: fold state is the one exception — like the cache /
    // backup sections, this section keeps its own UI state.
    val context = LocalContext.current
    var decoderExpanded by remember { mutableStateOf(Prefs.mineDecoderExpanded(context)) }
    var kernelExpanded by remember { mutableStateOf(Prefs.mineKernelExpanded(context)) }
            Text("播放设置", color = MaterialTheme.colorScheme.onSurface, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            // TV 恒横屏：锁定横屏开关无意义，整行隐藏（砍竖屏）。
            if (!Prefs.isTv) Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("播放时锁定横屏", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
                    Text("关掉则跟随手机旋转方向", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                }
                Switch(
                    checked = landscape,
                    onCheckedChange = { onLandscape(it) },
                    colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
                )
            }
            Spacer(Modifier.height(10.dp))
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp)
            ) {
                Text("双击快进 / 快退", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
                Text("播放时点屏幕左 / 右侧的步长", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                
                Spacer(Modifier.height(10.dp))
                Row {
                    listOf(10, 15, 30).forEach { sec ->
                        Box(
                            Modifier.clip(RoundedCornerShape(50)).background(if (seekSec == sec) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                                .clickable { onSeekSec(sec) }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("${sec}秒", color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
                        }
                        Spacer(Modifier.width(6.dp))
                    }

                }
            }
            Spacer(Modifier.height(10.dp))
            // TV 遥控无触摸手势：整行隐藏，手机版不变。
            if (!Prefs.isTv) Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("滑动手势调亮度 / 音量", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
                    Text("播放时在屏幕左 / 右侧上下滑", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                }
                Switch(
                    checked = gestures,
                    onCheckedChange = { onGestures(it) },
                    colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("字幕优先中文", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
                    Text("多条字幕时自动选中文轨", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                }
                Switch(
                    checked = subtitleZh,
                    onCheckedChange = { onSubtitleZh(it) },
                    colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("隧道模式", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
                    Text("硬解档位下音视频走硬件直通管线（省电、音画同步好）。若出现双扬声器只响一边，先关掉它再播同一片对比。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                }
                Switch(
                    checked = tunnelPref,
                    onCheckedChange = { onTunnel(it) },
                    colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
                )
            }
            Spacer(Modifier.height(10.dp))
            // v0.15.93: folded (user ask) — header carries the
            // current pick; the long explainer and the chips get
            // the full width when expanded instead of squeezing
            // the text into a narrow column beside the chips.
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth().clickable {
                        decoderExpanded = !decoderExpanded
                        Prefs.setMineDecoderExpanded(context, decoderExpanded)
                    },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("解码器", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp, modifier = Modifier.weight(1f))
                    Text(listOf("硬件+", "硬件", "软件+", "软件")[decoder], color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                    Spacer(Modifier.width(8.dp))
                    Text(if (decoderExpanded) "收起 ▴" else "展开 ▾", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp)
                }
                AnimatedVisibility(visible = decoderExpanded, enter = FoldEnter, exit = FoldExit) {
                    Column {
                    Spacer(Modifier.height(8.dp))
                    Text("硬件+ 硬解优先带 FFmpeg 兜底 · 硬件 仅硬解 · 软件+ 系统软解 · 软件 FFmpeg 软解；播不了换一档，播放中也能切。音频不受档位影响：始终系统解码优先 + FFmpeg 兜底（AC-3/DTS 也有声）", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                    Spacer(Modifier.height(10.dp))
                    Row {
                        listOf("硬件+", "硬件", "软件+", "软件").forEachIndexed { idx, label ->
                            Box(
                                Modifier.clip(RoundedCornerShape(50)).background(if (decoder == idx) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                                    .clickable { onDecoder(idx) }
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
                            }
                            Spacer(Modifier.width(6.dp))
                        }
                    }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            // v0.15.93: folded, same pattern as 解码器 above.
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth().clickable {
                        kernelExpanded = !kernelExpanded
                        Prefs.setMineKernelExpanded(context, kernelExpanded)
                    },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("播放内核", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp, modifier = Modifier.weight(1f))
                    Text(listOf("Exo", "IJK", "MPV")[kernel], color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                    Spacer(Modifier.width(8.dp))
                    Text(if (kernelExpanded) "收起 ▴" else "展开 ▾", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp)
                }
                AnimatedVisibility(visible = kernelExpanded, enter = FoldEnter, exit = FoldExit) {
                    Column {
                    Spacer(Modifier.height(8.dp))
                    Text("Exo（主力）：安卓原生内核，硬件解码。它独有的是四档解码切换（硬件+ / 硬件 / 软件+ / 软件）、音效和隧道模式。日常默认用它最稳。\n\nIJK（备用）：纯软件解码，不用硬件解码器。好处是老文件、冷门格式它都能啃，Exo 播不动的先换它试试，实测还最省电。短板是功能少：没有性能统计，字幕只认文件自带的。\n\nMPV（画质，作者推荐）：硬件解码，功能和 Exo 基本一样全，还多了画质三件套——超分、补帧、高刷，特效字幕能完整显示；GPU 智能调度和满血也在它身上跑，音效走它自己的滤镜链。\n\n切换后，下一次打开播放时生效；播放中途想换，播放页「更多」里也能带着进度切。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                    Spacer(Modifier.height(10.dp))
                    Row {
                        listOf("Exo", "IJK", "MPV").forEachIndexed { idx, label ->
                            Box(
                                Modifier.clip(RoundedCornerShape(50)).background(if (kernel == idx) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                                    .clickable { onKernel(idx) }
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
                            }
                            Spacer(Modifier.width(6.dp))
                        }
                    }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            // v0.15.93: the 高刷 row moved into the 「极帧画质引擎」
            // fold (user ruling) — see MineMpvSection's tail card.
}

@Composable
private fun MineMpvSection(
    superRes: Boolean, srMode: Int, onSrModePicked: (Int) -> Unit,
    patch: Boolean, onPatchChange: (Boolean) -> Unit,
    enhance: Boolean, onEnhanceChange: (Boolean) -> Unit,
    enhanceTier: Int, onEnhanceTier: (Int) -> Unit,
    interp: Boolean, onInterpChange: (Boolean) -> Unit,
    interpKernel: Int, onInterpKernel: (Int) -> Unit,
    gpuBoost: Boolean, gpuMax: Boolean, onGpuModePicked: (Int) -> Unit,
    frameRate: Boolean, onFrameRate: (Boolean) -> Unit
) {
    // TV 版不设超分：整张超分卡（含 FP16 精度改写，它只服务
    // 超分链）不出现，臻彩卡起头。手机版恒显示，行为不变。
    if (!Prefs.isTv) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp)
    ) {
        Text("MPV 超分（Anime4K）", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
        Text("智能：按片源分辨率与帧率自动拼 Anime4K 链，过热与丢帧自动让档；拉满：全程最重链（VL），4K 也 ×2、不让档——电量与发热也拉满。仅 MPV 内核；播放页「超分」芯片随开随关，开回到这里选的档。超分着色器基于开源的 Anime4K，链的编排、调度与设备适配为自研。用 Exo/IJK 时它不生效，也不用关，切回 MPV 自动按这档恢复。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        
        Spacer(Modifier.height(10.dp))
        Row {
            val srSel = if (!superRes) 0 else if (srMode == 1) 2 else 1
            listOf(0 to "关", 1 to "智能", 2 to "拉满").forEach { (mode, label) ->
                Box(
                    Modifier.clip(RoundedCornerShape(50)).background(if (srSel == mode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { onSrModePicked(mode) }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
                }
                Spacer(Modifier.width(6.dp))
            }

        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("着色器精度改写（FP16）", color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
                Text("超分着色器改用半精度跑，更省算力。个别老芯片若出现偏色或暗部断层，关掉它、用原始精度。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            }
            Switch(
                checked = patch,
                onCheckedChange = onPatchChange,
                colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
            )
        }
    }
    Spacer(Modifier.height(10.dp))
    } // if (!Prefs.isTv) — TV 版超分卡到此为止
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("极臻色彩（MPV）", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
                Text("锐化＋色彩增强：去色带、鲜艳度与 S 曲线对比、CAS 锐化一遍过，画面更通透。三档按内容选：通用／动漫（鲜艳与锐化更足）／真人（收着来，护肤色）。与超分互斥，开一个自动关另一个。HDR／杜比内容自动跳过。仅 MPV 内核，默认关；播放页「臻彩」芯片可随开随关。着色器为自研实现：锐化算法取自 AMD 公开的 CAS 技术，色彩增强为经典算法的融合实现，代码、编排与三档预设均为自研。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            }
            Switch(
                checked = enhance,
                onCheckedChange = onEnhanceChange,
                colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
            )
        }
        Spacer(Modifier.height(10.dp))
        Row {
            listOf(0 to "通用", 1 to "动漫", 2 to "真人").forEach { (tier, label) ->
                Box(
                    Modifier.clip(RoundedCornerShape(50)).background(if (enhanceTier == tier) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { onEnhanceTier(tier) }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
                }
                Spacer(Modifier.width(6.dp))
            }
        }
    }
    Spacer(Modifier.height(10.dp))
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("MPV 补帧（时域平滑）", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
            Text("动的是画面：在屏幕的高刷新节奏下把相邻帧做过渡平滑，让低帧率片源的横移、摇镜更连贯，个别场景有轻微「肥皂剧感」。它不生成新画面，与电视的 MEMC 插帧不是一回事；先开高刷再开它，效果最好。仅 MPV 内核，播放页「补帧」按钮可随开随关。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        Switch(
            checked = interp,
            onCheckedChange = onInterpChange,
            colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
        )
    }
    Spacer(Modifier.height(10.dp))
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp)
    ) {
        Text("补帧平滑核", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
        Text("混合核决定平滑的味道：锐利（oversample，圈内标准选法）／顺滑（catmull_rom）／均衡（mitchell，mpv 默认）／平滑（gaussian，最滑也最糊）。都不造新帧。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        
        Spacer(Modifier.height(10.dp))
        Row {
            listOf(0 to "锐利", 3 to "顺滑", 1 to "均衡", 2 to "平滑").forEach { (kernel, label) ->
                Box(
                    Modifier.clip(RoundedCornerShape(50)).background(if (interpKernel == kernel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { onInterpKernel(kernel) }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
                }
                Spacer(Modifier.width(6.dp))
            }
    
        }
    }
    Spacer(Modifier.height(10.dp))
    // TV 不设超分、盒子 SoC 弱：root GPU 调度卡隐藏，手机版不变。
    if (!Prefs.isTv) Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp)
    ) {
        Text("GPU 调度（实验）", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
        Text("仅 root 设备。智能：开播先按片源、超分链、补帧算一笔账，把频率定在「够用加余量」的档位；丢帧先归因再升频，链太重让超分/补帧让路，平稳自动降频。与上面超分都选「智能」时，由同一个仲裁器联动调度。满血：现读出厂 OPP 表请求顶格，并尝试探上限（热限幅仍会把实际顶压下来，实测热机约 1144MHz，以 HUD 现读为准）。无 root 自动无感失效；退出播放全恢复。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        
        Spacer(Modifier.height(10.dp))
        Row {
            val gpuSel = if (gpuMax) 2 else if (gpuBoost) 1 else 0
            listOf(0 to "关", 1 to "智能", 2 to "满血").forEach { (mode, label) ->
                Box(
                    Modifier.clip(RoundedCornerShape(50)).background(if (gpuSel == mode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { onGpuModePicked(mode) }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
                }
                Spacer(Modifier.width(6.dp))
            }

        }
    }
    Spacer(Modifier.height(10.dp))
    // v0.15.93: 高刷 moved in from 播放设置 (user ruling) — it is
    // the display-side arm of the same frame system, so it lives
    // at the tail of this fold. Same pref, same player-page chip.
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("高刷（刷新率跟随片源）", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
            Text("动的是屏幕：把屏幕刷新率切到片源帧率的整数倍（24 帧→120 Hz、60 帧→120 Hz），每帧停留一样长，消除帧步不均的抖动。不改变画面，不补帧。播放页「高刷」按钮与这里是同一个开关，退出播放自动恢复。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        Switch(
            checked = frameRate,
            onCheckedChange = onFrameRate,
            colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
        )
    }
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun MineSwitchRowsSection(
    pip: Boolean, onPipChange: (Boolean) -> Unit,
    autoPip: Boolean, onAutoPipChange: (Boolean) -> Unit,
    lowBattery: Boolean, onLowBatteryChange: (Boolean) -> Unit,
    netSpeed: Boolean, onNetSpeedChange: (Boolean) -> Unit,
    wifiLock: Boolean, onWifiLockChange: (Boolean) -> Unit,
    postplay: Boolean, onPostplayChange: (Boolean) -> Unit,
    rootPerf: Boolean, onRootPerfChange: (Boolean) -> Unit,
    rootProbeState: RootReader.State, rootBatchDiag: String, rootProbeDenied: Boolean
) {
    val ctx = LocalContext.current
    // TV 无画中画/电池：手机专属行隐藏，手机版不变。
    if (!Prefs.isTv) Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("画中画", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
            Text("画中画总开关；播放页「画中画」芯片手动进，或配合下面的自动小窗口", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        Switch(
            checked = pip,
            onCheckedChange = onPipChange,
            colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
        )
    }
    Spacer(Modifier.height(10.dp))
    // TV 无画中画/电池：手机专属行隐藏，手机版不变。
    if (!Prefs.isTv) Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("自动小窗口", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
            Text("播放中按 Home 或切到别的 App 时自动进画中画（需画中画开启）；暂停时不触发，后台播放开着时走后台播放", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        Switch(
            checked = autoPip,
            onCheckedChange = onAutoPipChange,
            colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
        )
    }
    Spacer(Modifier.height(10.dp))
    // TV 无画中画/电池：手机专属行隐藏，手机版不变。
    if (!Prefs.isTv) Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("低电量提醒", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
            Text("播放中电量到 20% / 10% 时各提醒一次，充电时不提醒", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        Switch(
            checked = lowBattery,
            onCheckedChange = onLowBatteryChange,
            colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
        )
    }
    Spacer(Modifier.height(10.dp))
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("显示网速", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
            Text("播放页常驻一小行本应用下行速率；本地播放显示「本地播放」", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        Switch(
            checked = netSpeed,
            onCheckedChange = onNetSpeedChange,
            colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
        )
    }
    Spacer(Modifier.height(10.dp))
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("WiFi 保活", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
            Text("播放网络视频（SMB/WebDAV）时锁定 WiFi 高性能连接，减少 NAS 休眠、漫游造成的断流；暂停和退出会自动释放。注意：开启更耗电", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        Switch(
            checked = wifiLock,
            onCheckedChange = onWifiLockChange,
            colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
        )
    }
    Spacer(Modifier.height(10.dp))
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("片尾下一集提示", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
            Text("播放到最后 30 秒时，右下角弹出下一集卡片并倒计时自动连播；关掉后不再弹（自动连播本身不受影响）", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        Switch(
            checked = postplay,
            onCheckedChange = onPostplayChange,
            colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
        )
    }
    Spacer(Modifier.height(10.dp))
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("Root 性能增强", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
            Text("已 root 时读整机 CPU 真值、GPU 占用/频率与 SoC 温度（只读监控节点，不改任何系统设置）。首次打开性能显示或信息页时才会请求授权；无 root 或被拒时自动降级为估算/标注。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            if (rootPerf) {
                val statusText = when (rootProbeState) {
                    RootReader.State.PROBING -> "状态：探测中…如弹出授权框请点允许"
                    RootReader.State.AVAILABLE ->
                        if (rootBatchDiag == "no-header" || rootBatchDiag == "resync-fail" || rootBatchDiag == "io" || rootBatchDiag == "empty")
                            "状态：已启用 √（采样异常：$rootBatchDiag）"
                        else "状态：已启用 √"
                    RootReader.State.UNAVAILABLE ->
                        if (rootProbeDenied) "状态：未获授权（点此重新探测）"
                        else "状态：探测超时（点此重试）"
                    RootReader.State.UNKNOWN -> "状态：未探测（点此探测）"
                }
                Text(
                    statusText,
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 4.dp)
                        .clickable { RootReader.probeNow(ctx) }
                )
            }
        }
        Switch(
            checked = rootPerf,
            onCheckedChange = onRootPerfChange,
            colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
        )
    }
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun MineLibrarySection(
    skipIntro: Int, onSkipIntro: (Int) -> Unit,
    skipOutro: Int, onSkipOutro: (Int) -> Unit,
    tmdbKey: String, onTmdbKeyChange: (String) -> Unit, onTmdbSave: () -> Unit,
    assrtToken: String, onAssrtTokenChange: (String) -> Unit, onAssrtSave: () -> Unit,
    openSubKey: String, onOpenSubKeyChange: (String) -> Unit, onOpenSubSave: () -> Unit,
    onKeysReloaded: () -> Unit = {}
) {
    // v0.15.93: 「海报与字幕」 fold state (section-local, like
    // PlaybackBasics' decoder/kernel folds).
    val context = LocalContext.current
    var posterSubExpanded by remember { mutableStateOf(Prefs.minePosterSubExpanded(context)) }
    // TV 专属：手机联动填 Key 入口（遥控器填长串太麻烦）。
    var showPhoneLink by remember { mutableStateOf(false) }
    if (Prefs.isTv) {
        if (showPhoneLink) {
            TvPhoneLinkCard(onSavedReload = onKeysReloaded, onClose = { showPhoneLink = false })
        } else {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .clickable { showPhoneLink = true }.padding(16.dp)
            ) {
                Text("手机联动填 Key", color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Text("电视出二维码，手机扫码填 TMDB Key / ASSRT Token，不用遥控器逐字敲",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            }
        }
        Spacer(Modifier.height(10.dp))
    }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp)
    ) {
        SkipChipsSection("跳过片头", "看剧时，没看过的新集自动跳过开头；已看过的按上次进度续播", skipIntro, onSkipIntro)
        Spacer(Modifier.height(14.dp))
        SkipChipsSection("跳过片尾", "还剩这么多秒时自动切下一集，不陪片尾字幕（先在 MPV 内核生效）", skipOutro, onSkipOutro)
    }
    Spacer(Modifier.height(10.dp))
    // v0.15.93: 「海报与字幕」 fold (user ask) — 海报来源 switches,
    // the TMDB key and the ASSRT token are one set-and-forget
    // cluster. Header summary: sources on-count + key/token
    // presence (never the values).
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).clickable {
            posterSubExpanded = !posterSubExpanded
            Prefs.setMinePosterSubExpanded(context, posterSubExpanded)
        }.padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("海报与字幕", color = MaterialTheme.colorScheme.onSurface, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Text(
                "海报源 ${listOf("douban", "bangumi", "anilist", "jikan", "tvmaze", "tmdb").count { Prefs.posterSourceEnabled(context, it) }}/6 开 · TMDB ${if (tmdbKey.isNotBlank()) "已填" else "未填"} · 字幕 Token ${if (assrtToken.isNotBlank()) "已填" else "未填"} · OS Key ${if (openSubKey.isNotBlank()) "已填" else "未填"}",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
            )
        }
        Text(if (posterSubExpanded) "收起 ▴" else "展开 ▾", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp)
    }
    Spacer(Modifier.height(10.dp))
    AnimatedVisibility(visible = posterSubExpanded, enter = FoldEnter, exit = FoldExit) {
    Column {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp)
    ) {
        Text("海报来源", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
        Text("在线海报按顺序尝试：豆瓣 →（剧集/动漫再试）Bangumi → AniList → Jikan → TVmaze → TMDB，全没命中就抓视频帧。关掉的源会被整段跳过。改动对还没缓存的条目立即生效。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        PosterSourceRow("豆瓣", "中文片名匹配，永远是第一顺位", "douban")
        PosterSourceRow("Bangumi", "动漫番剧，中文名匹配最准", "bangumi")
        PosterSourceRow("AniList", "动漫番剧，罗马字 / 英文名匹配", "anilist")
        PosterSourceRow("Jikan", "MyAnimeList 兜底，有访问限流，已自动节流", "jikan")
        PosterSourceRow("TVmaze", "剧集（欧美剧为主）", "tvmaze")
        PosterSourceRow("TMDB", "需先在下方填自己的 API Key 才生效", "tmdb")
    }
    Spacer(Modifier.height(10.dp))
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp)
    ) {
        Text("TMDB 海报（可选）", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
        Text("TMDB 是备用海报与资料源：填入你自己的 API Key 后启用——豆瓣没匹配到的条目会再试 TMDB，详情页的评分和简介也会用 TMDB 兜底（并标明来源）。Key 只存在本机。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                Field("TMDB API Key", tmdbKey, onChange = onTmdbKeyChange)
            }
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onTmdbSave) { Text("保存", color = MaterialTheme.colorScheme.primary) }
        }
    }
    Spacer(Modifier.height(10.dp))
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp)
    ) {
        Text("ASSRT 在线字幕 Token（可选）", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
        Text("播放页「字幕 → 搜索在线字幕」有四个源：ASSRT 是主源（官方接口搜中文字幕），另有 OpenSubtitles、SubHD、字幕库（实验）三个备选，搜索时选。ASSRT 用这里填的 Token：assrt.net 注册登录后在个人中心免费生成。只存在本机。不填则选 ASSRT 时会给出说明，其它源照常用。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                Field("ASSRT Token", assrtToken, onChange = onAssrtTokenChange)
            }
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onAssrtSave) { Text("保存", color = MaterialTheme.colorScheme.primary) }
        }
    }
    Spacer(Modifier.height(10.dp))
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp)
    ) {
        Text("OpenSubtitles API Key（可选）", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
        Text("备选字幕源 OpenSubtitles 的 Key：英文字幕最强、中文字幕偏少。免费：opensubtitles.com 注册后在 Consumers 页生成。只存在本机。免费账号每天有下载额度，用完第二天恢复。不填则选它时会给出说明。", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                Field("OpenSubtitles Key", openSubKey, onChange = onOpenSubKeyChange)
            }
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onOpenSubSave) { Text("保存", color = MaterialTheme.colorScheme.primary) }
        }
    }
    }
    }
    Spacer(Modifier.height(20.dp))
}

// ---------- v0.15.88: MineScreen split, pass 3 ----------
// Pure code motion (passes 1-2 pattern): tools rows, cache
// cluster, backup cluster and image-cap chips extracted
// verbatim; only state plumbing changed (cacheTick hoisted,
// section-local context/scope). UI and wiring unchanged.

@Composable
private fun MineToolsSection(
    onOpenStream: () -> Unit,
    scanning: Boolean,
    onRescan: () -> Unit,
    onOpenTutorial: () -> Unit,
    onOpenDiag: () -> Unit,
    onClearProgress: () -> Unit
) {
    // v0.15.99: clearing progress asks first (audit UI M5) — the
    // button wipes the whole progress table, not just a list.
    var pendingClearProgress by remember { mutableStateOf(false) }
    TonalButton(onClick = { onOpenStream() }, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Filled.Link, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text("打开网络串流", maxLines = 1, softWrap = false)
    }
    Spacer(Modifier.height(10.dp))
    TonalButton(onClick = onRescan, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Filled.Refresh, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text(if (scanning) "扫描中..." else "重新扫描全部", maxLines = 1, softWrap = false)
    }
    Spacer(Modifier.height(10.dp))
    TonalButton(onClick = onOpenTutorial, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Filled.MenuBook, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text("使用教程", maxLines = 1, softWrap = false)
    }
    Spacer(Modifier.height(10.dp))
    TonalButton(onClick = onOpenDiag, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Filled.Article, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text("诊断日志", maxLines = 1, softWrap = false)
    }
    Spacer(Modifier.height(10.dp))
    TonalButton(onClick = { pendingClearProgress = true }, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Filled.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error)
        Spacer(Modifier.width(8.dp))
        Text("清除观看记录", color = MaterialTheme.colorScheme.error, maxLines = 1, softWrap = false)
    }
    Spacer(Modifier.height(24.dp))
    if (pendingClearProgress) {
        AlertDialog(
            onDismissRequest = { pendingClearProgress = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("清除观看记录？", color = MaterialTheme.colorScheme.onSurface) },
            text = {
                Text(
                    "全部观看历史与续播进度都会被清除，不可恢复。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(onClick = { pendingClearProgress = false; onClearProgress() }) {
                    Text("确定清除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingClearProgress = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun MineCacheSection(cacheTick: Int, onBumpTick: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // ---------- v0.12: 清理缓存 (covers + online subs + metadata) ----------
    Text("清理缓存", color = MaterialTheme.colorScheme.onSurface, fontSize = 17.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(6.dp))
    Text(
        "只清可再生的缓存；观看记录、耗电记录、评分和媒体源配置不在此列。",
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
    )
    Spacer(Modifier.height(10.dp))
    var cacheSizes by remember { mutableStateOf<CacheMgmt.Sizes?>(null) }
    // Mis-tap lock: 清理 buttons never fire directly — they
    // arm this state and the AlertDialog below confirms.
    var pendingClear by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    LaunchedEffect(cacheTick) {
        // v0.12.1: guarded — this effect fires as soon as the Mine
        // page's cache section composes; a stats failure degrades
        // to "0 B" instead of crashing the app.
        cacheSizes = try {
            withContext(Dispatchers.IO) { CacheMgmt.sizeOf(context) }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            CacheMgmt.Sizes(0, 0, 0)
        }
    }
    @Composable
    fun cacheRow(label: String, bytes: Long?, onClear: () -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Text(
                if (bytes == null) "统计中…" else CacheMgmt.fmt(bytes),
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp
            )
            TextButton(onClick = { pendingClear = label to onClear }) {
                Text("清理", color = MaterialTheme.colorScheme.primary, fontSize = 13.sp)
            }
        }
    }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        cacheRow("封面缓存（含图片缓存）", cacheSizes?.covers) {
            scope.launch {
                val freed = withContext(Dispatchers.IO) {
                    val before = CacheMgmt.sizeOf(context).covers
                    CacheMgmt.clearCovers(context)
                    (before - CacheMgmt.sizeOf(context).covers).coerceAtLeast(0L)
                }
                onBumpTick()
                Toast.makeText(context, "已清出 ${CacheMgmt.fmt(freed)}", Toast.LENGTH_SHORT).show()
            }
        }
        cacheRow("在线字幕缓存", cacheSizes?.subs) {
            scope.launch {
                val freed = withContext(Dispatchers.IO) {
                    val before = CacheMgmt.sizeOf(context).subs
                    CacheMgmt.clearSubs(context)
                    (before - CacheMgmt.sizeOf(context).subs).coerceAtLeast(0L)
                }
                onBumpTick()
                Toast.makeText(context, "已清出 ${CacheMgmt.fmt(freed)}", Toast.LENGTH_SHORT).show()
            }
        }
        cacheRow("影片元数据缓存", cacheSizes?.meta) {
            scope.launch {
                val freed = withContext(Dispatchers.IO) {
                    val before = CacheMgmt.sizeOf(context).meta
                    CacheMgmt.clearMeta(context)
                    (before - CacheMgmt.sizeOf(context).meta).coerceAtLeast(0L)
                }
                onBumpTick()
                Toast.makeText(context, "已清出 ${CacheMgmt.fmt(freed)}", Toast.LENGTH_SHORT).show()
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("合计", color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Text(
                if (cacheSizes == null) "统计中…" else CacheMgmt.fmt(cacheSizes!!.total),
                color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp, fontWeight = FontWeight.Bold
            )
        }
    }
    Spacer(Modifier.height(12.dp))
    Button(
        onClick = {
            pendingClear = "全部缓存" to {
                scope.launch {
                    val freed = withContext(Dispatchers.IO) { CacheMgmt.clearAll(context) }
                    onBumpTick()
                    Toast.makeText(context, "缓存已清理，共清出 ${CacheMgmt.fmt(freed)}", Toast.LENGTH_SHORT).show()
                }
            }
        },
        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text("一键清理全部", fontSize = 15.sp)
    }
    pendingClear?.let { (label, action) ->
        AlertDialog(
            onDismissRequest = { pendingClear = null },
            title = { Text("清理「$label」？") },
            text = {
                Text(
                    when (label) {
                        "封面缓存（含图片缓存）" -> "清掉之后，海报墙要重新刮削、抓帧，慢慢才能长回来，期间大多是占位图。"
                        "全部缓存" -> "封面、字幕、元数据缓存一次全清；海报墙要重新刮削、抓帧，慢慢才能长回来。"
                        else -> "清掉之后，需要时会自动重新拉取。"
                    },
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(onClick = { pendingClear = null; action() }) { Text("确定清理") }
            },
            dismissButton = {
                TextButton(onClick = { pendingClear = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun MineBackupSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // v0.15.3: backup & restore — one zip via SAF pickers,
    // no storage permission needed; restore relaunches the
    // process so every in-memory state cache re-reads.
    Spacer(Modifier.height(20.dp))
    Text("备份与恢复", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(6.dp))
    Text(
        "把媒体源、观看进度、评分、收藏、耗电记录和全部设置打包成一个文件，默认存到「下载/极播备份」文件夹；换机、重装或降级翻车时从那里导回来即可恢复。注意：备份含媒体源的账号密码，请妥善保管。",
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
    )
    Spacer(Modifier.height(10.dp))
    var pendingImport by remember { mutableStateOf<Uri?>(null) }
    // Bug-hunt E8: export busy guard. Backup.stageArchive writes one
    // fixed staging file, so a double-tap ran two exports over the
    // same file and each finally deleted it under the other. Every
    // export entry (folder / SAF picker / 另存） shares this flag;
    // it is set before the picker even opens and cleared on cancel.
    var exportBusy by remember { mutableStateOf(false) }
    // v0.15.7: dedicated-folder restore picker (null = closed).
    var folderBackups by remember { mutableStateOf<List<Backup.FolderBackup>?>(null) }
    // v0.15.7: one-tap export into 下载/极播备份 — same staged
    // build + read-back verification as the SAF route, only
    // the destination differs (a MediaStore entry).
    val exportToFolder: () -> Unit = {
        if (!exportBusy) {
        exportBusy = true
        scope.launch {
          try {
            val msg = withContext(Dispatchers.IO) {
                var entryUri: Uri? = null
                try {
                    val (tmp, n) = Backup.stageArchive(context)
                    try {
                        val size = tmp.length()
                        entryUri = Backup.createFolderEntry(context, Backup.defaultFileName())
                            ?: throw IllegalStateException("在下载目录建不了备份文件")
                        val os = context.contentResolver.openOutputStream(entryUri!!, "wt")
                            ?: throw IllegalStateException("打不开目标文件")
                        os.use { out ->
                            tmp.inputStream().use { it.copyTo(out) }
                            out.flush()
                        }
                        var back = 0L
                        context.contentResolver.openInputStream(entryUri!!)?.use { ins ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val r = ins.read(buf)
                                if (r < 0) break
                                back += r
                            }
                        }
                        DiagLog.log("备份", "导出校验（备份夹）：本地 $size B · 条目 $n 个 · 回读 $back B")
                        if (back != size) {
                            Backup.deleteFolderEntry(context, entryUri!!)
                            entryUri = null
                            "导出失败：写入校验不符（应 $size B，实 $back B）"
                        } else {
                            Backup.publishFolderEntry(context, entryUri!!)
                            "备份已存入「下载/${Backup.FOLDER_NAME}」（${(size + 1023) / 1024} KB）"
                        }
                    } finally {
                        tmp.delete()
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    entryUri?.let { Backup.deleteFolderEntry(context, it) }
                    DiagLog.log("备份", "导出（备份夹）失败：${e.javaClass.simpleName}: ${e.message}")
                    "导出失败：${e.message ?: "未知错误"}"
                }
            }
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
          } finally {
            exportBusy = false
          }
        }
        }
    }
    val backupExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null) {
            exportBusy = false
        } else {
            scope.launch {
              try {
                val msg = withContext(Dispatchers.IO) {
                    try {
                        // v0.15.4: stage the archive as a plain
                        // local file, then copy it into the SAF
                        // document and READ IT BACK byte-counted
                        // before claiming success — v0.15.3
                        // exports completed in-app yet the
                        // document stayed 0 bytes.
                        val (tmp, n) = Backup.stageArchive(context)
                        try {
                            val size = tmp.length()
                            val os = context.contentResolver.openOutputStream(uri, "wt")
                                ?: throw IllegalStateException("打不开目标文件")
                            os.use { out ->
                                tmp.inputStream().use { it.copyTo(out) }
                                out.flush()
                            }
                            var back = 0L
                            context.contentResolver.openInputStream(uri)?.use { ins ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val r = ins.read(buf)
                                    if (r < 0) break
                                    back += r
                                }
                            }
                            DiagLog.log("备份", "导出校验：本地 $size B · 条目 $n 个 · 回读 $back B")
                            if (back != size) {
                                "导出失败：写入校验不符（应 $size B，实 $back B）"
                            } else {
                                "备份已导出（${(size + 1023) / 1024} KB）"
                            }
                        } finally {
                            tmp.delete()
                        }
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        DiagLog.log("备份", "导出失败：${e.javaClass.simpleName}: ${e.message}")
                        "导出失败：${e.message ?: "未知错误"}"
                    }
                }
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
              } finally {
                exportBusy = false
              }
            }
        }
    }
    // Launching the SAF picker can throw on TV boxes without
    // DocumentsUI; never leave the busy flag latched behind it.
    fun launchSafExport() {
        if (exportBusy) return
        exportBusy = true
        try {
            backupExporter.launch(Backup.defaultFileName())
        } catch (e: Exception) {
            exportBusy = false
            Toast.makeText(context, "这台设备没有文件选择器，备份已改存到「下载/${Backup.FOLDER_NAME}」", Toast.LENGTH_LONG).show()
            exportToFolder()
        }
    }
    val backupImporter = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) pendingImport = uri }
    Row {
        Button(
            onClick = {
                if (Backup.folderSupported()) exportToFolder()
                else launchSafExport()
            },
            enabled = !exportBusy,
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
            modifier = Modifier.weight(1f)
        ) { Text(if (exportBusy) "导出中…" else "导出备份", fontSize = 15.sp) }
        Spacer(Modifier.width(10.dp))
        Button(
            onClick = {
                if (Backup.folderSupported()) {
                    scope.launch {
                        folderBackups = withContext(Dispatchers.IO) {
                            Backup.listFolderBackups(context)
                        }
                    }
                } else backupImporter.launch(arrayOf("application/zip", "application/octet-stream"))
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurface
            ),
            modifier = Modifier.weight(1f)
        ) { Text("恢复备份", fontSize = 15.sp) }
    }
    if (Backup.folderSupported()) {
        Row {
            TextButton(onClick = { launchSafExport() }, enabled = !exportBusy) {
                Text("另存到其他位置", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { backupImporter.launch(arrayOf("application/zip", "application/octet-stream")) }) {
                Text("从其他位置恢复", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (folderBackups != null) {
        val bkList = folderBackups!!
        AlertDialog(
            onDismissRequest = { folderBackups = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("从备份夹恢复", color = MaterialTheme.colorScheme.onSurface) },
            text = {
                Column {
                    if (bkList.isEmpty()) {
                        Text(
                            "「下载/${Backup.FOLDER_NAME}」里还没有备份。先导出一份，或从其他位置选择。",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp
                        )
                    } else {
                        val fmt = remember {
                            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                        }
                        bkList.forEach { b ->
                            TextButton(
                                onClick = {
                                    folderBackups = null
                                    pendingImport = b.uri
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    "${b.name} · ${fmt.format(java.util.Date(b.modifiedMs))} · ${(b.size + 1023) / 1024} KB",
                                    color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    folderBackups = null
                    backupImporter.launch(arrayOf("application/zip", "application/octet-stream"))
                }) { Text("从其他位置选择", color = MaterialTheme.colorScheme.primary) }
            },
            dismissButton = {
                TextButton(onClick = { folderBackups = null }) {
                    Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        )
    }
    if (pendingImport != null) {
        AlertDialog(
            onDismissRequest = { pendingImport = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("恢复备份", color = MaterialTheme.colorScheme.onSurface) },
            text = {
                Text(
                    "将用备份覆盖当前的媒体源、观看进度、评分与全部设置，恢复完成后应用会自动重启。确定恢复？",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val uri = pendingImport
                    pendingImport = null
                    if (uri != null) {
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching {
                                    context.contentResolver.openInputStream(uri)?.use {
                                        Backup.import(context, it)
                                    } ?: throw IllegalArgumentException("打不开这个文件")
                                }
                            }
                            result.onSuccess { s ->
                                Toast.makeText(
                                    context,
                                    "恢复完成：${s.sources} 个媒体源 · ${s.progressRows} 条进度" +
                                        (if (s.credentialsStripped)
                                            "；备份不含密码，媒体源请重新填一次密码" else "") +
                                        "，正在重启",
                                    Toast.LENGTH_LONG
                                ).show()
                                val restart = context.packageManager
                                    .getLaunchIntentForPackage(context.packageName)
                                restart?.addFlags(
                                    Intent.FLAG_ACTIVITY_NEW_TASK or
                                        Intent.FLAG_ACTIVITY_CLEAR_TASK
                                )
                                if (restart != null) context.startActivity(restart)
                                android.os.Process.killProcess(android.os.Process.myPid())
                            }.onFailure { e ->
                                Toast.makeText(
                                    context,
                                    "恢复失败：${e.message ?: "文件有问题"}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }) { Text("恢复", color = MaterialTheme.colorScheme.primary) }
            },
            dismissButton = {
                TextButton(onClick = { pendingImport = null }) {
                    Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        )
    }
}

@Composable
private fun MineImageCapSection(onAfterEnforce: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // v0.14: image cache cap — poster/cover caches only
    // (Coil disk cache + covers frame grabs). Subtitles,
    // metadata, progress and power records are never capped.
    Spacer(Modifier.height(20.dp))
    var imgCapMb by remember { mutableIntStateOf(Prefs.imageCacheCapMb(context)) }
    Text("图片缓存上限", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(4.dp))
    Text(
        "只约束海报/封面图片缓存；超限时按最旧淘汰（抓帧组整组回收）。Coil 缓存部分下次启动生效，抓帧缓存立即生效。",
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, lineHeight = 17.sp
    )
    Spacer(Modifier.height(10.dp))
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        listOf(100, 200, 500, 1024, 0).forEach { mb ->
            val sel = imgCapMb == mb
            Box(
                Modifier.clip(RoundedCornerShape(50))
                    .background(
                        if (sel) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surface
                    )
                    .clickable {
                        imgCapMb = mb
                        Prefs.setImageCacheCapMb(context, mb)
                        scope.launch {
                            withContext(Dispatchers.IO) { CacheMgmt.enforceImageCap(context) }
                            onAfterEnforce()
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 7.dp)
            ) {
                Text(
                    if (mb == 0) "不限制" else if (mb == 1024) "1 GB" else "$mb MB",
                    color = if (sel) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurface,
                    fontSize = 13.sp
                )
            }
            Spacer(Modifier.width(8.dp))
        }
    }
    Spacer(Modifier.height(24.dp))
}

/** v0.16.7 SettingsPane rail: the settings categories on the
 * left of the tablet settings page, with the 平板模式 switch
 * pinned at the foot — it stays reachable from every category
 * (it is also the way OUT of tablet mode). */
@Composable
private fun SettingsPaneNav(
    categories: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    tabletMode: Boolean,
    onTabletModeChange: (Boolean) -> Unit,
    // v0.16.8: the rail width is the wide form's function
    // (FULL 208 / COMPACT 156 — see WideLayout.settingsNavWidth).
    width: Dp
) {
    Column(
        Modifier.width(width).fillMaxHeight()
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 12.dp, vertical = 16.dp)
    ) {
        Text("设置分类", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        categories.forEachIndexed { i, name ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(
                        if (selected == i) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                        else Color.Transparent
                    )
                    .clickable { onSelect(i) }
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    name,
                    color = if (selected == i) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurface,
                    fontSize = 15.sp,
                    fontWeight = if (selected == i) FontWeight.Bold else FontWeight.Normal
                )
            }
            Spacer(Modifier.height(4.dp))
        }
        Spacer(Modifier.weight(1f))
        // TV 恒宽屏：平板模式开关无意义，整行隐藏（手机版不变）。
        if (!Prefs.isTv) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "平板模式", color = MaterialTheme.colorScheme.onSurface,
                fontSize = 14.sp, modifier = Modifier.weight(1f)
            )
            Switch(
                checked = tabletMode,
                onCheckedChange = onTabletModeChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                    checkedTrackColor = MaterialTheme.colorScheme.primary
                )
            )
        }
    }
}

/** v0.16.8: STACKED wide form settings nav — the category rail
 * turned sideways: a horizontal chip strip above the list, so
 * tablet mode on a portrait phone still gets formed category
 * navigation instead of a squeezed side rail. The 平板模式
 * switch rides at the strip's end — still reachable from every
 * category, still the way OUT of tablet mode. */
@Composable
private fun SettingsCategoryStrip(
    categories: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    tabletMode: Boolean,
    onTabletModeChange: (Boolean) -> Unit
) {
    LazyRow(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        items(categories.size) { i ->
            val on = selected == i
            Box(
                Modifier.clip(RoundedCornerShape(999.dp))
                    .background(
                        if (on) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                        else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
                    )
                    .clickable { onSelect(i) }
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            ) {
                Text(
                    categories[i],
                    color = if (on) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurface,
                    fontSize = 14.sp,
                    fontWeight = if (on) FontWeight.Bold else FontWeight.Normal
                )
            }
        }
        if (!Prefs.isTv) item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "平板模式", color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 13.sp
                )
                Spacer(Modifier.width(4.dp))
                Switch(
                    checked = tabletMode,
                    onCheckedChange = onTabletModeChange,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                        checkedTrackColor = MaterialTheme.colorScheme.primary
                    )
                )
            }
        }
    }
}

@Composable
fun MineScreen(
    sources: List<MediaSource>,
    errors: Map<String, String>,
    scanning: Boolean,
    // v0.15.18: the built-in 本机视频 source's switch (the source
    // itself is synthetic and never appears in `sources`).
    deviceEnabled: Boolean = true,
    onToggleDevice: (Boolean) -> Unit = {},
    // v0.16.7: tablet mode — owned by the shell (CinemaRoot); this
    // page hosts the switch and, in tablet mode, re-lays itself
    // out as the SettingsPane (category rail + filtered list).
    tabletMode: Boolean = false,
    onTabletModeChange: (Boolean) -> Unit = {},
    onAddLocal: () -> Unit,
    onAddSmb: () -> Unit,
    onAddDav: () -> Unit,
    onBrowseNetwork: () -> Unit,
    // TV 专属：手机扫码填源建源回调（本地填写入口保留并存）。
    onAddSource: (MediaSource) -> Unit = {},
    onDelete: (MediaSource) -> Unit,
    onRescan: () -> Unit,
    onClearProgress: () -> Unit,
    onThemeSelected: (Int) -> Unit,
    // v0.14.3: the Mine page's 观看历史 entry row is gone — history
    // is the fourth bottom-nav tab now.
    // v0.14 (B/C): browse a source folder-by-folder; change its kind
    // (persists the source and triggers a rescan of everything).
    onBrowseSource: (MediaSource) -> Unit = {},
    onChangeKind: (MediaSource, SourceKind) -> Unit = { _, _ -> },
    onOpenAbout: () -> Unit = {},
    // v0.14.3: diagnostic log page entry.
    onOpenDiag: () -> Unit = {},
    // v0.14.4: tutorial page entry.
    onOpenTutorial: () -> Unit = {},
    // v0.14.3: bump CinemaRoot's wallpaper version tick after an
    // import/clear so the background layer re-reads the private copy.
    onWallpaperChanged: () -> Unit = {},
    // v0.14.7: after a hidden-path restore, the shell re-applies the
    // library rules so the content comes back without a rescan.
    onHiddenRestored: () -> Unit = {}
) {
    val context = LocalContext.current
    // v0.14.2: the footer / About row read the REAL versionName —
    // the hardcoded "v0.14" footer had already drifted a release
    // behind by 0.14.1.
    val appVersionName = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
    }
    val scope = rememberCoroutineScope()
    // v0.15.99: deleting a source asks first (audit UI M6) — the
    // sweep also removes its manual pins and hidden records.
    var pendingDeleteSource by remember { mutableStateOf<MediaSource?>(null) }
    var landscape by remember { mutableStateOf(Prefs.playerLandscape(context)) }
    var seekSec by remember { mutableIntStateOf(Prefs.seekSeconds(context)) }
    var gestures by remember { mutableStateOf(Prefs.gesturesEnabled(context)) }
    var subtitleZh by remember { mutableStateOf(Prefs.subtitleZh(context)) }
    var tunnelPref by remember { mutableStateOf(Prefs.tunnelingEnabled(context)) }
    var postplayPref by remember { mutableStateOf(Prefs.postplayPrompt(context)) }
    var decoder by remember { mutableIntStateOf(Prefs.decoderMode(context)) }
    var kernel by remember { mutableIntStateOf(Prefs.kernel(context)) }
    var frameRatePref by remember { mutableStateOf(Prefs.frameRateMatch(context)) }
    var superResPref by remember { mutableStateOf(Prefs.mpvSuperRes(context)) }
    var srModePref by remember { mutableStateOf(Prefs.mpvSuperResMode(context)) }
    var patchPref by remember { mutableStateOf(Prefs.shaderPatchEnabled(context)) }
    var enhancePref by remember { mutableStateOf(Prefs.mpvEnhance(context)) }
    var enhanceTierPref by remember { mutableIntStateOf(Prefs.mpvEnhanceTier(context)) }
    var interpPref by remember { mutableStateOf(Prefs.mpvInterp(context)) }
    var interpKernelPref by remember { mutableStateOf(Prefs.mpvInterpKernel(context)) }
    var gpuBoostPref by remember { mutableStateOf(Prefs.gpuBoost(context)) }
    var gpuMaxPref by remember { mutableStateOf(Prefs.gpuMax(context)) }
    var skipIntro by remember { mutableIntStateOf(Prefs.skipIntroSeconds(context)) }
    var skipOutro by remember { mutableIntStateOf(Prefs.skipOutroSeconds(context)) }
    var tmdbKey by remember { mutableStateOf(Prefs.tmdbApiKey(context)) }
    var themeId by remember { mutableIntStateOf(Prefs.themeId(context)) }
    var pipOn by remember { mutableStateOf(Prefs.pipEnabled(context)) }
    var autoPipOn by remember { mutableStateOf(Prefs.autoPipEnabled(context)) }
    var lowBattery by remember { mutableStateOf(Prefs.lowBatteryAlert(context)) }
    var netSpeed by remember { mutableStateOf(Prefs.showNetSpeed(context)) }
    var wifiLockPref by remember { mutableStateOf(Prefs.wifiLockEnabled(context)) }
    // v0.14: root-assisted performance reads (default on; the su
    // prompt itself only appears on first HUD/info use).
    var rootPerfPref by remember { mutableStateOf(Prefs.rootPerfEnabled(context)) }
    // v0.14.1: the root probe state is user-visible (it used to fail
    // silently and latch). Polled once a second while this page is
    // composed — cheap volatile/Prefs reads only.
    var rootProbeState by remember { mutableStateOf(RootReader.state) }
    var rootProbeDenied by remember { mutableStateOf(Prefs.rootProbeDenied(context)) }
    // v0.14.2: batch health rides along — "AVAILABLE but every
    // batch fails" must be visible here, not silent (that exact
    // split is what the 0.14.1 device evidence showed).
    var rootBatchDiag by remember { mutableStateOf(RootReader.lastBatchDiag) }
    LaunchedEffect(Unit) {
        while (true) {
            rootProbeState = RootReader.state
            rootProbeDenied = Prefs.rootProbeDenied(context)
            rootBatchDiag = RootReader.lastBatchDiag
            delay(1_000)
        }
    }
    var showStream by remember { mutableStateOf(false) }
    // v0.15.88 (split pass 3): hoisted — the cache section's
    // stats effect and the image-cap chips both bump this tick.
    var cacheTick by remember { mutableIntStateOf(0) }
    var streamUrl by remember { mutableStateOf("") }
    // v0.14.3: custom wallpaper — the picked image is imported into
    // the private dir by Wallpaper, so the original can move freely.
    // v0.14.4: the picker itself is now SAF (OpenDocument, image/*)
    // at the user's request — on HyperOS the photo picker
    // (PickVisualMedia) opens a limited "selected photos" stream,
    // while the user wants to browse folders for the image. The
    // one-shot read grant is all the import needs (it copies the
    // bytes immediately), so no permission persists.
    var hasWallpaper by remember { mutableStateOf(Wallpaper.current(context) != null) }
    // v0.14.5: wallpaper 雾化 level （关/轻/中/强）, default 中.
    var wallpaperBlur by remember { mutableIntStateOf(Prefs.wallpaperBlurLevel(context)) }
    val wallpaperPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) { Wallpaper.importFrom(context, uri) }
                if (ok) {
                    hasWallpaper = true
                    onWallpaperChanged()
                    Toast.makeText(context, "壁纸已设置", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "这张图片读不了，换一张试试", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    // v0.15.18: device-source permission state. Granting it kicks
    // a rescan so the index appears without leaving the page.
    // Bug-hunt F19: Android 14 partial access
    // (READ_MEDIA_VISUAL_USER_SELECTED, API 34) counts as granted
    // here — the user picked "仅选定照片/视频" and the old code kept
    // saying 未授权 with an empty scan and no explanation. (The
    // manifest declaration + Scanner.scanDevice gate live in
    // AndroidManifest/Data.kt, outside this pass.)
    fun partialMediaGranted(): Boolean =
        Build.VERSION.SDK_INT >= 34 &&
            context.checkSelfPermission("android.permission.READ_MEDIA_VISUAL_USER_SELECTED") ==
                PackageManager.PERMISSION_GRANTED
    fun devicePermNow(): Boolean = Scanner.devicePermissionGranted(context) || partialMediaGranted()
    var devicePerm by remember { mutableStateOf(devicePermNow()) }
    // Permanent denial ("不再询问" / second denial): the system
    // auto-denies every further request with no UI, so 「去授权」
    // looked dead. Detect it in the result callback — denied AND
    // no rationale should be shown — and guide to system settings.
    var showPermSettingsGuide by remember { mutableStateOf(false) }
    val devicePermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        devicePerm = granted || partialMediaGranted()
        if (devicePerm) {
            if (!granted) Toast.makeText(
                context, "已按「仅选定内容」授权，只索引你选中的视频", Toast.LENGTH_LONG
            ).show()
            onRescan()
        } else {
            val act = context as? Activity
            val rationale = act?.shouldShowRequestPermissionRationale(
                Scanner.deviceVideoPermission()
            ) ?: true
            if (!rationale) showPermSettingsGuide = true
            else Toast.makeText(
                context, "没有视频读取权限，本机视频暂时索引不了", Toast.LENGTH_LONG
            ).show()
        }
    }
    // Switch flipped ON while ungranted asks right away (entry into
    // the page does not — only the off->on transition).
    var prevDeviceEnabled by remember { mutableStateOf(deviceEnabled) }
    LaunchedEffect(deviceEnabled) {
        val was = prevDeviceEnabled
        prevDeviceEnabled = deviceEnabled
        if (!was && deviceEnabled && !devicePermNow()) {
            devicePermLauncher.launch(Scanner.deviceVideoPermission())
        }
    }
    // Bug-hunt F18 (delete half): removing a LOCAL source releases
    // its persisted SAF grant, or the system's per-app grant quota
    // fills up over add/delete cycles and new folders stop sticking.
    // Skipped while another remaining source points at the same tree.
    fun deleteSourceReleasingGrant(s: MediaSource) {
        if (s.type == SourceType.LOCAL && s.id != "test-folder" &&
            sources.none { it.id != s.id && it.root == s.root }
        ) {
            try {
                val uri = Uri.parse(s.root)
                if (context.contentResolver.persistedUriPermissions.any { it.uri == uri }) {
                    context.contentResolver.releasePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            } catch (_: Exception) {
                // Grant already gone / not persistable: deletion proceeds.
            }
        }
        onDelete(s)
    }
    // v0.10: ASSRT subtitle token + power-record history state.
    var assrtToken by remember { mutableStateOf(Prefs.assrtToken(context)) }
    // v0.16.1: OpenSubtitles backup-source API key (same pattern).
    var openSubKey by remember { mutableStateOf(Prefs.openSubtitlesKey(context)) }
    // v0.14 (C): which source's kind is being edited (dialog below).
    var kindEditFor by remember { mutableStateOf<MediaSource?>(null) }
    var powerRecords by remember { mutableStateOf(PowerRecords.loadAll(context)) }
    var deletePowerTarget by remember { mutableStateOf<PowerRecord?>(null) }
    var confirmClearPower by remember { mutableStateOf(false) }
    // v0.15.73: restore-all is bulk + irreversible — confirm first
    // (user fat-fingered it once, 2026-11-04).
    var confirmRestoreAll by remember { mutableStateOf(false) }
    // v0.15.74: per-item restore/delete get the same confirm —
    // both destroy the record (content returns either way), and
    // the two buttons sit side by side (user ask, 2026-11-04).
    // Pair = (record, isDelete).
    var hiddenItemAction by remember { mutableStateOf<Pair<HiddenPath, Boolean>?>(null) }
    // v0.14.7: folder-path exclusions （已移除条目）, managed below.
    var hiddenPaths by remember { mutableStateOf(HiddenPaths.all(context)) }
    // v0.14.8: the section moved to the very bottom of this screen and
    // is collapsed by default (user: 放到下面 + 展开模式）.
    var hiddenExpanded by remember { mutableStateOf(false) }
    // v0.15.70: media-source list collapses (default collapsed,
    // persisted) so the page stops growing with every added source.
    var sourcesExpanded by remember { mutableStateOf(Prefs.mineSourcesExpanded(context)) }
    // v0.15.92: the 「极帧」 group folds (default collapsed,
    // persisted) — same pattern as the source list above.
    var jizhenExpanded by remember { mutableStateOf(Prefs.mineJizhenExpanded(context)) }
    // Records are written while PlayerActivity is alive; refresh the list
    // whenever this screen comes back to the foreground.
    val hostActivity = context as? ComponentActivity
    DisposableEffect(hostActivity) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                powerRecords = PowerRecords.loadAll(context)
                hiddenPaths = HiddenPaths.all(context)
                devicePerm = devicePermNow()
            }
        }
        hostActivity?.lifecycle?.addObserver(observer)
        onDispose { hostActivity?.lifecycle?.removeObserver(observer) }
    }
    // v0.16.7: tablet settings pane — the selected category
    // (tablet mode only; phone mode ignores it and renders every
    // section in the historical order). Declared AFTER all
    // pre-existing state on this page: additions only, nothing
    // reordered.
    var settingsCategory by remember { mutableIntStateOf(0) }
    val settingsCategories = listOf("媒体源", "外观", "播放", "极帧", "片库与工具", "记录与关于")

    // v0.16.7: the section list as ONE local composable, so the
    // page mounts it two ways: full-width (phone) or beside the
    // category rail (tablet SettingsPane). The category guards
    // inside only filter in tablet mode — phone mode renders
    // every item in the original order, unchanged.
    @Composable
    fun MineList(modifier: Modifier) {
    LazyColumn(modifier.padding(horizontal = pageSidePadding())) {
        if (!tabletMode || settingsCategory == 0) {
        item {
            Spacer(Modifier.height(20.dp))
            Text("我的", color = MaterialTheme.colorScheme.onSurface, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(20.dp))
            // v0.15.70: the source list folds under this header row
            // (count includes the built-in device source). The
            // add-source buttons below stay outside the fold.
            // v0.15.72: the row is a real button now — surface fill,
            // a full-height tap target, brighter count, chevron.
            // (v0.15.70's plain text row read too small/faint over
            // the wallpaper; user-hit.) Count covers user sources
            // only: the device card sits outside the fold now.
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).clickable {
                    sourcesExpanded = !sourcesExpanded
                    Prefs.setMineSourcesExpanded(context, sourcesExpanded)
                }.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("媒体源", color = MaterialTheme.colorScheme.onSurface, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                Text("共 ${sources.size} 个源", color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
                Spacer(Modifier.width(8.dp))
                Text(if (sourcesExpanded) "收起 ▴" else "展开 ▾", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp)
            }
            Spacer(Modifier.height(10.dp))
        }
        // v0.15.18: the built-in device source, pinned above the
        // user sources. No browse/delete/kind rows — it is an
        // on/off index, not a folder.
        // v0.15.72: OUTSIDE the fold (user ruling) — it is a toggle,
        // not a list entry; its state must stay visible.
        item {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.Smartphone, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("本机视频", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        when {
                            !deviceEnabled -> "已关闭"
                            devicePerm -> "已开启 · 索引全机视频，与其他源混排"
                            else -> "需要视频读取权限才能索引"
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
                    )
                    if (deviceEnabled && !devicePerm) {
                        Text(
                            "去授权",
                            color = MaterialTheme.colorScheme.primary, fontSize = 12.sp,
                            modifier = Modifier.clickable {
                                devicePermLauncher.launch(Scanner.deviceVideoPermission())
                            }.padding(vertical = 2.dp)
                        )
                    }
                }
                Switch(
                    checked = deviceEnabled,
                    onCheckedChange = onToggleDevice,
                    colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
                )
            }
            Spacer(Modifier.height(10.dp))
        }
        if (sourcesExpanded) {
        items(sources, key = { it.id }) { s ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    when (s.type) {
                        SourceType.LOCAL -> Icons.Filled.FolderOpen
                        SourceType.SMB -> Icons.Filled.Storage
                        SourceType.WEBDAV -> Icons.Filled.Cloud
                        SourceType.DEVICE -> Icons.Filled.Smartphone
                    },
                    contentDescription = null, tint = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(s.name, color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(s.describe(), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    // v0.14 (C): the source's kind is visible and
                    // tappable — changing it re-saves the source and
                    // the shell rescans with the new rule.
                    Text(
                        "归属：${s.kindLabel()}（点此修改）",
                        color = MaterialTheme.colorScheme.primary, fontSize = 12.sp,
                        modifier = Modifier.clickable { kindEditFor = s }.padding(vertical = 2.dp)
                    )
                    errors[s.id]?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
                // v0.14 (B): browse this source as-is, folder by folder.
                TextButton(onClick = { onBrowseSource(s) }) {
                    Text("浏览", color = MaterialTheme.colorScheme.primary, fontSize = 14.sp)
                }
                if (s.id == "test-folder") {
                    // The preset test folder is app-owned scratch:
                    // its delete is a labeled button, and the shell
                    // wipes the folder itself along with the source
                    // entry (real sources never touch user files).
                    // S1/D1: it goes through the same confirmation
                    // dialog as every other source — no one-tap
                    // recursive delete.
                    TextButton(onClick = { pendingDeleteSource = s }) {
                        Text("删除测试文件夹", color = MaterialTheme.colorScheme.error, fontSize = 14.sp, maxLines = 1, softWrap = false)
                    }
                } else {
                    IconButton(onClick = { pendingDeleteSource = s }) {
                        Icon(Icons.Filled.Delete, contentDescription = "删除", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        }
        item {
            // v0.10/D+G: flat tonal buttons — solid secondaryContainer
            // fill, NO outline, stadium shape, equal weights, and labels
            // forced to a single line (WebDAV used to wrap into "WebD/AV"
            // inside its outlined button).
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TonalButton(
                    onClick = onAddLocal, modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 10.dp)
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Text("本地", maxLines = 1, softWrap = false)
                }
                TonalButton(
                    onClick = onAddSmb, modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 10.dp)
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Text("SMB", maxLines = 1, softWrap = false)
                }
                TonalButton(
                    onClick = onAddDav, modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 10.dp)
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Text("WebDAV", maxLines = 1, softWrap = false)
                }
            }
            Spacer(Modifier.height(10.dp))
            TonalButton(onClick = onBrowseNetwork, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.Wifi, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text("浏览本地网络（自动发现 SMB 设备）", maxLines = 1, softWrap = false)
            }
            // TV 专属（0.1.7-tv 用户定）：增加手机扫码填源入口，
            // 与上面 TV 本地填写并存、两种都行。
            if (Prefs.isTv) {
                Spacer(Modifier.height(10.dp))
                var phoneSourceType by remember { mutableStateOf<SourceType?>(null) }
                if (phoneSourceType != null) {
                    TvPhoneSourceCard(
                        type = phoneSourceType!!,
                        onAdd = { s -> onAddSource(s); phoneSourceType = null },
                        onClose = { phoneSourceType = null }
                    )
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TonalButton(
                            onClick = { phoneSourceType = SourceType.SMB },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 10.dp)
                        ) { Text("手机扫码填 SMB", maxLines = 1, softWrap = false) }
                        TonalButton(
                            onClick = { phoneSourceType = SourceType.WEBDAV },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 10.dp)
                        ) { Text("手机扫码填 WebDAV", maxLines = 1, softWrap = false) }
                    }
                }
            }
        }
        }
        if (!tabletMode || settingsCategory == 1) {
        item {
            MineThemeSection(
                themeId = themeId,
                onThemePicked = { themeId = it; onThemeSelected(it) },
                hasWallpaper = hasWallpaper,
                onPickWallpaper = { wallpaperPicker.launch(arrayOf("image/*")) },
                onClearWallpaper = {
                    Wallpaper.clear(context)
                    hasWallpaper = false
                    onWallpaperChanged()
                    Toast.makeText(context, "壁纸已清除", Toast.LENGTH_SHORT).show()
                },
                wallpaperBlur = wallpaperBlur,
                onBlurPicked = {
                    wallpaperBlur = it
                    Prefs.setWallpaperBlurLevel(context, it)
                    onWallpaperChanged()
                }
            )
            // v0.16.7: the tablet-mode switch itself — in the
            // list here; in tablet mode it is ALSO pinned at the
            // settings rail's foot, so it stays reachable from
            // every category (it is the way out of tablet mode).
            // TV 恒宽屏：整行隐藏，手机版不变。
            if (!Prefs.isTv) Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("平板模式", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
                    Text(
                        "开启后整个应用切到宽屏布局：海报墙加密、详情与设置双栏、左侧导航栏",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
                    )
                }
                Switch(
                    checked = tabletMode,
                    onCheckedChange = onTabletModeChange,
                    colors = SwitchDefaults.colors(checkedThumbColor = MaterialTheme.colorScheme.onPrimary, checkedTrackColor = MaterialTheme.colorScheme.primary)
                )
            }
            Spacer(Modifier.height(10.dp))
        }
        }
        if (!tabletMode || settingsCategory == 2) {
        item {
            MinePlaybackBasicsSection(
                landscape = landscape,
                onLandscape = { landscape = it; Prefs.setPlayerLandscape(context, it) },
                seekSec = seekSec,
                onSeekSec = { seekSec = it; Prefs.setSeekSeconds(context, it) },
                gestures = gestures,
                onGestures = { gestures = it; Prefs.setGesturesEnabled(context, it) },
                subtitleZh = subtitleZh,
                onSubtitleZh = { subtitleZh = it; Prefs.setSubtitleZh(context, it) },
                tunnelPref = tunnelPref,
                onTunnel = { tunnelPref = it; Prefs.setTunnelingEnabled(context, it) },
                decoder = decoder,
                onDecoder = { decoder = it; Prefs.setDecoderMode(context, it) },
                kernel = kernel,
                onKernel = { kernel = it; Prefs.setKernel(context, it) }
            )
        }
        }
        if (!tabletMode || settingsCategory == 3) {
        item {
            // v0.15.92: 「极帧」 fold — the MPV picture system
            // （超分/臻彩/补帧/GPU 调度） is one interlocking group
            // (mutual exclusion + one arbiter), so it folds as one.
            // Same header pattern as the 媒体源 fold; the summary
            // line mirrors the live prefs so a collapsed fold still
            // says what is on. Player-page chips keep quick toggles.
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(JizhenOrange.copy(alpha = 0.20f).compositeOver(MaterialTheme.colorScheme.surface)).clickable {
                    jizhenExpanded = !jizhenExpanded
                    Prefs.setMineJizhenExpanded(context, jizhenExpanded)
                }.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // v0.15.94: mini logo mark — brand-orange tile +
                // white bolt, echoing the app icon.
                Box(
                    Modifier.clip(RoundedCornerShape(8.dp)).background(JizhenOrange).padding(5.dp)
                ) {
                    Icon(Icons.Filled.Bolt, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("极帧画质引擎", color = MaterialTheme.colorScheme.onSurface, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Text(
                        if (Prefs.isTv) "臻彩 ${if (enhancePref) "开" else "关"} · 补帧 ${if (interpPref) "开" else "关"} · 高刷 ${if (frameRatePref) "开" else "关"}"
                        else "超分 ${if (!superResPref) "关" else if (srModePref == 1) "拉满" else "智能"} · 臻彩 ${if (enhancePref) "开" else "关"} · 补帧 ${if (interpPref) "开" else "关"} · 调度 ${if (gpuMaxPref) "满血" else if (gpuBoostPref) "智能" else "关"} · 高刷 ${if (frameRatePref) "开" else "关"}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp
                    )
                }
                Text(if (jizhenExpanded) "收起 ▴" else "展开 ▾", color = MaterialTheme.colorScheme.primary, fontSize = 15.sp)
            }
            Spacer(Modifier.height(10.dp))
            AnimatedVisibility(visible = jizhenExpanded, enter = FoldEnter, exit = FoldExit) {
                Column {
            // v0.15.95: white cards, black text inside 极帧 (user
            // ruling) — a light scheme scoped to the group flips
            // every scheme-driven colour in the section at once;
            // the fold header keeps the brand orange.
            val jizhenScheme = MaterialTheme.colorScheme.copy(
                surface = Color.White,
                onSurface = Color(0xFF1B1B1B),
                onSurfaceVariant = Color(0xFF4D4D4D),
                surfaceVariant = Color(0xFFE9E4DE)
            )
            MaterialTheme(colorScheme = jizhenScheme, typography = JiboTypography) {
            MineMpvSection(
                superRes = superResPref, srMode = srModePref,
                onSrModePicked = { mode ->
                    when (mode) {
                        0 -> {
                            superResPref = false
                            Prefs.setMpvSuperRes(context, false)
                        }
                        1 -> {
                            superResPref = true
                            srModePref = 0
                            Prefs.setMpvSuperRes(context, true)
                            Prefs.setMpvSuperResMode(context, 0)
                            enhancePref = false
                            Prefs.setMpvEnhance(context, false)
                        }
                        else -> {
                            superResPref = true
                            srModePref = 1
                            Prefs.setMpvSuperRes(context, true)
                            Prefs.setMpvSuperResMode(context, 1)
                            enhancePref = false
                            Prefs.setMpvEnhance(context, false)
                        }
                    }
                },
                patch = patchPref,
                onPatchChange = { patchPref = it; Prefs.setShaderPatchEnabled(context, it) },
                enhance = enhancePref,
                onEnhanceChange = {
                    enhancePref = it
                    Prefs.setMpvEnhance(context, it)
                    if (it) {
                        superResPref = false
                        Prefs.setMpvSuperRes(context, false)
                    }
                },
                enhanceTier = enhanceTierPref,
                onEnhanceTier = { enhanceTierPref = it; Prefs.setMpvEnhanceTier(context, it) },
                interp = interpPref,
                onInterpChange = { interpPref = it; Prefs.setMpvInterp(context, it) },
                interpKernel = interpKernelPref,
                onInterpKernel = { interpKernelPref = it; Prefs.setMpvInterpKernel(context, it) },
                gpuBoost = gpuBoostPref, gpuMax = gpuMaxPref,
                frameRate = frameRatePref,
                onFrameRate = { frameRatePref = it; Prefs.setFrameRateMatch(context, it) },
                onGpuModePicked = { mode ->
                    when (mode) {
                        0 -> {
                            gpuBoostPref = false
                            gpuMaxPref = false
                            Prefs.setGpuBoost(context, false)
                            Prefs.setGpuMax(context, false)
                            GpuBoost.releaseAll(context)
                        }
                        1 -> {
                            gpuBoostPref = true
                            gpuMaxPref = false
                            Prefs.setGpuBoost(context, true)
                            Prefs.setGpuMax(context, false)
                        }
                        else -> {
                            gpuBoostPref = false
                            gpuMaxPref = true
                            Prefs.setGpuBoost(context, false)
                            Prefs.setGpuMax(context, true)
                        }
                    }
                }
            )
            }
                }
            }
        }
        }
        if (!tabletMode || settingsCategory == 2) {
        item {
            MineSwitchRowsSection(
                pip = pipOn, onPipChange = { pipOn = it; Prefs.setPipEnabled(context, it) },
                autoPip = autoPipOn, onAutoPipChange = { autoPipOn = it; Prefs.setAutoPipEnabled(context, it) },
                lowBattery = lowBattery, onLowBatteryChange = { lowBattery = it; Prefs.setLowBatteryAlert(context, it) },
                netSpeed = netSpeed, onNetSpeedChange = { netSpeed = it; Prefs.setShowNetSpeed(context, it) },
                wifiLock = wifiLockPref, onWifiLockChange = { wifiLockPref = it; Prefs.setWifiLockEnabled(context, it) },
                postplay = postplayPref, onPostplayChange = { postplayPref = it; Prefs.setPostplayPrompt(context, it) },
                rootPerf = rootPerfPref,
                onRootPerfChange = {
                    rootPerfPref = it
                    Prefs.setRootPerfEnabled(context, it)
                    if (it) RootReader.probeNow(context)
                },
                rootProbeState = rootProbeState, rootBatchDiag = rootBatchDiag, rootProbeDenied = rootProbeDenied
            )
        }
        }
        if (!tabletMode || settingsCategory == 4) {
        item {
            MineLibrarySection(
                skipIntro = skipIntro,
                onSkipIntro = { sec -> skipIntro = sec; Prefs.setSkipIntroSeconds(context, sec) },
                skipOutro = skipOutro,
                onSkipOutro = { sec -> skipOutro = sec; Prefs.setSkipOutroSeconds(context, sec) },
                tmdbKey = tmdbKey, onTmdbKeyChange = { tmdbKey = it },
                onTmdbSave = {
                    Prefs.setTmdbApiKey(context, tmdbKey)
                    Toast.makeText(context, "TMDB Key 已保存，下次打开海报墙生效", Toast.LENGTH_SHORT).show()
                },
                assrtToken = assrtToken, onAssrtTokenChange = { assrtToken = it },
                onAssrtSave = {
                    Prefs.setAssrtToken(context, assrtToken)
                    Toast.makeText(context, "ASSRT Token 已保存", Toast.LENGTH_SHORT).show()
                },
                openSubKey = openSubKey, onOpenSubKeyChange = { openSubKey = it },
                onOpenSubSave = {
                    Prefs.setOpenSubtitlesKey(context, openSubKey)
                    Toast.makeText(context, "OpenSubtitles Key 已保存", Toast.LENGTH_SHORT).show()
                },
                // TV 专属：手机联动保存后刷新三项显示。
                onKeysReloaded = {
                    tmdbKey = Prefs.tmdbApiKey(context)
                    assrtToken = Prefs.assrtToken(context)
                    openSubKey = Prefs.openSubtitlesKey(context)
                }
            )
            MineToolsSection(
                onOpenStream = { showStream = true },
                scanning = scanning,
                onRescan = onRescan,
                onOpenTutorial = onOpenTutorial,
                onOpenDiag = onOpenDiag,
                onClearProgress = onClearProgress
            )

            MineCacheSection(cacheTick = cacheTick, onBumpTick = { cacheTick++ })
            MineBackupSection()
            MineImageCapSection(onAfterEnforce = { cacheTick++ })
        }
        }
        if (!tabletMode || settingsCategory == 5) {
        item {
            // v0.14: About entry (app-details style).
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .clickable { onOpenAbout() }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("关于", color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp, modifier = Modifier.weight(1f))
                Text("极播 $appVersionName ›", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            }
            Spacer(Modifier.height(16.dp))
            // v0.14.2: no single-device branding (the product
            // targets all devices now) and a dynamic version.
            Text("极播 v$appVersionName · SMB / WebDAV / 本地", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            Spacer(Modifier.height(4.dp))
            // v0.14.3: product credit (user's wording, verbatim).
            Text("戏言玩家 与 Muse 好大儿 共同制作", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            Spacer(Modifier.height(20.dp))
        }
        // ---------- v0.10: 耗电记录 (written by PlayerActivity) ----------
        // TV 插电使用：耗电记录整段隐藏，手机版不变。
        if (!Prefs.isTv) item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("耗电记录", color = MaterialTheme.colorScheme.onSurface, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (powerRecords.isNotEmpty()) {
                    TextButton(onClick = { confirmClearPower = true }) {
                        Text("清空", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            Text("整机功耗估算（含屏幕与系统），非仅本应用", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            Spacer(Modifier.height(10.dp))
            if (powerRecords.isEmpty()) {
                Text("暂无记录，在播放页点「耗电」芯片开始记录", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            } else {
                powerRecords.forEach { r ->
                    PowerRecordRow(r) { deletePowerTarget = r }
                    Spacer(Modifier.height(10.dp))
                }
            }
            Spacer(Modifier.height(20.dp))
        }
        // ---------- v0.14.8: 已移除条目 — moved to the very bottom of
        // this screen, collapsed by default (user: 放到下面、展开模式）.
        // Expanding shows compact rows; each carries 恢复 and 删除
        // (deleting the record — the record is the hiding mechanism, so
        // the folder returns to the library either way; the source
        // files are never touched). Hidden entirely when empty.
        if (hiddenPaths.isNotEmpty()) {
            item {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .clickable { hiddenExpanded = !hiddenExpanded }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Filled.FolderOpen, contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        "已移除条目（${hiddenPaths.size}）",
                        color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        if (hiddenExpanded) "收起" else "展开",
                        color = MaterialTheme.colorScheme.primary, fontSize = 14.sp
                    )
                }
                Spacer(Modifier.height(10.dp))
            }
            if (hiddenExpanded) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "长按海报或详情页选集选择「从片库移除」藏起来的文件夹与单个视频。恢复或删除记录后，内容都会原样回到片库（源文件未动）。",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { confirmRestoreAll = true }) { Text("恢复全部", color = MaterialTheme.colorScheme.primary, fontSize = 14.sp) }
                    }
                    Spacer(Modifier.height(10.dp))
                }
                items(hiddenPaths, key = { it.prefix }) { hp ->
                    // Compact row (v0.14.8): the subtitle shows only where
                    // the folder lives, in human terms — strip the scheme
                    // and source id off the internal prefix, drop the
                    // folder's own name (already the title), keep the
                    // parent path. The raw cinema-smb://… string used to
                    // eat two lines per row (user: 占地方）.
                    val hpLoc = hp.prefix.substringAfter("://", "")
                        .substringAfter('/', "")
                        .substringBeforeLast('/', "")
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surface).padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Filled.FolderOpen, contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(if (hp.file) "（单条）" + hp.name else hp.name, color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (hpLoc.isNotEmpty()) {
                                Text(hpLoc, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        TextButton(onClick = { hiddenItemAction = hp to false }) { Text("恢复", color = MaterialTheme.colorScheme.primary, fontSize = 14.sp) }
                        TextButton(onClick = { hiddenItemAction = hp to true }) { Text("删除", color = MaterialTheme.colorScheme.error, fontSize = 14.sp) }
                    }
                    Spacer(Modifier.height(10.dp))
                }
            }
        }
        }
    }
    }

    // v0.16.8: the settings shell follows THIS page's measured
    // width (BoxWithConstraints — the shell rail outside is
    // already subtracted). Phone mode: the historical full
    // list, untouched. Tablet STACKED: chip strip + single
    // column. COMPACT/FULL: SettingsPane with the form's rail
    // width. The category guards inside MineList key off
    // settingsCategory in every tablet form alike.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val form = wideForm(tabletMode, maxWidth.value.toInt())
        when {
            !tabletMode -> MineList(Modifier.fillMaxSize())
            form == WideForm.STACKED -> Column(Modifier.fillMaxSize()) {
                SettingsCategoryStrip(
                    categories = settingsCategories,
                    selected = settingsCategory,
                    onSelect = { settingsCategory = it },
                    tabletMode = tabletMode,
                    onTabletModeChange = onTabletModeChange
                )
                MineList(Modifier.weight(1f).fillMaxWidth())
            }
            else -> SettingsPane(
                nav = {
                    SettingsPaneNav(
                        categories = settingsCategories,
                        selected = settingsCategory,
                        onSelect = { settingsCategory = it },
                        tabletMode = tabletMode,
                        onTabletModeChange = onTabletModeChange,
                        width = settingsNavWidth(form)
                    )
                },
                content = { MineList(Modifier.fillMaxSize()) }
            )
        }
    }

    pendingDeleteSource?.let { s ->
        AlertDialog(
            onDismissRequest = { pendingDeleteSource = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("删除媒体源？", color = MaterialTheme.colorScheme.onSurface) },
            text = {
                Text(
                    when {
                        s.id == "test-folder" &&
                            Sources.isSafeTestFolder(context, s) ->
                            "删除「${s.name}」：测试文件夹里的文件（包括你放进去的视频）" +
                                "会一并删除，不可恢复。"
                        s.id == "test-folder" ->
                            // Forged/foreign test-folder entry: only
                            // the entry goes, files are not touched.
                            "删除「${s.name}」：只移除这个源条目，" +
                                "它指向的文件夹不会被删除。"
                        else ->
                            "删除「${s.name}」：该源的手动添加条目与隐藏记录会一并移除，" +
                                "不可恢复；源文件本身不会被删除。"
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDeleteSource = null
                    // S1/D1 defense in depth: an unsafe test-folder
                    // root is swapped for a nonexistent path inside
                    // the app-owned scratch dir before the shell
                    // sees it, so its recursive delete can only
                    // ever land on the real jibo-test folder.
                    val target = if (
                        s.id == "test-folder" &&
                        !Sources.isSafeTestFolder(context, s)
                    ) {
                        s.copy(
                            root = java.io.File(
                                Sources.expectedTestFolder(context),
                                ".jibo-delete-guard-nonexistent"
                            ).absolutePath
                        )
                    } else s
                    deleteSourceReleasingGrant(target)
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteSource = null }) { Text("取消") }
            }
        )
    }

    if (showPermSettingsGuide) {
        AlertDialog(
            onDismissRequest = { showPermSettingsGuide = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("权限已被系统拦截", color = MaterialTheme.colorScheme.onSurface) },
            text = {
                Text(
                    "视频读取权限之前被拒绝过，系统不再弹授权框了。到系统设置里把「极播」的照片和视频权限打开，回来就能索引本机视频。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showPermSettingsGuide = false
                    try {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null)
                            )
                        )
                    } catch (_: Exception) {
                        Toast.makeText(context, "打不开系统设置，请手动到设置里给极播开权限", Toast.LENGTH_LONG).show()
                    }
                }) { Text("去系统设置", color = MaterialTheme.colorScheme.primary) }
            },
            dismissButton = {
                TextButton(onClick = { showPermSettingsGuide = false }) {
                    Text("先不用", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        )
    }

    deletePowerTarget?.let { r ->
        AlertDialog(
            onDismissRequest = { deletePowerTarget = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("删除这条耗电记录？", color = MaterialTheme.colorScheme.onSurface) },
            text = { Text("《${r.title}》", color = MaterialTheme.colorScheme.onSurfaceVariant) },
            confirmButton = {
                TextButton(onClick = {
                    PowerRecords.delete(context, r.startMs)
                    powerRecords = PowerRecords.loadAll(context)
                    deletePowerTarget = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deletePowerTarget = null }) { Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant) } }
        )
    }
    if (confirmClearPower) {
        AlertDialog(
            onDismissRequest = { confirmClearPower = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("清空全部耗电记录？", color = MaterialTheme.colorScheme.onSurface) },
            confirmButton = {
                TextButton(onClick = {
                    PowerRecords.clear(context)
                    powerRecords = emptyList()
                    confirmClearPower = false
                }) { Text("清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClearPower = false }) { Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant) } }
        )
    }
    if (confirmRestoreAll) {
        AlertDialog(
            onDismissRequest = { confirmRestoreAll = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("恢复全部隐藏记录？", color = MaterialTheme.colorScheme.onSurface) },
            text = { Text("共 ${hiddenPaths.size} 条，恢复后这些内容都会回到片库（源文件不动）。", color = MaterialTheme.colorScheme.onSurfaceVariant) },
            confirmButton = {
                TextButton(onClick = {
                    HiddenPaths.restoreAll(context)
                    hiddenPaths = HiddenPaths.all(context)
                    onHiddenRestored()
                    confirmRestoreAll = false
                    Toast.makeText(context, "已恢复全部条目", Toast.LENGTH_SHORT).show()
                }) { Text("恢复全部", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmRestoreAll = false }) { Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant) } }
        )
    }
    hiddenItemAction?.let { (hp, isDelete) ->
        AlertDialog(
            onDismissRequest = { hiddenItemAction = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(if (isDelete) "删除这条移除记录？" else "恢复这一条？", color = MaterialTheme.colorScheme.onSurface) },
            text = { Text("《${hp.name}》会回到片库（源文件未动）。", color = MaterialTheme.colorScheme.onSurfaceVariant) },
            confirmButton = {
                TextButton(onClick = {
                    if (isDelete) HiddenPaths.deleteRecord(context, hp.prefix) else HiddenPaths.restore(context, hp.prefix)
                    hiddenPaths = HiddenPaths.all(context)
                    onHiddenRestored()
                    hiddenItemAction = null
                    Toast.makeText(context, if (isDelete) "已删除记录" else "已恢复", Toast.LENGTH_SHORT).show()
                }) { Text(if (isDelete) "删除" else "恢复", color = if (isDelete) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary) }
            },
            dismissButton = { TextButton(onClick = { hiddenItemAction = null }) { Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant) } }
        )
    }

    if (showStream) {
        AlertDialog(
            onDismissRequest = { showStream = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("打开网络串流", color = MaterialTheme.colorScheme.onSurface) },
            text = {
                Field("粘贴视频地址，如 http://192.168.2.10/movie.mp4", streamUrl) { streamUrl = it }
            },
            confirmButton = {
                TextButton(
                    enabled = streamUrl.trim().startsWith("http"),
                    onClick = {
                        val url = streamUrl.trim()
                        showStream = false
                        play(context, VideoItem(url, url.substringAfterLast('/').ifBlank { "网络串流" }, Kind.MOVIE, null, null, null, 0L, ""))
                    }
                ) { Text("播放", color = MaterialTheme.colorScheme.primary) }
            },
            dismissButton = { TextButton(onClick = { showStream = false }) { Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant) } }
        )
    }

    // v0.14 (C): change an existing source's kind; saving the source
    // re-triggers the shell's scan with the new classification rule.
    kindEditFor?.let { s ->
        AlertDialog(
            onDismissRequest = { kindEditFor = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("设置归属", color = MaterialTheme.colorScheme.onSurface) },
            text = {
                Column {
                    Text(
                        "《${s.name}》里的视频算电影还是剧集。改完会重新扫描，条目级的手动归属（长按海报设置）仍然优先。",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp
                    )
                    Spacer(Modifier.height(12.dp))
                    KindSelector(s.kind) { k ->
                        onChangeKind(s, k)
                        kindEditFor = null
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { kindEditFor = null }) { Text("取消", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        )
    }
}


/** m:ss / h:mm:ss duration for power-record rows. */
private fun fmtDurationMs(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
    else String.format("%02d:%02d", m, s)
}


/** One row of the 「我的」页耗电记录区； long-press asks to delete it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PowerRecordRow(record: PowerRecord, onLongPress: () -> Unit) {
    val date = remember(record.startMs) {
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(record.startMs))
    }
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .combinedClickable(onClick = {}, onLongClick = onLongPress)
            .padding(16.dp)
    ) {
        Text(
            record.title.ifBlank { "（无标题）" },
            color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(4.dp))
        val detail = buildString {
            append(date)
            append(" · 时长 ").append(fmtDurationMs(record.durationMs))
            append(" · ").append(record.mah?.let { String.format("约 %.0f mAh", it) } ?: "耗电估算不可用")
            append(" · 掉电 ").append(record.levelDrop).append('%')
            record.avgPowerW?.let { append(String.format(" · 平均 %.1f W", it)) }
            if (record.byLevelFallback) append(" · 按电量差估算")
        }
        Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        record.note?.let {
            Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
    }
}


/**
 * v0.14.4: one poster-source toggle row in 我的 → 海报来源. State
 * lives in Prefs (default ON for every source); CoverArt's chain
 * reads it on each resolution, so a flip applies to the next
 * uncached poster without any restart.
 */
@Composable
private fun PosterSourceRow(label: String, note: String, prefKey: String) {
    val context = LocalContext.current
    var on by remember { mutableStateOf(Prefs.posterSourceEnabled(context, prefKey)) }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
            Text(note, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        Switch(
            checked = on,
            onCheckedChange = { on = it; Prefs.setPosterSourceEnabled(context, prefKey, it) },
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                checkedTrackColor = MaterialTheme.colorScheme.primary
            )
        )
    }
}

