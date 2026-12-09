// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import dev.motodeck.client.DaemonClient
import dev.motodeck.launch.AppLog
import dev.motodeck.launch.DebugToggles
import dev.motodeck.launch.Launcher
import dev.motodeck.launch.PairingService
import dev.motodeck.session.DisplaySession
import dev.motodeck.session.ProjectionService
import java.util.function.Consumer

/** M1 调试界面：守护进程管理、虚拟屏预览与触控、自动拉起开关、日志。 */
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
            OutlinedButton(onClick = { work { ProjectionService.stop(ctx); Launcher.stop(ctx) } }) { Text("停止") }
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
            Text("横屏铺满（1280×720 / 160dpi）", fontSize = 14.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = daemon != null && session == null, onClick = {
                work { ProjectionService.start(ctx, resolveComponent(ctx, component) ?: return@work, landscape) }
            }) { Text("开始投屏") }
            OutlinedButton(enabled = session != null, onClick = { work { ProjectionService.stop(ctx) } }) { Text("结束投屏") }
        }
        session?.let { Preview(it) }

        Text("日志", style = MaterialTheme.typography.titleSmall)
        Text(log.lines().takeLast(60).joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp)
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
