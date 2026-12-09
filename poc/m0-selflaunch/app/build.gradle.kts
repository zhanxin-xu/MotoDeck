// SPDX-License-Identifier: AGPL-3.0-only
plugins {
    id("com.android.application")
}

android {
    namespace = "dev.motodeck.m0"
    compileSdk {
        version = release(37)
    }
    defaultConfig {
        applicationId = "dev.motodeck.m0"
        minSdk = 30          // Android 11：无线调试与配对码配对
        targetSdk = 36
        versionCode = 1
        versionName = "0.0.1-m0"
    }
    buildTypes {
        debug { isMinifyEnabled = false } // 守护进程按类名从 APK 加载，不能混淆
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources.excludes += listOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/*.kotlin_module")
    }
}

dependencies {
    // ADB 配对（SPAKE2）与 TLS 连接。Apache-2.0 / GPL-3.0-or-later 双许可，此处按 Apache-2.0 使用
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    // TLSv1.3 与 exportKeyingMaterial（配对所需）。Apache-2.0
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    // 生成 adb 客户端自签证书。MIT 风格 Bouncy Castle License
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")
    implementation("androidx.annotation:annotation:1.9.1")
}
