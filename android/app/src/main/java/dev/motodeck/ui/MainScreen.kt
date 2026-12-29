// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.res.painterResource
import android.view.MotionEvent
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.input.pointer.RequestDisallowInterceptTouchEvent
import androidx.compose.foundation.Canvas
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.motodeck.auto.AutoLaunch
import dev.motodeck.client.DaemonClient
import dev.motodeck.cluster.ClusterSession
import dev.motodeck.cluster.link.ClusterLinks
import dev.motodeck.cluster.vehicle.LinkSpec
import dev.motodeck.cluster.vehicle.ScreenInsets
import dev.motodeck.garage.ClusterConnect
import dev.motodeck.garage.Garage
import dev.motodeck.garage.SavedVehicle
import dev.motodeck.check.RunChecks
import dev.motodeck.dock.LandscapeMode
import dev.motodeck.dock.QuickApps
import dev.motodeck.launch.AppLog
import dev.motodeck.launch.Launcher
import dev.motodeck.launch.Pairing
import dev.motodeck.launch.WifiState
import dev.motodeck.session.DisplaySession
import dev.motodeck.session.ProjectionService
import dev.motodeck.session.ProxyInput
import dev.motodeck.session.ScreenApp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 「启动」后台服务的进度，主界面和别的入口共用。 */
object Starter {
    private val _launching = MutableStateFlow(false)
    val launching = _launching.asStateFlow()
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError = _lastError.asStateFlow()

    fun launch(ctx: Context) {
        if (_launching.value) return
        _launching.value = true
        _lastError.value = null
        Thread({
            try {
                val r = Launcher.launch(ctx.applicationContext, interactive = true)
                if (r is Launcher.Result.Failed) _lastError.value = r.message
            } catch (t: Throwable) {
                AppLog.e("启动失败", t)
                _lastError.value = t.message ?: t.javaClass.simpleName
            } finally {
                _launching.value = false
            }
        }, "launch").start()
    }
}

/** 应用图标缓存。 */
object AppIcons {
    private val cache = HashMap<String, ImageBitmap?>()
    fun get(ctx: Context, pkg: String): ImageBitmap? = synchronized(cache) {
        cache.getOrPut(pkg) {
            runCatching { ctx.packageManager.getApplicationIcon(pkg).toBitmap(144, 144).asImageBitmap() }.getOrNull()
        }
    }
}

/** 在虚拟屏上打开快捷应用：按「横屏铺满」设置决定是否开兼容开关。在后台线程调用。 */
fun openQuickApp(ctx: Context, pkg: String) {
    val component = QuickApps.launchComponent(ctx, pkg) ?: return AppLog.i("找不到 $pkg 的启动入口")
    val spec = ProjectionService.current.value?.spec ?: ProjectionService.defaultSpec(ctx)
    ProjectionService.openApp(ctx, component, QuickApps.wantsCompat(pkg, spec))
}

private enum class Ready { NotRunning, Starting, Ready, WifiOnly }

