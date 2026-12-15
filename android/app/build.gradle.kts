// SPDX-License-Identifier: AGPL-3.0-only
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

/**
 * 正式签名（白皮书「发布」）：CI 从环境变量 MOTODECK_KEYSTORE（.jks 路径）、MOTODECK_KEYSTORE_PASSWORD、
 * MOTODECK_KEY_ALIAS、MOTODECK_KEY_PASSWORD 读；本机从 ~/.motodeck/keystore.properties 读。
 * 两者都没有时 release 包不签名。密钥只放仓库外，任何时候都不提交。
 */
val releaseSigning: Map<String, String>? = run {
    val env = System.getenv()
    if (!env["MOTODECK_KEYSTORE"].isNullOrBlank()) {
        mapOf(
            "storeFile" to env.getValue("MOTODECK_KEYSTORE"),
            "storePassword" to env["MOTODECK_KEYSTORE_PASSWORD"].orEmpty(),
            "keyAlias" to (env["MOTODECK_KEY_ALIAS"] ?: "motodeck"),
            "keyPassword" to env["MOTODECK_KEY_PASSWORD"].orEmpty(),
        )
    } else {
        val f = File(System.getProperty("user.home"), ".motodeck/keystore.properties")
        if (!f.isFile) null else Properties().apply { f.inputStream().use { load(it) } }
            .let { p -> p.stringPropertyNames().associateWith { p.getProperty(it) } }
    }
}

android {
    namespace = "dev.motodeck"
    compileSdk { version = release(37) }

    defaultConfig {
        applicationId = "dev.motodeck"
        // getSentFromUid()（校验守护进程身份）需要 API 34；Android 13 的 ContentProvider 方案以后再补
        minSdk = 34
        targetSdk = 36
        versionCode = 12
        versionName = "0.1.0-preview.11"
        manifestPlaceholders["appLabel"] = "MotoDeck"
    }
    signingConfigs {
        releaseSigning?.let { s ->
            create("release") {
                storeFile = file(s.getValue("storeFile"))
                storePassword = s.getValue("storePassword")
                keyAlias = s.getValue("keyAlias")
                keyPassword = s.getValue("keyPassword")
            }
        }
    }
    buildTypes {
        // debug 版换包名，可与正式版同时安装（守护进程按包名分开，见 Protocol）
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            manifestPlaceholders["appLabel"] = "MotoDeck Debug"
            // 有正式密钥时 debug 也用它签：换一台电脑编出来的 debug 包也能直接覆盖安装，不用卸载重配对。
            // 没有密钥（例如 CI、贡献者）时退回默认调试密钥。
            if (releaseSigning != null) signingConfig = signingConfigs.getByName("release")
        }
        // 守护进程按类名从 APK 加载，混淆时必须 keep，M1 先不开
        release {
            isMinifyEnabled = false
            if (releaseSigning != null) signingConfig = signingConfigs.getByName("release")
        }
    }
    // 图文配对教程的截图直接取文档目录里的同一批文件，App 内离线显示（ui/PairingTutorial.kt）
    sourceSets.getByName("main") {
        assets.srcDir("../../docs/images/pairing")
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
    implementation("com.google.zxing:core:3.5.3")
    // 使用 Activity Result 扫码入口，核心库和 AndroidX 版本由本项目指定。
    implementation("com.journeyapps:zxing-android-embedded:4.3.0") { isTransitive = false }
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
