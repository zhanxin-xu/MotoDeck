// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.launch

import android.content.Context
import android.os.SystemClock
import dev.motodeck.auto.AutoLaunch
import dev.motodeck.check.RunChecks
import dev.motodeck.client.DaemonClient
import dev.motodeck.protocol.Protocol
import io.github.muntashirakon.adb.AdbPairingRequiredException
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * 不接电脑拉起守护进程（白皮书 8.1、8.3，M0 已验证）：
 * 记账并按需临时打开调试开关 → mDNS 找端口 → TLS 自连 127.0.0.1 → app_process → 等 Binder 握手 → 断开 → 恢复开关。
 */
object Launcher {
    sealed class Result(val message: String) {
        class Ok(message: String) : Result(message)
        class Failed(message: String) : Result(message)
    }

    /**
     * @param interactive 用户手动点的：遇到新网络确认弹窗时多等一会儿让用户点允许；自动拉起时不等。
     */
    @Synchronized
    fun launch(ctx: Context, interactive: Boolean): Result {
        val t = DebugToggles(ctx)
        val t0 = SystemClock.elapsedRealtime()
        AppLog.i("==== 启动守护进程 ==== ${t.describe()}")

        DaemonClient.get()?.let {
            val info = runCatching { DaemonClient.hello() }.getOrNull()
            if (info != null && DaemonClient.isCurrent(info)) return Result.Ok("守护进程已在运行").also { AppLog.i(it.message) }
            AppLog.i("守护进程不是当前版本，先关闭旧进程")
            runCatching { it.shutdown() }
            val deadline = SystemClock.elapsedRealtime() + 3000
            while (DaemonClient.isAlive() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
        }

        var ok = false
        try {
            if (t.get(DebugToggles.WIFI) == 0 && !WifiState.isConnected(ctx)) {
                return fail("没有连接 Wi-Fi：系统只允许在连着 Wi-Fi 时打开无线调试。请连上 Wi-Fi 后再试")
            }
            val wifiTemp = t.turnOnTemporarily(DebugToggles.WIFI)
            // 只在确知 USB 调试是关的时候临时打开；系统隐藏了状态（Android 17 起）就不碰，守护进程起来后由 keepAliveWith 按真实值处理
            if (wifiTemp && t.state(DebugToggles.USB) == 0) t.turnOnTemporarily(DebugToggles.USB)
            if (wifiTemp && !waitWirelessDebugging(t, interactive)) {
                return fail("系统没有打开无线调试。若出现「允许在此网络上使用无线调试」弹窗，请点允许（建议勾选「始终允许」）后重试")
            }

            val ports = AdbMdns.discoverPorts(ctx, AdbMdns.CONNECT, 12_000)
            if (ports.isEmpty()) return fail("没找到无线调试端口。请在开发者选项里把「无线调试」关掉再打开，然后重试")

            MotoAdbManager.reset()
            var adb = MotoAdbManager.get(ctx)
            var port = -1
            for (p in ports) {
                try {
                    if (adb.connect("127.0.0.1", p) || adb.isConnected) { port = p; break }
                } catch (e: AdbPairingRequiredException) {
                    Pairing.markUnpaired(ctx)
                    return fail("还没有配对，或配对已失效：请打开 MotoDeck 点「去配对」")
                } catch (e: Exception) {
                    AppLog.e("127.0.0.1:$p 连接失败", e)
                    MotoAdbManager.reset(); adb = MotoAdbManager.get(ctx)
                }
            }
            if (port < 0) return fail("连不上本机的无线调试。请在开发者选项里把「无线调试」关掉再打开，然后重试")
            AppLog.i("✅ adb 自连成功 127.0.0.1:$port")

            if (!t.canWrite()) {
                AppLog.i("授予自己 WRITE_SECURE_SETTINGS：" +
                    shellWithTimeout(adb, "pm grant ${ctx.packageName} android.permission.WRITE_SECURE_SETTINGS && echo granted", 10_000))
            }
            // 以收到守护进程 Binder 为准，不依赖 shell 输出读完：开机后高负载时实测出现过命令已执行完、
            // libadb 却一直收不到流结束而永久阻塞，导致后面的开关恢复没有执行
            val out = shellWithTimeout(adb, Protocol.launchCommand(ctx.applicationInfo.uid, ctx.packageName) + debugShellSuffix, 10_000) { DaemonClient.get() != null }
            AppLog.i("拉起：$out")
            if (!DaemonClient.await(8000)) return fail("后台服务没有启动成功，请重试；还不行请到「设置 → 诊断与日志」复制日志反馈")
            val info = DaemonClient.hello()
            if (!DaemonClient.isCurrent(info)) return fail("后台服务还是旧版本，请重试；还不行请重启手机")
            ok = true
            Pairing.markPaired(ctx)
            // 自动拉起不临时打开 USB 调试：自动启动只在它本来就常开时进行（交互设计 4.6）。
            // 系统隐藏状态时靠的是用户确认，确认过时了（其实是关的）就只靠无线调试活着，并撤销确认
            if (interactive) keepAliveWith(ctx, t) else runCatching { DevSettings.rememberUsb(ctx) }
            val key = WifiState.networkKey(ctx)
            if (interactive) AutoLaunch.onManualLaunchOk(ctx, key) else key?.let { AutoLaunch.rememberNetwork(ctx, it) }
            return Result.Ok("守护进程已启动（${SystemClock.elapsedRealtime() - t0}ms）").also { AppLog.i("✅ ${it.message}") }
        } catch (e: Throwable) {
            AppLog.e("❌ 拉起失败", e)
            return Result.Failed(e.message ?: e.toString())
        } finally {
            // 先恢复开关，再断开 adb：断开（libadb close 会 join 连接线程）万一卡住，也不影响开关恢复
            if (ok) t.restore(DebugToggles.WIFI) else t.restoreAll()
            closeAdbWithTimeout(5_000)
            AppLog.i("结束，用时 ${SystemClock.elapsedRealtime() - t0}ms。${t.describe()}，守护进程${if (DaemonClient.isAlive()) "存活" else "未运行"}")
        }
    }

    /**
     * 写 adb_wifi_enabled=1 后，系统会在未受信任的网络上弹确认框并把它改回 0（白皮书 8.4，未实测）。
     * 交互模式下最多等 60 秒让用户点允许。
     */
    private fun waitWirelessDebugging(t: DebugToggles, interactive: Boolean): Boolean {
        SystemClock.sleep(1500)
        if (t.get(DebugToggles.WIFI) == 1) return true
        AppLog.i("无线调试被系统改回关闭：可能正在弹出「允许在此网络上使用无线调试」确认框")
        if (!interactive) return false
        val deadline = SystemClock.elapsedRealtime() + 60_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (t.get(DebugToggles.WIFI) == 1) { AppLog.i("用户已允许，继续"); return true }
            SystemClock.sleep(500)
        }
        return false
    }

