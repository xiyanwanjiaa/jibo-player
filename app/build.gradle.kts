plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.kapt")
}

// 极播正式发布签名（2026-11-01 起；v0.16.2 scrub S4 改走
// local.properties）：keystore 与密码文件都在工程外单独保管，
// 本机路径只写在 local.properties 里（已 gitignore，绝不入仓），
// 键名见 local.properties.example。密码构建时从密码文件现读，
// 绝不明文写入任何工程文件。
// 注：这里不能写 java.util.Properties——app 模块的 Kotlin DSL 里
// `java` 被 java 插件扩展遮蔽，全限定名解析不了，故手写解析。
val jiboLocalProps: Map<String, String> = rootProject.file("local.properties")
    .takeIf { it.exists() }
    ?.readLines()
    ?.mapNotNull { line ->
        val t = line.trim()
        if (t.isEmpty() || t.startsWith("#") || !t.contains('=')) null
        else t.substringBefore('=').trim() to t.substringAfter('=').trim()
    }
    ?.toMap()
    ?: emptyMap()
val jiboStoreFile = jiboLocalProps["jibo.storeFile"]?.takeIf { it.isNotBlank() }
val jiboPassFile = jiboLocalProps["jibo.storePasswordFile"]?.takeIf { it.isNotBlank() }
val jiboKeyAlias = jiboLocalProps["jibo.keyAlias"]?.takeIf { it.isNotBlank() } ?: "jibo-release"
val jiboSigningReady = jiboStoreFile != null && jiboPassFile != null

// 缺签名配置时：debug 构建照常（方便任何人 clone 下来试编译），
// 但 release 构建直接报错说明缺什么——绝不静默产出未签名包。
gradle.taskGraph.whenReady {
    if (!jiboSigningReady && allTasks.any { it.name.contains("Release") }) {
        throw GradleException(
            "正式签名未配置：在工程根目录 local.properties 里设置 " +
                "jibo.storeFile 与 jibo.storePasswordFile（键名见 local.properties.example）"
        )
    }
}

android {
    namespace = "com.haodaer.cinema"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.haodaer.cinema"
        minSdk = 26
        targetSdk = 34
        versionCode = 152
        versionName = "1.12"
        ndk { abiFilters += "arm64-v8a" }
    }
    signingConfigs {
        create("release") {
            if (jiboSigningReady) {
                storeFile = file(jiboStoreFile!!)
                val pass = file(jiboPassFile!!).readText().trim()
                storePassword = pass
                keyAlias = jiboKeyAlias
                keyPassword = pass
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug { isMinifyEnabled = false }
    }
    buildFeatures { compose = true }
    composeOptions { kotlinCompilerExtensionVersion = "1.4.6" }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
}

dependencies {
    // 底盘共享库 :core（性能监控＋诊断日志层，底盘工程第一阶段抽出）
    implementation(project(":core"))
    testImplementation("junit:junit:4.13.2")
    val composeBom = platform("androidx.compose:compose-bom:2023.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.8.1")
    implementation("androidx.core:core-ktx:1.12.0")
    // v0.16.2 (scrub S2): EncryptedSharedPreferences for the settings
    // store — SMB/WebDAV passwords and user API keys no longer sit in
    // a plaintext prefs file (see SecurePrefs).
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.media3:media3-exoplayer:1.2.0")
    implementation("androidx.media3:media3-ui:1.2.0")
    implementation("androidx.media3:media3-common:1.2.0")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    kapt("androidx.room:room-compiler:2.6.1")
    implementation("io.coil-kt:coil-compose:2.5.0")
    implementation("io.coil-kt:coil-video:2.5.0")
    // NextLib FFmpeg extension (prebuilt libmedia3ext.so), pinned to the
    // release built against Media3 1.2.0 (nextlib v0.6.0, via JitPack,
    // vendored into the local offline repo).
    implementation("com.github.anilbeesetti.nextlib:nextlib-media3ext:v0.6.0")
    // IJKPlayer second kernel (v0.14, TVBox-style multi-kernel fallback):
    // a maintained fork published on Maven Central (the original
    // tv.danmaku coordinates died with jcenter). ijkplayer-java's POM
    // declares NO transitive deps, so the native .so artifact must be
    // declared explicitly. Both are vendored into the local offline repo.
    implementation("io.github.blankyn:ijkplayer-java:0.0.16")
    implementation("io.github.blankyn:ijkplayer-ex_so:0.0.16")
    implementation("com.hierynomus:smbj:0.13.0")
    // NanoHTTPD (BSD-3-Clause): the DLNA cast proxy's HTTP skeleton
    // (v0.16). Single artifact, no transitive deps; Range/HEAD/DLNA
    // headers are implemented in CastServer on top of it.
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
