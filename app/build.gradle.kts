plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.assistant.lalamoveauto.pembaca"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.assistant.lalamoveauto.pembaca"
        minSdk = 26
        targetSdk = 35
        // versionCode dinaikkan (237 -> 238) agar Shizuku tidak memakai ulang proses UserService lama
        // (Shizuku membandingkan .version(VERSION_CODE)) sehingga metode AIDL baru captureScreenPng()
        // langsung tersedia, dan APK bisa dipasang menimpa versi sebelumnya.
        versionCode = 238
        versionName = "2.3.5"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
        aidl = true
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Shizuku API & Provider untuk jalur cadangan shell Android 15
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // AIDL server Shizuku (moe.shizuku.server.IShizukuService / IRemoteProcess) untuk Direct Shell Mode.
    implementation("dev.rikka.shizuku:aidl:13.1.5")

    // v9: Google ML Kit Text Recognition (model Latin dibundel di APK, sepenuhnya offline/on-device)
    // untuk membaca screenshot Shizuku saat AccessibilityNodeInfo & uiautomator kosong.
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
