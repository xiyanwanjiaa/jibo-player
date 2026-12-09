# 第三方组件与许可证 / Third-Party Notices

极播（Jibo）以 GNU GPLv3 发布（见根目录 `LICENSE`）。以下为本应用随附的
第三方组件及其许可证。标注以实际随附的构建产物为准。

Jibo is licensed under the GNU GPL v3 (see `LICENSE` in the repository
root). The following third-party components are bundled with the app;
license attributions reflect the binaries actually shipped.

| 组件 | 用途 | 许可证 |
|---|---|---|
| FFmpeg（自编 libjiboav*.so，含 libdav1d、mbedTLS、libxml2 等组件） | 解码内核（NextLib 扩展与软件解码） | **GPL v3**（构建启用 `--enable-gpl --enable-version3`） |
| mpv / libmpv 0.41（自编，含 libass、libplacebo 等组件） | MPV 播放内核 | **GPL**（上游 LGPL v2.1+，本构建启用 GPL 组件，整体按 GPL 分发） |
| libjibompv（JNI 桥，自编） | libmpv 的 Kotlin 桥接 | GPL v3（本项目组件） |
| IJKPlayer（blankyn fork 0.0.16） | IJK 播放内核 | LGPL v2.1（基于 FFmpeg） |
| Media3 / ExoPlayer 1.2.0 | 主力播放内核 | Apache License 2.0 |
| NextLib nextlib-media3ext v0.6.0 | Media3 的 FFmpeg 解码扩展 | Apache License 2.0 |
| Anime4K（超分着色器，assets/anime4k） | 超分辨率着色器 | MIT License（Copyright bloc97，文件头保留原文） |
| FidelityFX CAS 衍生着色器（assets/enhance） | 锐化着色器 | AMD 许可（文件头保留原文） |
| smbj 0.13.0 | SMB 客户端 | Apache License 2.0 |
| OkHttp 4.12.0 | HTTP 客户端 | Apache License 2.0 |
| Coil 2.5.0 | 图片加载 | Apache License 2.0 |
| Room / AndroidX / Jetpack Compose / Kotlin | 框架与语言 | Apache License 2.0 |
| NanoHTTPD 2.3.1 | DLNA 投屏代理的 HTTP 骨架 | BSD-3-Clause |
| libc++_shared.so | C++ 运行时 | Apache License 2.0 with LLVM exception |
| JUnit 4（仅单元测试，不随 APK 分发） | 测试 | Eclipse Public License 1.0 |

## 对应源码（Corresponding Source）

自编 FFmpeg 与 libmpv 的构建脚本、补丁与对应源码，以及 libjibompv 桥的
C 源码，位于独立的 mpv 构建工程中。其公开途径与本仓库的对应关系将在
正式发布时一并给出（见仓库发布说明）。

The build scripts, patches and corresponding source for the self-built
FFmpeg / libmpv binaries, and the C source of the libjibompv JNI bridge,
live in a separate mpv build project; how to obtain them will be
published together with the first public release.
