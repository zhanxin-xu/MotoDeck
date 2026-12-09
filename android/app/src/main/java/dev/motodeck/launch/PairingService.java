// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.launch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;

import dev.motodeck.ui.MainActivity;

import java.util.ArrayList;
import java.util.List;

/**
 * 配对：系统「使用配对码配对设备」弹窗必须一直开着，切走就会关闭，
 * 所以由前台服务在后台用 mDNS 找配对端口，并在通知里放一个输入框收配对码（与 Shizuku 的做法相同）。
 */
public class PairingService extends Service {
    public static final String ACTION_START = "dev.motodeck.PAIR_START";
    public static final String ACTION_CODE = "dev.motodeck.PAIR_CODE";
    static final String ACTION_REPLY = "dev.motodeck.PAIR_REPLY";
    public static final String ACTION_STOP = "dev.motodeck.PAIR_STOP";
    private static final String CHANNEL = "pairing";
    public static final String KEY_CODE = "code";
    private static final int NOTIF_ID = 1;

    private final List<Integer> pairingPorts = new ArrayList<>();
    private volatile boolean discovering;
    private volatile boolean paired;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        AppLog.init(this);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "配对", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("输入无线调试配对码");
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_CODE.equals(action)) {
            // 调试入口（debug 版 DebugCommandReceiver 转发）：直接给配对码
            String code = intent.getStringExtra(KEY_CODE);
            if (code != null) onCode(code.trim());
            return START_NOT_STICKY;
        }
        if (ACTION_REPLY.equals(action)) {
            Bundle in = RemoteInput.getResultsFromIntent(intent);
            CharSequence code = in == null ? null : in.getCharSequence(KEY_CODE);
            if (code != null) onCode(code.toString().trim());
            return START_NOT_STICKY;
        }
        startForeground(NOTIF_ID, waiting("正在寻找配对端口…", "打开「开发者选项 → 无线调试 → 使用配对码配对设备」，保持该弹窗不要关闭"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        paired = false;
        startDiscovery();
        return START_NOT_STICKY;
    }

    private void startDiscovery() {
        if (discovering) return;
        discovering = true;
        new Thread(() -> {
            long deadline = SystemClock.elapsedRealtime() + 5 * 60_000L;
            try {
                while (!paired && SystemClock.elapsedRealtime() < deadline) {
                    List<Integer> ports = AdbMdns.discoverPorts(this, AdbMdns.PAIRING, 15_000);
                    if (!ports.isEmpty()) {
                        synchronized (pairingPorts) { pairingPorts.clear(); pairingPorts.addAll(ports); }
                        AppLog.i("找到配对端口 " + ports + "，等待在通知里输入配对码");
                        notifyInput("已找到配对端口 " + ports.get(0), "在下方输入系统弹窗里的 6 位配对码（看不到输入框：设置 → 通知与控制中心 → 通知样式 改为「原生样式」）");
                        return;
                    }
                }
                if (!paired) {
                    AppLog.i("5 分钟内未找到配对端口，已停止");
                    notifyText("未找到配对端口", "请确认已打开「使用配对码配对设备」弹窗后重新开始");
                }
            } finally {
                discovering = false;
            }
        }, "pair-mdns").start();
    }

    private void onCode(String code) {
        notifyText("正在配对…", "配对码 " + code);
        new Thread(() -> {
            List<Integer> ports;
            synchronized (pairingPorts) { ports = new ArrayList<>(pairingPorts); }
            if (ports.isEmpty()) ports = AdbMdns.discoverPorts(this, AdbMdns.PAIRING, 8_000);
            Exception last = null;
            for (int port : ports) {
                try {
                    AppLog.i("尝试配对 127.0.0.1:" + port);
                    boolean ok = MotoAdbManager.get(this).pair("127.0.0.1", port, code);
                    if (ok) {
                        paired = true;
                        Pairing.onPairingSucceeded(this);
                        AppLog.i("✅ 配对成功（端口 " + port + "）。系统「已配对的设备」里应出现 MotoDeck");
                        notifyText("配对成功，点此返回", "回到 MotoDeck 会自动启动后台服务");
                        SystemClock.sleep(4000);
                        stopForeground(STOP_FOREGROUND_REMOVE);
                        stopSelf();
                        return;
                    }
                    AppLog.i("配对返回失败（端口 " + port + "）");
                } catch (Exception e) {
                    last = e;
                    AppLog.e("配对异常（端口 " + port + "）", e);
                }
            }
            notifyInput("配对失败", (last == null ? "配对码可能不对" : last.getClass().getSimpleName()) + "，可重新输入；如弹窗已关闭请重新打开");
            startDiscovery();
        }, "pair").start();
    }

    private Notification.Builder base(String title, String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setOnlyAlertOnce(false)
                .setOngoing(true);
    }

    private Notification waiting(String title, String text) { return base(title, text).build(); }

    private void notifyText(String title, String text) {
        getSystemService(NotificationManager.class).notify(NOTIF_ID, base(title, text).build());
    }

    private void notifyInput(String title, String text) {
        RemoteInput ri = new RemoteInput.Builder(KEY_CODE).setLabel("6 位配对码").build();
        // RemoteInput 需要可变 PendingIntent；目标是本 App 的显式组件
        PendingIntent reply = PendingIntent.getService(this, 1,
                new Intent(this, PairingService.class).setAction(ACTION_REPLY),
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Action act = new Notification.Action.Builder(null, "输入配对码", reply)
                .addRemoteInput(ri).build();
        PendingIntent stop = PendingIntent.getService(this, 2,
                new Intent(this, PairingService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        getSystemService(NotificationManager.class).notify(NOTIF_ID,
                base(title, text).addAction(act)
                        .addAction(new Notification.Action.Builder(null, "取消", stop).build())
                        .build());
    }
}
