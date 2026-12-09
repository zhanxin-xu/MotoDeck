// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.motodeck.auto.AutoLaunch
import dev.motodeck.check.RunChecks
import dev.motodeck.client.DaemonClient
import dev.motodeck.launch.AppLog
import dev.motodeck.launch.DebugToggles
import dev.motodeck.launch.Launcher
import dev.motodeck.launch.Pairing
import dev.motodeck.launch.PairingService
import dev.motodeck.launch.WifiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 首次引导进度（交互设计 4.1、4.8），持久化，中途退出下次从没完成的那一步继续。 */
object Onboarding {
    enum class Step { CHECK, PAIR, LAUNCH, READY, DONE }
    private const val PREFS = "onboarding"
    private val _step = MutableStateFlow<Step?>(null)
    val step = _step.asStateFlow()

    fun load(ctx: Context): Step {
        _step.value?.let { return it }
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // 老版本升级上来、已经配对用过的手机，不再走引导
        val s = p.getString("step", null)?.let { runCatching { Step.valueOf(it) }.getOrNull() }
            ?: if (Pairing.isPaired(ctx)) Step.DONE else Step.CHECK
        _step.value = s
        return s
    }

    fun set(ctx: Context, s: Step) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("step", s.name).apply()
        _step.value = s
        AppLog.i("引导：$s")
    }

    /** 仅 debug：重新走引导（只清引导进度，不清配对）。 */
    fun reset(ctx: Context) = set(ctx, Step.CHECK)
}

/** 页面顶部：返回 + 标题。 */
@Composable
internal fun TopBar(title: String, onBack: (() -> Unit)?) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
        if (onBack != null) TextButton(onClick = onBack) { Text("‹ 返回") } else Spacer(Modifier.width(8.dp))
        Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** 引导步骤：A1 运行检查 → A2 配对 → A3 第一次启动 → A4 出门前就绪。 */
@Composable
fun GuideScreen(open: (Page) -> Unit) {
    val ctx = LocalContext.current
    val step by Onboarding.step.collectAsState()
    val next = { s: Onboarding.Step -> Onboarding.set(ctx, s) }
    when (step ?: Onboarding.load(ctx)) {
        Onboarding.Step.CHECK -> RunCheckScreen(guide = true, open = open, onBack = null, onNext = { next(Onboarding.Step.PAIR) })
        Onboarding.Step.PAIR -> PairScreen(guide = true, onBack = { next(Onboarding.Step.CHECK) }, onPaired = { next(Onboarding.Step.LAUNCH) })
        Onboarding.Step.LAUNCH -> FirstLaunchScreen(onBack = { next(Onboarding.Step.PAIR) }, onDone = { next(Onboarding.Step.READY) })
        Onboarding.Step.READY -> ReadyScreen(
            onAddCar = { next(Onboarding.Step.DONE); open(Page.SelectModel) },
            onLater = { next(Onboarding.Step.DONE); open(Page.Main) },
        )
        Onboarding.Step.DONE -> LaunchedEffect(Unit) { open(Page.Main) }
    }
}

/**
 * 运行检查（交互设计第 3 节）。引导模式（A1）只要求「必需」组，配对留给 A2。
 * 从系统设置返回时重新检测；「一项一项处理」从第一项未完成的开始，处理完回来自动跳到下一项。
 */
