// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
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
import dev.motodeck.launch.PairingProgress
import dev.motodeck.launch.PairingService
import dev.motodeck.launch.WifiState
import kotlinx.coroutines.delay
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
 * 运行检查（交互设计第 3 节）。引导模式（A1）一次配齐手机端必需项和 USB 调试，配对留给 A2。
 * 从系统设置或权限弹窗返回时立刻重检（含异步属性刷新与短延迟补检）；
 * 「一项一项处理」从第一项未完成的开始，处理完回来自动跳到下一项。
 */
@Composable
fun RunCheckScreen(guide: Boolean, open: (Page) -> Unit, onBack: (() -> Unit)?, onNext: () -> Unit = {}) {
    val ctx = LocalContext.current
    onBack?.let { BackHandler(onBack = it) }
    var tick by remember { mutableIntStateOf(0) }
    var resumeTick by remember { mutableIntStateOf(0) }
    var walkReturn by remember { mutableIntStateOf(0) }
    var leftForWalk by remember { mutableStateOf(false) }
    var notifAsked by remember { mutableStateOf(false) }
    val rev by RunChecks.revision.collectAsState()
    val refreshing by RunChecks.refreshing.collectAsState()
    // 一项一项处理：正在处理哪一项；回来且异步检查完成后，它好了就接着处理下一项
    var walking by remember { mutableStateOf<RunChecks.Id?>(null) }

    val askNotif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        RunChecks.notifyChanged(refreshAsync = false)
        tick++
        if (walking == RunChecks.Id.NOTIFICATIONS && !leftForWalk) walkReturn++
    }

    val allItems = remember(tick, rev) { RunChecks.all(ctx) }
    val items = remember(allItems, guide) { RunChecks.filterForScreen(allItems, guide) }
    val todo = items.filter { !it.ok && (guide || !it.optional) && it.action != null && it.group != RunChecks.Group.CLUSTER }

    fun handle(item: RunChecks.Item) {
        if (!item.actionEnabled) return
        when (item.id) {
            RunChecks.Id.PAIRED -> { walking = null; open(Page.Pair) }
            RunChecks.Id.AUTO_LAUNCH -> {
                AutoLaunch.setEnabled(ctx, true)
                RunChecks.notifyChanged(refreshAsync = false)
                tick++
                if (walking != null) walkReturn++
            }
            RunChecks.Id.USB_DEBUG -> if (Launcher.usbIsTemporary(ctx)) {
                Launcher.adoptUsb(ctx)
                RunChecks.notifyChanged(refreshAsync = false)
                tick++
                if (walking != null) walkReturn++
            } else {
                RunChecks.openFor(ctx, item.id)
            }
            RunChecks.Id.NOTIFICATIONS -> {
                if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !notifAsked) {
                    notifAsked = true
                    askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    RunChecks.openFor(ctx, item.id)
                }
            }
            else -> RunChecks.openFor(ctx, item.id)
        }
    }

    LifecycleResumeEffect(Unit) {
        RunChecks.notifyChanged(refreshAsync = true)
        tick++
        resumeTick++
        if (leftForWalk && walking != null) {
            leftForWalk = false
            walkReturn++
        }
        onPauseOrDispose {
            if (walking != null) leftForWalk = true
        }
    }
    LaunchedEffect(resumeTick) {
        if (resumeTick == 0) return@LaunchedEffect
        // 部分国产 ROM 关闭系统权限/电池优化弹窗后状态落盘略有延迟，短延迟后再补检一次
        delay(350)
        RunChecks.notifyChanged(refreshAsync = true)
    }
    LaunchedEffect(walkReturn, refreshing) {
        if (walkReturn == 0 || refreshing) return@LaunchedEffect
        val w = walking ?: return@LaunchedEffect
        val now = items.firstOrNull { it.id == w }
        // 回来时这一项还没好（或是要用户点「我已打开」的手动项）：停在这里，不自动往下走
        if (now != null && !now.ok) { walking = null; return@LaunchedEffect }
        val n = todo.firstOrNull { it.actionEnabled } ?: run { walking = null; return@LaunchedEffect }
        walking = n.id
        handle(n)
    }

    Column(
        Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TopBar(if (guide) "第 1 步 · 运行检查" else "运行检查", onBack)
        if (guide) Text("先把手机这边一次配齐。每一项都会带你去对应的系统设置，改完返回会自动检查打勾。", fontSize = 14.sp, color = Moto.TextDim)
        if (guide) {
            val missing = items.count { !it.ok }
            Row(Modifier.padding(top = 8.dp)) {
                Text("手机设置", Modifier.weight(1f), fontSize = 13.sp, color = Moto.TextDim)
                if (missing > 0) Text("$missing 项未完成", fontSize = 13.sp, color = Moto.Red)
            }
            items.forEach {
                CheckRow(
                    it,
                    guide = true,
                    onAction = { handle(it) },
                    onConfirm = { RunChecks.confirm(ctx, it.id); tick++ },
                )
            }
        } else {
            for (group in RunChecks.Group.entries) {
                val g = items.filter { it.group == group }
                if (g.isEmpty()) continue
                val missing = g.count { !it.ok && !it.optional }
                Row(Modifier.padding(top = 8.dp)) {
                    Text(group.title, Modifier.weight(1f), fontSize = 13.sp, color = Moto.TextDim)
                    if (missing > 0 && group != RunChecks.Group.CLUSTER) Text("$missing 项未完成", fontSize = 13.sp, color = if (group == RunChecks.Group.REQUIRED) Moto.Red else Moto.Yellow)
                }
                g.forEach {
                    CheckRow(
                        it,
                        guide = false,
                        onAction = { handle(it) },
                        onConfirm = { RunChecks.confirm(ctx, it.id); tick++ },
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        val firstTodo = todo.firstOrNull { it.actionEnabled }
        if (firstTodo != null) {
            Button(onClick = { walking = firstTodo.id; handle(firstTodo) }, Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp)) {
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
private fun CheckRow(item: RunChecks.Item, guide: Boolean, onAction: () -> Unit, onConfirm: () -> Unit) {
    val (icon, color) = when {
        item.ok -> "✓" to Moto.Green
        item.group == RunChecks.Group.CLUSTER -> "○" to Moto.Gray
        !guide && item.optional -> "○" to Moto.Gray
        guide || item.group == RunChecks.Group.REQUIRED -> "!" to Moto.Red
        else -> "!" to Moto.Yellow
    }
    // 图标与标题首行对齐；说明文字只在没完成时显示，完成的项一行
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Moto.Card).padding(horizontal = 14.dp, vertical = 12.dp)) {
        Text(icon, Modifier.width(24.dp), color = color, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        Column(Modifier.weight(1f)) {
            Text(item.title, fontSize = 15.sp)
            if (!item.ok) Text(item.hint, fontSize = 12.sp, color = Moto.TextDim, modifier = Modifier.padding(top = 2.dp))
            if (!item.ok && item.action != null) Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Link(item.action, enabled = item.actionEnabled, onClick = onAction)
                if (item.manual && item.actionEnabled) {
                    Link(if (item.id == RunChecks.Id.MIUI_NOTIF_STYLE) "我已改好" else "我已打开", color = Moto.TextDim, onClick = onConfirm)
                }
            }
        }
        if (item.ok && item.manual) Text("已确认", fontSize = 12.sp, color = Moto.TextDim)
    }
}

/**
 * A2 配对（交互设计 4.4）：先发配对通知（后台开始找配对端口），再跳开发者选项；在通知里输完配对码自动回来。
 * 页面按 [PairingProgress] 的阶段说明现在该做什么：还在找弹窗时通知里没有输入框是正常的；
 * 找了一阵还没找到、找到了但通知里没输入框、配对码不对，各给出处理办法。引导时已经配对过就直接跳过。
 */
@Composable
fun PairScreen(guide: Boolean, onBack: () -> Unit, onPaired: () -> Unit) {
    val ctx = LocalContext.current
    BackHandler(onBack = onBack)
    val enteredAt = remember { android.os.SystemClock.elapsedRealtime() }
    val pairedAt by Pairing.pairedAt.collectAsState()
    val progress by PairingProgress.state.collectAsState()
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose {} }
    val wifi = remember(tick) { WifiState.isConnected(ctx) }
    LaunchedEffect(Unit) { if (guide && Pairing.isPaired(ctx)) onPaired() }
    LaunchedEffect(pairedAt) { if (pairedAt > enteredAt) onPaired() }
    // 还在找弹窗时每秒刷新，找了一阵（SLOW_SEARCH_MS）还没找到就把处理办法摆出来
    var now by remember { mutableStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(progress) {
        while (progress.stage == PairingProgress.Stage.SEARCHING) {
            now = android.os.SystemClock.elapsedRealtime()
            delay(1000)
        }
    }
    val stage = progress.stage
    val active = stage != PairingProgress.Stage.IDLE
    // 进出小窗 / 分屏会触发配置变化，读 LocalConfiguration 让这里跟着重算
    @Suppress("UNUSED_VARIABLE") val config = LocalConfiguration.current
    val multiWindow = (ctx as? Activity)?.isInMultiWindowMode == true
    fun start() {
        ctx.startForegroundService(Intent(ctx, PairingService::class.java).setAction(PairingService.ACTION_START))
        RunChecks.openDevOptions(ctx, "toggle_adb_wireless", adjacent = multiWindow)
    }

    Column(Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TopBar(if (guide) "第 2 步 · 配对" else "重新配对", onBack)
        if (multiWindow) {
            // 小窗 / 分屏：输入框放最上面，其余收起，小窗里不用滚动
            CodeInput(stage, ctx)
            if (stage == PairingProgress.Stage.IDLE || stage == PairingProgress.Stage.NOT_FOUND) {
                OutlinedButton(onClick = { start() }, enabled = wifi, modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(14.dp)) {
                    Text("打开开发者选项（开在旁边）")
                }
            }
            if (!wifi) Text("请先连上 Wi‑Fi：系统只在连着 Wi‑Fi 时允许打开无线调试。", fontSize = 13.sp, color = Moto.Yellow)
            CompactStatus(progress)
            return@Column
        }
        Text("让 MotoDeck 连上本机的调试服务。一部手机只做一次，约 1 分钟。点「开始配对」会打开开发者选项，然后：", fontSize = 14.sp, color = Moto.TextDim)
        listOf(
            "点「无线调试」这几个字，进入它的页面，打开开关（只拨列表里右边的开关不够，要点进去）",
            "在这个页面点「使用配对码配对设备」，会弹出 6 位配对码，弹窗不要关",
            "下拉通知栏，展开 MotoDeck 的通知，点「输入配对码」，填弹窗上的 6 位数字",
        ).forEachIndexed { i, s -> Text("${i + 1}. $s", fontSize = 16.sp) }
        if (!wifi) Text("请先连上 Wi‑Fi：系统只在连着 Wi‑Fi 时允许打开无线调试。", fontSize = 14.sp, color = Moto.Yellow)
        Button(
            onClick = { start() },
            enabled = wifi, modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp),
        ) {
            Text(when (stage) {
                PairingProgress.Stage.IDLE -> "开始配对"
                PairingProgress.Stage.NOT_FOUND -> "重新开始"
                else -> "再打开一次开发者选项"
            })
        }
        if (active) PairStatus(progress, now, ctx)
        if (active) SmallWindowSteps()
    }
}

/** 全屏时的兜底说明：只给步骤，不给输入框（全屏切回来时系统弹窗已经关了，这时输入必然失败）。 */
@Composable
private fun SmallWindowSteps() {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Moto.Card).padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("通知里输不了？用小窗输入", fontSize = 15.sp, fontWeight = FontWeight.Medium)
        listOf(
            "把 MotoDeck 开成小窗，或和设置分屏",
            "在设置里点「使用配对码配对设备」，让配对码弹窗一直开着。弹窗所在的页面一切走，弹窗就会自己关掉，配对码也跟着作废",
            "对照弹窗上的 6 位数字，在 MotoDeck 里输入",
        ).forEachIndexed { i, t -> Text("${i + 1}. $t", fontSize = 14.sp) }
        Text("开成小窗或分屏后，这里会出现输入框。", fontSize = 13.sp, color = Moto.TextDim)
    }
}

/** 小窗 / 分屏里的一行进度。 */
@Composable
private fun CompactStatus(progress: PairingProgress.State) {
    val (text, color) = when (progress.stage) {
        PairingProgress.Stage.IDLE -> return
        PairingProgress.Stage.SEARCHING -> (progress.message ?: "正在找系统的配对弹窗…") to Moto.TextDim
        PairingProgress.Stage.FOUND -> "✓ 已找到配对弹窗" to Moto.Green
        PairingProgress.Stage.PAIRING -> "正在配对…" to Moto.TextDim
        PairingProgress.Stage.FAILED -> (progress.message ?: "配对没成功，请重新输入") to Moto.Red
        PairingProgress.Stage.NOT_FOUND -> "没找到系统的配对弹窗，点上面的按钮重新开始" to Moto.Red
    }
    Text(text, fontSize = 13.sp, color = color)
}

/**
 * 兜底输入框，只在 MotoDeck 处于小窗 / 分屏时出现：系统要求配对弹窗一直开着，全屏切回 MotoDeck 弹窗就会关，
 * 那时输入必然失败（App Manager 同样只在多窗口时给输入框）。
 * 输入后交给配对服务，端口查找、配对码规整和失败提示都与通知里输入一致。
 */
@Composable
private fun CodeInput(stage: PairingProgress.Stage, ctx: Context) {
    var code by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Moto.Card).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("在这里输入配对码", fontSize = 15.sp, fontWeight = FontWeight.Medium)
        Text("对照旁边弹窗上的 6 位数字输入。弹窗不见了，就重新点「使用配对码配对设备」，配对码会变。", fontSize = 13.sp, color = Moto.TextDim)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = code,
                onValueChange = { v -> code = v.filter { it.isDigit() }.take(6) },
                label = { Text("6 位配对码") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, autoCorrectEnabled = false),
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = {
                    // 还没开始配对（用户自己打开了系统弹窗）：先启动配对服务，它会去找端口
                    if (stage == PairingProgress.Stage.IDLE) {
                        ctx.startForegroundService(Intent(ctx, PairingService::class.java).setAction(PairingService.ACTION_START))
                    }
                    ctx.startService(Intent(ctx, PairingService::class.java).setAction(PairingService.ACTION_CODE).putExtra(PairingService.KEY_CODE, code))
                    code = ""
                },
                enabled = code.length == 6 && stage != PairingProgress.Stage.PAIRING,
                modifier = Modifier.height(52.dp), shape = RoundedCornerShape(14.dp),
            ) { Text("配对") }
        }
    }
}

