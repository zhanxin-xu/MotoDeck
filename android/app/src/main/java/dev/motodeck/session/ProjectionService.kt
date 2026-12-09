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
import dev.motodeck.cluster.ClusterSession
import dev.motodeck.cluster.link.EasyConnBleLink
import dev.motodeck.cluster.vehicle.VehicleProfile
import dev.motodeck.launch.AppLog
import dev.motodeck.ui.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 投屏期间的前台服务：持有 DisplaySession（以及投到仪表时的 ClusterSession），
 * App 退到后台、锁屏时帧继续进来并送往仪表。
 */
class ProjectionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "投屏", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val s = current.value
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_mapmode)
            .setContentTitle("MotoDeck 投屏中")
            .setContentText(cluster.value?.let { "仪表：${it.vehicle.title}" }
                ?: s?.let { "虚拟屏 ${it.displayId}：${it.width}x${it.height}" } ?: "准备中")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (s == null) stopSelf()
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "projection"
        private const val NOTIF_ID = 3

        private val _current = MutableStateFlow<DisplaySession?>(null)
        val current: StateFlow<DisplaySession?> = _current.asStateFlow()
        private val _cluster = MutableStateFlow<ClusterSession?>(null)
        val cluster: StateFlow<ClusterSession?> = _cluster.asStateFlow()

        /**
         * 投到仪表：按车辆配置建虚拟屏并启动 App，再连接仪表。在后台线程调用。
         * 仪表会话结束（断线、失败）时虚拟屏一起结束。
         */
        @Synchronized
        fun startCluster(ctx: Context, vehicle: VehicleProfile, device: EasyConnBleLink.Device, component: String, landscape: Boolean) {
            val vd = vehicle.virtualDisplay
            start(ctx, component, landscape, vd.width, vd.height, vd.dpi, captureFrames = true)
            val display = _current.value ?: return
            lateinit var session: ClusterSession
            session = ClusterSession(ctx, vehicle, device, display) { reason ->
                AppLog.i("仪表投屏结束：$reason")
                Thread({ stopIfCurrent(ctx, session) }, "cluster-stop").start()
            }
            _cluster.value = session
            session.start()
        }

        @Synchronized
        private fun stopIfCurrent(ctx: Context, session: ClusterSession) {
            if (_cluster.value === session) stop(ctx)
        }

        /** 在后台线程调用。 */
        @Synchronized
        fun start(
            ctx: Context, component: String, landscape: Boolean, width: Int = 1280, height: Int = 720, dpi: Int = 160,
            captureFrames: Boolean = false,
        ) {
            stop(ctx)
            val s = DisplaySession(width, height, dpi)
            // 要在 App 上屏之前打开：画面静止后虚拟屏不再出帧，晚开就拿不到第一帧
            s.captureFrames = captureFrames
            try {
                s.start(component, landscape)
            } catch (t: Throwable) {
                AppLog.e("❌ 投屏启动失败", t)
                runCatching { s.stop() }
                return
            }
            _current.value = s
            ctx.startForegroundService(Intent(ctx, ProjectionService::class.java))
        }

        @Synchronized
        fun stop(ctx: Context) {
            _cluster.value?.let { c -> _cluster.value = null; c.stop() }
            val s = _current.value ?: return
            _current.value = null
            s.stop()
            ctx.stopService(Intent(ctx, ProjectionService::class.java))
        }
    }
}