    /**
     * USB 保活（白皮书 8.3 第四行、交互设计 4.2）：守护进程只靠无线调试活着时，离开 Wi‑Fi 系统会关掉无线调试、
     * 守护进程随之退出。这里临时打开 USB 调试并记账，停止服务（或守护进程退出）时关回。
     * 不改无线调试：用户自己打开的无线调试保持原样（交互设计 Q3 待确认）。
     * @return 是否打开了；USB 调试本来就开着、或没有权限时返回 false
     */
    @Synchronized
    fun keepAlive(ctx: Context): Boolean = keepAliveWith(ctx, DebugToggles(ctx))

    private fun keepAliveWith(ctx: Context, t: DebugToggles): Boolean {
        if (!DaemonClient.isAlive()) return false
        // 系统对应用隐藏 USB 调试状态时（Android 17 起），把守护进程读到的真实值记下，开机时没有守护进程也能用
        runCatching { DevSettings.rememberUsb(ctx) }.onFailure { AppLog.e("记录 USB 调试状态失败", it) }
        // 拉起已经成功，这里出错不能让整次拉起算失败
        return runCatching { t.turnOnTemporarily(DebugToggles.USB) }
            .onFailure { AppLog.e("USB 保活失败", it) }.getOrDefault(false)
    }

    /** USB 调试是不是 App 临时打开的（自动启动要求用户自己常开它，交互设计 4.6）。 */
    fun usbIsTemporary(ctx: Context): Boolean = DebugToggles(ctx).pending(DebugToggles.USB)

    /** 「设为常开」：App 临时打开的 USB 调试交给用户，停止服务时不再关回。 */
    @Synchronized
    fun adoptUsb(ctx: Context) {
        DebugToggles(ctx).forget(DebugToggles.USB)
        // 系统隐藏 USB 调试状态时，开机自动启动靠这份确认判断它是常开的
        RunChecks.confirm(ctx, RunChecks.Id.USB_DEBUG)
    }

