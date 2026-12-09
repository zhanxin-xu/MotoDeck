// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck

import android.app.Application
import dev.motodeck.client.DaemonClient
import dev.motodeck.launch.AppLog
import dev.motodeck.launch.Launcher

class MotoDeckApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        DaemonClient.init(this)
        dev.motodeck.garage.Garage.init(this)
        dev.motodeck.check.RunChecks.migrate(this)
        dev.motodeck.dock.QuickApps.load(this)
        Thread({ runCatching { Launcher.recoverOnStart(this) } }, "recover").start()
    }
}
