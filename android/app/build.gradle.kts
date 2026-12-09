// SPDX-License-Identifier: AGPL-3.0-only
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "dev.motodeck"
    compileSdk { version = release(37) }

    defaultConfig {
        applicationId = "dev.motodeck"
        // getSentFromUid()（校验守护进程身份）需要 API 34；Android 13 的 ContentProvider 方案以后再补
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-m1"
    }
    buildTypes {
        // 守护进程按类名从 APK 加载，混淆时必须 keep，M1 先不开
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources.excludes += listOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    }
}

dependencies {
    implementation(project(":daemon"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    // 本机 adb 配对与 TLS 自连（M0 验证过的组合）
    implementation(libs.libadb)
    implementation(libs.conscrypt)
    implementation(libs.bcpkix)

    testImplementation(libs.junit)
    // JVM 单元测试里 android.jar 的 org.json 是空桩，换成真实实现
    testImplementation(libs.org.json)
}
