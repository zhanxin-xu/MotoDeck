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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.motodeck.client.DaemonClient
import dev.motodeck.cluster.ClusterSession
import dev.motodeck.cluster.link.ClusterDevice
import dev.motodeck.cluster.link.ClusterLinks
import dev.motodeck.cluster.link.KoveBleLink
import dev.motodeck.cluster.vehicle.LinkSpec
import dev.motodeck.BuildConfig
import dev.motodeck.cluster.protocol.thinkerride.THINKER_REVISION
import dev.motodeck.cluster.protocol.thinkerride.ThinkerNetwork
import dev.motodeck.cluster.vehicle.VehicleProfile
import dev.motodeck.cluster.vehicle.Vehicles
import dev.motodeck.garage.ClusterConnect
import dev.motodeck.garage.Garage
import dev.motodeck.garage.SavedVehicle
import dev.motodeck.launch.AppLog
import dev.motodeck.launch.Pairing
import dev.motodeck.launch.WifiState
import dev.motodeck.session.ProjectionService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private sealed interface Step {
    data object Scanning : Step
    data class Connecting(val device: ClusterDevice) : Step
    data class Failed(val reason: String, val device: ClusterDevice) : Step
}

/**
 * 连接仪表（交互设计 7.3）：外框（顶部栏、成功 / 失败 / 取消、保存绑定）由 App 统一，
 * 中间内容按连接方式决定（亿连蓝牙配网扫蓝牙；仪表 Wi‑Fi 扫直连设备，支持热点的车型另有「用热点连接」；
 * ThinkerRide 用仪表热点，按配置决定是否扫描蓝牙）。
 * 已绑定时按记住的仪表直连不扫描；添加和重新绑定时扫描，附近只有一块按名称规则认出的仪表就直接连，不让用户选。
 */
@Composable
fun ConnectScreen(mode: ConnectMode, onBack: () -> Unit, onPair: () -> Unit, onConnected: () -> Unit) {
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
    val thinker = profile.link as? LinkSpec.ThinkerRide
    // 仪表不报尺寸时要用户选屏幕形状（界面只看车辆配置给没给可选形状）
    val shapes = profile.screenShapes
    val brand = if (mode is ConnectMode.Add) mode.catalogBrand else saved?.catalogBrand
    var shape by rememberSaveable(profile.id) { mutableStateOf(saved?.screenShape) }
    // 添加车辆时第一步先选形状；重新绑定时在连接方式页里改
    var pickingShape by rememberSaveable(profile.id) { mutableStateOf(shapes != null && mode is ConnectMode.Add) }
    var wifiOnly by rememberSaveable(profile.id, mode is ConnectMode.Bound) {
        mutableStateOf(if (mode is ConnectMode.Bound) thinker?.wifiOnly else null)
    }
    if (shapes != null && pickingShape && mode !is ConnectMode.Bound) {
        ScreenShapePicker(
            title = "选择屏幕形状",
            subtitle = when (mode) { is ConnectMode.Add -> brand?.let { "$it ${profile.model}" } ?: profile.title; else -> saved?.name ?: profile.title },
            options = shapes, selected = shape, brand = brand,
            footnote = "开始投屏后记住这次选择，以后可以在车辆设置里修改。",
            // 添加车辆时这是第一步，返回就回到选车型
            onBack = if (mode is ConnectMode.Add) onBack else ({ pickingShape = false }),
            onPick = { shape = it; pickingShape = false },
        )
        return
    }
    if (thinker != null && wifiOnly == null) {
        val back = if (shapes != null && mode is ConnectMode.Add) ({ pickingShape = true }) else onBack
        BackHandler(onBack = back)
        Column(
            Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            TopBar("选择连接方式", back)
            Text(profile.title, fontSize = 18.sp, fontWeight = FontWeight.Medium)
            Text("请先退出思骑等投屏 App。两种方式都通过仪表热点传输画面。", color = Moto.TextDim, fontSize = 14.sp)
            for (only in listOf(thinker.wifiOnly, !thinker.wifiOnly)) {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Moto.Card)
                        .clickable { wifiOnly = only }.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val badge = if (only != thinker.wifiOnly) "" else if (saved != null) " · 上次使用" else " · 推荐"
                    Text((if (only) "Wi‑Fi 连接" else "蓝牙辅助投屏") + badge + "  ›", color = Moto.Accent, fontSize = 17.sp)
                    Text(if (only) "若未连接仪表热点，将打开扫码。也可手动选择热点。" else "先选择仪表蓝牙。画面仍走 Wi‑Fi，可扫码指定热点。", fontSize = 14.sp)
                }
            }
            if (shapes != null) {
                ScreenShapeRow(shapes.selected(shape), note = "开始投屏后记住，可在车辆设置里修改") { pickingShape = true }
            }
        }
        return
    }
    // 从「我的车辆」添加或重新绑定可以绕过首页的「启动」。先建好后台服务再申请仪表权限、扫码或扫描。
    val chooseAgain: (() -> Unit)? = when {
        thinker != null && mode !is ConnectMode.Bound -> ({ wifiOnly = null })
        shapes != null && mode is ConnectMode.Add -> ({ pickingShape = true })
        else -> null
    }
    val previous = chooseAgain ?: onBack
    val daemon by DaemonClient.state.collectAsState()
    val launching by Starter.launching.collectAsState()
    val readiness = connectionReadiness(daemon?.let { DaemonClient.isCurrent(it) } == true, launching)
    if (readiness != ConnectionReadiness.READY) {
        ConnectionStartup(profile.title, readiness, onPair, previous)
        return
    }
    val selected = if (thinker != null) {
        thinkerConnectProfile(profile.id, saved, shape, thinker.copy(wifiOnly = wifiOnly == true, requestWifi = mode is ConnectMode.Bound && saved?.thinkerNetwork != null))
    } else profile.withScreenShape(shape)
    key(selected.id, selected.link) {
        ConnectFlow(
            mode, saved, selected, shape = shape.takeIf { shapes != null },
            onBack = previous, onConnected = onConnected, canChooseAgain = thinker != null && chooseAgain != null,
        )
    }
}

