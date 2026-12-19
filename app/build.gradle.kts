plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

// Optional software-AV1 engine, see gradle.properties.
val ffmpegKit: String? = providers.gradleProperty("ffmpegKit").orNull?.takeIf { it.isNotBlank() }

android {
    namespace = "com.example.mediacompressor"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.mediacompressor"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        // The native codecs are built for 64-bit ARM only (see scripts/build_native.sh).
        ndk { abiFilters += listOf("arm64-v8a") }

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static")
                cppFlags += "-std=c++17"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }

    sourceSets.getByName("main").java.srcDir(
        if (ffmpegKit != null) "src/main/ffmpeg/java" else "src/main/noffmpeg/java"
    )
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.06.01")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.core:core-ktx:1.16.0")

    testImplementation("junit:junit:4.13.2")

    // HEIC (HEVC still image) encoding via the platform's HEVC encoder.
    implementation("androidx.heifwriter:heifwriter:1.2.0")

    // Video transcoding (H.265 and hardware AV1) via MediaCodec.
    val media3 = "1.11.1"
    implementation("androidx.media3:media3-common:$media3")
    implementation("androidx.media3:media3-transformer:$media3")
    implementation("androidx.media3:media3-effect:$media3")

    ffmpegKit?.let { implementation(it) }
}
