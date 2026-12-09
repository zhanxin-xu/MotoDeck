// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// Portions adapted from scrcpy (Apache-2.0):
//   Copyright (C) 2018 Genymobile
//   Copyright (C) 2018-2026 Romain Vimont
// The ActivityThread / system Context / FakeContext setup follows scrcpy server's
// Workarounds and FakeContext. See THIRD_PARTY_NOTICES.md.
package dev.motodeck.m0.daemon;

import android.annotation.SuppressLint;
import android.app.Application;
import android.app.BroadcastOptions;
import android.app.Instrumentation;
import android.content.AttributionSource;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.SystemClock;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * MotoDeck 守护进程入口（M0：只验证拉起、存活与 Binder 握手）。
 * 由 App 经本机 adb 执行：CLASSPATH=<apk> setsid app_process /system/bin --nice-name=motodeck_daemon
 * dev.motodeck.m0.daemon.DaemonMain <App 的 uid>
 * 本类运行在 shell(uid 2000) 进程里，不走 Android 组件生命周期，只能使用框架类。
 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi"})
public final class DaemonMain {
    public static final String DESCRIPTOR = "dev.motodeck.m0.IDaemon";
    public static final int TX_HELLO = 1;
    public static final int TX_SHUTDOWN = 10;
    public static final String EXTRA_BUNDLE = "b";
    public static final String EXTRA_BINDER = "binder";
    public static final String DIR = "/data/local/tmp/motodeck";
    public static final String NICE_NAME = "motodeck_daemon";
    static final int DAEMON_VERSION = 1;
    static final String APP_PKG = "dev.motodeck.m0";
    static final String RECEIVER = "dev.motodeck.m0.DaemonBinderReceiver";
    static final String SHELL_PKG = "com.android.shell";

    private static int appUid;
    private static Context context;
    private static final long startedAt = SystemClock.elapsedRealtime();
    private static Object activityThread;
    private static Class<?> atClass;

    private DaemonMain() { }