/** 主界面（交互设计第 5 节）：状态条 · 提示条 · 虚拟屏 · 车与仪表 · 快捷应用 · 主按钮。 */
@Composable
fun MainScreen(open: (Page) -> Unit) {
    val ctx = LocalContext.current
    val daemon by DaemonClient.state.collectAsState()
    val launching by Starter.launching.collectAsState()
    val launchError by Starter.lastError.collectAsState()
    val display by ProjectionService.current.collectAsState()
    val cluster by ProjectionService.cluster.collectAsState()
    val phase = cluster?.phase?.collectAsState()?.value
    val clusterState = cluster?.state?.collectAsState()?.value
    val lastEnd by ProjectionService.lastEnd.collectAsState()
    val vehicles by Garage.vehicles.collectAsState()
    val currentId by Garage.currentId.collectAsState()
    val current = vehicles.firstOrNull { it.id == currentId }
    var confirmClose by remember { mutableStateOf(false) }
    // 仪表已断开：投屏中断开（如熄火），虚拟屏还在，等用户「重新连接」（交互设计 5.2）
    val end = lastEnd
    val disconnected = cluster == null && end?.projecting == true
    // 主界面原地直连失败：还没出画面就结束了，留在主界面展示原因并给「重试连接 / 重新绑定」出口
    val connectFailed = cluster == null && end != null && !end.projecting && !end.end.everStreamed &&
        current != null && end.vehicle.id == current.modelId
    // 手机 Wi‑Fi 没开：先弹窗，打开后接着连
    var waitingWifi by remember { mutableStateOf(false) }
    fun connectOrAskWifi(spec: LinkSpec) {
        if (ClusterLinks.needsWifiOn(spec) && !WifiState.isEnabled(ctx)) waitingWifi = true
        else work { ClusterConnect.connectCurrent(ctx) }
    }
    if (waitingWifi) WifiOffPrompt(
        onCancel = { waitingWifi = false },
        onReady = { waitingWifi = false; work { ClusterConnect.connectCurrent(ctx) } },
    )
    val askClusterPerms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val v = Garage.current ?: return@rememberLauncherForActivityResult
        val profile = v.profile ?: return@rememberLauncherForActivityResult
        if (ClusterLinks.hasPermissions(ctx, profile.link)) {
            connectOrAskWifi(profile.link)
        } else {
            open(Page.Connect(ConnectMode.Bound(v.id)))
        }
    }
    fun connectCurrentInline() {
        val v = current ?: return
        val profile = v.profile ?: return
        if (ClusterLinks.hasPermissions(ctx, profile.link)) {
            connectOrAskWifi(profile.link)
        } else {
            askClusterPerms.launch(ClusterLinks.permissions(profile.link))
        }
    }
    // 开关和 Wi-Fi 不是可观察的：切回前台立刻重检，在前台时每 2 秒重读一次
    var tick by remember { mutableIntStateOf(0) }
    val rev by RunChecks.revision.collectAsState()
    LifecycleResumeEffect(Unit) {
        RunChecks.notifyChanged(refreshAsync = true)
        tick++
        onPauseOrDispose {}
    }
    LaunchedEffect(Unit) { while (true) { delay(2000); tick++ } }
    val usbOn = remember(tick, rev) { RunChecks.isUsbDebugOn(ctx) }
    val wifi = remember(tick, rev) { WifiState.isConnected(ctx) }

    val running = daemon?.let { DaemonClient.isCurrent(it) } == true
    // 运行检查：回到 App 或异步检查完成时立刻重检
    val checks = remember(tick, rev) { RunChecks.all(ctx) }
    val missing = checks.count { it.group == RunChecks.Group.REQUIRED && !it.ok }
    val autoOn = remember(tick, rev) { AutoLaunch.isEnabled(ctx) }
    val outdoorTip = RunChecks.outdoorBanner(checks, autoOn)
        ?.let { "开机自动启动前提未满足：${it.title}" }
    val ready = when {
        launching -> Ready.Starting
        !running -> Ready.NotRunning
        usbOn -> Ready.Ready
        else -> Ready.WifiOnly
    }

    Column(
        Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StatusBar(ready, onSettings = { open(Page.Settings) })
        // 提示条（交互设计 3.3）：必需项红色；开机自动启动前提未满足时黄色（在设置里关闭自动启动后不再提示）
        if (missing > 0) Banner("有 $missing 项设置需要处理", Moto.Red, "去处理") { open(Page.RunCheck) }
        else if (ready == Ready.WifiOnly) Banner("USB 调试是关的，离开 Wi‑Fi 后后台服务会停止", Moto.Yellow, "保持运行") {
            work { if (!Launcher.keepAlive(ctx)) AppLog.i("保持运行：没有打开 USB 调试") }
        }
        else if (outdoorTip != null) Banner(outdoorTip, Moto.Yellow, "去处理") { open(Page.RunCheck) }
        launchError?.let {
            if (running || launching) return@let
            if (remember(tick, rev, it) { Pairing.isPaired(ctx) }) Banner(it, Moto.Red) else Banner("还没有配对，或配对已失效", Moto.Red, "去配对") { open(Page.Pair) }
        }
        ScreenArea(display, current, running, onFullscreen = { open(Page.Fullscreen) }, onClose = {
            // 正在连仪表 / 投屏时先确认；没连仪表直接关
            if (cluster != null) confirmClose = true else work { ProjectionService.clearLastEnd(); ProjectionService.closeDisplay(ctx) }
        })
        VehicleRow(current?.name, phase, cluster?.streamingSince ?: 0L, disconnected, tick) {
            if (current == null) open(Page.SelectModel()) else open(Page.Garage)
        }
        if (phase == ClusterSession.Phase.CONNECTING || phase == ClusterSession.Phase.RECOVERING) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(clusterState ?: "正在连接仪表…", fontSize = 12.sp, color = Moto.TextDim)
                cluster?.let { ThinkerActivationPrompt(it) }
            }
        }
        Dock(display, onAdd = { open(Page.AddApps) })
        Spacer(Modifier.weight(1f))
        MainButton(
            ready = ready,
            wifi = wifi,
            phase = phase,
            disconnected = disconnected,
            connectFailed = connectFailed,
            lastEnd = lastEnd,
            vehicle = current,
            needsSetup = missing > 0,
            onConnectCurrent = { connectCurrentInline() },
            open = open,
        )
        Spacer(Modifier.height(8.dp))
    }
    if (confirmClose) AlertDialog(
        onDismissRequest = { confirmClose = false },
        title = { Text("关闭虚拟屏？") },
        text = { Text("会断开仪表，虚拟屏上的应用退出。") },
        confirmButton = { TextButton(onClick = {
            confirmClose = false
            work { ProjectionService.detachCluster(); ProjectionService.clearLastEnd(); ProjectionService.closeDisplay(ctx) }
        }) { Text("关闭") } },
        dismissButton = { TextButton(onClick = { confirmClose = false }) { Text("取消") } },
    )
}

