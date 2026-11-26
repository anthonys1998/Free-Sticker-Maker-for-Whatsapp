plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.stickermaker"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.stickermaker"
        minSdk = 23
        targetSdk = 34
        versionCode = 2
        versionName = "1.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    // Decodes animated GIFs into frames; we re-encode them as animated WebP ourselves.
    implementation("com.github.bumptech.glide:gifdecoder:4.16.0")
}
