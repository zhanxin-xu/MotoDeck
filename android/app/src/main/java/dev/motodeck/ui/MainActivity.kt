// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.motodeck.check.RunChecks
import dev.motodeck.dock.QuickApps
import dev.motodeck.launch.AppLog
import java.util.function.Consumer

/**
 * 页面（交互设计第 2 节）。不引入导航库：只有主界面和几个二级页，返回键回主界面。
 * 全屏页会转横屏，Activity 自己处理方向变化（Manifest configChanges），所以页面状态不用存进 Bundle。
 */
sealed interface Page {
    data object Main : Page
    data object AddApps : Page
    data object Fullscreen : Page
    data object Diagnostics : Page
    data object SelectModel : Page
    data class Connect(val mode: ConnectMode) : Page
    data class VehicleSettings(val id: String) : Page
    data object Guide : Page
    data object RunCheck : Page
    data object Pair : Page
    data object Settings : Page
}

/** 连接页的三种用途（交互设计 7.3）。 */
sealed interface ConnectMode {
    /** 添加车辆（B2）：扫描选仪表，第一次连接成功才保存。 */
    data class Add(val modelId: String) : ConnectMode
    /** 连已保存的车：按绑定的仪表地址直连。 */
    data class Bound(val vehicleId: String) : ConnectMode
    /** 重新绑定：扫描选仪表，成功才替换。 */
    data class Rebind(val vehicleId: String) : ConnectMode
}

class MainActivity : ComponentActivity() {
    private val logText = mutableStateOf("")
    private val listener = Consumer<String> { runOnUiThread { logText.value = AppLog.snapshot().takeLast(6000) } }
    private val requestNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        RunChecks.notifyChanged(refreshAsync = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        logText.value = AppLog.snapshot().takeLast(6000)
        AppLog.addListener(listener)
        QuickApps.load(this)
        val initialStep = Onboarding.load(this)
        // 首次引导里第 1 步有「通知权限 → 去允许」，不抢在用户读说明前弹窗；已用过的老用户直接申请
        if (initialStep == Onboarding.Step.DONE &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            MotoTheme {
                // 全面屏下键盘弹出时窗口不缩：在最外层统一让开键盘，里面各页面的 Scaffold 看到已扣除就不会再让一次
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.imePadding()) {
                        Box(Modifier.weight(1f)) {
                            // 引导没做完就从没完成的那一步继续（交互设计 4.8）
                            var page by remember { mutableStateOf<Page>(if (initialStep == Onboarding.Step.DONE) Page.Main else Page.Guide) }
                            val back = { page = Page.Main }
                            when (val p = page) {
                                Page.Main -> MainScreen(open = { page = it })
                                Page.AddApps -> AddAppsScreen(onBack = back)
                                Page.Fullscreen -> FullscreenScreen(onBack = back)
                                Page.Diagnostics -> DiagnosticsScreen(logText.value, onBack = back)
                                Page.SelectModel -> SelectModelScreen(onBack = back, onPick = { page = Page.Connect(ConnectMode.Add(it)) })
                                is Page.Connect -> ConnectScreen(p.mode, onBack = back)
                                is Page.VehicleSettings -> VehicleSettingsScreen(p.id, open = { page = it }, onBack = back)
                                Page.Guide -> GuideScreen(open = { page = it })
                                Page.RunCheck -> RunCheckScreen(guide = false, open = { page = it }, onBack = back)
                                Page.Pair -> PairScreen(guide = false, onBack = back, onPaired = { Starter.launch(this@MainActivity); page = Page.Main })
                                Page.Settings -> SettingsScreen(open = { page = it }, onBack = back)
                            }
                        }
                        // 代理输入：在任一页面的预览里点了投屏应用的输入框时弹手机键盘（白皮书 6.3），本身不可见
                        ProxyInputHost()
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 从系统设置或别的应用回来：卸载的应用要从快捷栏移除，同时立刻重检运行状态
        QuickApps.load(this)
        RunChecks.notifyChanged(refreshAsync = true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 透明系统弹窗（电池优化白名单、运行时权限）关闭后立刻重检，不漏刷
        if (hasFocus) RunChecks.notifyChanged(refreshAsync = true)
    }

    override fun onDestroy() {
        AppLog.removeListener(listener)
        super.onDestroy()
    }
}
