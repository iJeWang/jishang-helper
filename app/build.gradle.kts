plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 本地个人签名：keystore 不随仓库上传；缺失时 assembleRelease 产出未签名包
val releaseKeystore = rootProject.file("keystore/jishang.jks")

android {
    namespace = "com.jishang.helper"
    compileSdk = 33

    defaultConfig {
        applicationId = "com.jishang.helper"
        minSdk = 26
        targetSdk = 33
        versionCode = 2
        versionName = "1.0.1"
    }

    signingConfigs {
        create("release") {
            if (releaseKeystore.exists()) {
                storeFile = releaseKeystore
                storePassword = "jishang123"
                keyAlias = "jishang"
                keyPassword = "jishang123"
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
