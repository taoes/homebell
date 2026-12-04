// TV (Android TV) module — Xiaomi S65 compatible
// Reuses core module for shared signaling/state/WebRTC
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.homebell.tv"
    compileSdk = libs.versions.compileSdk.get().toInt()
    buildToolsVersion = libs.versions.buildTools.get()

    defaultConfig {
        applicationId = "com.homebell.tv"
        minSdk = libs.versions.minSdkTv.get().toInt()  // 21 — Android 5.0 (Leanback supported)
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures { viewBinding = true }

    // ⚠️ Jetifier — libuvccamera (com.serenegiant) 0.3.x has residual android.support
    // dependencies. Jetifier rewrites them to AndroidX at bytecode level.
    // MUST stay enabled until we upgrade to a fully AndroidX version (0.4.x+ has API changes).
    // See experience notes: Jetifier + exclude(old support groups) = minimal collision risk.
    buildTypes {
        all {
            isMinifyEnabled = false  // Keep minify OFF for UVC debug
        }
    }
}

configurations.all {
    // Exclude old android.support.* pulled in by libuvccamera 0.3.x transitive deps
    exclude(group = "com.android.support", module = "support-v4")
    exclude(group = "com.android.support", module = "appcompat-v7")
    exclude(group = "com.android.support.constraint", module = "constraint-layout")
}

// ⚠️ GLOBAL Jetifier — applies to ALL subprojects, keeps on for this module
// Root gradle.properties must contain: android.enableJetifier=true
//   (we write it there)

dependencies {
    implementation(project(":core"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.material)

    // Leanback (Android TV official UI library — D-Pad focus navigation)
    // ⛔ COMMENTED OUT for skeleton — no Kotlin code imports leanback classes yet.
    // When we add BrowseSupportFragment, GuidedStepSupportFragment etc, uncomment:
    //   implementation(libs.leanback)
    //   implementation(libs.leanback.preference)

    // ⚠️ UVC USB Camera for Android TV — PLACEHOLDER DEPENDENCY
    // Camera2 API does NOT expose USB UVC camera nodes on Xiaomi TV.
    // libuvccamera gives us direct user-space USB video capture via UsbManager.
    //
    // ⛔ CURRENTLY COMMENTED OUT — UvcCameraSource.kt has been refactored to use
    // pure Android UsbManager API + custom NV21→I420 (no libuvccamera required
    // for skeleton compilation). When ready: uncomment below AND wire up real
    // MJPEG/NV21 decode via libuvccamera's built-in decoders.
    //
    // implementation(libs.libuvccamera.core)
    // OR direct: implementation("com.serenegiant:usbcamera:0.3.16") // JitPack

    // ⚠️ AndroidUSBCamera — secondary fallback library
    // If libuvccamera fails on specific firmware version, try this one instead
    // implementation("com.jiangxqe:AndroidUSBCamera:1.3.4")

    // WorkManager (background guardian for TV process resurrection)
    implementation(libs.workmanager.runtime.ktx)

    // ExoPlayer for remote video rendering fallback (not full player yet)
    // implementation("androidx.media3:media3-exoplayer:1.3.1")
}