/** 思骑的连接方式和屏幕形状可以在连接页改，所以从车型重新建配置；这台车已有的激活记录和显示设置要带上。 */
internal fun thinkerConnectProfile(modelId: String, saved: SavedVehicle?, shape: Int?, link: LinkSpec.ThinkerRide): VehicleProfile {
    val base = checkNotNull(Vehicles.byId(modelId)).withScreenShape(shape).withKnownActivated(saved?.knownActivated == true).copy(link = link)
    return saved?.withDisplaySettings(base) ?: base
}

internal enum class ConnectionReadiness { NEEDS_START, STARTING, READY }

internal fun connectionReadiness(current: Boolean, launching: Boolean) = when {
    launching -> ConnectionReadiness.STARTING
    current -> ConnectionReadiness.READY
    else -> ConnectionReadiness.NEEDS_START
}

@Composable
private fun ConnectionStartup(title: String, readiness: ConnectionReadiness, onPair: () -> Unit, onBack: () -> Unit) {
    val ctx = LocalContext.current
    // 启动时才发现配对失效的，也会更新到这里
    val pairedState by Pairing.paired.collectAsState()
    val paired = pairedState ?: Pairing.isPaired(ctx)
    val error by Starter.lastError.collectAsState()
    val wifi = rememberWifiConnected()
    BackHandler(onBack = onBack)
    Column(
        Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        TopBar("准备投屏", onBack)
        Text(title, fontSize = 18.sp, fontWeight = FontWeight.Medium)
        if (readiness == ConnectionReadiness.STARTING) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("正在启动后台服务，启动后将继续连接。", fontSize = 15.sp)
        } else if (!paired) {
            // 没配对时启动一定失败，和 Wi‑Fi 无关：只给配对入口
            Text("手机还没有和 MotoDeck 配对，或系统已经让之前的配对失效。配对一次后就能启动后台服务。", fontSize = 15.sp)
            Button(onClick = onPair, Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp)) { Text("去配对") }
        } else {
            Text(
                if (wifi) "后台服务还没有启动，启动后再连接仪表。" else "后台服务还没有启动。启动需要连着 Wi‑Fi，可以连家里的 Wi‑Fi 或朋友的热点。",
                fontSize = 15.sp,
            )
            error?.let { Text(it, fontSize = 14.sp, color = Moto.Red) }
            if (!wifi) WifiSettingsLink()
            Button(onClick = { Starter.launch(ctx) }, Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp)) {
                Text(if (error == null) "启动后台服务" else "重试启动")
            }
        }
    }
}

