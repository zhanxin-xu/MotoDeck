// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.m0;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;

import dev.motodeck.m0.daemon.DaemonMain;

/**
 * 接收守护进程送来的 Binder。接收器是 exported 的，任何 App 都能发广播过来，
 * 所以必须校验发送方 uid：守护进程发送时开启了 BroadcastOptions.setShareIdentityEnabled(true)，
 * 这里 getSentFromUid() 才能拿到真实 uid（API 34+），只接受 shell(2000)。
 */
public class DaemonBinderReceiver extends BroadcastReceiver {
    private static final int SHELL_UID = 2000;

    @Override public void onReceive(Context context, Intent intent) {
        AppLog.init(context);
        int from = getSentFromUid();
        if (from != SHELL_UID) {
            AppLog.i("拒绝来自 uid=" + from + " 的 Binder 广播（只接受 shell 2000）");
            return;
        }
        Bundle b = intent.getBundleExtra(DaemonMain.EXTRA_BUNDLE);
        IBinder binder = b == null ? null : b.getBinder(DaemonMain.EXTRA_BINDER);
        if (binder != null) DaemonClient.onBinder(binder);
    }
}
