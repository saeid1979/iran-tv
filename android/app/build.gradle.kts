plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "tv.javid.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "tv.javid.app"
        minSdk = 24
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1)
        versionName = "1.20.2"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // کلید امضای ساده‌ی «نصب دستی» (sideload) — برای Google Play نیست.
    signingConfigs {
        create("javid") {
            storeFile = file("javidtv.keystore")
            storePassword = "javidtv123"
            keyAlias = "javidtv"
            keyPassword = "javidtv123"
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("javid")
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    implementation("com.alphacephei:vosk-android:0.3.47")
    implementation("com.google.android.gms:play-services-cast-framework:21.5.0")
    implementation("androidx.mediarouter:mediarouter:1.7.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
}
