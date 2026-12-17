// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.auto

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.provider.Settings
import dev.motodeck.check.RunChecks
import dev.motodeck.client.DaemonClient
import dev.motodeck.launch.AppLog
import dev.motodeck.launch.Launcher
import dev.motodeck.launch.WifiState
import dev.motodeck.ui.MainActivity

/**
 * 开机后首次连上 Wi-Fi 自动拉起守护进程（白皮书 8.5）。
 * 规则：默认开启（可在设置里关闭）；每次开机最多自动成功一次；用户手动停止后本次开机不再自动拉起；
 * 只在拉起成功过的网络上、且 USB 调试本来就开着时才自动拉起，否则只发通知。
 */
object AutoLaunch {
    const val DEFAULT_ENABLED = true
    private const val PREFS = "auto_launch"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_NETWORKS = "networks"
    private const val KEY_DONE_BOOT = "done_boot"
    private const val KEY_STOPPED_BOOT = "stopped_boot"
    private const val JOB_ID = 1001
    private const val CHANNEL = "auto_launch"
    private const val NOTIF_ID = 2

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun bootCount(ctx: Context): Int = Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun isEnabled(ctx: Context) = prefs(ctx).getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) schedule(ctx) else ctx.getSystemService(JobScheduler::class.java).cancel(JOB_ID)
        AppLog.i("开机后自动拉起：${if (enabled) "开" else "关"}")
    }

    fun knownNetworks(ctx: Context): Set<String> = prefs(ctx).getStringSet(KEY_NETWORKS, emptySet()) ?: emptySet()

    fun rememberNetwork(ctx: Context, key: String) {
        val set = knownNetworks(ctx)
        if (key in set) return
        prefs(ctx).edit().putStringSet(KEY_NETWORKS, set + key).apply()
        AppLog.i("记住可自动拉起的网络 $key")
    }

    fun forgetNetwork(ctx: Context, key: String) {
        prefs(ctx).edit().putStringSet(KEY_NETWORKS, knownNetworks(ctx) - key).apply()
        AppLog.i("不再自动拉起的网络 $key")
    }

    /** 本次开机是否手动停止过（停止后本次开机不再自动启动）。 */
    fun stoppedThisBoot(ctx: Context) = prefs(ctx).getInt(KEY_STOPPED_BOOT, -2) == bootCount(ctx)

    /** 用户手动启动成功：撤销本次开机的「手动停止过」，并记住这个网络。 */
    fun onManualLaunchOk(ctx: Context, networkKey: String?) {
        prefs(ctx).edit().remove(KEY_STOPPED_BOOT).apply()
        networkKey?.let { rememberNetwork(ctx, it) }
    }

    fun markUserStopped(ctx: Context) {
        prefs(ctx).edit().putInt(KEY_STOPPED_BOOT, bootCount(ctx)).apply()
    }

    /** 开机广播或用户打开开关时调用：排一个「连着 Wi-Fi 才执行」的任务。 */
    fun schedule(ctx: Context) {
        if (!isEnabled(ctx)) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(ctx, AutoLaunchJobService::class.java))
            .setRequiredNetwork(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) // 仪表或无外网的 Wi-Fi 也算
                    // JobScheduler 按 App 的默认网络判断；开着 VPN 时默认网络是 VPN（WIFI|VPN），
                    // 默认的 NOT_VPN 要求会让任务永远不执行（实测：开机后 ExpressVPN 连上，任务一直排队）
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
            )
            .build()
        val r = ctx.getSystemService(JobScheduler::class.java).schedule(job)
        AppLog.i("已排自动拉起任务（等待 Wi-Fi）：${if (r == JobScheduler.RESULT_SUCCESS) "成功" else "失败"}")
    }

    /** 任务执行体，在后台线程调用。返回 true 表示不需要再等。 */
    @Synchronized
    fun runOnce(ctx: Context, network: Network?): Boolean {
        val p = prefs(ctx)
        val boot = bootCount(ctx)
        AppLog.i("==== 自动拉起检查 ==== boot=$boot")
        if (!isEnabled(ctx)) return true.also { AppLog.i("未开启自动拉起") }
        if (p.getInt(KEY_STOPPED_BOOT, -2) == boot) return true.also { AppLog.i("本次开机用户手动停止过，不自动拉起") }
        if (DaemonClient.await(3000)) {
            val info = runCatching { DaemonClient.hello() }.getOrNull()
            if (info != null && DaemonClient.isCurrent(info)) {
                p.edit().putInt(KEY_DONE_BOOT, boot).apply()
                return true.also { AppLog.i("守护进程已在运行") }
            }
        }
        if (p.getInt(KEY_DONE_BOOT, -2) == boot) AppLog.i("本次开机已自动拉起过，守护进程又不在了，再试一次")

        // 系统隐藏 USB 调试状态时（Android 17 起）守护进程还没起来，以运行检查里的确认为准
        val usbKnown = RunChecks.usbDebugState(ctx)
        if (usbKnown == null && !RunChecks.isUsbDebugOn(ctx)) {
            notify(ctx, "读不到 USB 调试状态，没有自动启动", "这台手机的系统不让应用读取 USB 调试状态。请在 MotoDeck 的运行检查里确认「USB 调试保持打开」，之后就会自动启动")
            return true
        }
        if (usbKnown == false) {
            notify(ctx, "USB 调试是关的，没有自动启动", "自动启动会让 USB 调试一直开着，所以只在它本来就开着时进行。需要时请手动启动")
            return true
        }
        // 不用 JobParameters.network：开着 VPN 时那是 VPN 网络，标识会算错；只认底层真正的 Wi-Fi
        val wifi = WifiState.wifiNetwork(ctx)
        if (wifi == null) return false.also { AppLog.i("没有连接 Wi-Fi，等连上后再试") }
        val key = WifiState.networkKey(ctx, wifi)
        if (key == null || key !in knownNetworks(ctx)) {
            notify(ctx, "新的 Wi-Fi，没有自动启动", "在这个网络上手动启动一次，以后连上它就会自动启动（$key）")
            return true
        }
        return when (val r = Launcher.launch(ctx, interactive = false)) {
            is Launcher.Result.Ok -> {
                p.edit().putInt(KEY_DONE_BOOT, boot).apply()
                ctx.getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
                true
            }
            is Launcher.Result.Failed -> {
                notify(ctx, "自动启动失败", r.message)
                true
            }
        }
    }

    private fun notify(ctx: Context, title: String, text: String) {
        AppLog.i("通知：$title。$text")
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "自动启动", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        nm.notify(NOTIF_ID, android.app.Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(dev.motodeck.R.drawable.ic_stat_motodeck)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(android.app.Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build())
    }
}
