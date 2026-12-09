// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.motodeck.dock.QuickApps
import dev.motodeck.launch.AppLog
import java.util.function.Consumer

/** 页面（交互设计第 2 节）。不引入导航库：只有主界面和几个二级页，返回键回主界面。 */
enum class Page { Main, AddApps, Fullscreen, Connect, Diagnostics }

class MainActivity : ComponentActivity() {
    private val logText = mutableStateOf("")
    private val listener = Consumer<String> { runOnUiThread { logText.value = AppLog.snapshot().takeLast(6000) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        logText.value = AppLog.snapshot().takeLast(6000)
        AppLog.addListener(listener)
        QuickApps.load(this)
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setContent {
            MotoTheme {
                Surface(Modifier.fillMaxSize()) {
                    var page by rememberSaveable { mutableStateOf(Page.Main) }
                    val back = { page = Page.Main }
                    when (page) {
                        Page.Main -> MainScreen(open = { page = it })
                        Page.AddApps -> AddAppsScreen(onBack = back)
                        Page.Fullscreen -> FullscreenScreen(onBack = back)
                        Page.Connect -> ConnectScreen(onBack = back)
                        Page.Diagnostics -> DiagnosticsScreen(logText.value, onBack = back)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 从系统设置或别的应用回来：卸载的应用要从快捷栏移除
        QuickApps.load(this)
    }

    override fun onDestroy() {
        AppLog.removeListener(listener)
        super.onDestroy()
    }
}
