plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// 底盘共享库 :core（第一批：性能监控＋诊断日志层）。
// 该层只用 Android framework（org.json 在 framework 内）与 Kotlin
// 标准库，零第三方依赖；不含 Application、不含界面、不读 app 模块。
android {
    namespace = "com.haodaer.cinema.core"
    compileSdk = 34
    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = false }
}

dependencies {
    // SecurePrefs (EncryptedSharedPreferences) — Prefs stores credentials
    // encrypted since v0.16.2; same artifact + version as the app module.
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
}
