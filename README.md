# 极播

![License: GPLv3](https://img.shields.io/badge/License-GPLv3-blue.svg) ![Platform: Android](https://img.shields.io/badge/Platform-Android-green.svg) ![Kotlin](https://img.shields.io/badge/Kotlin-Compose-7F52FF.svg) ![Version: 1.12](https://img.shields.io/badge/Version-1.12-orange.svg)

> 一款为本地视频而生的播放器：手机里的文件、家里 NAS 上的片库，有视频源就能看。

极播是 Android 下的一个本地播放器。**无广告、无内购、无账号、不上传任何数据。** 打开就是片库，关掉什么都不留。片子在哪，它就直连过去播：SMB 和 WebDAV 原生支持，主力场景就是躺床上打开手机，接着昨晚的那一集往下看。

完整的产品介绍见 [极播-产品说明.md](极播-产品说明.md)。

---

## ✨ 核心能力

- **三内核，四档解码** — ExoPlayer 默认，IJK、MPV 可切换；硬件+ / 硬件 / 软件+ / 软件四档解码播放中随时换，个别疑难文件换个内核就是另一条路。Hi10P 这类喂给硬解会假死的片，提前认出来自动改走软解。
- **媒体库** — 层级浏览和文件本来的结构一模一样；源归属可选自动 / 电影 / 剧集，单个条目、单个文件夹都能手动改归属或钉入片库；剧集自动聚合，2:3 海报墙陈列。
- **海报刮削不用操心** — 豆瓣（免 Key）、Bangumi / AniList / Jikan、TVmaze、TMDB 多源逐级兜底，某个源不通自动跳过；本地海报优先；全网都没匹配上的，自动抓帧生成预览，不留空白占位。
- **极帧画质引擎** — 自研的超分（Anime4K 智能链）、补帧（时域重采样平滑）、极臻色彩（固定预设的色彩修复，与超分互斥、默认关），加上一套给它们算总账的 GPU 调度：够用就好，热了、丢帧了自己让档。
- **性能悬浮窗** — 播放页可开可拖动的悬浮窗：当前解码器与档位、CPU 逐核频率、GPU 频率与占用、五路温度、实时网速、本条目已耗电量，一眼全看见，面板一角还坐着看视频的 Q 版小极。读不到的标「不可读」，估算的标「估算」，不用假数字凑版面。另有一个独立的实际帧率小窗：显示的是三个内核各自实测的输出帧率，读不到就显示「不可读」，绝不拿片源帧率充数。
- **字幕三路都通** — 内嵌字幕直接选（默认优先中文），同目录外挂字幕自动挂载，在线字幕可搜索下载（ASSRT 等多源）。
- **DLNA 投屏** — 播放页一键投到局域网电视，手机代理供流，SMB / WebDAV / 本机文件统一转成电视能播的流，全程局域网离线。
- **七套主题** — 看板娘小极一个人撑七套：换主题就是给她换一套颜色的风衣、鞋子和发尾渐变，背景基调跟着一起换；打开影片时转圈的 Q 版小极，也会换成对应主题的颜色。默认那套青绿叫「小极·原色」。

---

## 🖼 界面一览

<p align="center">
  <img src="docs/screenshots/shot-home.png" width="260" alt="主页海报墙" />
  <img src="docs/screenshots/shot-themes.png" width="260" alt="七套小极主题" />
</p>
<p align="center">
  <img src="docs/screenshots/shot-player.png" width="720" alt="播放页与性能悬浮窗" />
</p>
<p align="center">
  <img src="docs/screenshots/tablet-movie.png" width="720" alt="平板模式横屏电影页（示意图）" />
</p>
<p align="center">
  <img src="docs/screenshots/tablet-detail.png" width="720" alt="平板模式横屏详情页（示意图）" />
</p>
<p align="center">
  <img src="docs/screenshots/tablet-settings.png" width="720" alt="平板模式横屏设置页（示意图）" />
</p>
<p align="center">
  <img src="docs/screenshots/tablet-home.png" width="720" alt="平板模式横屏主页（示意图）" />
</p>

---

## 📸 看板娘小极

极播的看板娘是小极，也是极系列共用的人物。她的样子、七套主题图和身上的记号出处，都在人设页里：

https://xiyanwanjiaa.github.io/jiqing/xiaoji.html

---

## 🚀 快速开始

### 运行环境贴

- Android 8.0 及以上，arm64 设备。

### 从源码构建

需要 JDK 17 与 Android SDK，细节见 [BUILDING.md](BUILDING.md)：

```
git clone https://github.com/xiyanwanjiaa/jibo-player.git
cd jibo-player
./gradlew :app:assembleDebug
```

仓库里带了预编译的 FFmpeg / libmpv 库（arm64），克隆下来就能编。发布签名不包含在源码里：没有签名配置时只能构建 debug 包，release 构建会明确报错，不会偷偷用别的密钥签。

### 安装包

到 [Releases](https://github.com/xiyanwanjiaa/jibo-player/releases) 下载最新版 APK，装到手机上直接用，不用自己构建。

---

## 使用前注意

- Root 性能增强纯属可选：不 root 完全不影响播放与媒体库功能，只是性能数值走降级口径并如实标注。
- 在线字幕的 ASSRT、OpenSubtitles 需要你填自己的免费 token / key，不填不影响内嵌与外挂字幕。
- 备份与恢复打包的文件里含媒体源密码，请妥善保管，别随手转发。
- 极播是免费分享的个人作品，没法保证每台设备上都万无一失；发现问题可以在 GitHub 反馈，我都会看。

---

## 播放

三内核各有分工：Exo 是主力，四档解码加音效、隧道模式；IJK 是纯软解，最省电；MPV 是画质与兼容担当，杜比视界 / HDR 混合封装、ASS 特效字幕全样式渲染、逐帧与章节都归它。播放中可以带进度手动切换内核，换个内核重开续播。

手势全套：左滑亮度、右滑音量、横滑拖进度、双击快退 / 快进、长按 2 倍速。画面比例三档（适应 / 拉伸 / 裁剪）三个内核都能在播放中切换。真播放列表配四种播放模式（顺序 / 列表循环 / 单集循环 / 随机），跳过片头片尾可设秒数，A-B 重复、睡眠定时器、画中画、后台播放都有。

## 极帧

极帧不是几个滤镜的拼盘，是一套会算账的系统。超分链先看片源——分辨率多高、帧率多少、要放大几倍——再决定上哪条链；GPU 调度在旁边记账：这条链要多少频率就抬多少，热了、丢帧了自己让档，稳住了再降回来省电。臻彩和补帧也长在同一套账上，所以开画质不用拿发热和续航换。

出身明牌：超分基于开源的 Anime4K，臻彩是自研着色器（锐化算法取自 AMD 公开的 CAS 技术），链的编排、调度与设备适配均为自研。

补帧一句实话：极帧的补帧是时域重采样平滑，不是 MEMC 运动插帧。安卓手机上第三方实现不了真插帧，我们不装有。

## 你的数据，都长在你自己手里

观看历史、五星评分、收藏、书签、单片记忆（每部片的音轨、字幕、倍速单独记）、耗电记录，全部只存本机。备份与恢复能把媒体源、观看进度、评分、收藏、耗电记录、自定义壁纸与全部设置一键打包成一个文件，默认存进「下载/极播备份」文件夹，换机、重装时导入原样恢复。

联网只有明账：抓海报时访问海报源、你主动搜在线字幕时访问字幕源、投屏只在局域网里。无遥测、无账号，除此之外不上传任何数据。

## 不做的事

- 不提供任何在线片源，只播你本地和局域网里的文件。
- 不上传观看数据，不做账号系统。
- GPU 智能 / 满血模式只在你主动开启时工作，只读白名单节点、只写 GPU 频率域，退出播放全量恢复；没 root 时自动降级，不装作有。

---

## 📁 项目结构

```
jibo-player/
├── app/              # 主程序：界面、播放页、三内核接入、主题
├── core/             # 共享底盘：媒体库、刮削、性能监控、GPU 调度
├── gradle/wrapper/   # Gradle 8.3 wrapper
├── BUILDING.md       # 构建说明
├── THIRD_PARTY.md    # 第三方组件与许可证清单
├── 极播-产品说明.md   # 完整产品介绍
└── LICENSE           # GPLv3
```

---

## 🔐 数据与隐私

| 内容 | 位置 |
| --- | --- |
| 媒体源凭据 | 只保存在本机，加密存储 |
| 备份文件 | 默认存到手机「下载/极播备份」文件夹，导出后自动回读校验；文件含媒体源密码 |
| 联网行为 | 只有三件，全是明账：抓海报时访问海报源（豆瓣 / Bangumi 等）；你主动搜索时访问在线字幕源；DLNA 投屏只在局域网内。无遥测、无账号、无后台上传 |
| Root 通道 | 只读一组白名单节点；写入只限你主动开启的 GPU 频率域，退出播放全量恢复 |

---

## 反馈问题

到 [Issues](https://github.com/xiyanwanjiaa/jibo-player/issues) 提就行。如果是播放或性能问题，把片子的编码信息和机型一并写上，能省很多来回。

## 鸣谢

FFmpeg、mpv / libmpv（GPL 构建）、Media3、NextLib、IJKPlayer、Anime4K、NanoHTTPD、smbj、Coil、OkHttp 等开源项目，完整清单与许可证见 [THIRD\_PARTY.md](THIRD_PARTY.md)。

开发过程中还参考了 Findroid、MX Player、mpv-android、Aniyomi 与 mpvKt，特此致谢。小喵 Player 仅在滤镜多档位上作参考，感谢其作者云起羽寒。

## 极系列

同系列的 Windows 磁盘清理工具 **极清**，仓库在 https://github.com/xiyanwanjiaa/jiqing ，看板娘同为小极。

## 制作

戏言玩家 与 Muse 好大儿 共同制作

## 📝 许可证

GPLv3，见 [LICENSE](LICENSE)。随仓库分发的 FFmpeg / libmpv 为 GPL 构建，其对应源码的获取方式见 [THIRD\_PARTY.md](THIRD_PARTY.md)。
