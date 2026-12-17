// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.launch

import android.content.Context
import android.os.Build
import android.provider.Settings
import dev.motodeck.check.RunChecks
import dev.motodeck.client.DaemonClient

/**
 * 读调试开关的真实状态（issue #10）。
 *
 * Android 17 QPR1 起，AOSP 给 Settings.Global 的 adb_enabled、development_settings_enabled 加了
 * `@Readable(redactedValue = "0")`：普通应用（拿到 WRITE_SECURE_SETTINGS 也一样）读到的永远是 0。
 * Pixel 从 QPR1 起生效，PixelOS 等基于它的系统跟着生效。shell 身份读到的是真实值
 * ——这一点来自 AOSP 改动和 LineageOS 的讨论，属资料推断，还没在受影响的手机上实测。
 *
 * 判断规则（[resolve]）：
 * - 系统只会把 1 报成 0，不会反过来：本机读到 1 一定是开着；
 * - 两项总是一起被屏蔽：本机读到开发者选项是 1，说明没被屏蔽，读到的 USB 调试 0 也可信；
 * - Android 17 以下读到 0 可信；
 * - 其余情况（Android 17 及以上、开发者选项读到 0）向守护进程要真实值，守护进程不在时算「不知道」。
 * 无线调试 adb_wifi_enabled 不在屏蔽之列，照常读。
 */
object DevSettings {
    const val ADB = "adb_enabled"
    const val DEV = "development_settings_enabled"
    const val ADB_WIFI = "adb_wifi_enabled"

    /** 从这个 API 级别起，系统可能对应用屏蔽这两项（Android 17；QPR1 才真正生效，但同一 API 级别分不出来）。 */
    const val REDACTION_SDK = 37
    private val REDACTABLE = setOf(ADB, DEV)

    /** 只给 debug 测试入口用：假装系统屏蔽了这两项（本机读数一律当 0、API 级别当 17），在不受影响的手机上走「不知道」的路径。 */
    @Volatile @JvmStatic var debugForceRedacted: Boolean = false

    /**
     * 判定规则（纯函数，单测覆盖）。[raw] 是本 App 自己读到的这一项，[rawDev] 是本 App 读到的开发者选项，
     * [shell] 只在本机的值不可信时才调用。
     * @return 1 开、0 关、null 不知道
     */
    fun resolve(key: String, raw: Int, rawDev: Int, sdk: Int, shell: () -> Int?): Int? {
        if (raw == 1) return 1
        if (key !in REDACTABLE || sdk < REDACTION_SDK) return raw
        if (rawDev == 1) return raw
        return shell()?.takeIf { it == 0 || it == 1 }
    }

    private fun raw(ctx: Context, key: String): Int =
        if (debugForceRedacted && key in REDACTABLE) 0 else Settings.Global.getInt(ctx.contentResolver, key, 0)

    private val sdk: Int get() = if (debugForceRedacted) maxOf(Build.VERSION.SDK_INT, REDACTION_SDK) else Build.VERSION.SDK_INT

    /** 本机的读数是否可能被屏蔽（这时 0 不可信）。 */
    fun mayBeRedacted(ctx: Context): Boolean = sdk >= REDACTION_SDK && raw(ctx, DEV) != 1

    /**
     * 调试开关的真实状态：1 开、0 关、null 不知道（系统不让读，守护进程也不在）。
     * 主线程上守护进程的读数来自缓存；要据此记账或恢复开关的，在后台线程调用（见 [DaemonClient.globalSetting]）。
     */
    @JvmStatic
    fun state(ctx: Context, key: String): Int? =
        resolve(key, raw(ctx, key), raw(ctx, DEV), sdk) { DaemonClient.globalSetting(key) }

    /**
     * 守护进程活着时：记日志，并把读到的 USB 调试真实状态记进运行检查的「我已打开」确认——
     * 开机时守护进程还没起来、读不到真实值，自动启动和运行检查就靠这份确认。
     * 只在本机读数可能被屏蔽时记；App 自己临时打开的不算用户常开。
     */
    fun rememberUsb(ctx: Context) {
        val real = DaemonClient.globalSetting(ADB)
        AppLog.i("调试开关读数：本机 USB 调试=${raw(ctx, ADB)} 开发者选项=${raw(ctx, DEV)}；守护进程 USB 调试=${real ?: "读不到"} 开发者选项=${DaemonClient.globalSetting(DEV) ?: "读不到"}")
        if (real == null || !mayBeRedacted(ctx)) return
        when {
            real == 0 -> RunChecks.revoke(ctx, RunChecks.Id.USB_DEBUG, "守护进程读到 USB 调试是关的")
            !DebugToggles(ctx).pending(ADB) && !RunChecks.confirmed(ctx, RunChecks.Id.USB_DEBUG) -> {
                AppLog.i("系统对应用隐藏了 USB 调试状态，守护进程读到是开的，记为已确认")
                RunChecks.confirm(ctx, RunChecks.Id.USB_DEBUG)
            }
        }
    }

    private const val PREF = "dev_settings"
    private const val KEY_JOURNAL_FIXED = "journalFixed"

    /**
     * 升级到本版时做一次：0.1.0-preview.11 及以前在屏蔽读数的系统上，每次拉起都把 USB 调试误记成
     * 「App 临时打开」（读到的永远是 0）。新代码能读到真实的 1，按账恢复就会关掉用户自己开着的 USB 调试。
     * 分不清账目真假，所以只删账、不动开关：最坏是用户原本关着的 USB 调试留着开，不会误关用户的。
     */
    fun fixOldJournal(ctx: Context) {
        val p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (p.getBoolean(KEY_JOURNAL_FIXED, false)) return
        val t = DebugToggles(ctx)
        if (mayBeRedacted(ctx) && t.pending(ADB)) {
            AppLog.i("系统可能对应用隐藏 USB 调试状态，旧版记下的「临时打开」可能不对：删账，不动开关")
            t.forget(ADB)
        }
        p.edit().putBoolean(KEY_JOURNAL_FIXED, true).apply()
    }
}
