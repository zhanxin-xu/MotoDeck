// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.motodeck.auto.AutoLaunch
import dev.motodeck.client.DaemonClient
import dev.motodeck.launch.AppLog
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
    override fun onReceive(context: Context, intent: Intent) {
        AppLog.i("[debug] ${intent.action} ${intent.extras?.keySet()?.associateWith { intent.extras?.get(it) } ?: ""}")
        // 不用 goAsync()：占着这条广播不放，会让守护进程送来的 Binder 广播在同一进程的队列里排队等它结束
        // （实测拉起时 Binder 晚到 7.8 秒，QUEUE_CONGESTION）。测试时 App 在前台，进程不会被回收。
        val app = context.applicationContext
        Thread({
            runCatching { handle(app, intent) }.onFailure { AppLog.e("[debug] 失败", it) }
        }, "debug-cmd").start()
    }

    private fun handle(ctx: Context, i: Intent) {
        when (i.action?.substringAfterLast('.')) {
            "PAIR_START" -> ctx.startForegroundService(Intent(ctx, PairingService::class.java).setAction(PairingService.ACTION_START))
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
            "STOP" -> { ProjectionService.stop(ctx); Launcher.stop(ctx) }
            "HELLO" -> if (DaemonClient.await(3000)) DaemonClient.hello() else AppLog.i("[debug] 守护进程未运行")
            "PROJECT" -> ProjectionService.start(ctx, resolveComponent(ctx, i.getStringExtra("app") ?: "com.autonavi.minimap") ?: return,
                i.getBooleanExtra("landscape", true))
            "UNPROJECT" -> ProjectionService.stop(ctx)
            "TAP" -> ProjectionService.current.value?.tap(i.getFloatExtra("x", 640f), i.getFloatExtra("y", 360f))
                ?: AppLog.i("[debug] 没有虚拟屏")
            "STATS" -> ProjectionService.current.value?.let {
                AppLog.i("[debug] 屏 ${it.displayId}：${it.stats.value.frames} 帧 ${it.stats.value.fps} fps")
            } ?: AppLog.i("[debug] 没有虚拟屏")
            "AUTO_ENABLE" -> AutoLaunch.setEnabled(ctx, i.getBooleanExtra("on", true))
            "AUTO_RUN" -> AppLog.i("[debug] 自动拉起检查结束：" + AutoLaunch.runOnce(ctx, null))
            "AUTO_SCHEDULE" -> AutoLaunch.schedule(ctx)
            else -> AppLog.i("[debug] 未知命令 ${i.action}")
        }
    }
}