/** 找了这么久还没找到系统弹窗，就显示处理办法。 */
private const val SLOW_SEARCH_MS = 20_000L

@Composable
private fun PairStatus(progress: PairingProgress.State, now: Long, ctx: Context) {
    val stage = progress.stage
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Moto.Card).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (stage) {
            PairingProgress.Stage.SEARCHING -> {
                Text("正在找系统的配对弹窗…", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("找到之前，MotoDeck 的通知里还没有输入框，这是正常的。", fontSize = 13.sp, color = Moto.TextDim)
                progress.message?.let { Text(it, fontSize = 13.sp, color = Moto.Yellow) }
                if (now - progress.since >= SLOW_SEARCH_MS) NotFoundTips(ctx)
            }
            PairingProgress.Stage.NOT_FOUND -> {
                Text("5 分钟内没找到系统的配对弹窗，已停止寻找", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Moto.Red)
                NotFoundTips(ctx)
                Text("处理好后点上面的「重新开始」。", fontSize = 13.sp, color = Moto.TextDim)
            }
            PairingProgress.Stage.FOUND -> {
                Text("✓ 已找到配对弹窗", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Moto.Green)
                Text("现在下拉通知栏，展开 MotoDeck 的通知，点「输入配对码」，填弹窗上的 6 位数字。通知里没有输入框，看下面「用小窗输入」。", fontSize = 14.sp)
                NoInputTips(ctx)
            }
            PairingProgress.Stage.PAIRING -> {
                Text("正在配对…", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            PairingProgress.Stage.FAILED -> {
                Text("配对没成功", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Moto.Red)
                progress.message?.let { Text(it, fontSize = 14.sp) }
                Text("在 MotoDeck 的通知里点「输入配对码」重新输入，或看下面「用小窗输入」。", fontSize = 13.sp, color = Moto.TextDim)
                NoInputTips(ctx)
            }
            PairingProgress.Stage.IDLE -> {}
        }
    }
}

/** 一直找不到系统弹窗时的处理办法（Shizuku 手册「一直显示正在搜索配对服务」同类问题）。 */
@Composable
private fun NotFoundTips(ctx: Context) {
    Text("一直找不到？依次试试：", fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 4.dp))
    Text(
        "· 确认已经点进「无线调试」页面，并点了「使用配对码配对设备」，6 位配对码的弹窗还开着\n" +
            "· 把「无线调试」开关关掉再打开，再点一次「使用配对码配对设备」\n" +
            "· 允许 MotoDeck 在后台运行：很多手机会断开后台 App 的网络，MotoDeck 就找不到弹窗。vivo、OPPO 等手机还要在电池设置里允许 MotoDeck「后台高耗电」",
        fontSize = 13.sp, color = Moto.TextDim,
    )
    Link("去设置后台运行") { RunChecks.openFor(ctx, RunChecks.Id.BATTERY) }
}

