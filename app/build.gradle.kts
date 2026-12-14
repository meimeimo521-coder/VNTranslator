plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.vntranslator.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.vntranslator.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "1.2"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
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
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    // Google ML Kit 离线拉丁文 OCR 识别库（内置模型，无需 GMS 与联网）
    implementation("com.google.mlkit:text-recognition:16.0.1")

    // Google ML Kit 纯离线设备端翻译库（支持英译中离线模型按需下载）
    implementation("com.google.mlkit:translate:17.0.3")

    // OkHttp 网络请求客户端（JSON 解析使用安卓自带 org.json）
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
