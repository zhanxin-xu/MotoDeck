// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.widget.Toast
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
import androidx.compose.material3.LinearProgressIndicator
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
import dev.motodeck.cluster.ClusterSession
import dev.motodeck.cluster.link.EasyConnBleLink
import dev.motodeck.cluster.vehicle.LinkSpec
import dev.motodeck.cluster.vehicle.VehicleProfile
import dev.motodeck.cluster.vehicle.Vehicles
import dev.motodeck.garage.ClusterConnect
import dev.motodeck.garage.Garage
import dev.motodeck.session.ProjectionService
import kotlinx.coroutines.flow.MutableStateFlow

private sealed interface Step {
    data object Scanning : Step
    data class Connecting(val device: EasyConnBleLink.Device) : Step
    data class Failed(val reason: String) : Step
}

/**
 * 连接仪表（交互设计 7.3）：外框（顶部栏、成功 / 失败 / 取消、保存绑定）由 App 统一，
 * 中间内容按连接方式决定。目前只有亿连蓝牙配网：已绑定时按地址直连不扫描；添加和重新绑定时扫描，
 * 附近只有一块符合的仪表就直接连，不让用户选。
 */
@Composable
fun ConnectScreen(mode: ConnectMode, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val saved = when (mode) {
        is ConnectMode.Bound -> Garage.byId(mode.vehicleId)
        is ConnectMode.Rebind -> Garage.byId(mode.vehicleId)
        is ConnectMode.Add -> null
    }
    val profile: VehicleProfile = (if (mode is ConnectMode.Add) Vehicles.byId(mode.modelId) else saved?.profile)
        ?: return Column(Modifier.safeDrawingPadding().padding(16.dp)) {
            BackHandler(onBack = onBack)
            Text("这台车的车型已不受支持")
            TextButton(onClick = onBack) { Text("返回") }
        }
    val spec = profile.link as LinkSpec.EasyConnBle
    val scanner = remember { EasyConnBleLink.Scanner(ctx.applicationContext, spec) }
    val scan by scanner.state.collectAsState()
    var granted by remember { mutableStateOf(EasyConnBleLink.hasPermissions(ctx, scan = true)) }
    var step by remember { mutableStateOf<Step>(Step.Scanning) }
    val streamed = remember { MutableStateFlow(false) }
    val succeeded by streamed.collectAsState()
    val cluster by ProjectionService.cluster.collectAsState()
    val clusterState = cluster?.state?.collectAsState()?.value
    val lastEnd by ProjectionService.lastEnd.collectAsState()
    // 进页面前留下的结束记录不算这次的失败
    val staleEnd = remember { ProjectionService.lastEnd.value }

    fun connect(device: EasyConnBleLink.Device) {
        scanner.stop()
        step = Step.Connecting(device)
        streamed.value = false
        work { ClusterConnect.attach(ctx, profile, device) { streamed.value = true } }
    }

    fun begin() {
        if (mode is ConnectMode.Bound && saved != null) connect(saved.device) else { step = Step.Scanning; scanner.start() }
    }

    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = EasyConnBleLink.hasPermissions(ctx, scan = true)
        if (granted) begin()
    }
    LaunchedEffect(Unit) { if (granted) begin() else ask.launch(EasyConnBleLink.permissions(scan = true)) }
    DisposableEffect(Unit) { onDispose { scanner.stop() } }

    // 附近只有一块符合的仪表时直接连（体验约定 2）
    LaunchedEffect(scan.scanning, scan.devices.size) {
        if (step == Step.Scanning && !scan.scanning && scan.devices.size == 1) connect(scan.devices.first())
    }
    // 成功：添加车辆时这时才保存；重新绑定时替换；回主界面
    LaunchedEffect(succeeded) {
        if (!succeeded) return@LaunchedEffect
        val device = (step as? Step.Connecting)?.device ?: return@LaunchedEffect
        when (mode) {
            is ConnectMode.Add -> {
                val (v, existed) = Garage.addOrSwitch(mode.modelId, device)
                Garage.lastPickedModel = null
                if (existed) Toast.makeText(ctx, "这块仪表已经是「${v.name}」", Toast.LENGTH_LONG).show()
            }
            is ConnectMode.Rebind -> Garage.rebind(mode.vehicleId, device)
            is ConnectMode.Bound -> {}
        }
        onBack()
    }
    // 失败：会话在出画面前就结束了
    LaunchedEffect(lastEnd) {
        val e = lastEnd ?: return@LaunchedEffect
        if (e === staleEnd) return@LaunchedEffect
        if (step is Step.Connecting && !e.end.everStreamed) step = Step.Failed(failureText(e.end, saved?.name))
    }

    val cancel = {
        if (step is Step.Connecting && !succeeded) work { ProjectionService.detachCluster() }
        onBack()
    }
    BackHandler(onBack = cancel)

    Column(
        Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = cancel) { Text("✕") }
            Column {
                Text(
                    when (mode) { is ConnectMode.Add -> "添加车辆 · ${profile.title}"; is ConnectMode.Rebind -> "重新绑定 · ${saved?.name}"; is ConnectMode.Bound -> saved?.name ?: profile.title },
                    fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                )
                if (mode !is ConnectMode.Bound) Text("第一次连接", fontSize = 12.sp, color = Moto.Accent)
            }
        }
        // 第一次连接把提示讲全，以后缩成一行（体验约定 4）
        Text(
            if (mode is ConnectMode.Bound) "${spec.prepareHint}。" else "${spec.prepareHint}，并先退出其他投屏 App（如亿连骑行、CarWithin）。",
            fontSize = if (mode is ConnectMode.Bound) 14.sp else 16.sp, color = Moto.Text,
        )
        if (!granted) {
            Text("需要「附近设备」权限来找仪表的蓝牙、建立直连网络。", fontSize = 13.sp, color = Moto.TextDim)
            Button(onClick = { ask.launch(EasyConnBleLink.permissions(scan = true)) }) { Text("授权") }
            return@Column
        }
        when (val s = step) {
            Step.Scanning -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (scan.scanning) scan.status else "", Modifier.weight(1f), fontSize = 13.sp, color = Moto.TextDim)
                    TextButton(enabled = !scan.scanning, onClick = { scanner.start() }) { Text("重新扫描") }
                }
                if (scan.scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (scan.devices.size > 1) Text("附近有 ${scan.devices.size} 块仪表，选你的那一块：", fontSize = 14.sp)
                for (device in scan.devices) {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Moto.Card)
                            .clickable { connect(device) }.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(device.name, Modifier.weight(1f), fontSize = 16.sp)
                        Garage.byDevice(device.address)?.let { Text("「${it.name}」  ", fontSize = 12.sp, color = Moto.TextDim) }
                        Text("连接 ›", color = Moto.Accent)
                    }
                }
                if (!scan.scanning && scan.devices.isEmpty()) Text("没找到仪表。请确认仪表停在 WIFI连接 页面、手机蓝牙已打开，然后重新扫描。", fontSize = 14.sp, color = Moto.Yellow)
            }
            is Step.Connecting -> {
                Text("仪表：${s.device.name}", fontSize = 14.sp, color = Moto.TextDim)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(clusterState ?: "准备连接…", fontSize = 15.sp)
            }
            is Step.Failed -> {
                Text(s.reason, fontSize = 15.sp, color = Moto.Red)
                Button(onClick = { begin() }, Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp)) { Text("重试") }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

/** 失败原因说成「在仪表上做什么」（体验约定 3）；技术细节在日志里。 */
private fun failureText(end: ClusterSession.End, vehicleName: String?): String {
    val r = end.reason
    return when {
        "蓝牙已断开" in r || "连接异常" in r || "超时" in r ->
            (vehicleName?.let { "没连上「$it」的仪表。" } ?: "没连上仪表。") + "请确认仪表已打开、停在 WIFI连接 页面，然后重试。"
        "权限" in r -> "缺少蓝牙或附近设备权限：$r"
        "开启蓝牙" in r -> "请先打开手机蓝牙。"
        "热点" in r || "Wi-Fi Direct" in r -> "$r。如果开着个人热点，先关掉再试。"
        else -> "连接失败：$r"
    }
}