@Composable
private fun StatusBar(ready: Ready, onSettings: () -> Unit) {
    val (color, word) = when (ready) {
        Ready.Ready -> Moto.Green to "已就绪"
        Ready.WifiOnly -> Moto.Yellow to "已运行"
        Ready.Starting -> Moto.Yellow to "启动中"
        Ready.NotRunning -> Moto.Gray to "未就绪"
    }
    // 与二级页 TopBar 同高；⚙ 贴右边缘（点击区域往左延伸）
    Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
        // 标志 + 名称：只用启动图标的前景层（双屏、箭头、橙线），不带深色底块，在深色界面上更干净。
        // 前景层画布 108dp，内容约占中间 256/432 宽；画布放大到 54dp，内容约 32×26dp，左边贴齐内容边缘
        Box(Modifier.size(32.dp, 26.dp), contentAlignment = Alignment.Center) {
            Image(painterResource(dev.motodeck.R.mipmap.ic_launcher_foreground), null, Modifier.requiredSize(54.dp))
        }
        Spacer(Modifier.width(10.dp))
        Text("MotoDeck", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Moto.Text)
        Spacer(Modifier.weight(1f))
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.size(6.dp))
        Text(word, fontSize = 14.sp, color = Moto.Text)
        Spacer(Modifier.size(12.dp))
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).clickable(onClick = onSettings), contentAlignment = Alignment.CenterEnd) {
            Text("⚙", fontSize = 20.sp, color = Moto.TextDim)
        }
    }
}

