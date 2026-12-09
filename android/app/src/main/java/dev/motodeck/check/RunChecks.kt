// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.check

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import dev.motodeck.auto.AutoLaunch
import dev.motodeck.cluster.link.ClusterLinks
import dev.motodeck.cluster.link.EasyConnBleLink
import dev.motodeck.launch.AppLog
import dev.motodeck.launch.DebugToggles
import dev.motodeck.launch.Launcher
import dev.motodeck.launch.Pairing

/**
 * 运行检查（交互设计第 3 节）。每一项：能自动检测的读系统状态；检测不到的（小米的几个开关）由用户点「我已打开」确认，
 * 之后出现对应症状时撤销确认（[revoke]）。只列当前厂商相关的项。
 *
 * 「后台服务在运行」不在这里：它由主界面状态条和「启动」按钮处理，不算「需要设置」。
 */
object RunChecks {
    enum class Group(val title: String) {
        REQUIRED("必需"),
        OUTDOOR("出门前就绪"),
        CLUSTER("连接仪表时需要"),
    }

    enum class Id { NOTIFICATIONS, DEV_OPTIONS, PAIRED, BATTERY, MIUI_NOTIF_STYLE, MIUI_USB_SECURITY, USB_DEBUG, AUTO_LAUNCH, MIUI_AUTOSTART, NEARBY }

    /** [manual]：检测不到，靠用户确认。[action]：去处理按钮文字，null 表示这里不处理。 */
    data class Item(
        val id: Id,
        val group: Group,
        val title: String,
        val hint: String,
        val ok: Boolean,
        val manual: Boolean = false,
        val action: String? = null,
    )

    val isXiaomi: Boolean get() = Build.MANUFACTURER.equals("Xiaomi", true) || Build.BRAND.equals("Redmi", true) || Build.BRAND.equals("POCO", true)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("run_checks", Context.MODE_PRIVATE)
    fun confirmed(ctx: Context, id: Id) = prefs(ctx).getBoolean(id.name, false)
    fun confirm(ctx: Context, id: Id) = prefs(ctx).edit().putBoolean(id.name, true).apply()

    /** 出现症状（配对通知没有输入框、点击虚拟屏无效）时撤销确认，运行检查和主界面重新提示。 */
    fun revoke(ctx: Context, id: Id, why: String) {
        if (!confirmed(ctx, id)) return
        prefs(ctx).edit().putBoolean(id.name, false).apply()
        AppLog.i("运行检查：撤销「$id」的确认（$why）")
    }

    /** 老版本升级上来已经在用的手机，不让它突然冒出「需要设置」：小米的手动项视为已确认。 */
    fun migrate(ctx: Context) {
        val p = prefs(ctx)
        if (p.getBoolean("migrated2", false)) return
        if (Pairing.isPaired(ctx) && isXiaomi) {
            // 已经配对成功过 = 通知样式没问题；已经开着自动启动 = 用户之前就按说明开了自启动
            p.edit().putBoolean(Id.MIUI_NOTIF_STYLE.name, true).putBoolean(Id.MIUI_USB_SECURITY.name, true)
                .apply { if (AutoLaunch.isEnabled(ctx)) putBoolean(Id.MIUI_AUTOSTART.name, true) }.apply()
        }
        p.edit().putBoolean("migrated2", true).apply()
    }

