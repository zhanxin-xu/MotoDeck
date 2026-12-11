// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.motodeck.auto.AutoLaunch
import dev.motodeck.check.RunChecks
import dev.motodeck.client.DaemonClient
import dev.motodeck.garage.Garage
import dev.motodeck.launch.Launcher
import dev.motodeck.launch.WifiState
import dev.motodeck.session.ProjectionService

/** 设置（交互设计第 9 节）。 */
@Composable
fun SettingsScreen(open: (Page) -> Unit, onBack: () -> Unit) {
    val ctx = LocalContext.current
    BackHandler(onBack = onBack)
    var tick by remember { mutableIntStateOf(0) }
    val rev by RunChecks.revision.collectAsState()
    LifecycleResumeEffect(Unit) {
        RunChecks.notifyChanged(refreshAsync = true)
        tick++
        onPauseOrDispose {}
    }
    val daemon by DaemonClient.state.collectAsState()
    val running = daemon?.let { DaemonClient.isCurrent(it) } == true
    val launching by Starter.launching.collectAsState()
    val display by ProjectionService.current.collectAsState()
    val vehicles by Garage.vehicles.collectAsState()
    var garage by remember { mutableStateOf(false) }
    var confirmStop by remember { mutableStateOf(false) }
    val missing = remember(tick, rev) { RunChecks.requiredMissing(ctx) }
    val outdoorMissing = remember(tick, rev) { RunChecks.outdoorMissing(ctx).size }
    val networks = remember(tick, rev) { AutoLaunch.knownNetworks(ctx).sorted() }
    val currentKey = remember(tick, rev) { WifiState.networkKey(ctx) }

    Column(Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TopBar("设置", onBack)

        Section("车辆")
        Entry("我的车辆", if (vehicles.isEmpty()) "还没有车" else "${vehicles.size} 台") {
            if (vehicles.isEmpty()) open(Page.SelectModel) else garage = true
        }

        Section("检查")
        Entry(
            "运行检查",
            when {
                missing > 0 -> "$missing 项必需设置未完成"
                outdoorMissing > 0 -> "$outdoorMissing 项自动启动前提未满足"
                else -> "全部满足"
            },
            dot = missing > 0,
        ) { open(Page.RunCheck) }

        Section("后台服务")
        AutoLaunchBlock(tick + rev) { tick++ }
        Text("已记住的 Wi‑Fi（只在这些网络上自动启动）", fontSize = 13.sp, color = Moto.TextDim, modifier = Modifier.padding(top = 4.dp))
        if (networks.isEmpty()) Text("还没有。在家里的 Wi‑Fi 上手动启动一次就会记住。", fontSize = 13.sp, color = Moto.TextDim)
        networks.forEach { key ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Moto.Card).padding(horizontal = 14.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(networkLabel(key) + if (key == currentKey) "（当前）" else "", Modifier.weight(1f), fontSize = 14.sp)
                Link("删除", color = Moto.TextDim) { AutoLaunch.forgetNetwork(ctx, key); tick++ }
            }
        }
        if (running) Entry("停止后台服务", "会关闭虚拟屏、断开仪表，关回临时打开的 USB 调试") { confirmStop = true }
        else Entry(if (launching) "启动中…" else "启动后台服务", if (WifiState.isConnected(ctx)) "约 5 秒" else "需要连着 Wi‑Fi") {
            if (!launching) Starter.launch(ctx)
        }
        Entry("重新配对", "配对失效时用") { open(Page.Pair) }

        Section("显示")
        Entry("添加快捷应用", null) { open(Page.AddApps) }
        if (display != null) Entry("关闭虚拟屏", "上面的应用会退出，常驻通知消失") {
            work { ProjectionService.closeDisplay(ctx) }
        }

        Section("帮助")
        Entry("诊断与日志", "后台服务、调试开关、仪表连接的详细状态") { open(Page.Diagnostics) }

        Section("关于")
        val version = remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() }
        Text("MotoDeck $version\n开源许可：AGPL-3.0-only\n仪表协议部分代码来自 CarWithin（xmz28，AGPL-3.0）\n思骑（ThinkerRide）、Yunmo 协议来自 MOTO-HUB（Vincenzo Buonomano，AGPL-3.0）\n九号七寸用 KCP（skywind3000，MIT）\n凯越 800X 硬汉参考 carwithin-kove（xxjtong，AGPL-3.0）", fontSize = 13.sp, color = Moto.TextDim)
        Entry("源代码", REPO_URL.removePrefix("https://")) {
            runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(REPO_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        Entry("QQ 交流群", "$QQ_GROUP（点击复制群号）") {
            ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("QQ 群号", QQ_GROUP))
            // Android 13 起系统自己会弹复制提示，再弹 Toast 就重复了。
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(ctx, "已复制群号", Toast.LENGTH_SHORT).show()
        }
        Spacer(Modifier.height(16.dp))
    }
    if (garage) GarageSheet(onDismiss = { garage = false }, open = open)
    if (confirmStop) AlertDialog(
        onDismissRequest = { confirmStop = false },
        title = { Text("停止后台服务？") },
        text = { Text("会关闭虚拟屏、断开仪表。本次开机内不再自动启动，要用时回到这里或主界面点「启动」。") },
        confirmButton = { TextButton(onClick = {
            confirmStop = false
            work { ProjectionService.closeDisplay(ctx); Launcher.stop(ctx) }
        }) { Text("停止") } },
        dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("取消") } },
    )
}

internal const val REPO_URL = "https://github.com/zhanxin-xu/MotoDeck"
private const val QQ_GROUP = "1139587363"

/** 记住的网络标识转成人能看懂的一行：没有定位权限读不到 Wi‑Fi 名称，只能显示网关或 BSSID。 */
private fun networkLabel(key: String) = when {
    key.startsWith("bssid:") -> "Wi‑Fi " + key.removePrefix("bssid:")
    key.startsWith("gw4:") -> "网关 " + key.removePrefix("gw4:").substringBefore('/') + " 的 Wi‑Fi"
    else -> key
}

@Composable
private fun Section(title: String) = Text(title, fontSize = 13.sp, color = Moto.Accent, modifier = Modifier.padding(top = 14.dp))

@Composable
private fun Entry(title: String, sub: String?, dot: Boolean = false, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Moto.Card).clickable(onClick = onClick).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp)
            sub?.let { Text(it, fontSize = 12.sp, color = Moto.TextDim) }
        }
        if (dot) Box(Modifier.padding(end = 8.dp).size(8.dp).clip(CircleShape).background(Moto.Red))
        Text("›", color = Moto.TextDim, fontSize = 18.sp)
    }
}
