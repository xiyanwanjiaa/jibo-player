package com.haodaer.cinema

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * v0.14.4 使用教程 page （我的 → 使用教程）. A scrollable, sectioned
 * in-app tutorial rewritten from the product doc for the CURRENT
 * feature surface — short paragraphs, no marketing copy, and the
 * honest edges (positioning trade-offs, optional Root / ASSRT /
 * TMDB) stated plainly. Static page, theme-driven colors.
 */
@Composable
fun TutorialScreen(onBack: () -> Unit) {
    // v0.16.7: WideContent — tablet mode caps the column (the
    // readability scrim then covers the capped column only).
    val tablet = LocalTabletMode.current
    val form = LocalWideForm.current
    Column(
        // v0.15.94: readability scrim — this page floats over the
        // wallpaper (unlike 关于/诊断， which sit on the plain
        // background), and body text washed out over bright
        // wallpapers (field screenshot, 2026-11-07). An 86%
        // background scrim keeps a hint of the wallpaper while
        // every paragraph stays readable on any theme.
        Modifier.wideContentMax(tablet, form)
            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.86f))
            .verticalScroll(rememberScrollState())
            .padding(horizontal = pageSidePadding())
    ) {
        Spacer(Modifier.height(16.dp))
        Text(
            "‹ 返回", color = MaterialTheme.colorScheme.primary, fontSize = 17.sp,
            modifier = Modifier.clickable { onBack() }.padding(vertical = 4.dp)
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "使用教程", color = MaterialTheme.colorScheme.onSurface,
            fontSize = 22.sp, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "极播主打本地播放：手机里的文件、家里 NAS 上的片库，直连打开就看。这一页按顺序讲清加源、海报、播放、解码、性能和出问题时怎么办。",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
            lineHeight = 20.sp
        )

        TutorialSection(
            "一、加源：把片库接进来",
            "主页、电影页、剧集页都有「添加」入口。推荐浏览式添加：从设备 → 共享 → 文件夹逐层点进去，选到装片子的文件夹为止，所见即所得，不用手敲路径。",
            "选文件夹时顺手选归属：自动 / 电影 / 剧集。归属是这个文件夹算电影还是剧集的依据（剧集会按子文件夹聚合成剧）；加错了也没关系，已有源能改归属，单个条目、单个文件夹还能长按单独改，手动设置优先于一切自动判断。",
            "浏览不到的场合留了手填兜底：直接输 SMB / WebDAV 地址，或者把单个文件、单个文件夹手动「钉入」片库——钉入的条目重扫也不会被冲掉。同一台 NAS 的账号密码只输一次，按主机记住，之后加同主机的文件夹不用再填。"
        )
        TutorialSection(
            "二、海报是怎么来的",
            "海报全自动，不用你配置。顺序是：视频旁边的本地海报文件（poster.jpg 等）→ 豆瓣（免 Key，主源）→ 剧集和动漫再依次试 Bangumi、AniList、Jikan → TVmaze → TMDB（在「我的」里填了你自己的 Key 才启用）→ 实在都没有，就抓视频画面当封面，抓帧的条目在详情页还有多帧动图预览，不留空白占位。",
            "每家源都能单独关：「我的 → 海报与字幕」里六家各一个开关，默认全开，关掉的源会被整段跳过。匹配是按片名 + 年份打分的，宁可抓帧也不会贴错海报。"
        )
        TutorialSection(
            "三、播放：手势与芯片",
            "手势：左侧上下滑调亮度，右侧上下滑调音量，横滑拖进度，左右双击快退 / 快进，播时长时间按住是 2 倍速。",
            "控制栏的文字芯片横滑可达，Exo 页前四位固定是锁定、性能、耗电、解码（不可移动、不可隐藏；IJK 页无解码档位，前三位固定），其余依次是：速度（九档列表直选）、模式（顺序 / 列表循环 / 单集循环 / 随机）、选集、音轨、字幕、A-B 重复、睡眠定时（含播完当前集）、夜间模式、音效、截图（存进相册「极播」文件夹）、后台播放、画中画、信息。",
            "防误触：长按「锁定」芯片进入真播放锁，手势和按钮全灭；解锁是长按屏幕右侧的角标。选集、自动下一集、跳过片头（在「我的」里设 60 / 90 / 120 秒）都建立在真实播放队列上；每部片的音轨、字幕、倍速会单独记住，下次打开自动套用。",
            "画面比例在「更多」里点「比例」选：点开是三档列表——适应（保比例、带黑边）、拉伸（忽略比例铺满）、裁剪（保比例裁满），当前档打勾，点哪档用哪档，三个内核都有，点了立刻生效，不用重开播放。"
        )
        TutorialSection(
            "四、解码四档与内核怎么选",
            "Exo 内核有四档解码：硬件+（硬解优先，解不动自动落 FFmpeg）、硬件（只用硬解）、软件+（系统软解）、软件（FFmpeg 软解，兼容最强、最耗电）。播放中随时能切，状态行显示的都是当前实际用的解码器，不糊弄。音频独立走硬解优先 + FFmpeg 兜底，不跟视频档位绑。",
            "三个内核：Exo 是默认，功能最全，HDR / 杜比视界靠它硬解直通；IJK 是备选，固定软解，老文件、疑难文件在 Exo 这边播不动时，换 IJK 往往就是另一条路（比如 Hi10P）。MPV 是画质担当，功能和 Exo 基本一样全，还独占极帧画质引擎（下一节细说）和完整的特效字幕显示。",
            "Hi10P 说明：这类编码喂给手机硬解会假死，极播能提前识别并自动改走软解，状态行会标注——这是预期行为，不用手动干预。硬解档下还可开隧道模式（「我的 → 播放设置」），更省电、音画更同步。"
        )
        TutorialSection(
            "五、极帧画质引擎：超分、补帧、臻彩、调度",
            "极帧是极播自研的画质引擎，只在 MPV 内核上工作：超分、补帧、臻彩、GPU 调度四件套，外加显示侧的高刷。设置在「我的 → 极帧画质引擎」里（默认折叠，点开就是）；播放页也有对应芯片，随开随关、两边状态同步。用 Exo / IJK 时它不生效，也不用关，切回 MPV 自动按原设置恢复。",
            "超分（Anime4K）：把低分辨率片源实时放大、补回细节。两档选一：智能按片源分辨率与帧率自动拼链，过热、丢帧自动让档；拉满全程最重链，画质优先，电量与发热也跟着拉满。附带的着色器精度改写（FP16）默认开着、更省算力；个别老芯片若出现偏色或暗部断层，把它关掉、用原始精度。",
            "补帧与高刷是一对：补帧做时域平滑，在高刷新屏幕上把相邻帧过渡得更连贯，低帧率片源的横移、摇镜不再一顿一顿；它不生成新画面，和电视的 MEMC 插帧不是一回事。高刷把屏幕刷新率切到片源帧率的整数倍，先消掉帧步不均的抖动——先开高刷、再开补帧，效果最好。平滑核四种口味（锐利 / 顺滑 / 均衡 / 平滑）在设置里选。",
            "臻彩（极臻色彩）：去色带、提鲜艳度与 S 曲线对比、CAS 锐化一遍过，定位是修发灰、色带这类破源问题。通用 / 动漫 / 真人三档按内容选，默认关；与超分互斥，开一个自动关另一个；HDR / 杜比内容自动跳过。提醒一句：老电影的胶片颗粒和色调是影片本身的一部分，臻彩是修复工具，别当滤镜用。",
            "GPU 调度（仅 root 设备）：智能在开播时先按片源、超分链和补帧算一笔账，把 GPU 频率定在「够用加余量」的档位，丢帧先归因、让画质链让档，再考虑升频；满血则请求出厂顶格频率。无 root 时自动无感失效，退出播放全部恢复，不影响任何其他功能。"
        )
        TutorialSection(
            "六、性能悬浮窗与 Root 增强",
            "播放页点「性能」芯片开悬浮窗：解码状态、整机 CPU 占用与逐核频率 / 占用、GPU 频率与占用、五路温度（SoC / CPU / GPU / 外壳 / 电池）、实时网速、本条目已耗电（mAh 和占电池容量百分比，切集重新计）。悬浮窗可以拖到任意位置，下次打开还在那儿。",
            "口径纪律：读得到就是读到，读不到标「不可读」，估算值标「估算」，不用假数字凑版面。",
            "想单看帧率：「更多」里有「帧率」开关，开出一个独立小窗，只显示实际播放帧率（不是片源标称值，读不到就显示「不可读」，暂停时显示「已暂停」），同样可以拖动、位置会记住。",
            "已 root 的设备可在「我的」打开 Root 性能增强：整机 CPU、GPU、温度改读系统真值。只读一组白名单监控节点，不改任何系统设置，不 root 也完全不影响播放和片库。想留档的话，播放页有「耗电」芯片（两个内核都有），一键记录整段观看的耗电并出报告，在「我的 → 耗电记录」里回看。"
        )
        TutorialSection(
            "七、字幕与音效",
            "字幕三路：内嵌字幕轨直接选（默认优先中文）；同目录的外挂字幕文件自动识别加载；在线字幕有四个源——ASSRT 主源（在「我的」填自己免费申请的 token 后启用）、OpenSubtitles（需自填免费 Key、英文字幕强）、SubHD、字幕库（实验），播放页「字幕」里选源搜、下、自动挂载。不填凭据不影响前两路，SubHD 与字幕库免填也能用。",
            "音效四件套：系统均衡器（带预设）、低音增强、立体声环绕、响度增强，全部默认关闭保持原声，想调再逐项开。设置在两个内核间共用，IJK 播放时同样生效。"
        )
        TutorialSection(
            "八、评分与「夯爆了」殿堂",
            "五星口径是自家定的：1 星「拉完了」、2 星「npc」、3 星「人上人」、4 星「顶级」、5 星「夯爆了」。电影、整部剧、单独一集都能打分——特别喜欢的那一集就该单独算。",
            "底部「评分」页按星级分区陈列你打过分的片；五星的不混在列表里，点页面顶部的殿堂入口进「夯爆了」专页，整墙供着。收藏、已看标记、全库搜索和多种排序也在各自页面里，观看历史是底部独立标签页，点开续播、长按删单条。"
        )
        TutorialSection(
            "九、出问题：先看诊断日志",
            "「我的 → 诊断日志」记录了启动、扫描、播放打开、解码落点、SMB 报错、Root 探测和崩溃事件，全在本地、永不上传，也不含密码和令牌。",
            "页面里可以直接长按选中复制，顶部还有「复制全部」按钮——出问题时把日志粘贴发给开发者或 AI，断案最快。也可以用「导出」存成文件再发。"
        )
        TutorialSection(
            "十、壁纸与主题",
            "「我的 → 自定义壁纸」从文件夹里选一张图铺满主界面（播放页不动），自动压一层罩保证文字可读，随时可换可清。",
            // TV 专属（2026-12-16 用户定）：TV 版单主题原色青绿。
            if (com.haodaer.cinema.core.Prefs.isTv) "TV 版就一套原色青绿主题，海边码头底图、主题模糊默认关。图片缓存上限也在「我的」里可调，默认 500MB 很宽裕。"
            else "主题有 7 套，每套连背景基调一起换：小极·原色（绿）、小极·天蓝（蓝）、小极·金黄（金）、小极·正红（红）、小极·粉红（粉）、小极·银白（浅色）、小极·纯黑（纯黑）。图片缓存上限也在「我的」里可调，默认 500MB 很宽裕。",
            if (com.haodaer.cinema.core.Prefs.isTv) "打开影片时居中转圈的是 Q 版小极（底下那行字是「小极加载中」），原色青绿一版。"
            else "打开影片时居中转圈的是 Q 版小极（底下那行字是「小极加载中」），她身上的颜色跟你当前主题走：选了天蓝主题，转圈的就是天蓝那版小极，七套主题各有一版。"
        )
        TutorialSection(
            "十一、常见问题",
            "投屏怎么用？播放页点「投屏」，选同一 Wi-Fi 下的电视即可——走的是局域网 DLNA 直推，不经过任何服务器，与本地播放的定位不冲突；外挂字幕只有部分品牌电视能显示。为什么没有弹幕？定位取舍：极播主打本地播放，弹幕这类在线化功能明确不做——想看弹幕不如直接去视频网站。为什么没有账号和云同步？你的源、进度、评分全存在自己设备上，不经过任何服务器，也就没有账号这回事。有新版怎么知道？启动时极播会静默查一次发布页，真有新版才在「我的 → 关于」里提一行，点它跳浏览器下载——不弹窗、不强制、更不自动下载；某个版本不想再被提醒，在关于页点「忽略这个版本」就行，下一个新版才会重新出声。",
            "某个文件播不动？先在播放页切解码档（软件档兼容最强），还不行就换 IJK 内核打开。打开转圈超过 25 秒会自己弹诊断框，按提示切软解或换内核即可。",
            "Root、ASSRT token、OpenSubtitles key 都是可选项：不 root、不填凭据，播放、片库、海报、字幕前两路都照常工作，在线字幕的免填源也能用；只是性能数值走降级口径、需凭据的两源不可用，界面上都会如实标注。"
        )
        Spacer(Modifier.height(28.dp))
    }
}

/** One tutorial section: a bold heading and short body paragraphs
 * with reading-friendly line height and paragraph spacing. */
@Composable
private fun TutorialSection(title: String, vararg paragraphs: String) {
    Spacer(Modifier.height(22.dp))
    Text(
        title, color = MaterialTheme.colorScheme.onSurface,
        fontSize = 16.sp, fontWeight = FontWeight.Bold
    )
    for (p in paragraphs) {
        Spacer(Modifier.height(6.dp))
        Text(
            p, color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.5.sp, lineHeight = 21.sp
        )
    }
}