@Composable
private fun Banner(text: String, color: Color, action: String? = null, onAction: () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(color.copy(alpha = 0.12f))
            .padding(horizontal = 12.dp, vertical = if (action != null) 2.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("⚠", color = color, fontSize = 13.sp)
        Spacer(Modifier.size(8.dp))
        Text(text, Modifier.weight(1f), fontSize = 13.sp, color = Moto.Text)
        if (action != null) Link(action, Modifier.padding(start = 12.dp), color = color, fontSize = 13.sp, onClick = onAction)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ScreenArea(display: DisplaySession?, vehicle: SavedVehicle?, running: Boolean, onFullscreen: () -> Unit, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val spec = display?.specState?.collectAsState()?.value ?: ProjectionService.defaultSpec(ctx)
    // 预览是送给仪表的整幅画面，包括收边留出的黑边；比例看输出尺寸，不看虚拟屏尺寸
    val ratio = spec.outWidth.toFloat() / spec.outHeight.coerceAtLeast(1)
    // 正在调整的显示区域（四条线现在的位置）；null 表示不在调整
    var draft by remember(display, vehicle?.id) { mutableStateOf<ScreenInsets?>(null) }
    // 进来时的值，点「取消」变回它
    var original by remember(display, vehicle?.id) { mutableStateOf(ScreenInsets.NONE) }
    fun edit(value: ScreenInsets?) { draft = value; display?.showDraft(value) }
    // 松手就生效并保存，应用马上按新的区域排版
    fun apply(value: ScreenInsets) {
        if (vehicle == null) return
        Garage.update(vehicle.copy(insets = value))
        display?.applyInsets(value, vehicle.profile?.layoutDpi)
    }
    // 离开主界面（切页、退到后台、关虚拟屏、换车）等于退出调整，仪表上的橙线要撤掉；松手时已经保存，不用另外处理
    LifecycleStartEffect(display, vehicle?.id) { onStopOrDispose { if (draft != null) edit(null) } }
    BackHandler(enabled = draft != null) { edit(null) }
    val screenApp by ProjectionService.screenApp.collectAsState()
    val shape = RoundedCornerShape(14.dp)
    // 横屏按满宽等比；竖屏仪表限高 340dp 并居中按原比例显示，避免把下方按钮顶出屏幕，也绝不横向拉伸
    val boxModifier = if (ratio >= 1f) {
        Modifier.fillMaxWidth().aspectRatio(ratio)
    } else {
        Modifier.height(340.dp).aspectRatio(ratio, matchHeightConstraintsFirst = true)
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            boxModifier.clip(shape)
                .background(Color.Black).border(1.dp, Color(0xFF2C3139), shape),
        ) {
            if (display != null) {
                VdPreview(display, Modifier.fillMaxSize())
            }
            val (message, action) = when {
                !running -> "后台服务没有运行" to null
                screenApp is ScreenApp.MovedToPhone -> "${ProjectionService.label(ctx, (screenApp as ScreenApp.MovedToPhone).component)}已切到手机上" to "放回仪表"
                screenApp is ScreenApp.Exited -> "${ProjectionService.label(ctx, (screenApp as ScreenApp.Exited).component)}已退出" to "重新打开"
                display == null || screenApp is ScreenApp.None -> "点下面的应用开始" to null
                else -> null to null
            }
            if (message != null && draft == null) {
                Column(
                    Modifier.fillMaxSize().background(Color(0xCC0E1013)),
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(message, color = Moto.Text, fontSize = 15.sp)
                    if (action != null) {
                        Spacer(Modifier.height(10.dp))
                        Button(onClick = { work { ProjectionService.reopen(ctx) } }) { Text(action) }
                    }
                }
            }
            draft?.let { ScreenAreaEditor(it, onChange = ::edit, onRelease = ::apply, Modifier.fillMaxSize()) }
        }
    }
    // 返回 / 显示区域 / 全屏 / 关闭放在画面外面：不挡虚拟屏上的应用，不用全屏也能点
    if (display != null && vehicle != null && draft != null) {
        // 调整时只留这两个：「返回」是发给虚拟屏上应用的，这时误点会退出导航
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ToolButton(OverlayIcon.CLOSE, "取消", onClick = { if (vehicle.insets != original) apply(original); edit(null) })
            ToolButton(OverlayIcon.CHECK, "确定", primary = true, onClick = { edit(null) })
        }
    } else if (display != null) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ToolButton(OverlayIcon.BACK, "返回", onClick = { display.back() })
            // 显示区域存在车辆里，还没有车时没地方存
            if (vehicle != null) ToolButton(OverlayIcon.AREA, "显示区域", onClick = { original = vehicle.insets; edit(vehicle.insets) })
            Spacer(Modifier.weight(1f))
            ToolButton(OverlayIcon.EXPAND, "全屏", onClick = onFullscreen)
            ToolButton(OverlayIcon.CLOSE, "关闭", onClick = onClose)
        }
    }
}

