// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.protocol;

/** App 与守护进程共用的常量。用 Java 写，避免守护进程依赖 Kotlin 标准库之外的东西出问题。 */
public final class Protocol {
    /** IMotoDeckDaemon 有任何变化都要递增。 */
    public static final int VERSION = 4;

    public static final String APP_PACKAGE = "dev.motodeck";
    public static final String BINDER_RECEIVER = "dev.motodeck.client.DaemonBinderReceiver";
    public static final String ACTION_BINDER = "dev.motodeck.action.DAEMON_BINDER";
    public static final String EXTRA_BUNDLE = "b";
    public static final String EXTRA_BINDER = "binder";

    public static final String DAEMON_CLASS = "dev.motodeck.daemon.DaemonMain";
    public static final String NICE_NAME = "motodeckd";
    public static final String DIR = "/data/local/tmp/motodeck";
    public static final String LOG = DIR + "/motodeckd.log";
    public static final String PID_FILE = DIR + "/motodeckd.pid";

    public static final String KEY_PROTOCOL = "protocol";
    public static final String KEY_PID = "pid";
    public static final String KEY_UID = "uid";
    public static final String KEY_APK = "apk";
    public static final String KEY_UPTIME_MS = "uptimeMs";
    public static final String KEY_DISPLAYS = "displays";

    private Protocol() { }

    /**
     * 拉起守护进程的 shell 命令（经本机 adb 自连或电脑 adb 执行）。
     * 必须在同一条命令里等守护进程出现再返回：sh 退出后 adbd 清理进程组，
     * 后台子进程若还没执行到 setsid() 会被连带杀掉（M0 实测）。
     */
    public static String launchCommand(int appUid) {
        return "mkdir -p " + DIR
                + "; APK=$(pm path " + APP_PACKAGE + " | head -n1 | cut -d: -f2 | tr -d '\\r')"
                + "; CLASSPATH=\"$APK\" setsid app_process /system/bin --nice-name=" + NICE_NAME
                + " " + DAEMON_CLASS + " " + appUid
                + " </dev/null >" + LOG + " 2>&1 &"
                + " for i in $(seq 1 50); do P=$(pidof " + NICE_NAME + ") && break; sleep 0.1; done;"
                + " if [ -n \"$P\" ]; then echo \"launched pid=$P\"; else echo NOT_RUNNING; tail -n 30 " + LOG + "; fi";
    }
}
