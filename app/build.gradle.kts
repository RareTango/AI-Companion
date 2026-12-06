import java.time.Instant

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// CI fills these in; local builds get placeholders.
val runNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
fun env(name: String, fallback: String) = System.getenv(name)?.takeIf { it.isNotBlank() } ?: fallback
fun quoted(v: String) = "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val keystorePath = System.getenv("SIGNING_KEYSTORE_PATH")

android {
    namespace = "com.raretango.aicompanion"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.raretango.aicompanion"
        minSdk = 33
        targetSdk = 36
        versionCode = runNumber
        versionName = "1.0.$runNumber"

        buildConfigField("String", "GIT_SHA", quoted(env("GITHUB_SHA", "local")))
        buildConfigField("String", "PUSHED_BY", quoted(env("PUSHED_BY", "local build")))
        buildConfigField("String", "GIT_BRANCH", quoted(env("GITHUB_REF_NAME", "local")))
        buildConfigField("String", "BUILD_TIME", quoted(Instant.now().toString()))
        buildConfigField("String", "GITHUB_REPO", quoted(env("GITHUB_REPOSITORY", "RareTango/AI-Companion")))

        // The on-phone brain (llama.cpp) is built for 64-bit ARM phones.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                arguments += "-DCMAKE_BUILD_TYPE=Release"
                arguments += "-DANDROID_STL=c++_shared"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
        }
    }

    signingConfigs {
        if (keystorePath != null && file(keystorePath).exists()) {
            create("release") {
                storeFile = file(keystorePath)
                storeType = if (keystorePath.endsWith(".p12")) "pkcs12" else "jks"
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // The Anthropic SDK relies on reflection (Jackson), so keep the code unshrunk.
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        // llama.cpp picks the CPU backend library for this phone at runtime, so the .so files
        // must be extracted to the native library folder.
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/INDEX.LIST",
                "META-INF/*.kotlin_module",
                "META-INF/versions/**",
                "**/module-info.class",
            )
        }
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // Shared with the PC client: brain, memory, feelings, personality, sync, training data.
    implementation(project(":core"))
    val composeBom = platform("androidx.compose:compose-bom:2025.08.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.2")
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
