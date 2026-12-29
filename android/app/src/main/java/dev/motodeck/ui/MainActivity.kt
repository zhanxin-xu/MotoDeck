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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.motodeck.check.RunChecks
import dev.motodeck.dock.QuickApps
import dev.motodeck.launch.AppLog
import java.util.function.Consumer

/**
 * 页面（交互设计第 2 节）。按实际进入顺序返回，连接成功后回到首页。
 * 平时固定竖屏（Manifest screenOrientation），只有全屏页临时转横屏、退出后恢复；Activity 自己处理方向变化（Manifest configChanges），所以页面状态不用存进 Bundle。
 */
sealed interface Page {
    data object Main : Page
    data object AddApps : Page
    data object Fullscreen : Page
    data object Diagnostics : Page
    data object Garage : Page
    data class SelectModel(val brand: String? = null) : Page
    data class Connect(val mode: ConnectMode) : Page
    data class VehicleSettings(val id: String) : Page
    data object Guide : Page
    data object RunCheck : Page
    data object Pair : Page
    data object Settings : Page
}

/** 连接页的三种用途（交互设计 7.3）。 */
sealed interface ConnectMode {
    /** 添加车辆（B2）：扫描选仪表，第一次连接成功才保存。[catalogBrand] 是选车型时的品牌入口，「通用仪表」为 null。 */
    data class Add(val modelId: String, val catalogBrand: String? = null) : ConnectMode
    /** 连已保存的车：按绑定的仪表地址直连。 */
    data class Bound(val vehicleId: String) : ConnectMode
    /** 重新绑定：扫描选仪表，成功才替换。 */
    data class Rebind(val vehicleId: String) : ConnectMode
}

/** 车库是覆盖在来源页上的弹层，也占一层返回历史。 */
internal class PageHistory(val pages: List<Page> = listOf(Page.Main)) {
    val current get() = pages.last()
    val content get() = if (current == Page.Garage) pages[pages.lastIndex - 1] else current

    fun open(next: Page): PageHistory = when {
        next == current -> this
        next == Page.Main -> PageHistory()
        // 完成首次引导后直接添加车辆，返回时不再进入引导。
        current == Page.Guide && next is Page.SelectModel -> PageHistory(listOf(Page.Main, next))
        else -> PageHistory(pages + next)
    }

    fun back() = if (pages.size > 1) PageHistory(pages.dropLast(1)) else this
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
                            Pages(initialStep, logText.value)
                        }
                        // 代理输入：在任一页面的预览里点了投屏应用的输入框时弹手机键盘（白皮书 6.3），本身不可见
                        ProxyInputHost()
                    }
                }
            }
        }
    }

    @Composable
    private fun Pages(initialStep: Onboarding.Step, log: String) {
        var history by remember {
            mutableStateOf(if (initialStep == Onboarding.Step.DONE) PageHistory() else PageHistory(listOf(Page.Guide)))
        }
        val states = rememberSaveableStateHolder()
        fun navigate(next: PageHistory) {
            // 只保留仍在历史里的页面。再次进入已退出的页面时，不能复用上次的搜索和连接方式。
            for (removed in history.pages - next.pages.toSet()) states.removeState(removed.toString())
            history = next
        }
        val open = { next: Page -> navigate(history.open(next)) }
        val back = { navigate(history.back()) }
        val done = { open(Page.Main) }
        val page = history.content
        states.SaveableStateProvider(page.toString()) {
            when (page) {
                Page.Main -> MainScreen(open = open)
                Page.AddApps -> AddAppsScreen(onBack = back)
                Page.Fullscreen -> FullscreenScreen(onBack = back)
                Page.Diagnostics -> DiagnosticsScreen(log, onBack = back)
                is Page.SelectModel -> SelectModelScreen(
                    brand = page.brand, onBack = back, onBrand = { open(Page.SelectModel(it)) },
                    onPick = { id, brand -> open(Page.Connect(ConnectMode.Add(id, brand))) },
                )
                is Page.Connect -> ConnectScreen(page.mode, onBack = back, onPair = { open(Page.Pair) }, onConnected = done)
                is Page.VehicleSettings -> VehicleSettingsScreen(page.id, open = open, onBack = back)
                Page.Guide -> GuideScreen(open = open)
                Page.RunCheck -> RunCheckScreen(guide = false, open = open, onBack = back)
                Page.Pair -> PairScreen(guide = false, onBack = back, onPaired = { Starter.launch(this@MainActivity); done() })
                Page.Settings -> SettingsScreen(open = open, onBack = back)
                Page.Garage -> error("车库需要来源页")
            }
        }
        if (history.current == Page.Garage) GarageSheet(onDismiss = back, open = open)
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
