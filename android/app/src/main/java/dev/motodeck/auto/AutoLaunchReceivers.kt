// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.auto

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.motodeck.launch.AppLog

/** 开机（或 App 升级后）排自动拉起任务。HyperOS 需要在安全中心给 MotoDeck 打开「自启动」才收得到。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AppLog.init(context)
        AppLog.i("收到 ${intent.action}")
        AutoLaunch.schedule(context)
    }
}

/** 连上 Wi-Fi 时由 JobScheduler 在后台执行。 */
class AutoLaunchJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        AppLog.init(this)
        Thread({
            val done = runCatching { AutoLaunch.runOnce(this, params.network) }
                .onFailure { AppLog.e("自动拉起异常", it) }
                .getOrDefault(true)
            jobFinished(params, !done)
        }, "auto-launch").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}
