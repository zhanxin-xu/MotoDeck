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
import dev.motodeck.launch.AppLog
import dev.motodeck.ui.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 投屏期间的前台服务：持有 DisplaySession，App 退到后台、锁屏时帧继续进来（M2 起继续送往仪表）。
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
            .setContentText(s?.let { "虚拟屏 ${it.displayId}：${it.width}x${it.height}" } ?: "准备中")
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

        /** 在后台线程调用。 */
        @Synchronized
        fun start(ctx: Context, component: String, landscape: Boolean, width: Int = 1280, height: Int = 720, dpi: Int = 160) {
            stop(ctx)
            val s = DisplaySession(width, height, dpi)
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
            val s = _current.value ?: return
            _current.value = null
            s.stop()
            ctx.stopService(Intent(ctx, ProjectionService::class.java))
        }
    }
}