    /**
     * 守护进程意外退出（不是 [stop]）后：等一会儿看是不是马上被重新拉起（如 App 升级），
     * 没有就把临时打开的 USB 调试关回，不让它一直开着。
     */
    fun onDaemonDied(ctx: Context) {
        Thread({
            synchronized(this) {
                val t = DebugToggles(ctx)
                if (!t.pending(DebugToggles.USB)) return@Thread
                // 退出时 USB 调试已经是关的（多半是用户自己关的）：立刻销账，以用户为准；
                // 不能等 8 秒后再看，那时用户可能又自己打开了，会被我们误关
                // 读不到（系统隐藏、守护进程已退出）时照常等，8 秒后按账关回
                if (t.state(DebugToggles.USB) == 0) { t.restore(DebugToggles.USB, 0); return@Thread }
                if (DaemonClient.await(8000)) return@Thread
                AppLog.i("守护进程已退出，关回临时打开的 USB 调试")
                t.restore(DebugToggles.USB)
            }
        }, "usb-restore").apply { isDaemon = true }.start()
    }

    /** 停止守护进程并恢复账上剩下的开关（USB 调试）。本次开机内不再自动拉起。 */
    @Synchronized
    fun stop(ctx: Context) {
        AutoLaunch.markUserStopped(ctx)
        // 停之前让守护进程读一次 USB 调试的真实值：停了以后系统隐藏状态时就读不到了
        val usbReal = DaemonClient.globalSetting(DebugToggles.USB)
        DaemonClient.get()?.let {
            runCatching { it.shutdown() }
            val deadline = SystemClock.elapsedRealtime() + 3000
            while (DaemonClient.isAlive() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
        }
        AppLog.i("守护进程${if (DaemonClient.isAlive()) "仍在运行" else "已停止"}")
        val t = DebugToggles(ctx)
        t.restore(DebugToggles.WIFI)
        t.restore(DebugToggles.USB, usbReal)
    }

    /**
     * App 启动时补恢复上次中途退出没恢复的开关（与 launch 共用一把锁，不会关掉正在进行的拉起）。
     * 无线调试只在拉起过程中需要，账上有就无条件关回；USB 调试守护进程活着要靠它，只在守护进程不在时恢复。
     */
    @Synchronized
    fun recoverOnStart(ctx: Context) {
        DevSettings.fixOldJournal(ctx)
        val t = DebugToggles(ctx)
        if (t.pending(DebugToggles.WIFI)) {
            AppLog.i("发现上次未恢复的无线调试，补恢复")
            t.restore(DebugToggles.WIFI)
        }
        if (!t.pending(DebugToggles.USB)) return
        if (DaemonClient.await(3500)) return
        AppLog.i("发现上次未恢复的 USB 调试，且守护进程不在，补恢复")
        t.restore(DebugToggles.USB)
    }

    /** 只给 debug 测试入口用：追加到拉起命令后面，模拟 shell 输出迟迟不结束。 */
    @Volatile @JvmStatic var debugShellSuffix: String = ""

    private fun closeAdbWithTimeout(timeoutMs: Long) {
        val th = Thread({ runCatching { MotoAdbManager.reset() } }, "adb-close").apply { isDaemon = true; start() }
        th.join(timeoutMs)
        if (th.isAlive) AppLog.i("⚠️ ${timeoutMs / 1000} 秒内没断开 adb 连接，不再等待")
    }

    private fun fail(msg: String): Result = Result.Failed(msg).also { AppLog.i("❌ $msg") }

    /**
     * 读 shell 输出最多等 timeoutMs；[enough] 成立（如已收到守护进程 Binder）后最多再等 1 秒。
     * 不等了就返回，之后断开 adb 连接会让读线程退出。
     */
    private fun shellWithTimeout(adb: MotoAdbManager, cmd: String, timeoutMs: Long, enough: () -> Boolean = { false }): String {
        val result = java.util.concurrent.FutureTask { shell(adb, cmd) }
        Thread(result, "adb-shell").apply { isDaemon = true }.start()
        var deadline = SystemClock.elapsedRealtime() + timeoutMs
        var graceSet = false
        while (!result.isDone && SystemClock.elapsedRealtime() < deadline) {
            if (!graceSet && enough()) { deadline = minOf(deadline, SystemClock.elapsedRealtime() + 1000); graceSet = true }
            SystemClock.sleep(50)
        }
        if (!result.isDone) {
            AppLog.i("⚠️ 没读完 shell 输出（${if (graceSet) "守护进程已就绪" else "${timeoutMs / 1000} 秒超时"}），继续")
            return "（输出未读完）"
        }
        return try {
            result.get().trim()
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
    }

    private fun shell(adb: MotoAdbManager, cmd: String): String {
        adb.openStream("shell:$cmd").use { s ->
            val input = s.openInputStream()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            val deadline = SystemClock.elapsedRealtime() + 15_000
            try {
                while (SystemClock.elapsedRealtime() < deadline) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            } catch (e: IOException) {
                // libadb：对端关闭后再 read 会抛 "Stream closed."，已读到的就是全部输出
                if (e.message?.startsWith("Stream closed") != true) throw e
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }
}
