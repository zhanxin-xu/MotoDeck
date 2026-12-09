// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.client

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import dev.motodeck.launch.AppLog
import dev.motodeck.protocol.Protocol

/**
 * 接收守护进程送来的 Binder。接收器必须 exported，任何 App 都能发广播过来，
 * 所以校验发送方 uid 必须是 shell(2000)：守护进程发送时开启了 setShareIdentityEnabled(true)。
 */
class DaemonBinderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val from = sentFromUid
        if (from != SHELL_UID) {
            AppLog.i("拒绝来自 uid=$from 的 Binder 广播（只接受 shell 2000）")
            return
        }
        val bundle: Bundle? = intent.getBundleExtra(Protocol.EXTRA_BUNDLE)
        val binder = bundle?.getBinder(Protocol.EXTRA_BINDER) ?: return
        // 握手是一次 Binder 调用，不放在主线程
        val pending = goAsync()
        Thread {
            try { DaemonClient.onBinder(binder) } finally { pending.finish() }
        }.start()
    }

    private companion object {
        const val SHELL_UID = 2000
    }
}