/** 虚拟屏实时画面，按帧原比例居中缩放（绝不拉伸），点击、拖动按实际画面区域透传。App 不在前台时停止预览（交互设计 5.4）。 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun VdPreview(s: DisplaySession, modifier: Modifier) {
    val frame by s.preview.collectAsState()
    val spec by s.specState.collectAsState()
    var size by remember { mutableStateOf(IntSize.Zero) }
    LifecycleStartEffect(s) {
        s.previewEnabled = true
        // 预览在屏上时才监听投屏应用的输入框（代理输入，白皮书 6.3）
        ProxyInput.acquire()
        onStopOrDispose {
            s.previewEnabled = false
            ProxyInput.release()
        }
    }
    // 按下时不让外层（主界面的上下滚动）接管手势，否则在预览上拖动会被当成滚动页面、拖不动地图
    val disallow = remember { RequestDisallowInterceptTouchEvent() }
    Canvas(
        modifier.onSizeChanged { size = it }
            .pointerInteropFilter(disallow) { ev ->
                val f = frame
                val (offX, offY, drawW, drawH) = fitFrameRect(f?.width ?: spec.outWidth, f?.height ?: spec.outHeight, size.width, size.height)
                // 虚拟屏只占收边之后的那块。按下时在黑边上，这一次触摸就整个不传；按在画面里再拖出去的继续传，应用才收得到抬起
                val area = spec.insets.area(drawW, drawH)
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    if (!area.contains(ev.x - offX, ev.y - offY)) return@pointerInteropFilter false
                    disallow(true)
                }
                s.injectFromPreview(ev, area.width, area.height, (offX + area.left).toFloat(), (offY + area.top).toFloat()); true
            },
    ) {
        // 只在绘制阶段读帧：新帧只触发重画，不重组
        val f = frame ?: return@Canvas
        val (offX, offY, drawW, drawH) = fitFrameRect(f.width, f.height, this.size.width.toInt(), this.size.height.toInt())
        drawImage(
            f.bitmap.asImageBitmap(),
            srcOffset = IntOffset.Zero,
            srcSize = IntSize(f.width, f.height),
            dstOffset = IntOffset(offX, offY),
            dstSize = IntSize(drawW, drawH),
            filterQuality = FilterQuality.Low,
        )
    }
}

internal data class FitRect(val left: Int, val top: Int, val width: Int, val height: Int)

internal fun fitFrameRect(srcW: Int, srcH: Int, dstW: Int, dstH: Int): FitRect {
    if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return FitRect(0, 0, dstW, dstH)
    val scale = minOf(dstW.toFloat() / srcW, dstH.toFloat() / srcH)
    val w = (srcW * scale).toInt().coerceAtLeast(1)
    val h = (srcH * scale).toInt().coerceAtLeast(1)
    return FitRect((dstW - w) / 2, (dstH - h) / 2, w, h)
}

/** 车与仪表状态（交互设计 5.1）：点一下进我的车辆；没有车时进添加车辆。 */
@Composable
private fun VehicleRow(name: String?, phase: ClusterSession.Phase?, since: Long, disconnected: Boolean, tick: Int, onClick: () -> Unit) {
    val (status, color) = when {
        name == null -> "添加" to Moto.Accent
        phase == ClusterSession.Phase.CONNECTING -> "连接中" to Moto.TextDim
        phase == ClusterSession.Phase.RECOVERING -> "重新握手中" to Moto.Yellow
        phase == ClusterSession.Phase.STREAMING -> {
            @Suppress("UNUSED_EXPRESSION") tick
            val s = (android.os.SystemClock.elapsedRealtime() - since) / 1000
            "已连接 %d:%02d".format(s / 60, s % 60) to Moto.Green
        }
        disconnected -> "仪表已断开" to Moto.Yellow
        else -> "未连接" to Moto.TextDim
    }
    Row(Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(name ?: "还没有车", fontSize = 15.sp, color = Moto.Text, fontWeight = FontWeight.Medium)
        Text(" · $status", fontSize = 14.sp, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("  ›", fontSize = 14.sp, color = Moto.TextDim)
    }
}

@Composable
private fun Dock(display: DisplaySession?, onAdd: () -> Unit) {
    val ctx = LocalContext.current
    val apps by QuickApps.apps.collectAsState()
    val app by ProjectionService.app.collectAsState()
    val screenApp by ProjectionService.screenApp.collectAsState()
    val currentPkg = (screenApp as? ScreenApp.Showing)?.component?.substringBefore('/') ?: app?.substringBefore('/')
    var editing by remember { mutableStateOf(false) }
    var pendingMove by remember { mutableStateOf<String?>(null) }
    var pendingOff by remember { mutableStateOf<String?>(null) }
    val spec = display?.specState?.collectAsState()?.value ?: ProjectionService.defaultSpec(ctx)

    fun tap(pkg: String) = work {
        // 应用正在手机前台时，打开会把它整个移过来（交互设计 5.6）
        val onPhone = DaemonClient.get()?.getTopActivity(0)?.substringBefore('/') == pkg
        if (onPhone && !QuickApps.skipMovePrompt(ctx)) pendingMove = pkg else openQuickApp(ctx, pkg)
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("快捷应用", fontSize = 15.sp, color = Moto.Text, fontWeight = FontWeight.Medium)
        Spacer(Modifier.weight(1f))
        if (apps.isNotEmpty()) Link(if (editing) "完成" else "编辑") { editing = !editing }
    }
    val cells: List<String?> = apps.map { it.pkg } + if (apps.size < QuickApps.MAX && !editing) listOf(null) else emptyList()
    // 每排 4 格、格宽 = 图标宽，两端贴齐内容边缘、中间平分；不满 4 个的排用空格占位，位置与上一排对齐
    for (row in cells.chunked(4)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            for (slot in 0 until 4) {
                if (slot >= row.size) { Spacer(Modifier.width(DOCK_CELL)); continue }
                val pkg = row[slot]
                Box(Modifier.width(DOCK_CELL)) {
                    if (pkg == null) AddCell(onAdd)
                    else DockCell(
                        pkg = pkg, index = apps.indexOfFirst { it.pkg == pkg }, count = apps.size,
                        current = pkg == currentPkg && display != null, editing = editing,
                        landscapeAvailable = QuickApps.landscapeAvailable(spec),
                        onTap = { tap(pkg) },
                        onMode = { mode ->
                            val old = QuickApps.modeOf(pkg)
                            val closes = mode == LandscapeMode.OFF ||
                                (mode == LandscapeMode.AUTO && old == LandscapeMode.ALWAYS && !QuickApps.compatEffective(spec))
                            if (closes && old != LandscapeMode.OFF) pendingOff = pkg + "|" + mode.name else QuickApps.setMode(ctx, pkg, mode)
                        },
                    )
                }
            }
        }
    }
    if (apps.isEmpty()) Text("还没有快捷应用，点「＋」添加", fontSize = 13.sp, color = Moto.TextDim)

    pendingMove?.let { pkg ->
        var skip by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { pendingMove = null },
            title = { Text("${ProjectionService.label(ctx, pkg)}正在手机上用") },
            text = {
                Column {
                    Text("会从手机上移到虚拟屏，手机回到桌面。")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = skip, onCheckedChange = { skip = it })
                        Text("不再提示", fontSize = 14.sp)
                    }
                }
            },
            confirmButton = { TextButton(onClick = {
                if (skip) QuickApps.setSkipMovePrompt(ctx, true)
                pendingMove = null
                work { openQuickApp(ctx, pkg) }
            }) { Text("移过来") } },
            dismissButton = { TextButton(onClick = { pendingMove = null }) { Text("取消") } },
        )
    }
    pendingOff?.let { v ->
        val pkg = v.substringBefore('|')
        val mode = LandscapeMode.valueOf(v.substringAfter('|'))
        AlertDialog(
            onDismissRequest = { pendingOff = null },
            title = { Text("关闭横屏铺满") },
            text = { Text("会结束「${ProjectionService.label(ctx, pkg)}」一次，下次打开时恢复竖屏布局。") },
            confirmButton = { TextButton(onClick = {
                pendingOff = null
                QuickApps.setMode(ctx, pkg, mode)
                work { DaemonClient.require().setLandscapeCompat(pkg, false) }
            }) { Text("关闭") } },
            dismissButton = { TextButton(onClick = { pendingOff = null }) { Text("取消") } },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DockCell(
    pkg: String, index: Int, count: Int, current: Boolean, editing: Boolean, landscapeAvailable: Boolean,
    onTap: () -> Unit, onMode: (LandscapeMode) -> Unit,
) {
    val ctx = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val icon = remember(pkg) { AppIcons.get(ctx, pkg) }
    val mode = QuickApps.modeOf(pkg)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box {
            // 直接显示应用自带的图标（它本身已有形状），不再套底色卡片和内边距；
            // 64dp 格子里图标 56dp，正在虚拟屏上的应用在外圈画橙色描边
            val ring = RoundedCornerShape(20.dp)
            Box(
                Modifier.size(DOCK_CELL).clip(ring)
                    .border(2.dp, if (current) Moto.Accent else Color.Transparent, ring)
                    .combinedClickable(onClick = { if (!editing) onTap() }, onLongClick = { if (!editing) menu = true }),
                contentAlignment = Alignment.Center,
            ) { icon?.let { Image(it, null, Modifier.size(DOCK_ICON)) } ?: Box(Modifier.size(DOCK_ICON).clip(RoundedCornerShape(16.dp)).background(Moto.Card)) }
            if (editing) Text("×", Modifier.align(Alignment.TopEnd).clip(CircleShape).background(Moto.Red)
                .clickable { QuickApps.remove(ctx, pkg) }.padding(horizontal = 7.dp), color = Color.White, fontSize = 14.sp)
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (index > 0) {
                    DropdownMenuItem(text = { Text("设为默认") }, onClick = { menu = false; QuickApps.setDefault(ctx, pkg) })
                    HorizontalDivider()
                }
                Text("横屏铺满", Modifier.padding(horizontal = 12.dp, vertical = 6.dp), fontSize = 12.sp, color = Moto.TextDim)
                for (m in LandscapeMode.entries) {
                    DropdownMenuItem(
                        text = { Text((if (m == mode) "✓ " else "    ") + m.label) },
                        enabled = landscapeAvailable || m == LandscapeMode.OFF || m == mode,
                        onClick = { menu = false; if (m != mode) onMode(m) },
                    )
                }
                if (!landscapeAvailable) Text("当前仪表是竖屏，不需要横屏铺满", Modifier.padding(horizontal = 12.dp), fontSize = 11.sp, color = Moto.TextDim)
                Text("打开或关闭开关会让该应用重启一次", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), fontSize = 11.sp, color = Moto.TextDim)
                HorizontalDivider()
                DropdownMenuItem(text = { Text("移除", color = Moto.Red) }, onClick = { menu = false; QuickApps.remove(ctx, pkg) })
            }
        }
        Text(ProjectionService.label(ctx, pkg), fontSize = 12.sp, color = Moto.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        when {
            editing -> Row {
                Text("‹", Modifier.clickable(enabled = index > 0) { QuickApps.move(ctx, pkg, -1) }.padding(horizontal = 10.dp),
                    color = if (index > 0) Moto.Text else Moto.Gray, fontSize = 18.sp)
                Text("›", Modifier.clickable(enabled = index < count - 1) { QuickApps.move(ctx, pkg, 1) }.padding(horizontal = 10.dp),
                    color = if (index < count - 1) Moto.Text else Moto.Gray, fontSize = 18.sp)
            }
            index == 0 -> Text("默认", fontSize = 10.sp, color = Moto.Accent)
        }
    }
}