@Composable
fun RunCheckScreen(guide: Boolean, open: (Page) -> Unit, onBack: (() -> Unit)?, onNext: () -> Unit = {}) {
    val ctx = LocalContext.current
    onBack?.let { BackHandler(onBack = it) }
    var tick by remember { mutableIntStateOf(0) }
    // 一项一项处理：正在处理哪一项；回来时它好了就接着处理下一项
    var walking by remember { mutableStateOf<RunChecks.Id?>(null) }
    val items = remember(tick) { RunChecks.all(ctx) }
        .filter { !guide || (it.group == RunChecks.Group.REQUIRED && it.id != RunChecks.Id.PAIRED) }
    val todo = items.filter { !it.ok && it.action != null && it.group != RunChecks.Group.CLUSTER }

    fun handle(item: RunChecks.Item) {
        when (item.id) {
            RunChecks.Id.PAIRED -> { walking = null; open(Page.Pair) }
            RunChecks.Id.AUTO_LAUNCH -> { AutoLaunch.setEnabled(ctx, true); tick++ }
            RunChecks.Id.USB_DEBUG -> if (Launcher.usbIsTemporary(ctx)) { Launcher.adoptUsb(ctx); tick++ }
                else RunChecks.intentFor(ctx, item.id)?.let { RunChecks.open(ctx, it) }
            else -> RunChecks.intentFor(ctx, item.id)?.let { RunChecks.open(ctx, it) }
        }
    }
    LifecycleResumeEffect(Unit) {
        tick++
        onPauseOrDispose {}
    }
    LaunchedEffect(tick) {
        val w = walking ?: return@LaunchedEffect
        val now = items.firstOrNull { it.id == w }
        // 回来时这一项还没好（或是要用户点「我已打开」的手动项）：停在这里，不自动往下走
        if (now != null && !now.ok) { walking = null; return@LaunchedEffect }
        val n = todo.firstOrNull() ?: run { walking = null; return@LaunchedEffect }
        walking = n.id; handle(n)
    }

    Column(
        Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TopBar(if (guide) "第 1 步 · 运行检查" else "运行检查", onBack)
        if (guide) Text("先把手机这边设置好。每一项都会带你去对应的系统设置，改完返回会自动打勾。", fontSize = 14.sp, color = Moto.TextDim)
        for (group in RunChecks.Group.entries) {
            val g = items.filter { it.group == group }
            if (g.isEmpty()) continue
            val missing = g.count { !it.ok }
            Row(Modifier.padding(top = 8.dp)) {
                Text(group.title, Modifier.weight(1f), fontSize = 13.sp, color = Moto.TextDim)
                if (missing > 0 && group != RunChecks.Group.CLUSTER) Text("$missing 项未完成", fontSize = 13.sp, color = if (group == RunChecks.Group.REQUIRED) Moto.Red else Moto.Yellow)
            }
            g.forEach { CheckRow(it, onAction = { handle(it) }, onConfirm = { RunChecks.confirm(ctx, it.id); tick++ }) }
        }
        Spacer(Modifier.height(8.dp))
        if (todo.isNotEmpty()) {
            Button(onClick = { todo.first().let { walking = it.id; handle(it) } }, Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp)) {
                Text("一项一项处理")
            }
        }
        if (guide) {
            OutlinedButton(onClick = onNext, enabled = todo.isEmpty(), modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp)) {
                Text(if (todo.isEmpty()) "下一步：配对" else "完成上面的设置后继续")
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun CheckRow(item: RunChecks.Item, onAction: () -> Unit, onConfirm: () -> Unit) {
    val (icon, color) = when {
        item.ok -> "✓" to Moto.Green
        item.group == RunChecks.Group.CLUSTER -> "○" to Moto.Gray
        item.group == RunChecks.Group.REQUIRED -> "!" to Moto.Red
        else -> "!" to Moto.Yellow
    }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Moto.Card).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(icon, Modifier.width(24.dp), color = color, fontWeight = FontWeight.Bold)
        Column(Modifier.weight(1f)) {
            Text(item.title, fontSize = 15.sp)
            if (!item.ok || item.manual) Text(item.hint, fontSize = 12.sp, color = Moto.TextDim)
            if (item.ok && item.manual) Text("已确认", fontSize = 12.sp, color = Moto.TextDim)
        }
        if (!item.ok && item.action != null) {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = onAction) { Text(item.action) }
                if (item.manual) TextButton(onClick = onConfirm) {
                    Text(if (item.id == RunChecks.Id.MIUI_NOTIF_STYLE) "我已改好" else "我已打开", color = Moto.TextDim, fontSize = 13.sp)
                }
            }
        }
    }
}

