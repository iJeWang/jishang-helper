plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 本地个人签名：keystore 不随仓库上传；缺失时 assembleRelease 产出未签名包
val releaseKeystore = rootProject.file("keystore/xingquan.jks")

android {
    namespace = "com.xingquan.helper"
    compileSdk = 33

    defaultConfig {
        applicationId = "com.xingquan.helper"
        minSdk = 26
        targetSdk = 33
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        create("release") {
            if (releaseKeystore.exists()) {
                storeFile = releaseKeystore
                storePassword = "xingquan123"
                keyAlias = "xingquan"
                keyPassword = "xingquan123"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (releaseKeystore.exists()) signingConfigs.getByName("release") else null
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
    }

    lint {
        // 个人自用项目：跳过耗时且需要额外下载依赖的 release lint 检查
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    // 零第三方依赖：仅使用 Android Framework 与 Kotlin 标准库
}
