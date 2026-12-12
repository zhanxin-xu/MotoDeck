// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.garage

import android.content.Context
import dev.motodeck.cluster.link.ClusterDevice
import dev.motodeck.cluster.vehicle.VehicleProfile
import dev.motodeck.dock.QuickApps
import dev.motodeck.launch.AppLog
import dev.motodeck.session.ProjectionService

/** 连接仪表的几种入口（交互设计 7.3），都走 [ProjectionService.attachCluster]。 */
object ClusterConnect {
    /** 连当前车辆：按绑定的仪表地址直连，不扫描（主界面「连接仪表」「重新连接」、通知按钮）。在后台线程调用。 */
    fun connectCurrent(ctx: Context, onStreaming: () -> Unit = {}) {
        val v = Garage.current ?: return AppLog.i("还没有车，不能连接仪表")
        val profile = v.profile ?: return AppLog.i("车型 ${v.modelId} 已不受支持")
        attach(ctx, profile, v.device) {
            Garage.touch(v.id)
            if (ProjectionService.cluster.value?.thinkerActivated == true) Garage.markThinkerActivated(v.id)
            onStreaming()
        }
    }

    /** 添加车辆或重新绑定：用扫描选中的仪表连接，出画面后由调用方保存。在后台线程调用。 */
    fun attach(ctx: Context, profile: VehicleProfile, device: ClusterDevice, onStreaming: () -> Unit) {
        val default = QuickApps.default
        val component = default?.let { QuickApps.launchComponent(ctx, it.pkg) }
        val compat = default?.let { QuickApps.wantsCompat(it.pkg, profile.virtualDisplay) } ?: false
        ProjectionService.attachCluster(ctx, profile, device, component, compat, onStreaming)
    }
}
