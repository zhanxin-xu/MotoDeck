// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.content.Intent
import android.provider.Settings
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
import dev.motodeck.cluster.link.ClusterDevice
import dev.motodeck.cluster.link.ClusterLinks
import dev.motodeck.cluster.link.KoveBleLink
import dev.motodeck.cluster.vehicle.LinkSpec
import dev.motodeck.cluster.vehicle.VehicleProfile
import dev.motodeck.cluster.vehicle.Vehicles
import dev.motodeck.garage.ClusterConnect
import dev.motodeck.garage.Garage
import dev.motodeck.session.ProjectionService
import kotlinx.coroutines.flow.MutableStateFlow

private sealed interface Step {
    data object Scanning : Step
    data class Connecting(val device: ClusterDevice) : Step
    data class Failed(val reason: String, val device: ClusterDevice) : Step
}

/**
 * 连接仪表（交互设计 7.3）：外框（顶部栏、成功 / 失败 / 取消、保存绑定）由 App 统一，
 * 中间内容按连接方式决定（亿连蓝牙配网扫蓝牙；仪表 Wi‑Fi 扫直连设备，支持热点的车型另有「用热点连接」；
 * ThinkerRide 扫仪表蓝牙，网络用手机当前连着的仪表热点）。
 * 已绑定时按记住的仪表直连不扫描；添加和重新绑定时扫描，附近只有一块按名称规则认出的仪表就直接连，不让用户选。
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
            Link("返回", onClick = onBack)
        }
    val spec = profile.link
    val wifi = spec as? LinkSpec.ClusterWifi
    // ThinkerRide：扫的是仪表蓝牙，网络用手机当前连着的仪表 Wi‑Fi
    val thinkerRide = spec is LinkSpec.ThinkerRide
    val koveBle = spec is LinkSpec.KoveBle
    // 没有可靠名称规则的车型只能列出附近全部设备，由用户自己选
    val mustShowAll = wifi != null && wifi.namePattern == null
    var showAll by remember { mutableStateOf(mustShowAll) }
    val scanner = remember { ClusterLinks.scanner(ctx.applicationContext, spec) }
    val scan by scanner.state.collectAsState()
    var granted by remember { mutableStateOf(ClusterLinks.hasPermissions(ctx, spec)) }
    var step by remember { mutableStateOf<Step>(Step.Scanning) }
    val streamed = remember { MutableStateFlow(false) }
    val succeeded by streamed.collectAsState()
    val cluster by ProjectionService.cluster.collectAsState()
    val clusterState = cluster?.state?.collectAsState()?.value
    val lastEnd by ProjectionService.lastEnd.collectAsState()
    // 进页面前留下的结束记录不算这次的失败
    val staleEnd = remember { ProjectionService.lastEnd.value }

    fun connect(device: ClusterDevice) {
        scanner.stop()
        step = Step.Connecting(device)
        streamed.value = false
        work { ClusterConnect.attach(ctx, profile, device) { streamed.value = true } }
    }

    fun begin() {
        val binding = saved?.device
        if (mode is ConnectMode.Bound && binding != null && (!koveBle || KoveBleLink.isBleBinding(binding))) {
            connect(binding)
        } else {
            step = Step.Scanning
            scanner.start(showAll)
        }
    }

    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = ClusterLinks.hasPermissions(ctx, spec)
        if (granted) begin()
    }
    LaunchedEffect(Unit) { if (granted) begin() else ask.launch(ClusterLinks.permissions(spec)) }
    DisposableEffect(Unit) { onDispose { scanner.stop() } }

    // 附近只有一块符合的仪表时直接连（体验约定 2）
    LaunchedEffect(scan.scanning, scan.devices.size) {
        if (step == Step.Scanning && !showAll && !koveBle && wifi?.autoConnect != false && !scan.scanning && scan.devices.size == 1) connect(scan.devices.first())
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
            is ConnectMode.Bound -> if (koveBle && saved?.device != device) {
                Garage.rebind(mode.vehicleId, device)
            } else {
                Garage.touch(mode.vehicleId)
            }
        }
        onBack()
    }
    // 失败：会话在出画面前就结束了
    LaunchedEffect(lastEnd) {
        val e = lastEnd ?: return@LaunchedEffect
        if (e === staleEnd) return@LaunchedEffect
        val s = step
        if (s is Step.Connecting && !e.end.everStreamed) step = Step.Failed(clusterFailureText(e.end, saved?.name, thinkerRide), s.device)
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
        TopBar(
            when (mode) { is ConnectMode.Add -> "添加车辆 · ${profile.title}"; is ConnectMode.Rebind -> "重新绑定 · ${saved?.name}"; is ConnectMode.Bound -> saved?.name ?: profile.title },
            onBack = cancel, glyph = "✕", subtitle = if (mode !is ConnectMode.Bound) "第一次连接" else null,
        )
        // 第一次连接把提示讲全，以后缩成一行（体验约定 4）
        Text(
            if (mode is ConnectMode.Bound) "${spec.prepareHint}。" else "${spec.prepareHint}，并先退出其他投屏 App（如亿连骑行、CarWithin）。",
            fontSize = if (mode is ConnectMode.Bound) 14.sp else 16.sp, color = Moto.Text,
        )
        if (!granted) {
            Text(
                when {
                    wifi != null -> "需要「附近设备」权限来找仪表、建立 Wi‑Fi 直连。"
                    thinkerRide -> "需要「附近设备」权限来找仪表的蓝牙、和仪表配对。"
                    else -> "需要「附近设备」权限来找仪表的蓝牙、建立直连网络。"
                },
                fontSize = 13.sp, color = Moto.TextDim,
            )
            Button(onClick = { ask.launch(ClusterLinks.permissions(spec)) }) { Text("授权") }
            return@Column
        }
        when (val s = step) {
            Step.Scanning -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (scan.scanning) scan.status else "", Modifier.weight(1f), fontSize = 13.sp, color = Moto.TextDim)
                    Link("重新扫描", Modifier.padding(start = 12.dp), enabled = !scan.scanning) { scanner.start(showAll) }
                }
                if ((wifi != null && !mustShowAll) || koveBle) {
                    Link(if (showAll) "只显示认得的仪表" else "找不到？显示附近全部设备") { showAll = !showAll; scanner.start(showAll) }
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
                if (!scan.scanning && scan.devices.isEmpty()) Text(
                    when {
                        wifi != null -> "没找到仪表。请确认已${spec.prepareHint}、手机 Wi‑Fi 已打开，然后重新扫描。"
                        thinkerRide -> "没找到仪表蓝牙。请确认仪表停在手机互联页面、手机蓝牙已打开，然后重新扫描。"
                        else -> "没找到仪表。请确认仪表停在 WIFI连接 页面、手机蓝牙已打开，然后重新扫描。"
                    },
                    fontSize = 14.sp, color = Moto.Yellow,
                )
                if (thinkerRide) WifiSettingsLink()
                wifi?.hotspot?.let { hotspot -> HotspotOption(hotspot) { connect(ClusterDevice.hotspot(profile.id)) } }
            }
            is Step.Connecting -> {
                Text("仪表：${s.device.name}", fontSize = 14.sp, color = Moto.TextDim)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(clusterState ?: "准备连接…", fontSize = 15.sp)
            }
            is Step.Failed -> {
                Text(s.reason, fontSize = 15.sp, color = Moto.Red)
                if (s.device.isHotspot || thinkerRide) WifiSettingsLink()
                Button(onClick = { begin() }, Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp)) { Text("重试") }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

/** 仪表也能开热点的车型：用户在系统 Wi‑Fi 里连上后点这里，不扫描直接连。 */
@Composable
private fun HotspotOption(hotspot: LinkSpec.ClusterWifi.Hotspot, onConnect: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Moto.Card).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("也可以用仪表热点", fontSize = 15.sp, fontWeight = FontWeight.Medium)
        Text(
            "先在系统 Wi‑Fi 里连上仪表的热点" + (hotspot.ssidHint?.let { "（名称类似 $it）" } ?: "") + "，再回来点「用热点连接」。",
            fontSize = 13.sp, color = Moto.TextDim,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            WifiSettingsLink()
            Spacer(Modifier.weight(1f))
            Link("用热点连接 ›", onClick = onConnect)
        }
    }
}

