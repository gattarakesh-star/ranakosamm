plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.tanakosam.downloader"
    compileSdk = 33
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.tanakosam.downloader"
        minSdk = 26
        targetSdk = 33
        versionCode = 20
        versionName = "1.16.0"

        // Optional build-time defaults for cloud upload (Oracle worker). Example:
        //   gradle assembleRelease -Ptanakosam.cloudWorkerUrl=https://your-vm:8080 -Ptanakosam.cloudApiKey=secret
        val cloudWorkerUrl = (project.findProperty("tanakosam.cloudWorkerUrl") as String? ?: "")
            .replace("\\", "\\\\").replace("\"", "\\\"")
        val cloudApiKey = (project.findProperty("tanakosam.cloudApiKey") as String? ?: "")
            .replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "CLOUD_WORKER_URL", "\"$cloudWorkerUrl\"")
        buildConfigField("String", "CLOUD_API_KEY", "\"$cloudApiKey\"")

        ndk {
            // Standalone APK: bundle ARM64 only (this device/target)
            abiFilters += listOf("arm64-v8a")
        }

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.create("release") {
                storeFile = file("../upload-keystore.jks")
                storePassword = "tanakosam123"
                keyAlias = "upload"
                keyPassword = "tanakosam123"
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

// Workaround for on-device build: only android-33 platform is installed.
tasks.matching { it.name.contains("check") && it.name.contains("AarMetadata") }.configureEach {
    enabled = false
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2023.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.6.2")
    implementation("androidx.activity:activity-compose:1.7.2")
    implementation("androidx.navigation:navigation-compose:2.6.0")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("io.coil-kt:coil-compose:2.4.0")

    // Room persistence (download state + history)
    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // Embedded yt-dlp + Python runtime + FFmpeg (standalone, no external installs)
    implementation("io.github.junkfood02.youtubedl-android:library:0.17.2")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.17.2")
    implementation("io.github.junkfood02.youtubedl-android:aria2c:0.17.2")
    // Already bundled at runtime by youtubedl-android; declared here so the fast YouTube
    // analyzer can map InnerTube responses with the library's own mapper models at compile time.
    implementation("com.fasterxml.jackson.core:jackson-databind:2.11.1")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