    static void log(String s) {
        System.out.println(new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date()) + " " + s);
        System.out.flush();
    }

    public static void main(String[] args) throws Exception {
        appUid = Integer.parseInt(args[0]);
        log("daemon start pid=" + Process.myPid() + " uid=" + Process.myUid() + " appUid=" + appUid + " v" + DAEMON_VERSION);
        killPrevious();

        Looper.prepareMainLooper();
        workarounds();
        context = new FakeContext(systemContext());

        Thread watcher = new Thread(DaemonMain::watchApp, "app-watcher");
        watcher.setDaemon(true);
        watcher.start();

        Looper.loop();
    }

    // ---------------- Binder ----------------
    private static final Binder BRIDGE = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws android.os.RemoteException {
            if (code >= FIRST_CALL_TRANSACTION && code <= LAST_CALL_TRANSACTION) {
                int caller = Binder.getCallingUid();
                if (caller != appUid) {
                    log("拒绝 uid=" + caller + " 的调用 code=" + code);
                    reply.writeException(new SecurityException("caller " + caller + " not allowed"));
                    return true;
                }
                data.enforceInterface(DESCRIPTOR);
                switch (code) {
                    case TX_HELLO: {
                        int appVersion = data.readInt();
                        reply.writeNoException();
                        reply.writeString("pid=" + Process.myPid() + " uid=" + Process.myUid() + " daemonV=" + DAEMON_VERSION
                                + " appV=" + appVersion + (appVersion == DAEMON_VERSION ? "" : "（版本不一致）")
                                + " 已运行 " + (SystemClock.elapsedRealtime() - startedAt) / 1000 + "s");
                        return true;
                    }
                    case TX_SHUTDOWN:
                        reply.writeNoException();
                        log("收到 SHUTDOWN");
                        new Thread(() -> { SystemClock.sleep(200); System.exit(0); }).start();
                        return true;
                    default:
                        break;
                }
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    /** App 进程每次（重新）出现时把 Binder 送过去。扫 /proc 足够简单；正式版改用进程观察者。 */
    private static void watchApp() {
        int lastSent = -1;
        while (true) {
            int pid = findAppPid();
            if (pid > 0 && pid != lastSent) {
                if (sendBinder()) lastSent = pid;
            } else if (pid <= 0) {
                lastSent = -1;
            }
            SystemClock.sleep(2000);
        }
    }

    private static int findAppPid() {
        File[] procs = new File("/proc").listFiles();
        if (procs == null) return -1;
        for (File p : procs) {
            String name = p.getName();
            if (name.isEmpty() || !Character.isDigit(name.charAt(0))) continue;
            try {
                byte[] b = Files.readAllBytes(new File(p, "cmdline").toPath());
                int end = 0;
                while (end < b.length && b[end] != 0) end++;
                if (APP_PKG.equals(new String(b, 0, end, StandardCharsets.UTF_8))) return Integer.parseInt(name);
            } catch (Exception ignored) { }
        }
        return -1;
    }

    private static boolean sendBinder() {
        try {
            Intent i = new Intent("dev.motodeck.m0.DAEMON_BINDER");
            i.setComponent(new ComponentName(APP_PKG, RECEIVER));
            i.addFlags(Intent.FLAG_RECEIVER_FOREGROUND | 0x01000000 /* FLAG_RECEIVER_INCLUDE_BACKGROUND */);
            Bundle b = new Bundle();
            b.putBinder(EXTRA_BINDER, BRIDGE);
            i.putExtra(EXTRA_BUNDLE, b);
            // 让接收方能用 getSentFromUid() 校验我们是 shell
            Bundle options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle();
            context.sendBroadcast(i, null, options);
            log("已向 App 发送 Binder");
            return true;
        } catch (Throwable t) {
            log("发送 Binder 失败 " + t);
            return false;
        }
    }

    /** 同一时间只保留一个守护进程。 */
    private static void killPrevious() {
        File dir = new File(DIR);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File pidFile = new File(dir, "daemon.pid");
        try {
            if (pidFile.exists()) {
                int old = Integer.parseInt(new String(Files.readAllBytes(pidFile.toPath()), StandardCharsets.UTF_8).trim());
                if (old != Process.myPid()) {
                    File cmd = new File("/proc/" + old + "/cmdline");
                    if (cmd.exists() && new String(Files.readAllBytes(cmd.toPath()), StandardCharsets.UTF_8).startsWith(NICE_NAME)) {
                        Process.killProcess(old);
                        log("结束旧守护进程 pid=" + old);
                    }
                }
            }
            try (FileOutputStream o = new FileOutputStream(pidFile)) {
                o.write(String.valueOf(Process.myPid()).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            log("pid 文件处理失败 " + e);
        }
    }

    // ---------------- scrcpy 风格的上下文初始化 ----------------
    private static void workarounds() throws Exception {
        atClass = Class.forName("android.app.ActivityThread");
        Constructor<?> c = atClass.getDeclaredConstructor();
        c.setAccessible(true);
        activityThread = c.newInstance();
        setField(atClass, null, "sCurrentActivityThread", activityThread);
        Field sys = atClass.getDeclaredField("mSystemThread");
        sys.setAccessible(true);
        sys.setBoolean(activityThread, true);
        try {
            Class<?> cc = Class.forName("android.app.ConfigurationController");
            Class<?> ati = Class.forName("android.app.ActivityThreadInternal");
            Constructor<?> ccc = cc.getDeclaredConstructor(ati);
            ccc.setAccessible(true);
            setField(atClass, activityThread, "mConfigurationController", ccc.newInstance(activityThread));
        } catch (Throwable t) {
            log("fillConfigurationController: " + t);
        }
        try {
            Class<?> abd = Class.forName("android.app.ActivityThread$AppBindData");
            Constructor<?> ac = abd.getDeclaredConstructor();
            ac.setAccessible(true);
            Object data = ac.newInstance();
            ApplicationInfo ai = new ApplicationInfo();
            ai.packageName = SHELL_PKG;
            setField(abd, data, "appInfo", ai);
            setField(atClass, activityThread, "mBoundApplication", data);
        } catch (Throwable t) {
            log("fillAppInfo: " + t);
        }
        try {
            Application app = Instrumentation.newApplication(Application.class, new FakeContext(systemContext()));
            setField(atClass, activityThread, "mInitialApplication", app);
        } catch (Throwable t) {
            log("fillAppContext: " + t);
        }
    }

    private static Context systemContext() throws Exception {
        Method m = atClass.getDeclaredMethod("getSystemContext");
        return (Context) m.invoke(activityThread);
    }

    private static void setField(Class<?> c, Object o, String name, Object v) throws Exception {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        f.set(o, v);
    }

    static final class FakeContext extends ContextWrapper {
        FakeContext(Context base) { super(base); }
        @Override public String getPackageName() { return SHELL_PKG; }
        @Override public String getOpPackageName() { return SHELL_PKG; }
        @Override public AttributionSource getAttributionSource() {
            return new AttributionSource.Builder(2000).setPackageName(SHELL_PKG).build();
        }
        @SuppressWarnings("unused") public int getDeviceId() { return 0; }
        @Override public Context getApplicationContext() { return this; }
    }
}