/**
 * A2 配对（交互设计 4.4）：先发配对通知（后台开始找配对端口），再跳开发者选项；在通知里输完配对码自动回来。
 * 引导时已经配对过就直接跳过。
 */
@Composable
fun PairScreen(guide: Boolean, onBack: () -> Unit, onPaired: () -> Unit) {
    val ctx = LocalContext.current
    BackHandler(onBack = onBack)
    val enteredAt = remember { android.os.SystemClock.elapsedRealtime() }
    val pairedAt by Pairing.pairedAt.collectAsState()
    var started by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose {} }
    val wifi = remember(tick) { WifiState.isConnected(ctx) }
    LaunchedEffect(Unit) { if (guide && Pairing.isPaired(ctx)) onPaired() }
    LaunchedEffect(pairedAt) { if (pairedAt > enteredAt) onPaired() }

    Column(Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TopBar(if (guide) "第 2 步 · 配对" else "重新配对", onBack)
        Text("让 MotoDeck 连上本机的调试服务。一部手机只做一次，约 1 分钟。", fontSize = 14.sp, color = Moto.TextDim)
        listOf(
            "打开「无线调试」",
            "点「使用配对码配对设备」，弹窗不要关",
            "下拉通知栏，在 MotoDeck 的通知里输入弹窗上的 6 位配对码",
        ).forEachIndexed { i, s -> Text("${i + 1}. $s", fontSize = 16.sp) }
        if (!wifi) Text("请先连上 Wi‑Fi：系统只在连着 Wi‑Fi 时允许打开无线调试。", fontSize = 14.sp, color = Moto.Yellow)
        Button(
            onClick = {
                started = true
                ctx.startForegroundService(Intent(ctx, PairingService::class.java).setAction(PairingService.ACTION_START))
                RunChecks.open(ctx, Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            },
            enabled = wifi, modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp),
        ) { Text(if (started) "再打开一次开发者选项" else "开始配对") }
        if (started) {
            Text("正在等你在通知里输入配对码…", fontSize = 14.sp, color = Moto.TextDim)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        Text("通知里没有输入框？", fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 8.dp))
        Text(
            (if (RunChecks.isXiaomi) "· 小米：设置 → 通知与控制中心 → 通知样式 改为「原生样式」\n" else "") +
                "· 部分系统要长按或下拉展开通知才出现输入框\n· 保持配对码弹窗不要关，关了要重新点「使用配对码配对设备」",
            fontSize = 13.sp, color = Moto.TextDim,
        )
        if (started && RunChecks.isXiaomi) TextButton(onClick = {
            RunChecks.revoke(ctx, RunChecks.Id.MIUI_NOTIF_STYLE, "用户反馈通知里没有输入框")
            RunChecks.open(ctx, Intent(Settings.ACTION_SETTINGS))
        }) { Text("没有输入框，去改通知样式") }
    }
}

/** A3 第一次启动（交互设计 4.5）：自动开始，成功后进 A4。USB 保活由 Launcher 处理（4.2）。 */
@Composable
private fun FirstLaunchScreen(onBack: () -> Unit, onDone: () -> Unit) {
    val ctx = LocalContext.current
    BackHandler(onBack = onBack)
    val launching by Starter.launching.collectAsState()
    val error by Starter.lastError.collectAsState()
    val daemon by DaemonClient.state.collectAsState()
    val running = daemon?.let { DaemonClient.isCurrent(it) } == true
    LaunchedEffect(Unit) { if (!running) Starter.launch(ctx) }
    LaunchedEffect(running, launching) { if (running && !launching) onDone() }

    Column(Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        TopBar("第 3 步 · 第一次启动", onBack)
        Text("连接本机调试服务 → 启动后台服务 → 完成，约 5 秒。", fontSize = 15.sp)
        if (launching) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("如果弹出「允许在此网络上使用无线调试」，请点允许，并勾选「始终允许」。", fontSize = 13.sp, color = Moto.TextDim)
        }
        if (!launching && error != null) {
            Text(error ?: "", fontSize = 15.sp, color = Moto.Red)
            Button(onClick = { Starter.launch(ctx) }, Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp)) { Text("重试") }
        }
    }
}

