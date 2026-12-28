plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlinSerialization)
}

android {
    namespace = "com.example.feeder"
    compileSdk {
        // Coil 3.7.0 requires compiling against android-37.1+ APIs.
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "com.example.feeder"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // Device target (Galaxy Z Fold 6 / Hexagon): arm64-v8a only.
            abiFilters += listOf("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                // The accelerated llama.cpp libs statically link their STL;
                // keep the wrapper the same so no libc++_shared is needed.
                arguments += "-DANDROID_STL=c++_static"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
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
    // Phase 2: Media3 datasource for cache-aware data sources
    implementation(libs.androidx.media3.datasource)
    // Phase 3.0b: on-device embedding inference (all-MiniLM-L6-v2 int8 ONNX)
    implementation(libs.onnxruntime.android)
    // Phase 3.1a: llama.cpp runtime (Llamatik, MIT) for Qwen3 0.6B text generation
    implementation(libs.llamatik.core)
    // Saved Videos: Coil 3 image loading (shared OkHttp network stack)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}