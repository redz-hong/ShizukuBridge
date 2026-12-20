plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.hongzhong.shizukubridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hongzhong.shizukubridge"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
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
        buildConfig = false
    }
}

dependencies {
    // NanoHTTPD：项目要求固定使用 2.3.1，不引入 Ktor / Netty / OkHttp。
    implementation("org.nanohttpd:nanohttpd:2.3.1")

    // Shizuku：规范中给出的 moe.shizuku.privileged 坐标在 Maven Central 不存在，
    // 这里使用官方稳定版坐标 dev.rikka.shizuku（API 与 Provider 均为 13.1.5）。
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
