plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseKeystoreDir = File(System.getProperty("user.home"), ".android-keystores/shizukubridge")
val releaseKeystoreFile = File(releaseKeystoreDir, "shizukubridge-release.p12")
val releasePasswordFile = File(releaseKeystoreDir, "keystore-password.txt")
val releaseKeystorePassword = if (releasePasswordFile.isFile) {
    releasePasswordFile.readText(Charsets.UTF_8).trim()
} else {
    ""
}

android {
    namespace = "com.hongzhong.shizukubridge"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.hongzhong.shizukubridge"
        minSdk = 26
        targetSdk = 35
        versionCode = 11
        versionName = "1.4.2"
    }

    signingConfigs {
        if (releaseKeystoreFile.isFile && releaseKeystorePassword.isNotEmpty()) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = releaseKeystorePassword
                keyAlias = "shizukubridge"
                keyPassword = releaseKeystorePassword
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfigs.findByName("release")?.let { signingConfig = it }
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
    // 客户端使用 Android 内置 HttpsURLConnection + 打包证书做固定信任，
    // 不再引入 NanoHTTPD 或其他 HTTP 框架。

    // Shizuku：规范中给出的 moe.shizuku.privileged 坐标在 Maven Central 不存在，
    // 这里使用官方稳定版坐标 dev.rikka.shizuku（API 与 Provider 均为 13.1.5）。
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // Dhizuku：DeviceOwner 权限共享 API（与 Shizuku 集成相互独立）。
    // 2.5.4 兼容当前 compileSdk 35；2.6.0+ 要求 compileSdk 36/37。
    implementation("io.github.iamr0s:Dhizuku-API:2.5.4")
}
