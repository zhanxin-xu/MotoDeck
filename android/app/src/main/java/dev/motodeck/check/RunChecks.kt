// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.check

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import dev.motodeck.auto.AutoLaunch
import dev.motodeck.cluster.link.ClusterLinks
import dev.motodeck.cluster.link.EasyConnBleLink
import dev.motodeck.launch.AppLog
import dev.motodeck.launch.DebugToggles
import dev.motodeck.launch.DevSettings
import dev.motodeck.launch.Launcher
import dev.motodeck.launch.Pairing
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 运行检查（交互设计第 3 节）。每一项：能自动检测的读系统状态；检测不到的由用户点「我已打开 / 我已改好」确认，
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

    /**
     * [manual]：系统未开放查询（或当前机型读不到）时靠用户确认。
     * [action]：去处理按钮文字，null 表示这里不处理。
     * [actionEnabled]：前置条件（如开发者选项）还没开时先禁用，防止跳错页面。
     * [optional]：用户主动关闭的可选功能（如开机自动启动），不计入未完成警告。
     */
    data class Item(
        val id: Id,
        val group: Group,
        val title: String,
        val hint: String,
        val ok: Boolean,
        val manual: Boolean = false,
        val action: String? = null,
        val actionEnabled: Boolean = true,
        val optional: Boolean = false,
    )

    val isXiaomi: Boolean get() = Build.MANUFACTURER.equals("Xiaomi", true) || Build.BRAND.equals("Redmi", true) || Build.BRAND.equals("POCO", true)

    private const val OP_MIUI_AUTO_START = 10008
    /** Android 17 QPR1 起部分系统不让应用读开发者选项和 USB 调试的状态，只能请用户确认。 */
    private const val HIDDEN_HINT = "已经打开但这里没打勾的，点「我已打开」（部分 Android 17 系统不让应用读取这一项）"
    private const val PAIRING_CHANNEL = "pairing"

    private val _revision = MutableStateFlow(0)
    /** 状态或异步系统检查完成时递增，驱动界面立刻重检，不等轮询。 */
    val revision = _revision.asStateFlow()

    private val _refreshing = MutableStateFlow(false)
    /** 异步系统检查（getprop）是否正在执行，供「一项一项处理」等待新结果再决定是否前进。 */
    val refreshing = _refreshing.asStateFlow()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("run_checks", Context.MODE_PRIVATE)
    fun confirmed(ctx: Context, id: Id) = prefs(ctx).getBoolean(id.name, false)
    fun confirm(ctx: Context, id: Id) {
        prefs(ctx).edit().putBoolean(id.name, true).apply()
        notifyChanged(refreshAsync = false)
    }

    /** 出现症状（配对通知没有输入框、点击虚拟屏无效）时撤销确认，运行检查和主界面重新提示。 */
    fun revoke(ctx: Context, id: Id, why: String) {
        if (!confirmed(ctx, id)) return
        prefs(ctx).edit().putBoolean(id.name, false).apply()
        AppLog.i("运行检查：撤销「$id」的确认（$why）")
        notifyChanged(refreshAsync = false)
    }

    /**
     * 通知观察者立刻重检；[refreshAsync] 为 true 时在后台重读 `persist.security.adbinput`，
     * 读完后再推一次 revision，确保从系统设置返回后立即变绿。
     */
    fun notifyChanged(refreshAsync: Boolean = false) {
        _revision.update { it + 1 }
        if (refreshAsync && isXiaomi) refreshAdbInputAsync()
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

    /** 通知权限及配对通知渠道是否可用（参考 Shizuku：不仅看运行时权限，也看系统总开关和配对渠道）。 */
    fun isNotificationsEnabled(ctx: Context): Boolean {
        if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return false
        val ch = nm.getNotificationChannel(PAIRING_CHANNEL)
        return ch == null || ch.importance != NotificationManager.IMPORTANCE_NONE
    }

    /**
     * 开发者选项的已知状态，null = 不知道。Android 17 QPR1 起系统对应用一律报 0（[DevSettings]）：
     * 此时守护进程在就问它；不在时无线调试开着也能证明开发者选项开着（关掉开发者选项会连带关掉无线调试）。
     */
    fun devOptionsState(ctx: Context): Boolean? = when (DevSettings.state(ctx, DevSettings.DEV)) {
        1 -> true
        0 -> false
        else -> if (DebugToggles(ctx).get(DebugToggles.WIFI) == 1) true else null
    }

    /** 不知道时：用户点过「我已打开」，或已经配对成功过（配对要用无线调试，必须先开开发者选项）。 */
    fun isDevOptionsEnabled(ctx: Context): Boolean =
        devOptionsState(ctx) ?: (confirmed(ctx, Id.DEV_OPTIONS) || Pairing.isPaired(ctx))

    /** USB 调试的已知状态，null = 不知道（系统隐藏、守护进程也不在）。 */
    fun usbDebugState(ctx: Context): Boolean? = DevSettings.state(ctx, DebugToggles.USB)?.let { it == 1 }

    /** 不知道时以用户的「我已打开」为准；守护进程起来后会按真实值更新这份确认（[DevSettings.rememberUsb]）。 */
    fun isUsbDebugOn(ctx: Context): Boolean = usbDebugState(ctx) ?: confirmed(ctx, Id.USB_DEBUG)

    /** 小米自启动是否已打开：优先反射 AppOps 10008 检测，读不到时退回手动确认。 */
    fun isMiuiAutoStartOk(ctx: Context): Boolean =
        miuiAutoStart(ctx) == true || confirmed(ctx, Id.MIUI_AUTOSTART)

    fun all(ctx: Context): List<Item> {
        val devKnown = devOptionsState(ctx)
        val devOn = devKnown ?: (confirmed(ctx, Id.DEV_OPTIONS) || Pairing.isPaired(ctx))
        val usbKnown = usbDebugState(ctx)
        val usbOn = usbKnown ?: confirmed(ctx, Id.USB_DEBUG)
        val usbTemp = Launcher.usbIsTemporary(ctx)
        val autoOn = AutoLaunch.isEnabled(ctx)
        return buildList {
            add(Item(
                Id.NOTIFICATIONS, Group.REQUIRED, "通知权限",
                "配对码要在通知里输入，投屏状态也在通知里",
                isNotificationsEnabled(ctx), action = "去允许",
            ))
            add(Item(
                Id.BATTERY, Group.REQUIRED, "后台运行不受限",
                if (isXiaomi) "防止锁屏骑行被系统停掉。小米另请在应用信息 →「省电策略」确认「无限制」" else "防止锁屏骑行被系统停掉",
                ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName),
                action = "去允许",
            ))
            if (isXiaomi) {
                val autoStart = miuiAutoStart(ctx)
                val autoStartOk = autoStart == true || confirmed(ctx, Id.MIUI_AUTOSTART)
                add(Item(
                    Id.MIUI_AUTOSTART, Group.REQUIRED, "小米：允许自启动",
                    "防止锁屏骑行被系统冻结断连，并保证手机重启后能自动就绪。在打开的应用信息页里打开「自启动」",
                    autoStartOk, manual = autoStart != true, action = "去设置",
                ))
                add(Item(
                    Id.MIUI_NOTIF_STYLE, Group.REQUIRED, "小米：通知样式为「原生样式」",
                    "否则配对通知里没有输入框。路径：设置 → 通知与状态栏（或通知与控制中心）→ 通知样式",
                    confirmed(ctx, Id.MIUI_NOTIF_STYLE), manual = true, action = "去设置",
                ))
            }
            add(Item(
                Id.DEV_OPTIONS, Group.REQUIRED, "开发者选项",
                (if (isXiaomi) "没有它无法配对和保活。在「我的设备 → 全部参数」里连点「OS 版本」7 次" else "没有它无法配对和保活。在「关于手机」里连点「版本号」7 次") +
                    if (devKnown == null) "。$HIDDEN_HINT" else "",
                devOn, manual = devKnown == null, action = "去打开",
            ))
            // 放在开发者选项正下方：首次引导里开完开发者选项后，和下面小米「USB 调试（安全设置）」一次在同一页开完
            add(Item(
                Id.USB_DEBUG, Group.OUTDOOR, "USB 调试保持打开",
                when {
                    !devOn -> "请先完成上面的「开发者选项」"
                    usbKnown == null && !usbOn -> "离开 Wi‑Fi 后后台服务不断开，重启后也能自动就绪。$HIDDEN_HINT"
                    usbOn && usbTemp -> "当前是 App 临时打开的，停止服务时会关回。离开 Wi‑Fi 保活与开机自动启动需要它常开（部分银行 App 可能提示风险，可在设置关闭自动启动）"
                    usbOn -> "离开 Wi‑Fi 后后台服务不断开，重启后也能自动就绪"
                    autoOn -> "关闭时离开 Wi‑Fi 会断开后台服务，且手机重启后无法自动启动；部分银行 App 可能提示风险，如不想常开可在「设置 → 后台服务」关闭自动启动"
                    else -> "已关闭开机自动启动：每次手动启动时会临时打开、停止服务时关回；但手机重启后需在有 Wi‑Fi 时手动启动"
                },
                ok = usbOn && !usbTemp,
                manual = usbKnown == null && devOn,
                action = when {
                    !devOn -> "需先开开发者选项"
                    usbOn && usbTemp -> "设为常开"
                    else -> "去打开"
                },
                actionEnabled = devOn,
                optional = !autoOn,
            ))
            if (isXiaomi) {
                // 实测 HyperOS 普通应用能读到 persist.security.adbinput（开 = 1）；读不到时退回手动确认
                val adbInput = miuiAdbInput()
                add(Item(
                    Id.MIUI_USB_SECURITY, Group.REQUIRED, "小米：USB 调试（安全设置）",
                    if (!devOn) "请先完成上面的「开发者选项」" else "否则在 App 里点虚拟屏没反应。开发者选项里，就在「USB 调试」正下面",
                    adbInput ?: confirmed(ctx, Id.MIUI_USB_SECURITY),
                    manual = devOn && adbInput == null,
                    action = if (devOn) "去打开" else "需先开开发者选项",
                    actionEnabled = devOn,
                ))
            }
            add(Item(
                Id.PAIRED, Group.REQUIRED, "已配对",
                "让 MotoDeck 能连本机的调试服务。超过 7 天没启动过，系统可能会让配对失效，要重新配一次",
                Pairing.isPaired(ctx), action = "去配对",
            ))
            add(Item(
                Id.AUTO_LAUNCH, Group.OUTDOOR, "开机后连 Wi‑Fi 自动启动",
                if (autoOn) "手机重启或更新后，连上记住的 Wi‑Fi 自动准备好，避免出门没 Wi‑Fi 启动不了"
                else "已关闭。平时可手动停服务关掉 USB 调试，但手机重启或更新后须在有 Wi‑Fi 时手动点「启动」，否则出门无法投屏",
                ok = autoOn,
                action = if (autoOn) null else "开启",
                optional = !autoOn,
            ))
            add(Item(
                Id.NEARBY, Group.CLUSTER, "附近设备权限", "找仪表的蓝牙、建立直连网络。连接仪表时再申请",
                // 按当前车辆的连接方式查；还没车时按蓝牙配网（要求最多）
                dev.motodeck.garage.Garage.current?.profile?.link?.let { ClusterLinks.hasPermissions(ctx, it) }
                    ?: EasyConnBleLink.hasPermissions(ctx, scan = true),
            ))
        }
    }

    /** 引导第 1 步（A1）显示的项：全部必需项（配对留给 A2）+ USB 调试（与小米安全设置在同一页一次配齐）。 */
    fun filterForScreen(items: List<Item>, guide: Boolean): List<Item> =
        if (!guide) items
        else items.filter { (it.group == Group.REQUIRED && it.id != Id.PAIRED) || it.id == Id.USB_DEBUG }

    /**
     * 主界面黄色提示条：用户主动关闭开机自动启动时不再反复催促；
     * 开启开机自动启动但前置条件（如 USB 调试常开）未满足时才提示。
     */
    fun outdoorBanner(items: List<Item>, autoLaunchEnabled: Boolean): Item? {
        if (!autoLaunchEnabled) return null
        return items.firstOrNull { it.group == Group.OUTDOOR && !it.ok && !it.optional }
    }

    /**
     * 小米「USB 调试（安全设置）」：true / false；读不到返回 null。
     * 第一次同步读，之后由 [refreshAdbInputAsync] 在切回页面时立刻后台重读并通知 UI，不再用 5 秒陈旧缓存卡住。
     */
    @Volatile private var adbInput: Boolean? = null
    @Volatile private var adbInputLoaded = false
    private val adbInputLock = Any()
    private var adbInputPending = false

    private fun miuiAdbInput(): Boolean? {
        if (!adbInputLoaded) {
            adbInput = readAdbInput()
            adbInputLoaded = true
        }
        return adbInput
    }

    private fun refreshAdbInputAsync() {
        synchronized(adbInputLock) {
            if (_refreshing.value) {
                adbInputPending = true
                return
            }
            _refreshing.value = true
            adbInputPending = false
        }
        Thread({
            try {
                while (true) {
                    val v = readAdbInput()
                    val changed = !adbInputLoaded || adbInput != v
                    adbInput = v
                    adbInputLoaded = true
                    var again = false
                    synchronized(adbInputLock) {
                        if (adbInputPending) {
                            adbInputPending = false
                            again = true
                        } else {
                            _refreshing.value = false
                        }
                    }
                    if (changed || !again) _revision.update { it + 1 }
                    if (!again) break
                }
            } catch (t: Throwable) {
                synchronized(adbInputLock) {
                    adbInputPending = false
                    _refreshing.value = false
                }
                AppLog.i("读取 persist.security.adbinput 失败：${t.javaClass.simpleName}")
            }
        }, "getprop").start()
    }

    private fun readAdbInput(): Boolean? = runCatching {
        val p = ProcessBuilder("getprop", "persist.security.adbinput").redirectErrorStream(true).start()
        val v = p.inputStream.bufferedReader().readText().trim()
        p.waitFor()
        when (v) { "1" -> true; "0" -> false; else -> null }
    }.getOrNull()

    /**
     * 通过 MIUI/HyperOS 私有 AppOps 10008 读取自启动状态。
     * 仅明确返回 MODE_ALLOWED / MODE_IGNORED 时采信；其他值或反射受限时返回 null 退回手动确认，绝不误锁引导。
     */
    private fun miuiAutoStart(ctx: Context): Boolean? = runCatching {
        val mgr = ctx.getSystemService(AppOpsManager::class.java) ?: return null
        val m = AppOpsManager::class.java.getMethod(
            "checkOpNoThrow",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            String::class.java,
        )
        when (m.invoke(mgr, OP_MIUI_AUTO_START, Process.myUid(), ctx.packageName) as Int) {
            AppOpsManager.MODE_ALLOWED -> true
            AppOpsManager.MODE_IGNORED -> false
            else -> null
        }
    }.getOrNull()

    fun requiredMissing(ctx: Context) = all(ctx).count { it.group == Group.REQUIRED && !it.ok }
    fun outdoorMissing(ctx: Context): List<Item> {
        val autoOn = AutoLaunch.isEnabled(ctx)
        return if (!autoOn) emptyList() else all(ctx).filter { it.group == Group.OUTDOOR && !it.ok && !it.optional }
    }

    /** 构造开发者选项 Intent，附带高亮项 key（Shizuku 做法：支持滚动高亮「无线调试 / USB 调试」）。 */
    fun devOptionsIntent(highlightKey: String? = null): Intent =
        Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            if (highlightKey != null) {
                putExtra(":settings:fragment_args_key", highlightKey)
                putExtra(":settings:show_fragment_args", Bundle().apply {
                    putString(":settings:fragment_args_key", highlightKey)
                })
            }
        }

    /** 按项返回按优先级排列的候选系统页，每项有贴合自己的兜底，不再一律跌进应用信息页。 */
    fun intentsFor(ctx: Context, id: Id): List<Intent> {
        val pkg = Uri.parse("package:${ctx.packageName}")
        val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
        val settingsHome = Intent(Settings.ACTION_SETTINGS)
        return when (id) {
            Id.NOTIFICATIONS -> listOf(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName),
                appDetails,
            )
            Id.DEV_OPTIONS -> listOf(
                Intent(Settings.ACTION_DEVICE_INFO_SETTINGS),
                settingsHome,
            )
            Id.BATTERY -> buildList {
                add(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg))
                if (isXiaomi) {
                    add(Intent().setComponent(ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"))
                        .putExtra("package_name", ctx.packageName)
                        .putExtra("package_label", "MotoDeck"))
                }
                add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                add(appDetails)
            }
            Id.MIUI_NOTIF_STYLE -> listOf(
                Intent("android.settings.NOTIFICATION_SETTINGS"),
                settingsHome,
            )
            Id.MIUI_USB_SECURITY -> if (isDevOptionsEnabled(ctx)) {
                listOf(devOptionsIntent("adb_input"), settingsHome)
            } else {
                listOf(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS), settingsHome)
            }
            Id.USB_DEBUG -> when {
                Launcher.usbIsTemporary(ctx) -> emptyList()
                isDevOptionsEnabled(ctx) -> listOf(devOptionsIntent("enable_adb"), settingsHome)
                else -> listOf(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS), settingsHome)
            }
            // 小米应用信息页第一屏直接就是本应用的「自启动」开关（旁边也是省电策略），比在几十个 App 的总表里翻更准
            Id.MIUI_AUTOSTART -> listOf(
                appDetails,
                Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
                settingsHome,
            )
            Id.PAIRED, Id.AUTO_LAUNCH, Id.NEARBY -> emptyList()
        }
    }

    /** 兼容单 Intent 查询（取优先级最高的候选）。 */
    fun intentFor(ctx: Context, id: Id): Intent? = intentsFor(ctx, id).firstOrNull()

    /** 打开某项对应的系统设置页。 */
    fun openFor(ctx: Context, id: Id) {
        val list = intentsFor(ctx, id)
        if (list.isNotEmpty()) openList(ctx, list)
    }

    /** 打开开发者选项并尝试高亮指定开关（例如配对时高亮 `toggle_adb_wireless`）。 */
    /** @param adjacent MotoDeck 在小窗 / 分屏里时为 true：设置开在旁边，系统配对弹窗和 MotoDeck 能同时看见。 */
    fun openDevOptions(ctx: Context, highlightKey: String? = null, adjacent: Boolean = false) {
        openList(ctx, listOf(devOptionsIntent(highlightKey), Intent(Settings.ACTION_SETTINGS)),
            if (adjacent) Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT else 0)
    }

    /** 打开系统页面；对设置类页面加 CLEAR_TASK，避免系统把后台停留在上一页的旧设置栈拉回前台。 */
    fun open(ctx: Context, intent: Intent) = openList(ctx, listOf(intent, Intent(Settings.ACTION_SETTINGS)))

    private fun openList(ctx: Context, intents: List<Intent>, extraFlags: Int = 0) {
        for (raw in intents) {
            try {
                val i = Intent(raw)
                val isSystemDialog = i.action == Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
                if (isSystemDialog) {
                    if (ctx !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                } else {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or extraFlags)
                }
                ctx.startActivity(i)
                return
            } catch (e: Exception) {
                AppLog.i("打不开 ${raw.action ?: raw.component}：${e.javaClass.simpleName}")
            }
        }
    }
}