/** 找到弹窗了，但通知里看不到输入框时的处理办法。 */
@Composable
private fun NoInputTips(ctx: Context) {
    Text("通知里没有「输入配对码」？", fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 4.dp))
    Text(
        (if (RunChecks.isXiaomi) "· 小米：设置 → 通知与状态栏（或通知与控制中心）→ 通知样式 改为「原生样式」\n" else "") +
            "· 按钮收在通知下面：点通知右边的展开箭头，或用两指往下拉开通知\n" +
            "· 通知被折叠进「不重要通知」里了：在通知设置里把 MotoDeck 的「配对」通知设为允许横幅、重要\n" +
            "· 弹窗关了就要重新点「使用配对码配对设备」，配对码也会变\n" +
            "· 实在没有：看下面「用小窗输入」",
        fontSize = 13.sp, color = Moto.TextDim,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        if (RunChecks.isXiaomi) Link("去改通知样式") {
            RunChecks.revoke(ctx, RunChecks.Id.MIUI_NOTIF_STYLE, "用户反馈通知里没有输入框")
            RunChecks.openFor(ctx, RunChecks.Id.MIUI_NOTIF_STYLE)
        }
        Link("MotoDeck 通知设置") { RunChecks.openFor(ctx, RunChecks.Id.NOTIFICATIONS) }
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
    var tick by remember { mutableIntStateOf(0) }
    val rev by RunChecks.revision.collectAsState()
    LifecycleResumeEffect(Unit) {
        RunChecks.notifyChanged(refreshAsync = true)
        tick++
        onPauseOrDispose {}
    }
    Column(Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("✓ 已就绪", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Moto.Green, modifier = Modifier.padding(top = 16.dp))
        Text("后台服务已运行。以后手机重启，只要连上家里或记住的 Wi‑Fi 会自动准备好，避免出门没 Wi‑Fi 启动不了。", fontSize = 15.sp)
        AutoLaunchBlock(tick + rev) { tick++ }
        Spacer(Modifier.height(8.dp))
        Text("手机这边准备好了。现在在车旁吗？", fontSize = 16.sp, fontWeight = FontWeight.Medium)
        Button(onClick = onAddCar, Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp)) { Text("添加我的车") }
        OutlinedButton(onClick = onLater, Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp)) { Text("以后再说") }
    }
}

