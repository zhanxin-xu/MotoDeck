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
import dev.motodeck.cluster.link.EasyConnBleLink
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
            combine(current, cluster, clusterState, app) { d, c, s, _ -> Triple(d, c, s) }.collect { (d, c, s) ->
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
        }
        if (current.value == null) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun build(d: DisplaySession?, c: ClusterSession?, clusterState: String?): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val appName = app.value?.let { label(this, it) }
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_mapmode)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (c != null) {
            b.setContentTitle(clusterState ?: "连接 ${c.vehicle.title}…")
                .setContentText(listOfNotNull(c.vehicle.title, appName).joinToString(" · "))
                .addAction(Notification.Action.Builder(null, "断开",
                    PendingIntent.getService(this, 1, Intent(this, ProjectionService::class.java).setAction(ACTION_DETACH), PendingIntent.FLAG_IMMUTABLE)).build())
        } else {
            b.setContentTitle("MotoDeck · 虚拟屏" + (appName?.let { "：$it" } ?: ""))
                .setContentText(d?.let { "${it.width}×${it.height}，未连接仪表" } ?: "准备中")
        }
        return b.build()
    }

    companion object {
        private const val CHANNEL = "projection"
        private const val NOTIF_ID = 3
        private const val ACTION_DETACH = "dev.motodeck.action.DETACH_CLUSTER"

        /** 没有车时的默认尺寸：方便在手机上用（交互设计 5.4）。 */
        val PHONE_DISPLAY = DisplaySpec(1280, 720, 160)

        private val _current = MutableStateFlow<DisplaySession?>(null)
        val current: StateFlow<DisplaySession?> = _current.asStateFlow()
        private val _cluster = MutableStateFlow<ClusterSession?>(null)
        val cluster: StateFlow<ClusterSession?> = _cluster.asStateFlow()
        /** 最近一次在虚拟屏上打开的应用（组件名）。 */
        private val _app = MutableStateFlow<String?>(null)
        val app: StateFlow<String?> = _app.asStateFlow()

        fun label(ctx: Context, component: String): String = runCatching {
            val pm = ctx.packageManager
            pm.getApplicationInfo(component.substringBefore('/'), 0).loadLabel(pm).toString()
        }.getOrDefault(component.substringBefore('/'))

        /** 确保有虚拟屏：没有就按 [spec] 建，有就就地调整到 [spec]（不重建、不关应用）。在后台线程调用。 */
        @Synchronized
        fun ensureDisplay(ctx: Context, spec: DisplaySpec = PHONE_DISPLAY): DisplaySession {
            _current.value?.let { it.resize(spec.width, spec.height, spec.dpi); return it }
            val s = DisplaySession(spec.width, spec.height, spec.dpi)
            try {
                s.create()
            } catch (t: Throwable) {
                runCatching { s.stop() }
                throw t
            }
            _current.value = s
            ctx.startForegroundService(Intent(ctx, ProjectionService::class.java))
            return s
        }

        /** 在虚拟屏上打开（或切到）一个应用；没有虚拟屏就先按 [spec] 建。在后台线程调用。 */
        @Synchronized
        fun openApp(ctx: Context, component: String, landscape: Boolean, spec: DisplaySpec? = null) {
            val s = _current.value ?: ensureDisplay(ctx, spec ?: PHONE_DISPLAY)
            s.launch(component, landscape)
            _app.value = component
        }

        /**
         * 连接仪表：虚拟屏没有就按车辆配置建，有就调整到仪表分辨率；没有应用时打开 [defaultApp]。
         * 仪表会话结束（断线、失败）时只清掉会话，虚拟屏和应用保留。在后台线程调用。
         */
        @Synchronized
        fun attachCluster(ctx: Context, vehicle: VehicleProfile, device: EasyConnBleLink.Device, defaultApp: String?, landscape: Boolean) {
            detachCluster()
            val display = ensureDisplay(ctx, vehicle.virtualDisplay)
            if (_app.value == null && defaultApp != null) openApp(ctx, defaultApp, landscape)
            lateinit var session: ClusterSession
            session = ClusterSession(ctx, vehicle, device, display) { reason ->
                AppLog.i("仪表投屏结束：$reason（虚拟屏保留）")
                synchronized(this) { if (_cluster.value === session) _cluster.value = null }
            }
            _cluster.value = session
            session.start()
        }

        /** 断开仪表，虚拟屏保留。 */
        @Synchronized
        fun detachCluster() {
            _cluster.value?.let { c -> _cluster.value = null; c.stop() }
        }

        /** 关闭虚拟屏（连同仪表会话）；上面的应用随屏释放。 */
        @Synchronized
        fun closeDisplay(ctx: Context) {
            detachCluster()
            val s = _current.value ?: return
            _current.value = null
            _app.value = null
            s.stop()
            ctx.stopService(Intent(ctx, ProjectionService::class.java))
        }
    }
}
