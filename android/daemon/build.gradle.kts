// SPDX-License-Identifier: AGPL-3.0-only
// 守护进程：由 app_process 以 shell(uid 2000) 身份从 MotoDeck 的 APK 加载运行。
// 不走 Android 组件生命周期，只能用框架类（隐藏 API 一律反射），不要引入 AndroidX。
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.motodeck.daemon"
    compileSdk { version = release(37) }
    defaultConfig { minSdk = 34 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":protocol"))
    testImplementation(libs.junit)
}