    fun all(ctx: Context): List<Item> {
        val t = DebugToggles(ctx)
        val usbOn = t.get(DebugToggles.USB) == 1
        val usbTemp = Launcher.usbIsTemporary(ctx)
        return buildList {
            add(Item(Id.NOTIFICATIONS, Group.REQUIRED, "通知权限", "配对码要在通知里输入，投屏状态也在通知里",
                ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED, action = "去允许"))
            add(Item(Id.DEV_OPTIONS, Group.REQUIRED, "开发者选项",
                if (isXiaomi) "没有它无法配对。在「我的设备 → 全部参数」里连点「OS 版本」7 次" else "没有它无法配对。在「关于手机」里连点「版本号」7 次",
                Settings.Global.getInt(ctx.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1, action = "去打开"))
            add(Item(Id.PAIRED, Group.REQUIRED, "已配对", "让 MotoDeck 能连本机的调试服务，一部手机只做一次", Pairing.isPaired(ctx), action = "去配对"))
            add(Item(Id.BATTERY, Group.REQUIRED, "后台运行不受限",
                if (isXiaomi) "投屏时锁屏也不被系统停掉。小米另需在「省电策略」里选「无限制」" else "投屏时锁屏也不被系统停掉",
                ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName), action = "去允许"))
            if (isXiaomi) {
                add(Item(Id.MIUI_NOTIF_STYLE, Group.REQUIRED, "小米：通知样式为「原生样式」", "否则配对通知里没有输入框。设置 → 通知与控制中心 → 通知样式",
                    confirmed(ctx, Id.MIUI_NOTIF_STYLE), manual = true, action = "去设置"))
                // 实测 HyperOS 普通应用能读到 persist.security.adbinput（开 = 1）；读不到时退回手动确认
                val adbInput = miuiAdbInput()
                add(Item(Id.MIUI_USB_SECURITY, Group.REQUIRED, "小米：USB 调试（安全设置）", "否则在 App 里点虚拟屏没反应。开发者选项里，在「USB 调试」下面",
                    adbInput ?: confirmed(ctx, Id.MIUI_USB_SECURITY), manual = adbInput == null, action = "去打开"))
            }
            add(Item(Id.USB_DEBUG, Group.OUTDOOR, "USB 调试保持打开",
                when {
                    usbOn && usbTemp -> "现在是 App 临时打开的，停止服务时会关回。开机自动启动需要你自己把它设为常开"
                    usbOn -> "离开 Wi‑Fi 后后台服务也能继续运行"
                    else -> "关着时离开 Wi‑Fi 后后台服务会停止，开机也不会自动启动"
                },
                usbOn && !usbTemp, action = if (usbOn && usbTemp) "设为常开" else "去打开"))
            add(Item(Id.AUTO_LAUNCH, Group.OUTDOOR, "开机自动启动", "手机重启后连上记住的 Wi‑Fi 自动启动后台服务",
                AutoLaunch.isEnabled(ctx), action = "开启"))
            if (isXiaomi) {
                add(Item(Id.MIUI_AUTOSTART, Group.OUTDOOR, "小米：允许自启动", "开机自动启动需要", confirmed(ctx, Id.MIUI_AUTOSTART), manual = true, action = "去设置"))
            }
            add(Item(Id.NEARBY, Group.CLUSTER, "附近设备权限", "找仪表的蓝牙、建立直连网络。连接仪表时再申请",
                // 按当前车辆的连接方式查；还没车时按蓝牙配网（要求最多）
                dev.motodeck.garage.Garage.current?.profile?.link?.let { ClusterLinks.hasPermissions(ctx, it) }
                    ?: EasyConnBleLink.hasPermissions(ctx, scan = true)))
        }
    }

    /**
     * 小米「USB 调试（安全设置）」：true / false；读不到返回 null。
     * 主界面每 2 秒重检一次，不能每次都在主线程起 getprop 进程：第一次同步读，之后过期了在后台刷新、先用旧值。
     */
    @Volatile private var adbInput: Boolean? = null
    @Volatile private var adbInputAt = 0L
    @Volatile private var adbInputRefreshing = false
    private fun miuiAdbInput(): Boolean? {
        val now = android.os.SystemClock.elapsedRealtime()
        if (adbInputAt == 0L) { adbInput = readAdbInput(); adbInputAt = now }
        else if (now - adbInputAt > 5_000 && !adbInputRefreshing) {
            adbInputRefreshing = true
            Thread({ adbInput = readAdbInput(); adbInputAt = android.os.SystemClock.elapsedRealtime(); adbInputRefreshing = false }, "getprop").start()
        }
        return adbInput
    }

    private fun readAdbInput(): Boolean? = runCatching {
        val p = ProcessBuilder("getprop", "persist.security.adbinput").redirectErrorStream(true).start()
        val v = p.inputStream.bufferedReader().readText().trim()
        p.waitFor()
        when (v) { "1" -> true; "0" -> false; else -> null }
    }.getOrNull()

    fun requiredMissing(ctx: Context) = all(ctx).count { it.group == Group.REQUIRED && !it.ok }
    fun outdoorMissing(ctx: Context) = all(ctx).filter { it.group == Group.OUTDOOR && !it.ok }

    /** 去处理：返回要打开的系统页面；null 表示 App 内处理（配对、自动启动开关）。厂商页面打不开时退回通用页面。 */
    fun intentFor(ctx: Context, id: Id): Intent? {
        val pkg = Uri.parse("package:${ctx.packageName}")
        return when (id) {
            Id.NOTIFICATIONS -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            Id.DEV_OPTIONS -> Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
            Id.BATTERY -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg)
            Id.MIUI_NOTIF_STYLE -> Intent(Settings.ACTION_SETTINGS)
            Id.MIUI_USB_SECURITY -> Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            Id.MIUI_AUTOSTART -> Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
            Id.USB_DEBUG -> if (Launcher.usbIsTemporary(ctx)) null else Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            Id.PAIRED, Id.AUTO_LAUNCH, Id.NEARBY -> null
        }
    }

    /** 打开系统页面；失败时退回 App 详情页，再不行退回设置首页。 */
    fun open(ctx: Context, intent: Intent) {
        val tries = listOf(intent, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")), Intent(Settings.ACTION_SETTINGS))
        for (i in tries) {
            try {
                ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return
            } catch (e: Exception) {
                AppLog.i("打不开 ${i.action ?: i.component}：${e.javaClass.simpleName}")
            }
        }
    }
}
