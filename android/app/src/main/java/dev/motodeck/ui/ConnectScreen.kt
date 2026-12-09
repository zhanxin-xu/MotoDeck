// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.motodeck.cluster.link.EasyConnBleLink
import dev.motodeck.cluster.vehicle.LinkSpec
import dev.motodeck.cluster.vehicle.Vehicles
import dev.motodeck.dock.QuickApps
import dev.motodeck.session.ProjectionService

/**
 * 连接仪表（交互设计 7.3）：外框由 App 统一，中间内容由连接方式决定。
 * 目前只有亿连蓝牙配网（凯越 450RR）这一种：提示在仪表上打开 WIFI连接 页面 → 扫描 → 选仪表 → 连接。
 */
@Composable
fun ConnectScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    val vehicle = Vehicles.KOVE_450RR_MAN_ISLAND_1
    val spec = vehicle.link as LinkSpec.EasyConnBle
    val scanner = remember { EasyConnBleLink.Scanner(ctx.applicationContext, spec) }
    val scan by scanner.state.collectAsState()
    var granted by remember { mutableStateOf(EasyConnBleLink.hasPermissions(ctx, scan = true)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = EasyConnBleLink.hasPermissions(ctx, scan = true)
        if (granted) scanner.start()
    }
    LaunchedEffect(Unit) { if (granted) scanner.start() else ask.launch(EasyConnBleLink.permissions(scan = true)) }
    DisposableEffect(Unit) { onDispose { scanner.stop() } }

    Column(Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("✕ 关闭") }
            Text(vehicle.title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        }
        Text("在仪表上打开「连接设置 → WIFI连接」页面，并先退出其他投屏 App。", fontSize = 15.sp, color = Moto.Text)
        if (!granted) {
            Text("需要「附近设备」权限来找仪表的蓝牙和建立直连网络。", fontSize = 13.sp, color = Moto.TextDim)
            Button(onClick = { ask.launch(EasyConnBleLink.permissions(scan = true)) }) { Text("授权") }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(scan.status, Modifier.weight(1f), fontSize = 13.sp, color = Moto.TextDim)
                TextButton(enabled = !scan.scanning, onClick = { scanner.start() }) { Text("重新扫描") }
            }
            for (device in scan.devices) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Moto.Card)
                        .clickable {
                            scanner.stop()
                            val default = QuickApps.default
                            val component = default?.let { QuickApps.launchComponent(ctx, it.pkg) }
                            val compat = default?.let { QuickApps.wantsCompat(it.pkg, vehicle.virtualDisplay) } ?: false
                            work { ProjectionService.attachCluster(ctx, vehicle, device, component, compat) }
                            onBack()
                        }
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(device.name, Modifier.weight(1f), fontSize = 16.sp)
                    Text("连接 ›", color = Moto.Accent)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}