@Composable
private fun WifiSettingsLink() {
    val ctx = LocalContext.current
    Link("打开 Wi‑Fi 设置") { ctx.startActivity(Intent(Settings.Panel.ACTION_WIFI).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/** [ClusterSession] 重试用尽时给原因加的前缀；ThinkerRide 不自动重试，提示里去掉它。 */
private const val RETRY_FAILED = "画面推送恢复失败（"

/** 失败原因说成「在仪表上做什么」（体验约定 3）；技术细节在日志里。供连接页和主界面原地直连共用。 */
internal fun clusterFailureText(end: ClusterSession.End, vehicleName: String?, thinkerRide: Boolean): String {
    val r = end.reason
    return when {
        // ThinkerRide 的报错已经写明在仪表上做什么（按连接方式判断，不按措辞，免得截走亿连蓝牙的报错）
        thinkerRide -> (if (r.startsWith(RETRY_FAILED) && r.endsWith("）")) r.substring(RETRY_FAILED.length, r.length - 1) else r) + "。"
        // 亿连 Wi‑Fi 族的连接层报错已经写明该做什么
        "仪表热点" in r || "Wi‑Fi 直连" in r || "直连组" in r -> "$r。"
        "蓝牙已断开" in r || "连接异常" in r || "超时" in r ->
            (vehicleName?.let { "没连上「$it」的仪表。" } ?: "没连上仪表。") + "请确认仪表已打开、停在 WIFI连接 页面，然后重试。"
        "权限" in r -> "缺少蓝牙或附近设备权限：$r"
        "开启蓝牙" in r -> "请先打开手机蓝牙。"
        "热点" in r || "Wi-Fi Direct" in r -> "$r。如果开着个人热点，先关掉再试。"
        else -> "连接失败：$r"
    }
}
