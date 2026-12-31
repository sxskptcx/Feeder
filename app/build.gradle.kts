import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlinSerialization)
}

val keystoreProperties = Properties().apply {
    val propertiesFile = rootProject.file("keystore.properties")
    if (propertiesFile.exists()) {
        propertiesFile.inputStream().use { load(it) }
    }
}

fun releaseSigningValue(key: String, env: String): String? =
    keystoreProperties.getProperty(key)?.takeIf { it.isNotBlank() }
        ?: System.getenv(env)?.takeIf { it.isNotBlank() }

val releaseStoreFilePath = releaseSigningValue("storeFile", "FEEDER_KEYSTORE_PATH")
val releaseStorePassword = releaseSigningValue("storePassword", "FEEDER_KEYSTORE_PASSWORD")
val releaseKeyAlias = releaseSigningValue("keyAlias", "FEEDER_KEY_ALIAS")
val releaseKeyPassword = releaseSigningValue("keyPassword", "FEEDER_KEY_PASSWORD")
val hasReleaseSigning = listOf(
    releaseStoreFilePath,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
).all { it != null }

fun expandUserHome(path: String): String =
    if (path.startsWith("~/")) System.getProperty("user.home") + path.substring(1) else path

android {
    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(expandUserHome(releaseStoreFilePath!!))
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }
    namespace = "com.example.feeder"
    compileSdk {
        // Coil 3.7.0 requires compiling against android-37.1+ APIs.
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "com.example.feeder"
        minSdk = 26
        targetSdk = 36
        versionCode = 3
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // Connected device target: arm64-v8a.
            abiFilters += listOf("arm64-v8a")
        }
    }

    androidResources {
        // .bin assets are already deterministic gzip/compact payloads; store them as-is
        // instead of letting APK deflate inflate them by ~5%.
        noCompress += "bin"
    }

    packaging {
        jniLibs {
            // Legacy packaging = .so files are extracted to the native library
            // dir at install time (android:extractNativeLibs=true). Required so
            // the bundled python can link its support libs at exec time —
            // otherwise every yt-dlp run dies with a libandroid-support.so
            // linker crash. The Python/FFmpeg bundles are zips named *.zip.so
            // and must never be stripped.
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.zip.so"
        }
    }

    buildTypes {
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
    testOptions {
        unitTests.all {
            it.systemProperty("feeder.benchmark.out", System.getProperty("feeder.benchmark.out", ""))
            it.systemProperty("feeder.cookbenchmark.out", System.getProperty("feeder.cookbenchmark.out", ""))
            it.systemProperty("feeder.cookafter.out", System.getProperty("feeder.cookafter.out", ""))
            it.systemProperty("feeder.comparison.out", System.getProperty("feeder.comparison.out", ""))
        }
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.material3.window.size)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.androidx.media3.ui)
    implementation(libs.youtubedl.android.library)
    implementation(libs.youtubedl.android.ffmpeg)
    implementation(libs.kotlinx.serialization.json)
    // Phase 2: WorkManager background discovery worker
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.sqlite.bundled)
    // Phase 6.3: non-secret Reddit session status metadata only
    implementation(libs.androidx.datastore.preferences)
    // Instagram same-origin WebView read-only document-start fetch hook
    implementation(libs.androidx.webkit)
    // Phase 2: Media3 datasource for cache-aware data sources
    implementation(libs.androidx.media3.datasource)
    // Saved Videos: Coil 3 image loading (shared OkHttp network stack)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    testImplementation(libs.junit)
    testImplementation(libs.sqlite.jdbc)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}