@Composable
private fun ConnectFlow(
    mode: ConnectMode, saved: SavedVehicle?, profile: VehicleProfile,
    /** 用户选的屏幕形状（不需要选的车型为 null），连接成功时记进车辆。 */
    shape: Int?,
    onBack: () -> Unit, onConnected: () -> Unit, canChooseAgain: Boolean,
) {
    val ctx = LocalContext.current
    val spec = profile.link
    val wifi = spec as? LinkSpec.ClusterWifi
    val thinkerRide = spec is LinkSpec.ThinkerRide
    val koveBle = spec is LinkSpec.KoveBle
    // 乐骑：只列蓝牙名认得的仪表，由用户自己选（乐骑机车也这样），换了仪表就改绑
    val leqiBle = spec is LinkSpec.LeqiBle
    val easyConn = spec as? LinkSpec.EasyConnBle
    // 亿连骑行：先扫码，用户说仪表没有二维码才扫蓝牙
    var scanQr by remember { mutableStateOf(easyConn?.qrFirst == true) }
    // 二维码写明了仪表的蓝牙地址：扫到它就连
    var wantedBle by remember { mutableStateOf<String?>(null) }
    // 没有可靠名称规则的车型只能列出附近全部设备，由用户自己选
    val mustShowAll = wifi != null && wifi.namePattern == null
    var showAll by remember { mutableStateOf(mustShowAll) }
    val scanner = remember(spec) { ClusterLinks.scanner(ctx.applicationContext, spec) }
    val scan = scanner?.state?.collectAsState()?.value
    var granted by remember { mutableStateOf(ClusterLinks.hasPermissions(ctx, spec)) }
    var step by remember { mutableStateOf<Step>(Step.Scanning) }
    var scanned by remember { mutableStateOf<ThinkerNetwork?>(null) }
    val streamed = remember { MutableStateFlow(false) }
    val succeeded by streamed.collectAsState()
    val cluster by ProjectionService.cluster.collectAsState()
    val clusterState = cluster?.state?.collectAsState()?.value
    val lastEnd by ProjectionService.lastEnd.collectAsState()
    // 进页面前留下的结束记录不算这次的失败
    val staleEnd = remember { ProjectionService.lastEnd.value }

    val bluetoothOff = ClusterLinks.usesBluetooth(spec) && rememberBluetoothOff()

    val scope = rememberCoroutineScope()
    // 手机 Wi‑Fi 没开：先弹窗，打开后接着连这块仪表
    var waitingWifi by remember { mutableStateOf<ClusterDevice?>(null) }
    fun connect(device: ClusterDevice) {
        if (step is Step.Connecting) return
        scanner?.stop()
        if (ClusterLinks.needsWifiOn(spec) && !WifiState.isEnabled(ctx)) {
            waitingWifi = device
            return
        }
        if (spec is LinkSpec.ThinkerRide) {
            val modeLabel = if (spec.wifiOnly) "Wi‑Fi" else "蓝牙辅助"
            AppLog.i("ThinkerRide：开始连接 $THINKER_REVISION · $modeLabel · 尺寸 ${shape ?: "自动"}")
        }
        val attempt = Step.Connecting(device)
        step = attempt
        streamed.value = false
        // 虚拟屏或默认应用启动失败时还没有 ClusterSession，不能只等 lastEnd。
        scope.launch {
            val error = withContext(Dispatchers.IO) {
                try {
                    // 「添加」时这块仪表可能已经属于另一台车，连上后会切到那台车，这次就按它的显示设置投
                    val owner = if (mode is ConnectMode.Add) Garage.byDevice(device.address) else null
                    ClusterConnect.attach(ctx, owner?.withDisplaySettings(profile) ?: profile, device) { streamed.value = true }
                    null
                } catch (e: Exception) {
                    if (thinkerRide) AppLog.i("ThinkerRide：准备投屏失败（${e.javaClass.simpleName}）")
                    AppLog.e("准备投屏失败", e)
                    e
                }
            }
            if (error != null && step === attempt && !streamed.value) {
                step = Step.Failed("准备投屏失败：${error.message ?: error.javaClass.simpleName}。请检查后台服务和默认应用后重试。", device)
            }
        }
    }

    fun withNetwork(device: ClusterDevice, network: ThinkerNetwork): ClusterDevice {
        val id = if (device.isHotspot && network.binding != null) "hotspot:${profile.id}:${network.binding}" else device.address
        return device.copy(address = id, thinkerNetwork = network)
    }

    fun begin() {
        val binding = saved?.device
        if (mode is ConnectMode.Bound && binding != null && (!koveBle || KoveBleLink.isBleBinding(binding))) {
            connect(binding)
        } else {
            step = Step.Scanning
            if (!scanQr) scanner?.start(showAll)
        }
    }

    fun useBluetooth(address: String?) {
        scanQr = false
        wantedBle = address
        showAll = address != null
        step = Step.Scanning
        scanner?.start(showAll)
    }

    fun useQr() {
        scanner?.stop()
        scanQr = true
        wantedBle = null
        step = Step.Scanning
    }

    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = ClusterLinks.hasPermissions(ctx, spec)
        if (granted) begin()
    }
    LaunchedEffect(Unit) { if (granted) begin() else ask.launch(ClusterLinks.permissions(spec)) }
    DisposableEffect(Unit) { onDispose { scanner?.stop() } }

    // 附近只有一块符合的仪表时直接连（体验约定 2）；拿不准是不是仪表的设备只列出来
    LaunchedEffect(scan?.scanning, scan?.devices?.size) {
        if (scan == null || step != Step.Scanning || scanQr) return@LaunchedEffect
        val wanted = wantedBle
        if (wanted != null) {
            scan.devices.firstOrNull { it.address.equals(wanted, ignoreCase = true) }?.let(::connect)
            return@LaunchedEffect
        }
        val sure = scan.devices.filter { it.address !in scan.unsure }
        if (!showAll && !koveBle && !leqiBle && !thinkerRide && wifi?.autoConnect != false && !scan.scanning && sure.size == 1) connect(sure.first())
    }
    // 成功：添加车辆时这时才保存；重新绑定时替换；回主界面
    LaunchedEffect(succeeded) {
        if (!succeeded) return@LaunchedEffect
        val device = (step as? Step.Connecting)?.device ?: return@LaunchedEffect
        val activated = ProjectionService.cluster.value?.thinkerActivated == true
        when (mode) {
            is ConnectMode.Add -> {
                val (v, existed) = Garage.addOrSwitch(mode.modelId, device, shape, mode.catalogBrand)
                if (activated) Garage.markActivated(v.id)
                Garage.forgetPick()
                if (existed) Toast.makeText(ctx, "这块仪表已经是「${v.name}」", Toast.LENGTH_LONG).show()
            }
            is ConnectMode.Rebind -> Garage.rebind(mode.vehicleId, device, shape)
            is ConnectMode.Bound -> if ((koveBle || leqiBle || thinkerRide || easyConn != null) && saved?.device != device) {
                Garage.rebind(mode.vehicleId, device, shape)
            } else {
                Garage.touch(mode.vehicleId)
            }
        }
        if (activated) when (mode) {
            is ConnectMode.Rebind -> Garage.markActivated(mode.vehicleId)
            is ConnectMode.Bound -> Garage.markActivated(mode.vehicleId)
            is ConnectMode.Add -> {}
        }
        onConnected()
    }
    // 失败：会话在出画面前就结束了
    LaunchedEffect(lastEnd) {
        val e = lastEnd ?: return@LaunchedEffect
        if (e === staleEnd) return@LaunchedEffect
        val s = step
        if (s is Step.Connecting && !e.end.everStreamed) {
            if (thinkerRide) AppLog.i("ThinkerRide：连接失败（${if (e.end.linkLost) "网络或蓝牙断开" else "未开始推流"}）")
            step = Step.Failed(clusterFailureText(e.end, saved?.name, thinkerRide, spec.prepareHint), s.device)
        }
    }

    val cancel: () -> Unit = {
        if (!streamed.value) {
            if (step is Step.Connecting) work { ProjectionService.detachCluster() }
            onBack()
        }
    }
    BackHandler(onBack = cancel)

    waitingWifi?.let { device ->
        WifiOffPrompt(
            onCancel = { waitingWifi = null; step = Step.Failed("${ClusterLinks.WIFI_OFF}。", device) },
            onReady = { waitingWifi = null; connect(device) },
        )
    }
    Column(
        Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TopBar(
            when (mode) { is ConnectMode.Add -> "添加车辆 · ${profile.title}"; is ConnectMode.Rebind -> "重新绑定 · ${saved?.name}"; is ConnectMode.Bound -> saved?.name ?: profile.title },
            onBack = cancel, subtitle = if (mode is ConnectMode.Add) "第一次连接" else null,
        )
        if (thinkerRide && BuildConfig.DEBUG) {
            Text("$THINKER_REVISION · 按思骑 3.7.1 核对的测试版", fontSize = 13.sp, color = Moto.TextDim)
        }
        if (canChooseAgain && step !is Step.Connecting) Link("‹ 切换连接方式", onClick = cancel)
        // 第一次连接把提示讲全，以后缩成一行（体验约定 4）
        Text(
            if (thinkerRide || mode is ConnectMode.Bound) "${spec.prepareHint}。" else "${spec.prepareHint}，并先退出其他投屏 App（如亿连骑行、CarWithin）。",
            fontSize = if (mode is ConnectMode.Bound) 14.sp else 16.sp, color = Moto.Text,
        )
        if (!granted) {
            Text(
                when {
                    wifi != null -> "需要「附近设备」权限来找仪表、建立 Wi‑Fi 直连。"
                    spec is LinkSpec.ThinkerRide && spec.wifiOnly -> "需要「附近设备」权限来连接已保存的仪表热点。"
                    thinkerRide -> "需要「附近设备」权限来找仪表蓝牙并配对。"
                    else -> "需要「附近设备」权限来找仪表的蓝牙、建立直连网络。"
                },
                fontSize = 13.sp, color = Moto.TextDim,
            )
            Button(onClick = { ask.launch(ClusterLinks.permissions(spec)) }) { Text("授权") }
            return@Column
        }
        when (val s = step) {
            Step.Scanning -> if (scanQr) {
                EasyConnQrOption(
                    modelId = profile.id, openAtOnce = mode !is ConnectMode.Bound,
                    onDevice = ::connect, onBluetooth = ::useBluetooth,
                )
                Link("仪表没有二维码？用蓝牙连接 ›") { useBluetooth(null) }
            } else if (scanner == null || scan == null) {
                Text("思骑出行 · Wi‑Fi 连接", fontSize = 16.sp, fontWeight = FontWeight.Medium)
                Text("请确认手机连的是自己仪表的热点，提示无法上网时选择保持连接。", fontSize = 14.sp, color = Moto.TextDim)
                ThinkerQrOption(scanIfOffline = mode !is ConnectMode.Bound) {
                    connect(withNetwork(ClusterDevice.hotspot(profile.id), it))
                }
                WifiSettingsLink()
                Button(
                    onClick = { connect(ClusterDevice.hotspot(profile.id)) },
                    modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp),
                ) { Text("已连接仪表热点，开始投屏") }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (scan.scanning) scan.status else "", Modifier.weight(1f), fontSize = 13.sp, color = Moto.TextDim)
                    Link("重新扫描", Modifier.padding(start = 12.dp), enabled = !scan.scanning) { scanner.start(showAll) }
                }
                if (easyConn?.qrFirst == true) Link("改用扫码连接 ›") { useQr() }
                if ((wifi != null && !mustShowAll) || koveBle || easyConn != null) {
                    Link(if (showAll) "只显示认得的仪表" else "找不到？显示附近全部设备") { showAll = !showAll; wantedBle = null; scanner.start(showAll) }
                }
                if (scan.scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (scan.devices.size > 1) Text("附近有 ${scan.devices.size} 块仪表，选你的那一块：", fontSize = 14.sp)
                for (device in scan.devices) {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Moto.Card)
                            .clickable { connect(scanned?.let { withNetwork(device, it) } ?: device) }.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(device.name, Modifier.weight(1f), fontSize = 16.sp)
                        Garage.byDevice(device.address)?.let { Text("「${it.name}」  ", fontSize = 12.sp, color = Moto.TextDim) }
                        Text("连接 ›", color = Moto.Accent)
                    }
                }
                if (!scan.scanning && scan.devices.isEmpty() && bluetoothOff) {
                    Text("手机蓝牙没有打开，找不到仪表。", fontSize = 14.sp, color = Moto.Yellow)
                    BluetoothOnLink { scanner.start(showAll) }
                } else if (!scan.scanning && scan.devices.isEmpty()) Text(
                    when {
                        wifi != null -> "没找到仪表。请确认已${spec.prepareHint}、手机 Wi‑Fi 已打开，然后重新扫描。"
                        easyConn?.qrFirst == true -> "没找到仪表。请确认仪表停在投屏页面、手机蓝牙已打开，然后重新扫描；仪表显示二维码时请改用扫码连接。"
                        thinkerRide -> "没找到仪表蓝牙。请确认仪表停在手机互联页面、手机蓝牙已打开，然后重新扫描。"
                        else -> "没找到仪表。请确认已${spec.prepareHint}，然后重新扫描。"
                    },
                    fontSize = 14.sp, color = Moto.Yellow,
                )
                if (thinkerRide) {
                    ThinkerQrOption { scanned = it }
                    if (scanned != null) {
                        Text("已指定热点，请选择仪表蓝牙。")
                        Link("改用当前 Wi‑Fi") { scanned = null }
                    }
                    WifiSettingsLink()
                }
                wifi?.hotspot?.let { hotspot -> HotspotOption(hotspot) { connect(ClusterDevice.hotspot(profile.id)) } }
            }
            is Step.Connecting -> {
                Text("仪表：${s.device.name}", fontSize = 14.sp, color = Moto.TextDim)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(clusterState ?: "正在准备虚拟屏和默认应用…", fontSize = 15.sp)
                cluster?.let { ThinkerActivationPrompt(it) }
                if (thinkerRide && s.device.thinkerNetwork == null) WifiSettingsLink()
            }
            is Step.Failed -> {
                Text(s.reason, fontSize = 15.sp, color = Moto.Red)
                if (s.device.isHotspot || thinkerRide) WifiSettingsLink()
                if (bluetoothOff && "蓝牙" in s.reason) BluetoothOnLink()
                if (easyConn?.qrFirst == true) {
                    Link("重新扫码连接 ›") { useQr() }
                    if (s.device.easyConn != null) Link("改用蓝牙连接 ›") { useBluetooth(null) }
                }
                if (thinkerRide) {
                    ThinkerQrOption { connect(withNetwork(s.device, it)) }
                    if (s.device.thinkerNetwork != null) {
                        Link("仅用当前 Wi‑Fi 连接") { connect(s.device.copy(thinkerNetwork = null)) }
                    }
                }
                Button(onClick = { if (scanner == null || s.device.easyConn != null) connect(s.device) else begin() }, Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp)) { Text("重试") }
            }
        }
        if (step is Step.Connecting || step is Step.Failed) CopyDebugLog()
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
internal fun WifiSettingsLink() {
    val ctx = LocalContext.current
    Link("打开 Wi‑Fi 设置") { ctx.startActivity(Intent(Settings.Panel.ACTION_WIFI).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/** [ClusterSession] 重试用尽时给原因加的前缀，提示里去掉它。 */
private const val RETRY_FAILED = "画面推送恢复失败（"

/**
 * 失败原因说成「在仪表上做什么」（体验约定 3）；技术细节在日志里。供连接页和主界面原地直连共用。
 * 原因里已经写明该做什么（带「请」）的原样显示；没写的按这台车的 [prepareHint] 提示，各家仪表的页面名字不一样。
 */
internal fun clusterFailureText(end: ClusterSession.End, vehicleName: String?, thinkerRide: Boolean, prepareHint: String): String {
    val r = end.reason.let { if (it.startsWith(RETRY_FAILED) && it.endsWith("）")) it.substring(RETRY_FAILED.length, it.length - 1) else it }
    return when {
        r == ClusterLinks.WIFI_OFF -> "$r。"
        // 思骑连接层自行处理通道重接，显示具体原因。
        thinkerRide -> "$r。"
        "权限" in r -> "缺少蓝牙或附近设备权限：$r"
        "开启蓝牙" in r || "开启手机蓝牙" in r -> "请先打开手机蓝牙。"
        "请" in r -> "$r。"
        // 亿连骑行的连接层报错已经写明该做什么
        "扫码" in r || "二维码" in r -> "$r。"
        // 亿连 Wi‑Fi 族的连接层报错已经写明该做什么
        "仪表热点" in r || "Wi‑Fi 直连" in r || "直连组" in r -> "$r。"
        "蓝牙已断开" in r || "连接异常" in r || "超时" in r ->
            (vehicleName?.let { "没连上「$it」的仪表。" } ?: "没连上仪表。") + "请确认仪表已打开，按这一步准备好再重试：$prepareHint。"
        "热点" in r || "Wi-Fi Direct" in r -> "$r。如果开着个人热点，先关掉再试。"
        else -> "连接失败：$r"
    }
}
