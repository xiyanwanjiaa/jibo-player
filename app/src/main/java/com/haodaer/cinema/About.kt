package com.haodaer.cinema

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * v0.14 About page (Findroid-style app-details layout): the app mark,
 * name and version, then a hand-written open-source credits list —
 * name + license for everything the app actually ships. No
 * AboutLibraries dependency; this is a static page by design.
 */
@Composable
fun AboutScreen(onBack: () -> Unit) {
    // v0.14.2: dynamic version (was hardcoded and drifting).
    val context = LocalContext.current
    // v0.16.7: WideContent — tablet mode caps the column.
    val tablet = LocalTabletMode.current
    // TV 专属（2026-12-16 用户定）：TV 版是新版本、独立产品线，
    // 与手机版不同步代码/文案——关于页标题、理念、亮点、更新
    // 记录全部走 TV 自己的，手机版 0.16.x 记录不进 TV 包。
    // 共享文件里的 TV 改动一律 isTv 门控并标注 TV 专属，
    // 不回同步手机版；手机版分支原文不动。
    val isTv = com.haodaer.cinema.core.Prefs.isTv
    val form = LocalWideForm.current
    val versionText = remember {
        try {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
            "版本 ${pi.versionName}（$code）"
        } catch (_: Exception) {
            "版本 —"
        }
    }
    val credits = listOf(
        "Media3 / ExoPlayer" to "Apache License 2.0",
        "NextLib（FFmpeg 扩展）" to "Apache License 2.0",
        "FFmpeg" to "LGPL v2.1",
        "IJKPlayer" to "LGPL v2.1（基于 FFmpeg）",
        "mpv / libmpv 0.41（自编）" to "LGPL v2.1",
        "Anime4K（超分着色器）" to "MIT License",
        "smbj（SMB 客户端）" to "Apache License 2.0",
        "Coil（图片加载）" to "Apache License 2.0",
        "Room / AndroidX" to "Apache License 2.0",
        "OkHttp" to "Apache License 2.0",
        "Kotlin / Jetpack Compose" to "Apache License 2.0",
        // v0.16.6: the UI typeface — attribution per the font's
        // own license agreement (bundled with Huawei's font pack).
        "HarmonyOS Sans SC（界面字体 · 鸿蒙黑体）" to
            "HarmonyOS Sans Fonts License Agreement（© Huawei Device Co., Ltd.）"
    )
    Column(
        Modifier.wideContentMax(tablet, form).verticalScroll(rememberScrollState())
            .padding(horizontal = pageSidePadding())
    ) {
        Spacer(Modifier.height(16.dp))
        Text(
            "‹ 返回", color = MaterialTheme.colorScheme.primary, fontSize = 17.sp,
            modifier = Modifier.clickable { onBack() }.padding(vertical = 4.dp)
        )
        Spacer(Modifier.height(24.dp))
        Box(
            Modifier.size(76.dp).clip(RoundedCornerShape(18.dp)),
            contentAlignment = Alignment.Center
        ) {
            Image(
                painterResource(R.drawable.ic_launcher_background),
                contentDescription = null, modifier = Modifier.fillMaxSize()
            )
            Image(
                painterResource(R.drawable.ic_launcher_foreground),
                contentDescription = null, modifier = Modifier.fillMaxSize()
            )
        }
        Spacer(Modifier.height(16.dp))
        Text(
            if (isTv) "极播 TV 版" else "极播",
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = 22.sp, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(4.dp))
        Text(
            versionText,
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp
        )
        Spacer(Modifier.height(10.dp))
        // v0.14.3: product credit (user's wording, verbatim) —
        // prominent, next to the version, not a footnote.
        Text(
            "戏言玩家 与 Muse 好大儿 共同制作",
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = 16.sp, fontWeight = FontWeight.SemiBold
        )
        if (!isTv) {
        Spacer(Modifier.height(28.dp))
        // 项目地址 — the repo. v0.16.3 shipped it as tap-to-copy;
        // v0.16.4 (user call): a real link — bright text, tap opens
        // the repo in the browser. (On the 纯黑 theme the primary
        // IS a mid grey, so the brighter secondary carries it.)
        // Below it, the one-line update hint fed by the silent
        // startup check: this page is its ONLY surface.
        Text(
            "项目地址", color = MaterialTheme.colorScheme.onSurface,
            fontSize = 16.sp, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "极播已开源，源码与新版都在 GitHub 仓库里发布。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.5.sp, lineHeight = 21.sp
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "github.com/xiyanwanjiaa/jibo-player",
            color = MaterialTheme.colorScheme.secondary, fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
            modifier = Modifier.clickable {
                try {
                    context.startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(
                                "https://github.com/xiyanwanjiaa/jibo-player"
                            )
                        )
                    )
                } catch (_: Exception) {
                }
            }.padding(vertical = 4.dp)
        )
        // The update hint: shown only when the last successful
        // silent check found a release strictly newer than the
        // running build AND the user hasn't ignored that version.
        // Tapping opens the release page in the browser; 忽略
        // silences exactly that version (a newer one re-arms it).
        var ignoredTag by remember {
            mutableStateOf(com.haodaer.cinema.core.Prefs.ignoredUpdateTag(context))
        }
        val latestFound = remember { com.haodaer.cinema.core.Prefs.updateLatest(context) }
        val currentVersion = remember {
            try {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            } catch (_: Exception) {
                null
            }
        }
        val updateTag = latestFound?.first
        val updateTitle = latestFound?.second ?: updateTag
        if (updateTag != null && updateTag != ignoredTag && currentVersion != null &&
            UpdateCheck.isNewer(updateTag, currentVersion)
        ) {
            Spacer(Modifier.height(10.dp))
            Text(
                "发现新版：$updateTitle（点此去下载）",
                color = MaterialTheme.colorScheme.primary,
                fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable {
                    try {
                        context.startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(UpdateCheck.releaseUrl(updateTag))
                            )
                        )
                    } catch (_: Exception) {
                    }
                }.padding(vertical = 4.dp)
            )
            Text(
                "忽略这个版本",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
                modifier = Modifier.clickable {
                    com.haodaer.cinema.core.Prefs.setIgnoredUpdateTag(context, updateTag)
                    ignoredTag = updateTag
                }.padding(vertical = 4.dp)
            )
        }
        }
        Spacer(Modifier.height(28.dp))
        // v0.14.4: 产品理念 — plain words, no ad-speak. The credit
        // above keeps its prominent spot; this section sits between
        // the credit and the open-source list.
        Text(
            "产品理念", color = MaterialTheme.colorScheme.onSurface,
            fontSize = 16.sp, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(8.dp))
        (if (isTv) listOf(
            // TV 专属文案：独立产品线，不带手机版理念原文。
            "极播 TV 版是给电视和盒子做的独立版本，全程横屏、遥控器操作，本地文件和家里 NAS 直连播放。",
            "不设超分，只留臻彩并默认开——电视盒子的性能留给流畅播放。无广告，没捆绑，不需要注册。"
        ) else listOf(
            // v0.15.26: 理念为老大亲笔原稿（2026-11-02），仅经断句/错字/顺序的轻润色，老大亲审定版
            "一款以极致为目标的播放器。无广告，没捆绑，不需要注册。",
            "作为一款本地播放器，我们加了很多创意和创新，比如性能展示和功耗记录——这些东西，其他播放器很少会带。这款产品诞生之初，就是为了在看视频的时候能检测功耗、温度、占用率这些数据，这也是它的核心功能之一。",
            "有些功能需要 ROOT 才能用，用起来非常好，所以才叫「极播」。当然，没有 ROOT 也能正常运行，大部分功能照样跑得起来——没有 ROOT，它也是一款合格的播放器！",
            "而且这是一款市面上没有的、主打性能监视和功耗记录的播放器。不仅如此，还加入了很多更有趣的东西，希望大家用起来愉快！"
        )).forEach { para ->
            Text(
                para, color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.5.sp, lineHeight = 21.sp
            )
            Spacer(Modifier.height(8.dp))
        }
        Spacer(Modifier.height(16.dp))
        // v0.15.3: 产品亮点 — the user's own feature list, verbatim
        // wording (merged highlights + the MPV section).
        Text(
            "产品亮点", color = MaterialTheme.colorScheme.onSurface,
            fontSize = 16.sp, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(8.dp))
        (if (isTv) listOf(
            // TV 专属亮点：只讲电视上真有的，不带手机版超分/ROOT/调度文案。
            "横屏货架，遥控选片" to "全程横屏，海报墙加继续观看；侧边导航带文字标签，焦点环跟着遥控器走。",
            "三内核播放" to "默认 MPV 内核，Exo、IJK 可在设置里换；本地文件与 SMB/WebDAV 直连家里 NAS。",
            "臻彩默认开" to "修破源的轻量画质链默认开启、默认动漫档；不设超分，盒子性能优先保流畅。",
            "小极原色主题" to "海边码头底图配原色青绿一套，主题模糊默认关，图看得清、字也看得清。"
        ) else listOf(
            "三内核随心切换" to "Exo 主力全能、IJK 备用啃硬骨头、MPV 画质兼容王。一个内核播不动的片，换一个就播——设置里一键切换，下次打开即生效。",
            "解码四档，疑难自动改道" to "硬件+／硬件／软件+／软件四档任选，音频独立走硬解优先；碰上 Hi10P 这类解码器谎报支持的暗坑，自动识别改道软解，不让你对着黑屏干等。",
            "海报墙，多源供图" to "TMDB、豆瓣、Bangumi、AniList、TVmaze 多家海报源自动匹配成墙；贴错了还能在详情页手动换图钉住，一次选对，全剧共用。",
            "片库再乱也找得到" to "扫描聚合之外保留层级浏览：按文件夹一层层点进去，文件永远找得到；海报贴错了还能手动换图钉住、重新匹配资料。",
            "MPV 内核" to "第三内核 MPV（自编 libmpv 0.41）正式入列。专为画质与兼容而来：ASS 特效字幕完整渲染，Hi10P、杜比视界等疑难编码最稳；独享 Anime4K 智能超分（智能分档/拉满双模式，温度与丢帧双信号自动让档），低清片源实时锐化；外加高刷（屏幕跟随片源帧率，帧步均匀）与补帧（帧间过渡平滑，非插帧，平滑核三档可选）——超分、高刷、补帧在播放页都有芯片，随手开关。外挂字幕自动挂载，在线字幕可搜可选。root 设备另有智能调度与「满血」实验模式（见下面「ROOT 增强」条）。",
            "字幕管够" to "同目录外挂字幕自动挂载，ASS 特效完整渲染；没有现成的就在线搜（ASSRT 主源 + OpenSubtitles、SubHD、字幕库三个备选），下载即挂、按片缓存，下次打开还在。",
            "ROOT 增强：智能调度与硬件监测" to "可选增强，不开也不缺功能。开启后播放页直读整机 CPU/GPU 的频率、温度、占用与实时功耗，耗电按单片记账、播完出报告（无 root 自动降级、如实标注）。再进一步是智能调度：超分、补帧、GPU 频率三方联动——开播算账定频、丢帧先归因再升频、链太重依次让路、发热跟随系统限幅收顶，每次调整回读验证。",
            "看到哪，记到哪" to "断点续播、继续观看、观看历史、书签、单片设置记忆——一部片一个待遇；片尾自动提示下一集，连着看不用动手找。",
            "备份与恢复，一键搬家" to "媒体源、观看进度、评分、收藏、耗电记录和全部设置，打包成一个文件导出；换机、重装、降级翻车，选回备份导入即恢复。出于安全，备份文件不含源密码和各类 Key，恢复后重新填一次即可。",
            "评分，从「拉完了」到「夯爆了」" to "五档评分不用端着的话术：拉完了、npc、人上人、顶级、夯爆了。你觉得夯的，打满五星就自动进「夯殿堂」收藏目录——好片不用记名字，殿堂里随时翻出来重温。"
        )).forEach { (title, body) ->
            Text(
                title, color = MaterialTheme.colorScheme.onSurface,
                fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(2.dp))
            Text(
                body, color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.5.sp, lineHeight = 21.sp
            )
            Spacer(Modifier.height(10.dp))
        }
        Spacer(Modifier.height(16.dp))
        // 看板娘小极 — 一小段介绍＋人设页跳转（用户 2026-12-09 亲点补上；
        // 与开源版关于页同款，两条线保持一致）。
        Text(
            "看板娘小极", color = MaterialTheme.colorScheme.onSurface,
            fontSize = 16.sp, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(8.dp))
        Text(
            if (isTv) "极播 TV 版的看板娘是小极，极系列共用的人物。TV 版就一套原色青绿主题，海边码头底图里的她穿的就是原色风衣。她的来历、样子和身上的记号，都写在人设页里。"
            else "极播的看板娘是小极，极系列共用的人物。极播的七套主题全是她一个人：换主题，就是给她换一套颜色的风衣、鞋子和发尾渐变；默认那套青绿，就是她的原色。她的来历、样子和身上的记号，都写在人设页里。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.5.sp, lineHeight = 21.sp
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "小极人设页（点此打开）",
            color = MaterialTheme.colorScheme.secondary, fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
            modifier = Modifier.clickable {
                try {
                    context.startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(
                                "https://xiyanwanjiaa.github.io/jiqing/xiaoji.html"
                            )
                        )
                    )
                } catch (_: Exception) {
                }
            }.padding(vertical = 4.dp)
        )
        Spacer(Modifier.height(16.dp))
        // 极系列 — 同系列作品互带（用户 2026-12-09 亲点，v0.16.6
        // 落地）：极清的仓库地址与项目地址、人设页同款——亮字、
        // 点一下直接跳浏览器，不再停在纯文本复制。
        Text(
            "极系列", color = MaterialTheme.colorScheme.onSurface,
            fontSize = 16.sp, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "极清", color = MaterialTheme.colorScheme.onSurface,
            fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold
        )
        Spacer(Modifier.height(2.dp))
        Text(
            "同系列的 Windows 磁盘清理工具。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.5.sp, lineHeight = 21.sp
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "github.com/xiyanwanjiaa/jiqing",
            color = MaterialTheme.colorScheme.secondary, fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
            modifier = Modifier.clickable {
                try {
                    context.startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(
                                "https://github.com/xiyanwanjiaa/jiqing"
                            )
                        )
                    )
                } catch (_: Exception) {
                }
            }.padding(vertical = 4.dp)
        )
        Spacer(Modifier.height(16.dp))
        // 更新记录 — 只留最近 10 个版本（用户 2026-11-07 定），
        // 新版插入时最旧一条滚出。再往前靠 git 与产品说明留底。
        Text(
            "更新记录", color = MaterialTheme.colorScheme.onSurface,
            fontSize = 16.sp, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        (if (isTv) listOf(
            // TV 专属更新记录（独立产品线）：0.1.0 起逐版，
            // 只留最近 10 条，新版插入最旧滚出。手机版记录不进 TV。
            "0.1.8-tv" to "稳定性与安全大修：备份导入加白名单与限额、伪造源删不了任意目录、凭据加密迁移更稳；扫码填源会话会过期、填错不烧会话、Key 不再大屏明文；返回键逐层关、控制条不打断遥控导航；扫描防环路、网络响应限额、投屏令牌不进日志",
            "0.1.7-tv" to "默认 MPV 内核、臻彩默认开动漫档（手动选过的照旧尊重）；媒体源增加手机扫码填 SMB/WebDAV，与本地填写并存；按钮配色跟原色青绿主题走；播放页遥控适配：方向键遍历芯片与更多菜单、橙色焦点环、进度条左右键快进退，锁定/画中画/后台/截图 TV 隐藏；主页标题改「极播 TV 版」",
            "0.1.6-tv" to "砍多主题：TV 版只留原色青绿一套，主题选择入口移除，其余六套素材不进包；之前选过别的颜色更新后自动落回原色",
            "0.1.5-tv" to "TV 版独立成线：关于页换 TV 自己的版本与更新记录，不再挂手机版的记录。新增手机联动填 Key：「我的」里点开出二维码，手机扫码填 TMDB Key / ASSRT Token 保存即传到电视，不用遥控器逐字敲",
            "0.1.4-tv" to "七色主题修发色：发尾渐变跟主题走、银灰主体不动，下半身绿色残留扫净，粉红调浅",
            "0.1.3-tv" to "界面重构：主题模糊默认关、新海边码头图做七色主题，侧边导航玻璃卡带文字标签",
            "0.1.2-tv" to "设置页藏净手机专属项：平板模式开关、手势调亮度音量、画中画、GPU 调度、耗电记录等 TV 不显示",
            "0.1.1-tv" to "比例按电视重定：逻辑宽归一 1280dp 整体降一档、海报一屏多露，全程横屏砍竖屏，UI 按电视重做",
            "0.1.0-tv" to "TV 版首包：横屏货架、遥控焦点环、三内核播放，臻彩默认开、不设超分"
        ) else listOf(
            "1.14" to "1.13 三件小事转正（全库搜索原名演职类型、Windows 共享访客封堵提示、缓冲判因），外加稳定性与安全大修：备份导入白名单与限额、凭据加密迁移、地址里带的密码不再明文显示进备份、扫描防环路、网络与海报限额、三内核单片记忆互通、画中画三页可用、拔耳机自动暂停",
            "1.13" to "三件小事：一、全库搜索能搜已刮到的原名、导演、演员和类型了（只查本地已刮的资料，没刮到的条目还是按片名搜，不联网）；二、连 Windows 电脑共享没填账号被拒绝时，提示会说明新版 Windows 默认封堵访客、要填电脑真实的账号密码；三、播放持续缓冲时，加载提示下面会给一句判因——当前网速和本片码率比一比，告诉你卡顿多半是网络跟不上，还是带宽够、问题在别处",
            "0.16.9" to "平板模式能横屏了：之前主界面被锁死竖屏，手机上开平板模式也转不过去，横屏的紧凑形态根本进不去。现在平板模式开着时主界面跟随旋转，横过来就是紧凑形态；关掉平板模式还是竖屏锁定，老样子。翻开关立即生效，不用重启",
            "0.16.8" to "平板模式改成真自适应：不再是一套写死的宽屏布局，而是随窗口宽度自然伸缩——真平板横屏是完整的双栏加侧边导航；手机横屏是紧凑形态（导航只剩图标、双栏变窄）；手机竖屏也成形：导航变顶部横排、设置分类变横排按钮、详情回单列，不再把内容挤成一条。顺带三件：MPV 页「臻彩」改成点开选（关、通用、动漫、真人四档列出来，当前档高亮）；应用图标补上位图版，在下载管理和文件管理里也能显示橙色闪电，不再是安卓机器人；修一个旋转屏幕时性能悬浮窗可能触发的崩溃",
            "0.16.7" to "新增「平板模式」（在「我的」里开）：打开后整个应用切到宽屏布局——海报墙按宽度加密列数，不再是三列巨型海报；详情页变双栏，左边海报和信息、右边简介和选集，背景也换成高清图打底；设置页变双栏，左边选分类、右边看内容；底部页签挪到左边竖排；历史、浏览、关于、教程、投屏这些页限宽居中，不再拉满整屏。关掉开关就是原来的手机布局，一点没动。手机上保持关着就行，这个模式是给平板用的，也是后面 TV 版的底子",
            "0.16.6" to "修播放页三处毛病：性能悬浮窗不再压住顶部的片名和状态行（给顶栏让出了位置，拖也拖不上去）；打开「更多」这类面板时，悬浮窗和帧率窗自动退场，关了面板再回来；「比例」改成点开选——适应、拉伸、裁剪三档列出来点，当前档打勾，不再点一下换一档。关于页补上「极系列」：极清的仓库地址改成亮字，点一下直接跳浏览器。另外全应用字体换成鸿蒙黑体（HarmonyOS Sans SC），跟极清统一：标题、正文、按钮、悬浮窗里的数字都走它",
            "0.16.5" to "MPV、IJK 两页补上画面缩放：播放时在「更多」里点「比例」，适应、拉伸、裁剪三档循环切换，跟 Exo 页同名同序、点了立刻生效，不用重开播放。至此三个内核的画面比例齐了。另外修了使用教程页开着时点底部页签不跳页的毛病，教程内容也同步到了最新功能",
            "0.16.4" to "主题全线换人：七套主题从原来的角色主题换成小极七色——原色、天蓝、金黄、正红、粉红、银白、纯黑，换的还是颜色：风衣、鞋子、发尾渐变三处一起换，背景跟着走同色系。你原来选的是哪个颜色，更新后自动落到对应的小极主题上（比如黑色落到小极·纯黑），不用重新挑。原来的角色主题就此退役。另外：关于页的项目地址改成点一下直接跳浏览器打开，字也提亮了；加载圆圈的小极跟主题换色，选哪个主题，转圈的就是哪个颜色的她",
            "0.16.3" to "小极进播放页了：打开影片的转圈头像换成 Q 版小极，底下那行字改成「小极加载中」；性能悬浮窗左上角坐进了看视频的 Q 版小极（透明底、嵌在面板里），解码/分辨率/整机负载三行挪到她右边，其余数据行没动；「更多」里新增「帧率」开关——单独一个小窗，可拖动、位置会记住，显示的是实测的实际播放帧率：三个内核各读各的真实统计（Exo 数渲染帧、MPV 读 estimated-vf-fps、IJK 读原生输出帧率），读不到就老实显示「不可读」，绝不拿片源帧率充数；关于页贴上了项目地址（GitHub 仓库，点一下复制），启动时会静默查一眼有没有新版——真有才在关于页提一句，点提示跳浏览器下载，不强制、不自动下载，查不到就当无事发生、绝不误报；某个版本不想再被提醒，点「忽略这个版本」就不再提它，下一个新版才会重新出声",
            "0.16.2" to "安全收尾一版：媒体源密码和自填的各类 Key 改为加密存储（系统密钥库托管，旧设置自动迁移、明文副本清除）；导出的备份不再包含密码和 Key（恢复后媒体源需重新填一次密码）；关闭系统自动备份，海报缓存改为临时文件写完再原子换名，堵住并发抓海报时偶发的图片撕裂",
        )).forEach { (ver, note) ->
            Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                Text(ver, color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
                Text(
                    note, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.5.sp, lineHeight = 18.sp
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(
            "开源致谢", color = MaterialTheme.colorScheme.onSurface,
            fontSize = 16.sp, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "本应用基于以下开源项目构建：",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp
        )
        Spacer(Modifier.height(14.dp))
        credits.forEach { (name, license) ->
            Column(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
                Text(name, color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp)
                Text(
                    license, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp
                )
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}
