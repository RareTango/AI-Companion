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
    }
}
rootProject.name = "AI-Companion"

// Shared brain: memory, emotions, personality, sync and training data. Pure Kotlin/JVM.
include(":core")
// The PC client (runs on Windows, macOS and Linux with Java 17+).
include(":desktop")
// The Android app needs the Android SDK; set SKIP_ANDROID=1 to build only core + desktop.
if (System.getenv("SKIP_ANDROID").isNullOrBlank()) include(":app")
