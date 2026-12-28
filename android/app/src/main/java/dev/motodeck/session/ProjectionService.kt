// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import dev.motodeck.client.DaemonClient
import dev.motodeck.cluster.ClusterSession
import dev.motodeck.cluster.link.ClusterDevice
import dev.motodeck.cluster.link.ClusterLinks
import dev.motodeck.cluster.vehicle.DisplaySpec
import dev.motodeck.cluster.vehicle.VehicleProfile
import dev.motodeck.launch.AppLog
import dev.motodeck.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/**
 * 虚拟屏存在期间的前台服务（交互设计 5.5）：虚拟屏跟着本进程走，进程被系统杀掉虚拟屏就没了，
 * 所以只要有虚拟屏就常驻一条低优先级通知。虚拟屏与仪表会话的生命周期分开：
 * 仪表断开（熄火、失败）时虚拟屏和上面的应用保留，只有「关闭虚拟屏」、停止后台服务或守护进程退出时才释放。
 */
class ProjectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "虚拟屏", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIF_ID, build(current.value, cluster.value, null), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        observe()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observe() {
        val clusterState = cluster.flatMapLatest { it?.state ?: flowOf(null) }
        scope.launch {
            combine(current, cluster, clusterState, screenApp, lastEnd) { d, c, s, _, _ -> Triple(d, c, s) }.collect { (d, c, s) ->
                if (d == null) { stopSelf(); return@collect }
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, build(d, c, s))
            }
        }
        // 守护进程退出时它建的屏已被释放，本地也跟着结束
        scope.launch {
            DaemonClient.state.collect { if (it == null && current.value != null) Thread({ closeDisplay(this@ProjectionService) }, "vd-close").start() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DETACH -> Thread({ detachCluster() }, "cluster-detach").start()
            ACTION_CONNECT -> Thread({ runCatching { dev.motodeck.garage.ClusterConnect.connectCurrent(this) }.onFailure { AppLog.e("连接仪表失败", it) } }, "cluster-connect").start()
            ACTION_CLOSE -> Thread({ runCatching { clearLastEnd(); closeDisplay(this) }.onFailure { AppLog.e("关闭虚拟屏失败", it) } }, "vd-close").start()
            ACTION_REOPEN -> Thread({ runCatching { reopen(this) }.onFailure { AppLog.e("放回虚拟屏失败", it) } }, "vd-reopen").start()
        }
        if (current.value == null) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun closeAction() = Notification.Action.Builder(null, "关闭虚拟屏",
        PendingIntent.getService(this, 4, Intent(this, ProjectionService::class.java).setAction(ACTION_CLOSE), PendingIntent.FLAG_IMMUTABLE)).build()

    private fun build(d: DisplaySession?, c: ClusterSession?, clusterState: String?): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val appName = app.value?.let { label(this, it) }
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(dev.motodeck.R.drawable.ic_stat_motodeck)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        val reopen = PendingIntent.getService(this, 2, Intent(this, ProjectionService::class.java).setAction(ACTION_REOPEN), PendingIntent.FLAG_IMMUTABLE)
        val black = if (c != null) "，仪表现在是黑屏" else ""
        // 虚拟屏空了最要紧（投屏中仪表会黑屏），放在第一位（交互设计 5.6）
        when (val sa = screenApp.value) {
            is ScreenApp.MovedToPhone -> return b.setContentTitle("${label(this, sa.component)}已切到手机上$black")
                .setContentText(c?.vehicle?.title ?: "点「放回仪表」把它移回虚拟屏")
                .addAction(Notification.Action.Builder(null, "放回仪表", reopen).build()).apply { if (c == null) addAction(closeAction()) }.build()
            is ScreenApp.Exited -> return b.setContentTitle("${label(this, sa.component)}已退出$black")
                .setContentText(c?.vehicle?.title ?: "虚拟屏上没有应用")
                .addAction(Notification.Action.Builder(null, "重新打开", reopen).build()).apply { if (c == null) addAction(closeAction()) }.build()
            else -> {}
        }
        val connect = PendingIntent.getService(this, 3, Intent(this, ProjectionService::class.java).setAction(ACTION_CONNECT), PendingIntent.FLAG_IMMUTABLE)
        // 没连仪表时随时能关掉虚拟屏（上面的应用退出、通知消失）
        val close = closeAction()
        val end = lastEnd.value
        if (c == null && end != null && end.projecting) {
            // 投屏中仪表断开（如熄火）：虚拟屏和应用保留，一键按地址重连（交互设计 5.5、E14b）
            return b.setContentTitle((if (end.reconnectFailed) "没连上仪表。" else "仪表已断开。") +
                (if (end.end.reason == ClusterLinks.WIFI_OFF) ClusterLinks.WIFI_OFF else end.vehicle.link.prepareHint))
                .setContentText(listOfNotNull(end.vehicle.title, appName).joinToString(" · "))
                .addAction(Notification.Action.Builder(null, "重新连接", connect).build()).addAction(close).build()
        }
        if (c != null) {
            b.setContentTitle(clusterState ?: "连接 ${c.vehicle.title}…")
                .setContentText(listOfNotNull(c.vehicle.title, appName).joinToString(" · "))
                .addAction(Notification.Action.Builder(null, "断开",
                    PendingIntent.getService(this, 1, Intent(this, ProjectionService::class.java).setAction(ACTION_DETACH), PendingIntent.FLAG_IMMUTABLE)).build())
        } else {
            b.setContentTitle("MotoDeck · 虚拟屏" + (appName?.let { "：$it" } ?: ""))
                .setContentText(d?.let { "${it.width}×${it.height}，未连接仪表" } ?: "准备中")
            if (dev.motodeck.garage.Garage.current != null) b.addAction(Notification.Action.Builder(null, "连接仪表", connect).build())
            b.addAction(close)
        }
        return b.build()
    }

    companion object {
        private const val CHANNEL = "projection"
        private const val NOTIF_ID = 3
        private const val ACTION_DETACH = "dev.motodeck.action.DETACH_CLUSTER"
        private const val ACTION_REOPEN = "dev.motodeck.action.REOPEN_APP"
        private const val ACTION_CONNECT = "dev.motodeck.action.CONNECT_CLUSTER"
        private const val ACTION_CLOSE = "dev.motodeck.action.CLOSE_DISPLAY"
        private const val POLL_MS = 2000L

        /**
         * 没连仪表时虚拟屏用多大（交互设计 5.4）：有当前车辆就按这台车的仪表建（和上车后看到的一样，连上时不用再调整）；
         * 没有车就用仪表常见的 16:9（1280×720），按同一条规则算（手机 dpi、最短边 [DisplaySpec.TARGET_SW_DP]）。
         * 也试过按手机横屏比例（约 2.18:1），但那不是仪表会有的比例。
         */
        fun defaultSpec(@Suppress("UNUSED_PARAMETER") ctx: Context): DisplaySpec {
            dev.motodeck.garage.Garage.current?.profile?.let { return it.virtualDisplay }
            return DisplaySpec.forCluster(1280, 720, null)
        }

        private val _current = MutableStateFlow<DisplaySession?>(null)
        val current: StateFlow<DisplaySession?> = _current.asStateFlow()
        private val _cluster = MutableStateFlow<ClusterSession?>(null)
        val cluster: StateFlow<ClusterSession?> = _cluster.asStateFlow()

        /**
         * 上一次仪表会话怎么结束的；新会话开始或用户「结束投屏」时清掉。
         * [projecting]：仍处在"投屏中仪表断开"——这次出过画面，或这次是断开后对同一台车的重新连接（失败了也还在这个状态，
         * 继续显示「重新连接」，而不是退回「未连接」）。
         */
        data class LastEnd(val vehicle: VehicleProfile, val end: ClusterSession.End, val projecting: Boolean = end.everStreamed) {
            /** 断开后点了「重新连接」但没连上。 */
            val reconnectFailed get() = projecting && !end.everStreamed
        }
        private val _lastEnd = MutableStateFlow<LastEnd?>(null)
        val lastEnd: StateFlow<LastEnd?> = _lastEnd.asStateFlow()
        /** 虚拟屏上最近一个应用（组件名）：打开的，或轮询看到的前台应用。 */
        private val _app = MutableStateFlow<String?>(null)
        val app: StateFlow<String?> = _app.asStateFlow()
        private val landscapeByPackage = HashMap<String, Boolean>()

        private val _screenApp = MutableStateFlow<ScreenApp>(ScreenApp.None)
        /** 虚拟屏上应用的状态，每 2 秒向守护进程查询一次（交互设计 5.6、E15、E19）。 */
        val screenApp: StateFlow<ScreenApp> = _screenApp.asStateFlow()
        @Volatile private var poller: Thread? = null

        fun label(ctx: Context, component: String): String = runCatching {
            val pm = ctx.packageManager
            pm.getApplicationInfo(component.substringBefore('/'), 0).loadLabel(pm).toString()
        }.getOrDefault(component.substringBefore('/'))

        /** 确保有虚拟屏：没有就按 [spec] 建，有就就地调整到 [spec]（不重建、不关应用）。在后台线程调用。 */
        @Synchronized
        fun ensureDisplay(ctx: Context, wanted: DisplaySpec? = null): DisplaySession {
            val spec = wanted ?: defaultSpec(ctx)
            _current.value?.let { it.resize(spec); return it }
            val s = DisplaySession(spec)
            try {
                s.create()
            } catch (t: Throwable) {
                runCatching { s.stop() }
                throw t
            }
            _current.value = s
            ctx.startForegroundService(Intent(ctx, ProjectionService::class.java))
            startPolling(ctx.applicationContext, s)
            return s
        }

        /** 在虚拟屏上打开（或切到）一个应用；没有虚拟屏就先按 [spec] 建。在后台线程调用。 */
        @Synchronized
        fun openApp(ctx: Context, component: String, landscape: Boolean, spec: DisplaySpec? = null) {
            val s = _current.value ?: ensureDisplay(ctx, spec)
            synchronized(landscapeByPackage) { landscapeByPackage[component.substringBefore('/')] = landscape }
            s.launch(component, landscape)
            _app.value = component
            _screenApp.value = ScreenApp.Showing(component)
        }

        /**
         * 连接仪表：虚拟屏没有就按车辆配置建，有就调整到仪表分辨率；
         * 虚拟屏上没有前台应用时自动打开 [defaultApp]，若之前的应用被切回手机或已退出则自动拉回，避免仪表黑屏。
         * 仪表会话结束（断线、失败）时只清掉会话，虚拟屏和应用保留。在后台线程调用。
         */
        @Synchronized
        fun attachCluster(
            ctx: Context, vehicle: VehicleProfile, device: ClusterDevice, defaultApp: String?, landscape: Boolean,
            onStreaming: () -> Unit = {},
        ) {
            detachCluster()
            val resuming = _lastEnd.value?.let { it.projecting && it.vehicle.id == vehicle.id } == true
            _lastEnd.value = null
            val display = ensureDisplay(ctx, vehicle.virtualDisplay)
            ensureAppOnDisplay(ctx, display, defaultApp, landscape)
            lateinit var session: ClusterSession
            session = ClusterSession(ctx, vehicle, device, display, onStreaming) { end ->
                AppLog.i("仪表投屏结束：${end.reason}（虚拟屏保留）")
                synchronized(this) {
                    if (_cluster.value === session) {
                        _lastEnd.value = LastEnd(vehicle, end, projecting = end.everStreamed || resuming)
                        _cluster.value = null
                    }
                }
            }
            _cluster.value = session
            session.start()
        }

        private fun ensureAppOnDisplay(ctx: Context, display: DisplaySession, defaultApp: String?, landscape: Boolean) {
            val top = if (display.displayId >= 0) runCatching { DaemonClient.get()?.getTopActivity(display.displayId) }.getOrNull() else null
            val screenEmpty = if (top != null) top.isEmpty() else _screenApp.value !is ScreenApp.Showing
            when {
                _app.value == null && defaultApp != null -> openApp(ctx, defaultApp, landscape)
                screenEmpty && _app.value != null -> reopen(ctx)
                screenEmpty && defaultApp != null -> openApp(ctx, defaultApp, landscape)
            }
        }

        /** 仅 debug：模拟"投屏中仪表断开"，检查界面与通知（没有实车时）。 */
        fun debugSetLastEnd(v: LastEnd?) { _lastEnd.value = v }

        /** 「结束投屏」：仪表已断开时不再提示重新连接。 */
        fun clearLastEnd() { _lastEnd.value = null }

        /** 断开仪表，虚拟屏保留。 */
        @Synchronized
        fun detachCluster() {
            _cluster.value?.let { c -> _cluster.value = null; c.stop() }
        }

        /** 「放回仪表」/「重新打开」：再在虚拟屏上启动一次；应用在手机上时系统会把整个任务移过来。 */
        fun reopen(ctx: Context) {
            val c = _app.value ?: return
            val landscape = synchronized(landscapeByPackage) { landscapeByPackage[c.substringBefore('/')] } ?: true
            openApp(ctx, c, landscape)
        }

        private fun startPolling(ctx: Context, s: DisplaySession) {
            poller = Thread({
                var emptyPolls = 0
                while (_current.value === s) {
                    runCatching { poll(s, ++emptyPolls) }.onSuccess { if (it) emptyPolls = 0 }
                    try { Thread.sleep(POLL_MS) } catch (_: InterruptedException) { break }
                }
            }, "vd-top-poll").apply { isDaemon = true; start() }
        }

        /** 返回 true 表示虚拟屏上有应用。连续两次（约 4 秒）为空才判定，避开应用启动、兼容开关重启时的空档。 */
        private fun poll(s: DisplaySession, emptyPolls: Int): Boolean {
            val d = DaemonClient.get() ?: return true
            if (s.displayId < 0) return true
            val top = d.getTopActivity(s.displayId)
            if (top.isNotEmpty()) {
                if (_app.value != top) _app.value = top
                _screenApp.value = ScreenApp.Showing(top)
                return true
            }
            val last = _app.value
            if (last == null) { _screenApp.value = ScreenApp.None; return false }
            if (emptyPolls < 2) return false
            val onPhone = d.getTopActivity(0).substringBefore('/') == last.substringBefore('/')
            val next = if (onPhone) ScreenApp.MovedToPhone(last) else ScreenApp.Exited(last)
            if (_screenApp.value != next) {
                _screenApp.value = next
                AppLog.i(if (onPhone) "虚拟屏空了：${last.substringBefore('/')} 被移到了手机上" else "虚拟屏空了：${last.substringBefore('/')} 已退出")
            }
            return false
        }

        /** 关闭虚拟屏（连同仪表会话）；上面的应用随屏释放。 */
        @Synchronized
        fun closeDisplay(ctx: Context) {
            detachCluster()
            _lastEnd.value = null
            val s = _current.value ?: return
            _current.value = null
            _app.value = null
            _screenApp.value = ScreenApp.None
            poller?.interrupt(); poller = null
            s.stop()
            ctx.stopService(Intent(ctx, ProjectionService::class.java))
        }
    }
}

/** 虚拟屏上应用的状态。 */
sealed interface ScreenApp {
    data object None : ScreenApp
    data class Showing(val component: String) : ScreenApp
    /** 用户在手机上打开了同一个应用，任务被整个移到了手机上，虚拟屏变空（交互设计 5.6、E19）。 */
    data class MovedToPhone(val component: String) : ScreenApp
    /** 应用退出或崩溃（E15）。 */
    data class Exited(val component: String) : ScreenApp
}
