// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.motodeck.auto.AutoLaunch
import dev.motodeck.client.DaemonClient
import dev.motodeck.cluster.link.ClusterDevice
import dev.motodeck.cluster.link.EasyConnBleLink
import dev.motodeck.cluster.protocol.pxc.EasyRideOptions
import dev.motodeck.cluster.protocol.pxc.EasyRideSession
import dev.motodeck.cluster.vehicle.LinkSpec
import dev.motodeck.cluster.vehicle.DisplaySpec
import dev.motodeck.cluster.vehicle.Vehicles
import dev.motodeck.check.RunChecks
import dev.motodeck.launch.AppLog
import dev.motodeck.launch.DevSettings
import dev.motodeck.launch.Launcher
import dev.motodeck.launch.PairingService
import dev.motodeck.session.ProjectionService
import dev.motodeck.ui.resolveComponent

/**
 * 仅 debug 版：用 adb 驱动自动化测试。接收器要求发送方持有 android.permission.DUMP，
 * 普通 App 拿不到，只有 shell 能发：
 *   adb shell am broadcast -n dev.motodeck/.debug.DebugCommandReceiver -a dev.motodeck.debug.LAUNCH
 */
class DebugCommandReceiver : BroadcastReceiver() {
    companion object {
        @Volatile private var lastScan: List<ClusterDevice> = emptyList()
    }

    override fun onReceive(context: Context, intent: Intent) {
        AppLog.i("[debug] ${intent.action} ${intent.extras?.keySet()?.associateWith { intent.extras?.get(it) } ?: ""}")
        // 不用 goAsync()：占着这条广播不放，会让守护进程送来的 Binder 广播在同一进程的队列里排队等它结束
        // （实测拉起时 Binder 晚到 7.8 秒，QUEUE_CONGESTION）。测试时 App 在前台，进程不会被回收。
        val app = context.applicationContext
        Thread({
            runCatching { handle(app, intent) }.onFailure { AppLog.e("[debug] 失败", it) }
        }, "debug-cmd").start()
    }

    private fun clusterScan(ctx: Context, seconds: Int, all: Boolean = false): List<ClusterDevice> {
        val spec = Vehicles.KOVE_450RR_MAN_ISLAND_1.link as LinkSpec.EasyConnBle
        val scanner = EasyConnBleLink.Scanner(ctx, spec)
        scanner.start(showAll = all)
        Thread.sleep(seconds * 1000L)
        val found = scanner.state.value.devices
        scanner.stop()
        lastScan = found
        AppLog.i("[debug] 扫描结果（${scanner.state.value.status}）：" + found.joinToString { "${it.name} ${it.address}" }.ifEmpty { "无" })
        return found
    }

    private fun easyRide(i: Intent) {
        val preset = i.getStringExtra("preset")
        if (preset == "clear") {
            EasyRideSession.debugOverride = null
            return AppLog.i("[debug] 亿连骑行通用：恢复车型默认做法")
        }
        var o = when (preset) {
            "official" -> EasyRideOptions()
            "kove" -> EasyRideOptions.KOVE
            else -> EasyRideSession.debugOverride ?: EasyRideOptions()
        }
        i.getStringExtra("encoder")?.let { o = o.copy(encoder = EasyRideOptions.Encoder.valueOf(it)) }
        i.getStringExtra("switchFront")?.let { o = o.copy(switchFront = EasyRideOptions.SwitchFront.valueOf(it)) }
        i.getStringExtra("geometry")?.let { o = o.copy(geometry = EasyRideOptions.Geometry.valueOf(it)) }
        i.getStringExtra("replies")?.let { o = o.copy(replies = EasyRideOptions.Replies.valueOf(it)) }
        i.getStringExtra("identity")?.let { o = o.copy(identity = EasyRideOptions.Identity.valueOf(it)) }
        i.getStringExtra("capability")?.let { o = o.copy(capability = EasyRideOptions.Capability.valueOf(it)) }
        i.getStringExtra("serial")?.let { o = o.copy(serial = EasyRideOptions.Serial.valueOf(it)) }
        if (i.hasExtra("probe")) o = o.copy(heartbeatProbe = i.getBooleanExtra("probe", true))
        if (i.hasExtra("echoCheck")) o = o.copy(echoCheck = i.getBooleanExtra("echoCheck", true))
        EasyRideSession.debugOverride = o
        AppLog.i("[debug] 亿连骑行通用下次连接用：${o.describe()}")
    }

