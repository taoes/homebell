// Core module — shared code for both phone and TV
// Contains: signaling client, state machine, WebRTC engine interface, ICE sorter, config
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.homebell.core"
    compileSdk = libs.versions.compileSdk.get().toInt()
    buildToolsVersion = libs.versions.buildTools.get()

    defaultConfig {
        minSdk = 21  // Android 5.0 — lowest common: tv minSdk=21, mobile minSdk=24
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Kotlin coroutines (Flow state machine)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.core)

    // OkHttp WebSocket for signaling channel
    implementation(libs.okhttp)

    // AndroidX
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)

    // 真实 WebRTC（org.webrtc.*，Maven Central：io.github.webrtc-sdk:android）
    // 用 api 暴露给 mobile/tv —— 两端 XML 直接使用 org.webrtc.SurfaceViewRenderer
    api(libs.webrtc.sdk.android)
}
