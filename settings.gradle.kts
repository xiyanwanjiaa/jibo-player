pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // NextLib (com.github.anilbeesetti.nextlib) is published via JitPack.
        maven { url = uri("https://jitpack.io") }
    }
}
rootProject.name = "PhonePlayer"
include(":app")
include(":core")
