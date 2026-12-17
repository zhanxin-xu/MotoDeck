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
 * `@Readable(redactedValue = "0")`：普通应用（拿到 WRITE_SECURE_SETTINGS 也一样）读到的永远是 0，
 * shell 身份读到的才是真实值。Pixel 从 QPR1 起生效，PixelOS 等基于它的系统跟着生效。
 * 系统只会把 1 报成 0，不会反过来，所以：
 * - 本机读到 1：真的开着；
 * - Android 17 以下读到 0：真的关着；
 * - Android 17 及以上读到 0：不可信，向守护进程（shell 身份）要真实值，守护进程不在时算「不知道」（null）。
 * 无线调试 adb_wifi_enabled 不在屏蔽之列，照常读。
 */
object DevSettings {
    const val ADB = "adb_enabled"
    const val DEV = "development_settings_enabled"
    const val ADB_WIFI = "adb_wifi_enabled"

    /** 从这个 API 级别起，系统可能对应用屏蔽这两项（Android 17；QPR1 才真正生效，但同一 API 级别分不出来）。 */
    const val REDACTION_SDK = 37
    private val REDACTABLE = setOf(ADB, DEV)

    /**
     * 判定规则（纯函数，单测覆盖）。[raw] 是本 App 自己读到的值，[shell] 只在本机的值不可信时才调用。
     * @return 1 开、0 关、null 不知道
     */
    fun resolve(key: String, raw: Int, sdk: Int, shell: () -> Int?): Int? {
        if (raw == 1) return 1
        if (key !in REDACTABLE || sdk < REDACTION_SDK) return raw
        return shell()?.takeIf { it == 0 || it == 1 }
    }

    /** 调试开关的真实状态：1 开、0 关、null 不知道（系统不让读，守护进程也不在）。 */
    @JvmStatic
    fun state(ctx: Context, key: String): Int? =
        resolve(key, Settings.Global.getInt(ctx.contentResolver, key, 0), Build.VERSION.SDK_INT) { DaemonClient.globalSetting(key) }

    /** 系统是不是把本机读到的值屏蔽了：本机读到 0、守护进程读到 1。 */
    private fun redacted(ctx: Context, key: String, real: Int?): Boolean =
        real == 1 && Settings.Global.getInt(ctx.contentResolver, key, 0) == 0

    /**
     * 守护进程活着时，把读到的 USB 调试真实状态记进运行检查的「我已打开」确认：
     * 开机时守护进程还没起来、读不到真实值，自动启动和运行检查就靠这份确认。
     * 只在系统屏蔽了本机读数时记；App 自己临时打开的不算用户常开。
     */
    fun rememberUsb(ctx: Context) {
        val real = DaemonClient.globalSetting(ADB) ?: return
        when {
            real == 0 -> RunChecks.revoke(ctx, RunChecks.Id.USB_DEBUG, "守护进程读到 USB 调试是关的")
            redacted(ctx, ADB, real) && !DebugToggles(ctx).pending(ADB) &&
                !RunChecks.confirmed(ctx, RunChecks.Id.USB_DEBUG) -> {
                AppLog.i("系统对应用隐藏了 USB 调试状态，守护进程读到是开的，记为已确认")
                RunChecks.confirm(ctx, RunChecks.Id.USB_DEBUG)
            }
        }
    }
}
