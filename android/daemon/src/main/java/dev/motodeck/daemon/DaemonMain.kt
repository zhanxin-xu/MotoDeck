// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.daemon

import android.annotation.SuppressLint
import android.app.BroadcastOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import dev.motodeck.protocol.Protocol
import java.io.File
import kotlin.system.exitProcess

/**
 * 守护进程入口。由 App 经 adb 执行（见 Protocol.launchCommand）：
 * CLASSPATH=<apk> setsid app_process /system/bin --nice-name=motodeckd dev.motodeck.daemon.DaemonMain <App uid> <App 包名>
 * 包名缺省为正式版；debug 版（dev.motodeck.debug）的进程名、目录带 "-debug"，两个版本可同时运行。
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
object DaemonMain {
    /** 本进程加载的 APK。App 升级或卸载后这个文件会消失，守护进程随之退出。 */
    val apkPath: String = System.getProperty("java.class.path").orEmpty()

    /** 服务的 App：正式版或 debug 版。 */
    lateinit var appPackage: String
        private set
    private lateinit var context: Context
    private lateinit var service: DaemonService

    @JvmStatic
    fun main(args: Array<String>) {
        val appUid = args.firstOrNull()?.toIntOrNull() ?: run {
            Dlog.i("用法：DaemonMain <App uid> [App 包名]"); exitProcess(2)
        }
        appPackage = args.getOrNull(1) ?: Protocol.APP_PACKAGE
        if (!Protocol.isAppPackage(appPackage)) { Dlog.i("不是 MotoDeck 的包名：$appPackage，退出"); exitProcess(2) }
        Dlog.i("守护进程启动 pid=${Process.myPid()} uid=${Process.myUid()} app=$appPackage appUid=$appUid protocol=${Protocol.VERSION} apk=$apkPath")
        checkAppUid(appUid)
        replacePrevious()

        Looper.prepareMainLooper()
        Workarounds.apply()
        context = FakeContext(Workarounds.systemContext())
        service = DaemonService(appUid, context)
        service.removeStaleVirtualDevice()

        Thread(::watch, "app-watcher").apply { isDaemon = true }.start()
        Looper.loop()
    }

    /** 调用方校验的前提：传入的 uid 确实属于 MotoDeck（白皮书 10.1）。 */
    private fun checkAppUid(uid: Int) {
        val pm = Class.forName("android.app.ActivityThread").getMethod("getPackageManager").invoke(null)!!
        @Suppress("UNCHECKED_CAST")
        val pkgs = pm.javaClass.getMethod("getPackagesForUid", Int::class.javaPrimitiveType).invoke(pm, uid) as Array<String>?
        if (pkgs == null || appPackage !in pkgs) {
            Dlog.i("uid $uid 不属于 $appPackage（${pkgs?.joinToString()}），退出")
            exitProcess(3)
        }
    }

    /** 同一时间只保留一个守护进程：结束 pid 文件里记录的旧进程。 */
    private fun replacePrevious() {
        val pidFile = File(Protocol.pidFile(appPackage))
        runCatching {
            pidFile.parentFile?.mkdirs()
            val old = pidFile.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull()
            if (old != null && old != Process.myPid()) {
                val cmd = File("/proc/$old/cmdline")
                if (cmd.exists() && cmd.readText().substringBefore('\u0000') == Protocol.niceName(appPackage)) {
                    Process.killProcess(old)
                    Dlog.i("结束旧守护进程 pid=$old")
                }
            }
            pidFile.writeText(Process.myPid().toString())
        }.onFailure { Dlog.i("pid 文件处理失败: $it") }
    }

    /**
     * 每 2 秒：App 进程（重新）出现时送 Binder；APK 不在了就退出。
     * 扫 /proc 是 M0 已验证的简单做法；以后可换成 IActivityManager 进程观察者。
     */
    private fun watch() {
        var sentTo = -1
        while (true) {
            if (apkPath.isNotEmpty() && !File(apkPath).exists()) {
                Dlog.i("APK 已被替换或卸载（$apkPath），退出")
                service.releaseEverything()
                exitProcess(0)
            }
            val pid = findAppPid()
            if (pid > 0 && pid != sentTo) {
                if (sendBinder()) sentTo = pid
            } else if (pid <= 0) {
                sentTo = -1
            }
            SystemClock.sleep(2000)
        }
    }

    private fun findAppPid(): Int {
        val procs = File("/proc").listFiles() ?: return -1
        for (p in procs) {
            val name = p.name
            if (name.isEmpty() || !name[0].isDigit()) continue
            val cmdline = runCatching { File(p, "cmdline").readBytes() }.getOrNull() ?: continue
            val end = cmdline.indexOf(0).let { if (it < 0) cmdline.size else it }
            if (String(cmdline, 0, end) == appPackage) return name.toInt()
        }
        return -1
    }

    private fun sendBinder(): Boolean = runCatching {
        val intent = Intent(Protocol.ACTION_BINDER)
            .setComponent(ComponentName(appPackage, Protocol.BINDER_RECEIVER))
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND or 0x01000000 /* FLAG_RECEIVER_INCLUDE_BACKGROUND */)
            .putExtra(Protocol.EXTRA_BUNDLE, Bundle().apply { putBinder(Protocol.EXTRA_BINDER, service) })
        // 让 App 能用 getSentFromUid() 校验发送方是 shell
        val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
        context.sendBroadcast(intent, null, options)
        Dlog.i("已向 App 发送 Binder")
    }.onFailure { Dlog.e("发送 Binder 失败", it) }.isSuccess
}
