// SPDX-License-Identifier: AGPL-3.0-only
// App 与守护进程共用的 Binder 接口与协议常量。只能依赖 Android 框架：守护进程运行在 app_process 里。
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.motodeck.protocol"
    compileSdk { version = release(37) }
    defaultConfig { minSdk = 34 }
    buildFeatures { aidl = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