/** A4 出门前就绪（交互设计 4.6）。 */
@Composable
private fun ReadyScreen(onAddCar: () -> Unit, onLater: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose {} }
    Column(Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("✓ 已就绪", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Moto.Green, modifier = Modifier.padding(top = 16.dp))
        Text("手机重启后需要重新启动后台服务，而启动必须连着 Wi‑Fi。", fontSize = 15.sp)
        AutoLaunchBlock(tick) { tick++ }
        Spacer(Modifier.height(8.dp))
        Text("手机这边准备好了。现在在车旁吗？", fontSize = 16.sp, fontWeight = FontWeight.Medium)
        Button(onClick = onAddCar, Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp)) { Text("添加我的车") }
        OutlinedButton(onClick = onLater, Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp)) { Text("以后再说") }
    }
}

/** 开机自动启动开关 + 生效条件（引导 A4 和设置共用，交互设计 4.6、白皮书 8.5）。 */
@Composable
internal fun AutoLaunchBlock(tick: Int, changed: () -> Unit) {
    val ctx = LocalContext.current
    @Suppress("UNUSED_EXPRESSION") tick
    val enabled = AutoLaunch.isEnabled(ctx)
    val usbOn = DebugToggles(ctx).get(DebugToggles.USB) == 1
    val usbTemp = Launcher.usbIsTemporary(ctx)
    val key = WifiState.networkKey(ctx)
    val remembered = key != null && key in AutoLaunch.knownNetworks(ctx)
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Moto.Card).padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("开机后连上记住的 Wi‑Fi 自动启动", fontSize = 15.sp)
                Text("推荐打开", fontSize = 12.sp, color = Moto.TextDim)
            }
            Switch(checked = enabled, onCheckedChange = { AutoLaunch.setEnabled(ctx, it); changed() })
        }
        Cond(usbOn && !usbTemp, when {
            usbOn && usbTemp -> "USB 调试现在是 App 临时打开的，停止服务时会关回。自动启动需要它常开"
            usbOn -> "USB 调试保持打开"
            else -> "USB 调试保持打开（现在是关的）"
        }, fixLabel = if (usbOn && usbTemp) "设为常开" else "去设置") {
            if (usbOn && usbTemp) { Launcher.adoptUsb(ctx); changed() } else RunChecks.open(ctx, Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        }
        if (RunChecks.isXiaomi) {
            val ok = RunChecks.confirmed(ctx, RunChecks.Id.MIUI_AUTOSTART)
            Cond(ok, "小米：允许 MotoDeck 自启动", onFix = { RunChecks.intentFor(ctx, RunChecks.Id.MIUI_AUTOSTART)?.let { RunChecks.open(ctx, it) } },
                onConfirm = { RunChecks.confirm(ctx, RunChecks.Id.MIUI_AUTOSTART); changed() })
        }
        Cond(remembered, if (remembered) "当前网络已记住" else if (key == null) "当前没连 Wi‑Fi" else "当前网络还没记住（在这里手动启动一次就会记住）")
        Text("手动停止后台服务后，本次开机内不再自动启动；下次手动启动成功后恢复。", fontSize = 12.sp, color = Moto.TextDim)
    }
}

@Composable
private fun Cond(ok: Boolean, text: String, fixLabel: String = "去设置", onConfirm: (() -> Unit)? = null, onFix: (() -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (ok) "✓" else "○", Modifier.width(22.dp), color = if (ok) Moto.Green else Moto.Gray)
        Text(text, Modifier.weight(1f), fontSize = 13.sp, color = if (ok) Moto.Text else Moto.TextDim)
        if (!ok && onFix != null) TextButton(onClick = onFix) { Text(fixLabel, fontSize = 13.sp) }
        if (!ok && onConfirm != null) TextButton(onClick = onConfirm) { Text("我已打开", fontSize = 13.sp, color = Moto.TextDim) }
    }
}