/** 快捷应用格宽 = 图标宽。 */
private val DOCK_CELL = 64.dp
private val DOCK_ICON = 56.dp

@Composable
private fun AddCell(onAdd: () -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        // 和应用图标同样 56dp、居中在 64dp 格子里
        Box(Modifier.size(DOCK_CELL), contentAlignment = Alignment.Center) {
            Box(
                Modifier.size(DOCK_ICON).clip(RoundedCornerShape(16.dp)).border(1.dp, Color(0xFF2C3139), RoundedCornerShape(16.dp))
                    .clickable(onClick = onAdd),
                contentAlignment = Alignment.Center,
            ) { Text("＋", fontSize = 24.sp, color = Moto.TextDim) }
        }
        Text("添加", fontSize = 12.sp, color = Moto.TextDim)
    }
}

@Composable
private fun MainButton(
    ready: Ready,
    wifi: Boolean,
    phase: ClusterSession.Phase?,
    disconnected: Boolean,
    connectFailed: Boolean,
    lastEnd: ProjectionService.Companion.LastEnd?,
    vehicle: SavedVehicle?,
    needsSetup: Boolean,
    onConnectCurrent: () -> Unit,
    open: (Page) -> Unit,
) {
    val ctx = LocalContext.current
    val hasCluster = phase != null && phase != ClusterSession.Phase.ENDED
    val streaming = phase == ClusterSession.Phase.STREAMING
    val hint = vehicle?.profile?.link?.prepareHint
    val retryFailed = lastEnd?.reconnectFailed == true
    val wifiOff = lastEnd?.end?.reason == ClusterLinks.WIFI_OFF
    val (label, enabled, action) = when {
        // 必需项没满足：去处理（交互设计 3.3）；但正在投屏 / 仪表已断开时不抢主按钮
        needsSetup && !hasCluster && !disconnected -> Triple("去处理", true) { open(Page.RunCheck) }
        ready == Ready.Starting -> Triple("启动中…", false) {}
        ready == Ready.NotRunning && wifi -> Triple("启动", true) { Starter.launch(ctx) }
        ready == Ready.NotRunning -> Triple("打开 Wi‑Fi 设置", true) {
            ctx.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        hasCluster && streaming -> Triple("断开仪表", true) { work { ProjectionService.detachCluster() } }
        hasCluster -> Triple("取消", true) { work { ProjectionService.detachCluster() } }
        vehicle == null -> Triple("添加车辆", true) { open(Page.SelectModel()) }
        // 已绑定车辆统一在主界面原地一键直连（不跳二级页），出问题时下方给「重新绑定」进连接页排查
        disconnected -> Triple("重新连接", true) { onConnectCurrent() }
        connectFailed -> Triple("重试连接", true) { onConnectCurrent() }
        else -> Triple("连接仪表", true) { onConnectCurrent() }
    }
    Button(
        onClick = action, enabled = enabled,
        modifier = Modifier.fillMaxWidth().height(56.dp),
        shape = RoundedCornerShape(14.dp),
        colors = if (hasCluster) ButtonDefaults.buttonColors(containerColor = Moto.CardHigh, contentColor = Moto.Text) else ButtonDefaults.buttonColors(),
    ) { Text(label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
    val rebindLabel = if (vehicle?.profile?.link is LinkSpec.ThinkerRide) "切换连接方式" else "重新绑定"
    if (disconnected && !hasCluster && vehicle != null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (wifiOff) "没连上仪表。${ClusterLinks.WIFI_OFF}"
                else (if (retryFailed) "没连上仪表。" else "") + (hint?.let { "$it，然后点「重新连接」" } ?: ""),
                Modifier.weight(1f), fontSize = 12.sp, color = if (retryFailed) Moto.Yellow else Moto.TextDim,
            )
            Link(rebindLabel, Modifier.padding(start = 12.dp), fontSize = 13.sp) { open(Page.Connect(ConnectMode.Rebind(vehicle.id))) }
            Link("结束投屏", Modifier.padding(start = 12.dp), color = Moto.TextDim, fontSize = 13.sp) { ProjectionService.clearLastEnd() }
        }
    } else if (connectFailed && !hasCluster && vehicle != null && lastEnd != null) {
        val thinkerRide = vehicle.profile?.link is LinkSpec.ThinkerRide
        val failure = clusterFailureText(lastEnd.end, vehicle.name, thinkerRide, hint.orEmpty())
        val bluetoothOff = vehicle.profile?.link?.let(ClusterLinks::usesBluetooth) == true && rememberBluetoothOff()
        Text(failure, fontSize = 12.sp, color = Moto.Red)
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            if (vehicle.device.isHotspot || thinkerRide || wifiOff) {
                Link("打开 Wi‑Fi 设置", fontSize = 13.sp) {
                    ctx.startActivity(Intent(Settings.Panel.ACTION_WIFI).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            if (bluetoothOff && "蓝牙" in failure) BluetoothOnLink(13.sp)
            Link(rebindLabel, fontSize = 13.sp) { open(Page.Connect(ConnectMode.Rebind(vehicle.id))) }
            Link("忽略", color = Moto.TextDim, fontSize = 13.sp) { ProjectionService.clearLastEnd() }
        }
    }
    if (ready == Ready.NotRunning && !wifi) {
        Text("启动需要连着 Wi‑Fi，可以连家里的 Wi‑Fi 或朋友的热点", fontSize = 12.sp, color = Moto.TextDim)
    }
}
