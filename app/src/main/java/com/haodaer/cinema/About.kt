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
            .padding(horizontal = 20.dp)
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
            "极播", color = MaterialTheme.colorScheme.onSurface,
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
        Spacer(Modifier.height(28.dp))
        // v0.14.4: 产品理念 — plain words, no ad-speak. The credit
        // above keeps its prominent spot; this section sits between
        // the credit and the open-source list.
        Text(
            "产品理念", color = MaterialTheme.colorScheme.onSurface,
            fontSize = 16.sp, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(8.dp))
        listOf(
            // v0.15.26: 理念为老大亲笔原稿（2026-11-02），仅经断句/错字/顺序的轻润色，老大亲审定版
            "一款以极致为目标的播放器。无广告，没捆绑，不需要注册。",
            "作为一款本地播放器，我们加了很多创意和创新，比如性能展示和功耗记录——这些东西，其他播放器很少会带。这款产品诞生之初，就是为了在看视频的时候能检测功耗、温度、占用率这些数据，这也是它的核心功能之一。",
            "有些功能需要 ROOT 才能用，用起来非常好，所以才叫「极播」。当然，没有 ROOT 也能正常运行，大部分功能照样跑得起来——没有 ROOT，它也是一款合格的播放器！",
            "而且这是一款市面上没有的、主打性能监视和功耗记录的播放器。不仅如此，还加入了很多更有趣的东西，希望大家用起来愉快！"
        ).forEach { para ->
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
        listOf(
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
        ).forEach { (title, body) ->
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
            "极播的看板娘是小极，极系列共用的人物。极播的七套主题全是她一个人：换主题，就是给她换一套颜色的风衣、鞋子和发尾渐变；默认那套青绿，就是她的原色。她的来历、样子和身上的记号，都写在人设页里。",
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
        listOf(
            "1.12" to "新增「平板模式」（在「我的」里开）：打开后整个应用切到宽屏布局，海报墙按宽度加密列数，详情页、设置页变双栏，底部页签挪到左边竖排；布局随窗口宽度自然伸缩——真平板横屏是完整双栏，手机横屏是紧凑形态，手机竖屏导航变顶部横排，不挤成一条。平板模式开着时主界面跟随旋转，横过来就是紧凑形态；关掉还是竖屏锁定，翻开关立即生效。播放页三处顺手：性能悬浮窗不再压住顶部片名，打开「更多」面板时悬浮窗自动退场，「比例」改成点开选（适应、拉伸、裁剪列出来点，当前档打勾）；MPV 页「臻彩」也改成点开选（关、通用、动漫、真人四档）。全应用字体换成鸿蒙黑体（HarmonyOS Sans SC），跟极清统一；应用图标补上位图版，下载管理和文件管理里也能显示橙色闪电。关于页补上看板娘小极的介绍和人设页跳转，极清地址改成亮字点开直达。另外修了一个旋转屏幕时性能悬浮窗可能触发的崩溃",
            "1.1" to "小极进播放页了：打开影片时居中转圈的换成 Q 版小极（底下那行字是「小极加载中」），她身上的颜色跟你当前主题走——选了天蓝主题，转圈的就是天蓝那版，七套主题各有一版；性能悬浮窗左上角也坐进了看视频的 Q 版小极，解码、分辨率、整机负载三行挪到她右边，其余数据行没动。「更多」里新增「帧率」开关：单独一个小窗，可拖动、位置会记住，显示的是实测的实际播放帧率——三个内核各读各的真实统计，读不到就老实显示「不可读」，绝不拿片源帧率充数。MPV、IJK 两页补上画面缩放：「更多」里点「比例」，适应、拉伸、裁剪三档循环，跟 Exo 页同名同序、点了立刻生效，至此三个内核的画面比例齐了。关于页的项目地址改成亮字，点一下直接跳浏览器打开仓库；启动时还会静默查一眼有没有新版——真有才在关于页提一句，点提示跳浏览器下载，不强制、不自动下载，查不到就当无事发生、绝不误报；某个版本不想再被提醒，点「忽略这个版本」就不再提它，下一个新版才会重新出声。使用教程同步到了最新功能，另外修了教程页开着时点底部页签不跳页的毛病",
            "1.0" to "开源首发版：源代码以 GPLv3 公开。七套主题换成看板娘小极的七色配色——小极·原色（青绿）/ 天蓝 / 金黄 / 正红 / 粉红 / 银白 / 纯黑，每套连小极的风衣、鞋子、发尾渐变与背景基调一起换；旧版本存下的主题选择会自动映射到相同色系的新主题。关于页许可证标注按实际构建更正：自编 FFmpeg 与 libmpv 为 GPL 构建，标注由 LGPL 改为 GPL",
            "0.16.2" to "安全收尾一版：媒体源密码和自填的各类 Key 改为加密存储（系统密钥库托管，旧设置自动迁移、明文副本清除）；导出的备份不再包含密码和 Key（恢复后媒体源需重新填一次密码）；关闭系统自动备份，海报缓存改为临时文件写完再原子换名，堵住并发抓海报时偶发的图片撕裂",
            "0.16.1" to "在线字幕加三个备选源：播放页搜字幕时先选源——ASSRT 仍是主源；OpenSubtitles（官方接口、英文字幕强，需在「我的」自填免费 Key）、SubHD（中文字幕）、字幕库（实验：站点有验证墙，时好时坏，过不去会提示换源）。SubHD 与字幕库免填 Key",
            "0.16.0" to "新功能：DLNA 投屏——播放页点「投屏」选同一 Wi-Fi 下的电视，手机把 NAS/本机文件经局域网代理直推电视，带进度同步、暂停、seek、音量与断点续投，全程局域网离线、不经任何服务器。须知：外挂字幕只有部分品牌电视能显示；DTS 等音轨部分电视解不了会无声，投前会提醒",
            "0.15.99" to "纯修复版（全仓复审定点修）：备份恢复改为先全量校验再整体落盘，坏备份不再丢进度；修 MPV 秒进秒退漏销毁句柄、WebDAV 站外地址跟随（凭据外送面）、番剧海报命中记成未命中的错账、满血探上限存档窗口；TVmaze 海报补 60 分门槛，字幕下载补文件名清洗，清除记录/删源加确认框，删源不再误伤同名共享的另一台源",
            "0.15.98" to "评分五档换词（老大定）：从低到高改叫拉完了、npc、人上人、顶级、夯爆了；详情页评分词、评分页与殿堂称呼、教程口径同步更新",
            "0.15.97" to "原生桥接层重编：MPV 桥接的全部入口补齐空句柄守卫、用现行工具链重新编译（此前只有 Kotlin 层有锁门，原生层靠约定）——连切闪退案的最后一道纵深防御落地；功能与界面不变",
            "0.15.96" to "详情页资料链补上负缓存：豆瓣与 TMDB 都搜不到的片名，不再每次打开详情都把两条梯子重爬一遍——按剧记住 6 小时，同剧其他集直接跳过（手动刷新可立即重试）；更新记录瘦身：只保留最近 10 个版本，旧记录滚出（此前三十多条乱序堆积，一并清掉）",
        ).forEach { (ver, note) ->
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