/** 开机自动启动开关 + 取舍说明 + 生效条件（引导 A4 和设置共用，交互设计 4.6、白皮书 8.5）。 */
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
                Text(
                    if (enabled) "推荐保持开启，需保持 USB 调试常开（随时可在这里关闭）"
                    else "已关闭：手机重启或更新后需在有 Wi‑Fi 时手动点「启动」，否则出门没 Wi‑Fi 无法投屏",
                    fontSize = 12.sp,
                    color = if (enabled) Moto.TextDim else Moto.Yellow,
                )
            }
            Switch(checked = enabled, onCheckedChange = {
                AutoLaunch.setEnabled(ctx, it)
                RunChecks.notifyChanged(refreshAsync = false)
                changed()
            })
        }
        if (enabled) {
            Cond(usbOn && !usbTemp, when {
                usbOn && usbTemp -> "USB 调试现在是 App 临时打开的，停止服务时会关回。自动启动需要它常开"
                usbOn -> "USB 调试保持打开"
                else -> "USB 调试保持打开（现在是关的，重启后不会自动启动）"
            }, fixLabel = if (usbOn && usbTemp) "设为常开" else "去设置") {
                if (usbOn && usbTemp) {
                    Launcher.adoptUsb(ctx)
                    RunChecks.notifyChanged(refreshAsync = false)
                    changed()
                } else {
                    RunChecks.openFor(ctx, RunChecks.Id.USB_DEBUG)
                }
            }
            if (RunChecks.isXiaomi) {
                val ok = RunChecks.isMiuiAutoStartOk(ctx)
                Cond(
                    ok,
                    "小米：允许 MotoDeck 自启动",
                    onFix = { RunChecks.openFor(ctx, RunChecks.Id.MIUI_AUTOSTART) },
                    onConfirm = { RunChecks.confirm(ctx, RunChecks.Id.MIUI_AUTOSTART); changed() },
                )
            }
            Cond(remembered, if (remembered) "当前网络已记住" else if (key == null) "当前没连 Wi‑Fi" else "当前网络还没记住（在这里手动启动一次就会记住）")
            Text("手动停止后台服务后，本次开机内不再自动启动；下次手动启动成功后恢复。如在意部分银行 App 提示调试风险，可关闭此开关并手动停止服务。", fontSize = 12.sp, color = Moto.TextDim)
        } else {
            Text("关闭后的取舍：平时不用车时可以手动「停止后台服务」以关闭 USB 调试；但手机重启（如半夜自动更新）后不会自动拉起，下次出门前请记得先连 Wi‑Fi 启动。", fontSize = 12.sp, color = Moto.TextDim)
        }
    }
}

@Composable
private fun Cond(ok: Boolean, text: String, fixLabel: String = "去设置", onConfirm: (() -> Unit)? = null, onFix: (() -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (ok) "✓" else "○", Modifier.width(22.dp), color = if (ok) Moto.Green else Moto.Gray)
        Text(text, Modifier.weight(1f), fontSize = 13.sp, color = if (ok) Moto.Text else Moto.TextDim)
        if (!ok && onFix != null) Link(fixLabel, Modifier.padding(start = 12.dp), fontSize = 13.sp, onClick = onFix)
        if (!ok && onConfirm != null) Link("我已打开", Modifier.padding(start = 12.dp), color = Moto.TextDim, fontSize = 13.sp, onClick = onConfirm)
    }
}
