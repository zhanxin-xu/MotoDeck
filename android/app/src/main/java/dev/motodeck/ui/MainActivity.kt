// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.motodeck.auto.AutoLaunch
import dev.motodeck.cluster.link.EasyConnBleLink
import dev.motodeck.cluster.vehicle.LinkSpec
import dev.motodeck.cluster.vehicle.Vehicles
import dev.motodeck.client.DaemonClient
import dev.motodeck.launch.AppLog
import dev.motodeck.launch.DebugToggles
import dev.motodeck.launch.Launcher
import dev.motodeck.launch.PairingService
import dev.motodeck.session.DisplaySession
import dev.motodeck.session.ProjectionService
import java.util.function.Consumer

/** 调试界面：守护进程管理、虚拟屏预览与触控、投到仪表、自动拉起开关、日志。正式交互另行设计。 */
class MainActivity : ComponentActivity() {
    private val logText = mutableStateOf("")
    private val listener = Consumer<String> { runOnUiThread { logText.value = AppLog.snapshot().takeLast(6000) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        logText.value = AppLog.snapshot().takeLast(6000)
        AppLog.addListener(listener)
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { Screen(logText.value) } } }
    }

    override fun onDestroy() {
        AppLog.removeListener(listener)
        super.onDestroy()
    }
}

private fun work(block: () -> Unit) = Thread({ runCatching(block).onFailure { AppLog.e("操作失败", it) } }, "ui-work").start()

@Composable
private fun Screen(log: String) {
    val ctx = LocalContext.current
    val daemon by DaemonClient.state.collectAsState()
    val session by ProjectionService.current.collectAsState()
    var component by remember { mutableStateOf("com.autonavi.minimap") }
    var landscape by remember { mutableStateOf(true) }
    var auto by remember { mutableStateOf(AutoLaunch.isEnabled(ctx)) }

    Column(
        Modifier.safeDrawingPadding().padding(12.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("MotoDeck", style = MaterialTheme.typography.titleLarge)
        Text(
            daemon?.let { "守护进程：pid ${it.pid}，uid ${it.uid}，协议 ${it.protocol}，已运行 ${it.uptimeMs / 1000}s" + if (DaemonClient.isCurrent(it)) "" else "（旧版本）" }
                ?: "守护进程：未运行",
        )
        Text(DebugToggles(ctx).describe(), fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                ctx.startForegroundService(Intent(ctx, PairingService::class.java).setAction(PairingService.ACTION_START))
                AppLog.i("已开始配对：请到「开发者选项 → 无线调试 → 使用配对码配对设备」，然后在通知里输入配对码")
            }) { Text("配对") }
            Button(onClick = { work { Launcher.launch(ctx, interactive = true) } }) { Text("启动守护进程") }
            OutlinedButton(onClick = { work { ProjectionService.closeDisplay(ctx); Launcher.stop(ctx) } }) { Text("停止") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = auto, onCheckedChange = { auto = it; AutoLaunch.setEnabled(ctx, it) })
            Spacer(Modifier.padding(4.dp))
            Text("开机后首次连上 Wi-Fi 自动启动", fontSize = 14.sp)
        }

        OutlinedTextField(
            value = component, onValueChange = { component = it.trim() },
            label = { Text("要投的 App（包名，或 包名/Activity）") },
            singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = landscape, onCheckedChange = { landscape = it })
            Text("横屏铺满（兼容开关，已开着则跳过）", fontSize = 14.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = daemon != null, onClick = {
                work { ProjectionService.openApp(ctx, resolveComponent(ctx, component) ?: return@work, landscape) }
            }) { Text(if (session == null) "建虚拟屏并打开" else "在虚拟屏上打开") }
            OutlinedButton(enabled = session != null, onClick = { work { ProjectionService.closeDisplay(ctx) } }) { Text("关闭虚拟屏") }
        }
        val screenApp by ProjectionService.screenApp.collectAsState()
        when (val sa = screenApp) {
            is dev.motodeck.session.ScreenApp.MovedToPhone, is dev.motodeck.session.ScreenApp.Exited -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (sa is dev.motodeck.session.ScreenApp.MovedToPhone) "${ProjectionService.label(ctx, sa.component)}已切到手机上" else "虚拟屏上的应用已退出", fontSize = 14.sp)
                Spacer(Modifier.padding(4.dp))
                Button(onClick = { work { ProjectionService.reopen(ctx) } }) { Text(if (sa is dev.motodeck.session.ScreenApp.MovedToPhone) "放回仪表" else "重新打开") }
            }
            else -> {}
        }
        ClusterCard(component, landscape, daemon != null)
        session?.let { Preview(it) }

        Text("日志", style = MaterialTheme.typography.titleSmall)
        Text(log.lines().takeLast(60).joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp)
    }
}

