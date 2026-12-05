plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.wuming.localai"
    compileSdk = 35
    defaultConfig {
        // Separate application ID so this safety-test build can coexist with
        // the user's installed app and cannot overwrite its private data.
        applicationId = "com.wuming.localai.preview"
        minSdk = 29
        targetSdk = 35
        versionCode = 31
        versionName = "0.30.0-round33-vector-verified-relay"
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
