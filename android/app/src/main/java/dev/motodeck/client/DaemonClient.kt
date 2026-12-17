// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.client

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Looper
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

    /**
     * 以 shell 身份读调试开关的真实值（协议版本 7 起，见 [dev.motodeck.launch.DevSettings]）。
     * 守护进程不在、还没握手、版本太旧或读不到时返回 null。旧守护进程不认识这个调用，所以先看握手的协议版本。
     *
     * 守护进程每次要起一个 settings 进程，主线程上不能等：主线程只拿缓存（没有就是 null），
     * 缓存过期就在后台重读，值变了再通知界面重检。其他线程一律现读，记账、恢复开关都靠这个，不能用旧值。
     */
    fun globalSetting(key: String): Int? {
        val info = _state.value ?: return null
        if (info.protocol < PROTOCOL_GLOBAL_SETTING) return null
        val d = get() ?: return null
        val binder = d.asBinder()
        val now = SystemClock.elapsedRealtime()
        val cached = synchronized(settingCache) { settingCache[key]?.takeIf { it.binder == binder } }
        val fresh = cached != null && now - cached.at < SETTING_CACHE_MS
        if (Looper.getMainLooper().isCurrentThread) {
            if (!fresh) refreshAsync(key, d)
            return cached?.value
        }
        return readNow(key, d)
    }

    private fun readNow(key: String, d: IMotoDeckDaemon): Int? {
        val v = runCatching { d.getGlobalSetting(key) }
            .onFailure { AppLog.i("守护进程读 $key 失败：${it.javaClass.simpleName}") }
            .getOrNull()?.takeIf { it == 0 || it == 1 } ?: return null
        synchronized(settingCache) { settingCache[key] = CachedSetting(d.asBinder(), SystemClock.elapsedRealtime(), v) }
        return v
    }

    private fun refreshAsync(key: String, d: IMotoDeckDaemon) {
        synchronized(settingCache) { if (!refreshing.add(key)) return }
        Thread({
            try {
                val before = synchronized(settingCache) { settingCache[key]?.takeIf { it.binder == d.asBinder() }?.value }
                val v = readNow(key, d)
                if (v != null && v != before) dev.motodeck.check.RunChecks.notifyChanged(refreshAsync = false)
            } finally {
                synchronized(settingCache) { refreshing.remove(key) }
            }
        }, "daemon-setting").apply { isDaemon = true }.start()
    }

    /** App 改了开关后作废缓存，界面下次重检时重读。 */
    fun forgetSetting(key: String) {
        synchronized(settingCache) { settingCache.remove(key) }
    }

    private class CachedSetting(val binder: IBinder, val at: Long, val value: Int)

    private const val PROTOCOL_GLOBAL_SETTING = 7
    private const val SETTING_CACHE_MS = 2000L
    private val settingCache = HashMap<String, CachedSetting>()
    private val refreshing = HashSet<String>()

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