/** 投到仪表（M2）：目前只有一款车，扫描仪表蓝牙后点设备即连接并投屏。 */
@Composable
private fun ClusterCard(component: String, landscape: Boolean, daemonReady: Boolean) {
    val ctx = LocalContext.current
    val vehicle = Vehicles.KOVE_450RR_MAN_ISLAND_1
    val spec = vehicle.link as LinkSpec.EasyConnBle
    val scanner = remember { EasyConnBleLink.Scanner(ctx.applicationContext, spec) }
    val scan by scanner.state.collectAsState()
    val cluster by ProjectionService.cluster.collectAsState()
    val clusterState = cluster?.state?.collectAsState()
    var granted by remember { mutableStateOf(EasyConnBleLink.hasPermissions(ctx, scan = true)) }
    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = EasyConnBleLink.hasPermissions(ctx, scan = true)
    }
    DisposableEffect(Unit) { onDispose { scanner.stop() } }

    Text("仪表：${vehicle.title}（${vehicle.status.label}）", style = MaterialTheme.typography.titleSmall)
    Text("请让仪表停在「连接设置 → WIFI连接」页面，并先退出亿连骑行、CarWithin 等其他投屏 App", fontSize = 12.sp)
    clusterState?.let { Text(it.value, fontSize = 13.sp) }
    if (!granted) {
        Button(onClick = { askPermissions.launch(EasyConnBleLink.permissions(scan = true)) }) { Text("授权蓝牙与附近设备") }
        return
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(enabled = cluster == null && !scan.scanning, onClick = { scanner.start() }) { Text("扫描仪表蓝牙") }
        Text(scan.status, fontSize = 12.sp)
    }
    if (cluster != null) {
        OutlinedButton(onClick = { work { ProjectionService.detachCluster() } }) { Text("断开仪表（虚拟屏保留）") }
    } else {
        for (device in scan.devices) {
            Button(enabled = daemonReady, onClick = {
                scanner.stop()
                work { ProjectionService.attachCluster(ctx, vehicle, device, resolveComponent(ctx, component), landscape) }
            }) { Text("连接 ${device.name} 并投屏") }
        }
    }
}

/** 包名 → 启动 Activity。 */
fun resolveComponent(ctx: android.content.Context, input: String): String? {
    if ('/' in input) return input
    val c = ctx.packageManager.getLaunchIntentForPackage(input)?.component
    if (c == null) AppLog.i("找不到 $input 的启动入口")
    return c?.flattenToString()
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Preview(s: DisplaySession) {
    val bmp by s.preview.collectAsState()
    val stats by s.stats.collectAsState()
    var size by remember { mutableStateOf(IntSize.Zero) }
    DisposableEffect(s) {
        s.previewEnabled = true
        onDispose { s.previewEnabled = false }
    }
    Text("虚拟屏 ${s.displayId}：${stats.frames} 帧，${"%.1f".format(stats.fps)} fps（预览可点击、拖动）", fontSize = 12.sp)
    val m = Modifier.fillMaxWidth().aspectRatio(s.width.toFloat() / s.height).background(Color.Black)
        .onSizeChanged { size = it }
        .pointerInteropFilter { ev -> s.injectFromPreview(ev, size.width, size.height); true }
    bmp?.let { Image(it.asImageBitmap(), "虚拟屏预览", m, contentScale = ContentScale.FillBounds) }
        ?: Spacer(m.height(1.dp))
}
