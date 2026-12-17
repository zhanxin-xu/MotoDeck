// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.launch;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.provider.Settings;

import dev.motodeck.client.DaemonClient;

/**
 * 调试开关的"临时打开、用完恢复"。规则（用户已确认）：
 * - 原本开着的开关一律不动；
 * - 原本关着的才临时打开，并先记账（commit 落盘）再修改；
 * - 恢复时只在当前值仍是我们设的 1 时才关回去；期间用户手动改过的，以用户为准；
 * - App 崩溃或被杀后，下次启动发现账上有未恢复的记录就补恢复。
 */
public final class DebugToggles {
    public static final String USB = Settings.Global.ADB_ENABLED;
    public static final String WIFI = "adb_wifi_enabled";

    private final Context ctx;
    private final ContentResolver cr;
    private final SharedPreferences journal;

    public DebugToggles(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.cr = this.ctx.getContentResolver();
        this.journal = this.ctx.getSharedPreferences("toggle_journal", Context.MODE_PRIVATE);
    }

    /**
     * 本 App 自己读到的值。Android 17 QPR1 起系统对应用把 USB 调试一律报成 0（见 {@link DevSettings}），
     * 只有无线调试可以直接信它；要判断 USB 调试用 {@link #state}。
     */
    public int get(String key) { return Settings.Global.getInt(cr, key, 0); }

    /** 真实状态：1 开、0 关、null 不知道（系统不让读、守护进程也不在）。 */
    public Integer state(String key) { return DevSettings.state(ctx, key); }

    boolean canWrite() {
        return ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    /** @return true 表示原本是关的、这次由我们临时打开 */
    boolean turnOnTemporarily(String key) {
        Integer now = state(key);
        if (now == null) {
            // 不知道原本是开是关就不碰：记成「临时打开」可能日后把用户自己开着的开关关掉
            AppLog.i(label(key) + "读不到真实状态（系统对应用隐藏），不临时打开");
            return false;
        }
        if (now == 1) return false;
        if (!canWrite()) throw new IllegalStateException(label(key) + "是关的，且本 App 还没有 WRITE_SECURE_SETTINGS：首次请手动打开无线调试");
        if (!journal.edit().putBoolean(key, true).commit()) throw new IllegalStateException("记账失败，不修改开关");
        Settings.Global.putInt(cr, key, 1);
        DaemonClient.INSTANCE.forgetSetting(key);
        AppLog.i("临时打开 " + label(key) + "（原本是关的，已记账）");
        return true;
    }

    /** 只恢复账上记着的开关。 */
    void restore(String key) { restore(key, null); }

    /**
     * @param known 调用方事先读到的真实状态（例如停止守护进程前让它读的），null 时现读。
     * 现读也读不到（系统隐藏、守护进程已退出）时按账关回：账上有说明是我们从关打开的，
     * 用户期间只可能把它关掉，写 0 不改变什么；唯一照顾不到的是用户关掉后又自己打开。
     */
    void restore(String key, Integer known) {
        if (!journal.getBoolean(key, false)) return;
        Integer now = known != null ? known : state(key);
        if (now == null) AppLog.i(label(key) + "读不到真实状态（系统对应用隐藏），按账关回");
        if (now == null || now == 1) {
            if (canWrite()) {
                Settings.Global.putInt(cr, key, 0);
                DaemonClient.INSTANCE.forgetSetting(key);
                AppLog.i("已恢复 " + label(key) + " 为关");
            } else {
                AppLog.i("无权限，无法恢复 " + label(key) + "，保留账目");
                return;
            }
        } else {
            AppLog.i(label(key) + " 已被改成关，以用户为准，不再改动");
        }
        journal.edit().remove(key).commit();
    }

    void restoreAll() {
        restore(WIFI);
        restore(USB);
    }

    boolean pending(String key) { return journal.getBoolean(key, false); }

    /** 用户要把临时打开的开关当成自己的：只删账，不动开关，以后也不再关回。 */
    void forget(String key) {
        if (!journal.getBoolean(key, false)) return;
        journal.edit().remove(key).commit();
        AppLog.i(label(key) + " 改为用户常开，不再恢复");
    }

    boolean hasPending() { return pending(USB) || pending(WIFI); }

    public String describe() {
        return "USB 调试=" + onOff(state(USB)) + (pending(USB) ? "（临时打开，待恢复）" : "")
                + "，无线调试=" + onOff(get(WIFI)) + (pending(WIFI) ? "（临时打开，待恢复）" : "")
                + "，WRITE_SECURE_SETTINGS=" + (canWrite() ? "有" : "无");
    }

    static String label(String key) { return USB.equals(key) ? "USB 调试" : "无线调试"; }

    private static String onOff(Integer v) { return v == null ? "读不到" : v == 1 ? "开" : "关"; }
}
