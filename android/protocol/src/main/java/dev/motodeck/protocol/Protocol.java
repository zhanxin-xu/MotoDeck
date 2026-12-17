// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.protocol;

/** App 与守护进程共用的常量。用 Java 写，避免守护进程依赖 Kotlin 标准库之外的东西出问题。 */
public final class Protocol {
    /** IMotoDeckDaemon 有任何变化都要递增。 */
    public static final int VERSION = 7;

    /** 正式版包名。debug 版是 {@link #DEBUG_PACKAGE}，两者可同时安装，各自一个守护进程。 */
    public static final String APP_PACKAGE = "dev.motodeck";
    public static final String DEBUG_PACKAGE = APP_PACKAGE + ".debug";
    public static final String BINDER_RECEIVER = "dev.motodeck.client.DaemonBinderReceiver";
    public static final String ACTION_BINDER = "dev.motodeck.action.DAEMON_BINDER";
    public static final String EXTRA_BUNDLE = "b";
    public static final String EXTRA_BINDER = "binder";

    public static final String DAEMON_CLASS = "dev.motodeck.daemon.DaemonMain";

    /** 只接受 MotoDeck 自己的两个包名：守护进程以 shell 身份运行，不能替任意应用干活。 */
    public static boolean isAppPackage(String pkg) {
        return APP_PACKAGE.equals(pkg) || DEBUG_PACKAGE.equals(pkg);
    }

    /** 正式版为空，debug 版为 "-debug"：进程名、目录、pid 文件都带上它，两个版本的守护进程互不结束对方。 */
    private static String suffix(String pkg) {
        if (!isAppPackage(pkg)) throw new IllegalArgumentException("not MotoDeck: " + pkg);
        return APP_PACKAGE.equals(pkg) ? "" : "-" + pkg.substring(APP_PACKAGE.length() + 1);
    }

    /** 正式版 motodeckd，debug 版 motodeckd-debug。 */
    public static String niceName(String pkg) { return "motodeckd" + suffix(pkg); }
    /** 正式版 /data/local/tmp/motodeck，debug 版 /data/local/tmp/motodeck-debug。 */
    public static String dir(String pkg) { return "/data/local/tmp/motodeck" + suffix(pkg); }
    public static String log(String pkg) { return dir(pkg) + "/" + niceName(pkg) + ".log"; }
    public static String pidFile(String pkg) { return dir(pkg) + "/" + niceName(pkg) + ".pid"; }

    /**
     * {@code getGlobalSetting} 允许读的键：只有调试开关，守护进程不替 App 读别的设置。
     * 字面值与 Settings.Global.ADB_ENABLED、DEVELOPMENT_SETTINGS_ENABLED 和隐藏的 adb_wifi_enabled 一致。
     */
    public static boolean isReadableGlobalSetting(String key) {
        return "adb_enabled".equals(key) || "development_settings_enabled".equals(key) || "adb_wifi_enabled".equals(key);
    }

    /** 代理输入一次最多写入的字符数，防止误传超长内容。 */
    public static final int MAX_PROXY_TEXT = 500;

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
    public static String launchCommand(int appUid, String appPackage) {
        String name = niceName(appPackage);
        String log = log(appPackage);
        return "mkdir -p " + dir(appPackage)
                + "; APK=$(pm path " + appPackage + " | head -n1 | cut -d: -f2 | tr -d '\\r')"
                + "; CLASSPATH=\"$APK\" setsid app_process /system/bin --nice-name=" + name
                + " " + DAEMON_CLASS + " " + appUid + " " + appPackage
                + " </dev/null >" + log + " 2>&1 &"
                + " for i in $(seq 1 50); do P=$(pidof " + name + ") && break; sleep 0.1; done;"
                + " if [ -n \"$P\" ]; then echo \"launched pid=$P\"; else echo NOT_RUNNING; tail -n 30 " + log + "; fi";
    }
}
