# 构建说明 / Building

## 环境要求 / Requirements

- JDK 17
- Android SDK（compileSdk 34），通过 `ANDROID_HOME` 或 `local.properties`
  的 `sdk.dir` 指定
- Gradle 8.3（仓库自带 wrapper，直接用 `./gradlew`）

## 构建 / Build

```bash
./gradlew :app:assembleDebug
```

产物在 `app/build/outputs/apk/debug/`。

依赖仓库在 `settings.gradle.kts` 声明：google()、mavenCentral()，
以及 NextLib 所在的 JitPack（`https://jitpack.io`）。首次构建需要联网
拉取依赖。

预编译的原生库（自编 FFmpeg、libmpv、IJK 等 .so）已随仓库放在
`app/src/main/jniLibs/arm64-v8a/`，构建 APK 不需要 NDK 或交叉编译环境。
目前只发布 arm64-v8a。

## 正式签名 / Release signing

Release 签名是可选的：没有签名配置时 debug 构建照常，release 构建会
直接报错说明缺什么。把根目录的 `local.properties.example` 复制为
`local.properties`（已 gitignore，绝不入仓），填入三项：

- `jibo.storeFile`：你的 keystore 路径
- `jibo.storePasswordFile`：只含签名密码一行的文本文件路径
- `jibo.keyAlias`：keystore 内别名

```bash
./gradlew :app:assembleRelease
```
