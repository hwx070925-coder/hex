plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.wuming.localai"
    compileSdk = 35
    defaultConfig {
        // Side-by-side preview package: keep the existing Round33 install and
        // its private app data untouched while testing this newer build.
        applicationId = "com.wuming.localai.preview.round34"
        minSdk = 29
        targetSdk = 35
        versionCode = 32
        versionName = "0.32.0-round34-session-life"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    kotlinOptions {
        jvmTarget = "21"
    }
    buildFeatures { buildConfig = true }
}

dependencies {
    implementation(project(":llama-kt"))
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
}
