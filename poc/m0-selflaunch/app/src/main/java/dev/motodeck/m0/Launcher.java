// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.m0;

import android.content.Context;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import dev.motodeck.m0.daemon.DaemonMain;
import io.github.muntashirakon.adb.AdbPairingRequiredException;
import io.github.muntashirakon.adb.AdbStream;

/**
 * 不接电脑拉起守护进程：
 * 记账并按需临时打开调试开关 → mDNS 找端口 → 用已配对的密钥 TLS 自连 127.0.0.1 →
 * 执行 setsid app_process → 等 Binder 握手 → 断开 adb → 按规则恢复开关。
 */
final class Launcher {
    private Launcher() { }

    static synchronized void launch(Context ctx) {
        DebugToggles t = new DebugToggles(ctx);
        long t0 = SystemClock.elapsedRealtime();
        AppLog.i("==== 启动守护进程 ==== " + t.describe());
        if (DaemonClient.isAlive()) {
            AppLog.i("守护进程已在运行，不重复拉起");
            return;
        }
        // App 被杀后重新打开时，守护进程可能还活着：它每 2 秒检查一次本 App 的进程，发现新进程会重发 Binder
        if (DaemonClient.awaitBinder(3000)) {
            AppLog.i("已连上仍在运行的守护进程，不重复拉起");
            return;
        }

        boolean ok = false;
        try {
            boolean wifiTemp = t.turnOnTemporarily(DebugToggles.WIFI);
            // 两个都关时才需要临时打开 USB 调试：握手后无线调试要关回去，USB 调试留着保活
            if (wifiTemp && t.get(DebugToggles.USB) == 0) t.turnOnTemporarily(DebugToggles.USB);

            List<Integer> ports = AdbMdns.discoverPorts(ctx, AdbMdns.CONNECT, 12_000);
            if (ports.isEmpty()) throw new IllegalStateException("没找到无线调试端口：手机需要连着 Wi-Fi，且无线调试已打开");

            M0AdbManager.reset();
            M0AdbManager adb = M0AdbManager.get(ctx);
            int connectedPort = -1;
            for (int port : ports) {
                try {
                    if (adb.connect("127.0.0.1", port) || adb.isConnected()) { connectedPort = port; break; }
                } catch (AdbPairingRequiredException e) {
                    throw new IllegalStateException("本 App 还没配对：先点「① 配对」");
                } catch (Exception e) {
                    AppLog.e("127.0.0.1:" + port + " 连接失败", e);
                    M0AdbManager.reset();
                    adb = M0AdbManager.get(ctx);
                }
            }
            if (connectedPort < 0) throw new IllegalStateException("所有端口都连不上");
            AppLog.i("✅ adb 自连成功 127.0.0.1:" + connectedPort);

            if (!t.canWrite()) {
                String out = shell(adb, "pm grant " + ctx.getPackageName() + " android.permission.WRITE_SECURE_SETTINGS && echo granted");
                AppLog.i("授予自己 WRITE_SECURE_SETTINGS：" + out.trim());
            }

            int uid = ctx.getApplicationInfo().uid;
            String cmd = "mkdir -p " + DaemonMain.DIR
                    + "; APK=$(pm path " + ctx.getPackageName() + " | head -n1 | cut -d: -f2 | tr -d '\\r')"
                    + "; CLASSPATH=\"$APK\" setsid app_process /system/bin --nice-name=" + DaemonMain.NICE_NAME
                    + " " + DaemonMain.class.getName() + " " + uid
                    + " </dev/null >" + DaemonMain.DIR + "/daemon.log 2>&1 &"
                    // sh 一退出 adbd 就会清理进程组；后台子进程若还没执行到 setsid() 会被一起杀掉。
                    // 所以在同一条命令里等到守护进程真正出现再返回。
                    + " for i in $(seq 1 50); do P=$(pidof " + DaemonMain.NICE_NAME + ") && break; sleep 0.1; done;"
                    + " if [ -n \"$P\" ]; then echo \"launched pid=$P apk=$APK\"; else echo \"NOT RUNNING apk=$APK\"; cat " + DaemonMain.DIR + "/daemon.log; fi";
            AppLog.i("执行：" + cmd);
            AppLog.i("输出：" + shell(adb, cmd).trim());

            if (!DaemonClient.awaitBinder(8000)) {
                String log;
                try { log = shell(adb, "cat " + DaemonMain.DIR + "/daemon.log 2>&1 | tail -n 20"); }
                catch (Exception e) { log = "（读取失败：" + e + "）"; }
                throw new IllegalStateException("8 秒内没收到守护进程 Binder。daemon.log：\n" + log);
            }
            AppLog.i("✅ 握手：" + DaemonClient.hello(BuildInfo.VERSION_CODE));
            ok = true;
        } catch (Throwable e) {
            AppLog.e("❌ 拉起失败", e);
        } finally {
            try { M0AdbManager.reset(); AppLog.i("已断开 adb 连接"); } catch (Throwable ignored) { }
            if (ok) {
                t.restore(DebugToggles.WIFI);
            } else {
                t.restoreAll();
            }
            AppLog.i("结束，用时 " + (SystemClock.elapsedRealtime() - t0) + "ms。" + t.describe()
                    + "，守护进程" + (DaemonClient.isAlive() ? "存活" : "未运行"));
        }
    }

    /** 投屏结束：先停守护进程，再恢复账上剩下的开关（USB 调试）。 */
    static synchronized void stop(Context ctx) {
        DebugToggles t = new DebugToggles(ctx);
        try {
            if (DaemonClient.isAlive()) {
                DaemonClient.shutdown();
                long deadline = SystemClock.elapsedRealtime() + 3000;
                while (DaemonClient.isAlive() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100);
                AppLog.i("守护进程" + (DaemonClient.isAlive() ? "仍在运行" : "已停止"));
            } else {
                AppLog.i("守护进程本来就没运行");
            }
        } catch (Throwable e) {
            AppLog.e("停止守护进程异常", e);
        }
        t.restoreAll();
        AppLog.i(t.describe());
    }

    /** App 启动时：账上有未恢复的开关、而守护进程又不在了，说明上次中途退出，补恢复。 */
    static void recoverOnStart(Context ctx) {
        DebugToggles t = new DebugToggles(ctx);
        if (!t.hasPending()) return;
        if (DaemonClient.awaitBinder(3500)) {
            AppLog.i("账上有临时打开的开关，守护进程仍在运行，保持不动");
            return;
        }
        AppLog.i("发现上次未恢复的开关，且守护进程不在，补恢复");
        t.restoreAll();
    }

    private static String shell(M0AdbManager adb, String cmd) throws Exception {
        try (AdbStream s = adb.openStream("shell:" + cmd)) {
            InputStream in = s.openInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            long deadline = SystemClock.elapsedRealtime() + 10_000;
            int n;
            try {
                while (SystemClock.elapsedRealtime() < deadline && (n = in.read(buf)) > 0) out.write(buf, 0, n);
            } catch (java.io.IOException e) {
                // libadb：对端关闭后再 read 会抛 "Stream closed."，此时已读到的就是全部输出
                if (!String.valueOf(e.getMessage()).startsWith("Stream closed")) throw e;
            }
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }
}
