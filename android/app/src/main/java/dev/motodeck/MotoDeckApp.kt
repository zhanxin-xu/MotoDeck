// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck

import android.app.Application
import android.content.res.Configuration
import dev.motodeck.cluster.vehicle.DisplaySpec
import dev.motodeck.client.DaemonClient
import dev.motodeck.launch.AppLog
import dev.motodeck.launch.Launcher

class MotoDeckApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DisplaySpec.hostDpi = resources.configuration.densityDpi
        AppLog.init(this)
        DaemonClient.init(this)
        dev.motodeck.garage.Garage.init(this)
        dev.motodeck.check.RunChecks.migrate(this)
        dev.motodeck.dock.QuickApps.load(this)
        Thread({ runCatching { Launcher.recoverOnStart(this) } }, "recover").start()
    }

    /** 用户改了手机的显示大小时跟着变：虚拟屏 dpi 要与手机主屏一致（见 [DisplaySpec.hostDpi]）。 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        DisplaySpec.hostDpi = newConfig.densityDpi
    }
}