    private fun handle(ctx: Context, i: Intent) {
        when (i.action?.substringAfterLast('.')) {
            "PAIR_START" -> ctx.startForegroundService(Intent(ctx, PairingService::class.java).setAction(PairingService.ACTION_START))
            "PAIR_STOP" -> ctx.startService(Intent(ctx, PairingService::class.java).setAction(PairingService.ACTION_STOP))
            "PAIR_CODE" -> ctx.startService(Intent(ctx, PairingService::class.java).setAction(PairingService.ACTION_CODE)
                .putExtra(PairingService.KEY_CODE, i.getStringExtra("code")))
            "LAUNCH" -> {
                Launcher.debugShellSuffix = i.getStringExtra("suffix") ?: ""
                try {
                    AppLog.i("[debug] 结果：" + Launcher.launch(ctx, i.getBooleanExtra("interactive", false)).message)
                } finally {
                    Launcher.debugShellSuffix = ""
                }
            }
            "STOP" -> { ProjectionService.closeDisplay(ctx); Launcher.stop(ctx) }
            // FAKE_REDACT --ez on true|false：假装系统对应用隐藏开发者选项和 USB 调试状态（Android 17 QPR1，issue #10），只在本进程内存里生效
            "FAKE_REDACT" -> {
                DevSettings.debugForceRedacted = i.getBooleanExtra("on", true)
                AppLog.i("[debug] 模拟隐藏调试开关状态 = ${DevSettings.debugForceRedacted}")
                RunChecks.notifyChanged(refreshAsync = false)
            }
            "HELLO" -> if (DaemonClient.await(3000)) DaemonClient.hello() else AppLog.i("[debug] 守护进程未运行")
            // PROJECT：没有虚拟屏就按尺寸建，有就就地调整；再打开应用。OPEN：只在现有虚拟屏上切应用
            "PROJECT" -> {
                // 不带 width/height 时按仪表分辨率（cw/ch，默认 640×352）用正式规则算；带了就按给的逻辑尺寸，输出尺寸 ow/oh 默认同 cw/ch
                val cw = i.getIntExtra("cw", 640); val ch = i.getIntExtra("ch", 352)
                val spec = if (i.hasExtra("width")) DisplaySpec(
                    i.getIntExtra("width", 1280), i.getIntExtra("height", 720), i.getIntExtra("dpi", DisplaySpec.hostDpi),
                    i.getIntExtra("ow", cw), i.getIntExtra("oh", ch),
                ) else DisplaySpec.forCluster(cw, ch, if (i.hasExtra("cdpi")) i.getIntExtra("cdpi", 0) else null)
                ProjectionService.ensureDisplay(ctx, spec)
                ProjectionService.openApp(ctx, resolveComponent(ctx, i.getStringExtra("app") ?: "com.autonavi.minimap") ?: return, i.getBooleanExtra("landscape", true))
            }
            "OPEN" -> ProjectionService.openApp(ctx, resolveComponent(ctx, i.getStringExtra("app") ?: return) ?: return, i.getBooleanExtra("landscape", true))
            "UNPROJECT" -> ProjectionService.closeDisplay(ctx)
            "REOPEN" -> ProjectionService.reopen(ctx)
            // 引导：ONBOARDING_RESET 从第 1 步重新走（只清引导进度，不清配对）；ONBOARDING_DONE 标记完成
            // 运行检查：REVOKE_CHECK --es id MIUI_NOTIF_STYLE 撤销一项手动确认（只改 App 自己的记录），检查「去处理」
            // CHECKS：把运行检查每一项的状态和调试开关读数写进日志（不改任何东西）
            "CHECKS" -> {
                val t = dev.motodeck.launch.DebugToggles(ctx)
                AppLog.i("[debug] 调试开关：开发者选项=${RunChecks.devOptionsState(ctx) ?: "不知道"} USB 调试=${RunChecks.usbDebugState(ctx) ?: "不知道"}，${t.describe()}，USB 账=${Launcher.usbIsTemporary(ctx)}")
                RunChecks.all(ctx).forEach { AppLog.i("[debug] 检查 ${it.id}：ok=${it.ok} manual=${it.manual} action=${it.action} enabled=${it.actionEnabled}") }
            }
            "REVOKE_CHECK" -> dev.motodeck.check.RunChecks.revoke(ctx, dev.motodeck.check.RunChecks.Id.valueOf(i.getStringExtra("id") ?: "MIUI_NOTIF_STYLE"), "debug")
            "ONBOARDING_RESET" -> dev.motodeck.ui.Onboarding.reset(ctx)
            "ONBOARDING_DONE" -> dev.motodeck.ui.Onboarding.set(ctx, dev.motodeck.ui.Onboarding.Step.DONE)
            // 车辆：GARAGE_ADD --es address AA:BB.. --es name KY..（不连接，直接保存，测界面用）[--ei shape 屏幕形状] [--es brand 品牌入口]；GARAGE_CLEAR 删除全部
            "GARAGE_ADD" -> dev.motodeck.garage.Garage.addOrSwitch(i.getStringExtra("vehicle") ?: Vehicles.KOVE_450RR_MAN_ISLAND_1.id,
                ClusterDevice(i.getStringExtra("address") ?: "00:11:22:33:44:55", i.getStringExtra("name") ?: "KYTEST"),
                shape = if (i.hasExtra("shape")) i.getIntExtra("shape", 0) else null, catalogBrand = i.getStringExtra("brand"))
            "GARAGE_CLEAR" -> dev.motodeck.garage.Garage.vehicles.value.forEach { dev.motodeck.garage.Garage.delete(it.id) }
            // 模拟投屏中仪表断开（everStreamed=true），检查「仪表已断开 / 重新连接」
            "FAKE_DISCONNECT" -> ProjectionService.debugSetLastEnd(ProjectionService.Companion.LastEnd(Vehicles.KOVE_450RR_MAN_ISLAND_1,
                dev.motodeck.cluster.ClusterSession.End("P2P 热点已断开", everStreamed = true, linkLost = true)))
            "SCREEN_APP" -> AppLog.i("[debug] 虚拟屏应用：${ProjectionService.screenApp.value}；手机主屏顶层：${DaemonClient.get()?.getTopActivity(0)}")
            // RESIZE：改逻辑尺寸/dpi，输出尺寸默认不变（ow/oh 可改）
            "RESIZE" -> ProjectionService.current.value?.let { s ->
                val cur = s.spec
                s.resize(DisplaySpec(
                    i.getIntExtra("width", cur.width), i.getIntExtra("height", cur.height), i.getIntExtra("dpi", cur.dpi),
                    i.getIntExtra("ow", cur.outWidth), i.getIntExtra("oh", cur.outHeight), cur.insets,
                ))
            }
                ?: AppLog.i("[debug] 没有虚拟屏")
            "TAP" -> ProjectionService.current.value?.tap(i.getFloatExtra("x", 640f), i.getFloatExtra("y", 360f))
                ?: AppLog.i("[debug] 没有虚拟屏")
            "STATS" -> ProjectionService.current.value?.let {
                AppLog.i("[debug] 屏 ${it.displayId}：${it.stats.value.frames} 帧 ${it.stats.value.fps} fps")
            } ?: AppLog.i("[debug] 没有虚拟屏")
            // 仪表：CLUSTER_SCAN [--ei seconds 8] [--ez all true 列出所有有名字的蓝牙]；CLUSTER_CONNECT [--es address AA:BB..] [--es app 包名]
            "CLUSTER_SCAN" -> clusterScan(ctx, i.getIntExtra("seconds", 8), i.getBooleanExtra("all", false))
            "CLUSTER_CONNECT" -> {
                val vehicle = Vehicles.byId(i.getStringExtra("vehicle")) ?: Vehicles.KOVE_450RR_MAN_ISLAND_1
                val address = i.getStringExtra("address")
                val device = (if (address == null) clusterScan(ctx, 8).firstOrNull() else lastScan.firstOrNull { it.address == address }
                    ?: ClusterDevice(address, i.getStringExtra("name") ?: address))
                    ?: return AppLog.i("[debug] 没找到仪表")
                ProjectionService.attachCluster(ctx, vehicle, device,
                    resolveComponent(ctx, i.getStringExtra("app") ?: "com.autonavi.minimap"), i.getBooleanExtra("landscape", true))
            }
            // 亿连骑行通用的实车对照（下一次连接生效）：EASYRIDE [--es preset official|kove|clear]
            // [--es encoder ECHO|FIXED_3] [--es switchFront ON_CONNECT|FLAVOR3_ONLY|KOVE_TWICE|NONE]
            // [--es geometry ROUND16|EVEN] [--es replies OFFICIAL|KOVE] [--es identity OFFICIAL|KOVE]
            // [--es capability OFFICIAL|KOVE] [--es serial ONLINE_OK|OFFLINE] [--ez probe true] [--ez echoCheck true]
            "EASYRIDE" -> easyRide(i)
            "CLUSTER_STOP" -> ProjectionService.detachCluster()
            "CLUSTER_STATUS" -> AppLog.i("[debug] 仪表：" + (ProjectionService.cluster.value?.state?.value ?: "无会话"))
            "P2P_SELFTEST" -> P2pSelfTest.run(ctx, i.getLongExtra("holdMs", 8000))
            "ENCODER_SELFTEST" -> EncoderSelfTest.run(ctx, i.getStringExtra("app") ?: "com.autonavi.minimap", i.getIntExtra("seconds", 4), i.getBooleanExtra("existing", false), i.getStringExtra("vehicle"))
            // IME_POLICY --ei policy 1：0 输入法在虚拟屏，1 在手机主屏，2 不显示
            "IME_POLICY" -> ProjectionService.current.value?.let { s ->
                dev.motodeck.client.DaemonClient.require().setImePolicy(s.displayId, i.getIntExtra("policy", 1))
                AppLog.i("[debug] 屏 ${s.displayId} 输入法策略 = ${i.getIntExtra("policy", 1)}")
            } ?: AppLog.i("[debug] 没有虚拟屏")
            "AUTO_ENABLE" -> AutoLaunch.setEnabled(ctx, i.getBooleanExtra("on", true))
            "AUTO_RUN" -> AppLog.i("[debug] 自动拉起检查结束：" + AutoLaunch.runOnce(ctx, null))
            "AUTO_SCHEDULE" -> AutoLaunch.schedule(ctx)
            else -> AppLog.i("[debug] 未知命令 ${i.action}")
        }
    }
}
