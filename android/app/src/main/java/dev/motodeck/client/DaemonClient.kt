// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.client

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import dev.motodeck.launch.AppLog
import dev.motodeck.protocol.IMotoDeckDaemon
import dev.motodeck.protocol.Protocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 守护进程的当前状态。 */
data class DaemonInfo(val pid: Int, val uid: Int, val protocol: Int, val apk: String, val uptimeMs: Long, val displays: IntArray)

/**
 * App 侧持有守护进程 Binder。
 * 守护进程每次发现本 App 进程（重新）出现都会送来 Binder；这里握手、检查版本并感知它死亡。
 */
object DaemonClient {
    private val lock = Object()
    private var daemon: IMotoDeckDaemon? = null

    /** 交给守护进程的令牌：本进程死亡时守护进程据此释放我们建的屏。 */
    private val clientToken = Binder()

    private val _state = MutableStateFlow<DaemonInfo?>(null)
    val state: StateFlow<DaemonInfo?> = _state.asStateFlow()

    private lateinit var appContext: Context

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    internal fun onBinder(binder: IBinder) {
        val d = IMotoDeckDaemon.Stub.asInterface(binder)
        synchronized(lock) {
            if (daemon?.asBinder() == binder) return
            daemon = d
            lock.notifyAll()
        }
        runCatching {
            binder.linkToDeath({
                synchronized(lock) { if (daemon?.asBinder() == binder) daemon = null }
                _state.value = null
                AppLog.i("⚠️ 守护进程已退出")
                dev.motodeck.launch.Launcher.onDaemonDied(appContext)
            }, 0)
        }
        AppLog.i("收到守护进程 Binder")
        runCatching { hello() }.onFailure { AppLog.e("握手失败", it) }
    }

    /** 握手并检查守护进程是否运行着当前安装的 APK、协议版本是否一致。 */
    fun hello(): DaemonInfo {
        val b = require().hello(Protocol.VERSION, clientToken)
        val info = DaemonInfo(
            pid = b.getInt(Protocol.KEY_PID),
            uid = b.getInt(Protocol.KEY_UID),
            protocol = b.getInt(Protocol.KEY_PROTOCOL),
            apk = b.getString(Protocol.KEY_APK).orEmpty(),
            uptimeMs = b.getLong(Protocol.KEY_UPTIME_MS),
            displays = b.getIntArray(Protocol.KEY_DISPLAYS) ?: IntArray(0),
        )
        _state.value = info
        AppLog.i("✅ 握手：pid=${info.pid} uid=${info.uid} protocol=${info.protocol} 已运行 ${info.uptimeMs / 1000}s 屏=${info.displays.toList()}")
        if (!isCurrent(info)) AppLog.i("⚠️ 守护进程运行的不是当前版本，需要重启守护进程")
        else dev.motodeck.session.ProxyInput.onDaemonReady()
        return info
    }

    fun isCurrent(info: DaemonInfo): Boolean =
        info.protocol == Protocol.VERSION && info.apk == appContext.applicationInfo.sourceDir

    fun get(): IMotoDeckDaemon? = synchronized(lock) { daemon?.takeIf { it.asBinder().pingBinder() } }

    fun require(): IMotoDeckDaemon = get() ?: throw IllegalStateException("守护进程未运行")

    fun isAlive(): Boolean = get() != null

    /** 等守护进程送来 Binder（刚拉起，或 App 重开后守护进程 2 秒内会重发）。 */
    fun await(timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        synchronized(lock) {
            while (daemon?.asBinder()?.pingBinder() != true) {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) return false
                lock.wait(left)
            }
            return true
        }
    }
}
