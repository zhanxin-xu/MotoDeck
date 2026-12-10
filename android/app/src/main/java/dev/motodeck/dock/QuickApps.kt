// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.dock

import android.content.Context
import android.content.Intent
import android.os.Build
import dev.motodeck.cluster.vehicle.DisplaySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 横屏铺满（交互设计第 6 节）：背后是系统的横屏兼容开关（白皮书 6.2）。 */
enum class LandscapeMode(val label: String) {
    /** 车型屏幕是横向大屏时由 MotoDeck 打开开关；已开着就跳过。 */
    AUTO("自动（推荐）"),
    ALWAYS("总是"),
    /** 关掉开关（会结束该应用一次）。 */
    OFF("关闭"),
}

data class QuickApp(val pkg: String, val mode: LandscapeMode = LandscapeMode.AUTO)

/**
 * 快捷应用栏（交互设计第 6 节）：每排 4 个、最多 12 个；第一个就是默认应用。全局共用一套（Q8）。
 */
object QuickApps {
    const val MAX = 12
    private const val PREFS = "dock"
    private const val KEY_APPS = "apps"
    private const val KEY_INIT = "initialized"
    private const val KEY_SKIP_MOVE_PROMPT = "skip_move_prompt"

    /** 首次使用时预置：已安装的第一个地图应用。 */
    private val PRESET = listOf("com.autonavi.minimap", "com.baidu.BaiduMap", "com.tencent.map")

    private val _apps = MutableStateFlow<List<QuickApp>>(emptyList())
    val apps: StateFlow<List<QuickApp>> = _apps.asStateFlow()

    fun load(ctx: Context) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var list = prefs.getString(KEY_APPS, "").orEmpty().split(',').filter { it.isNotBlank() }.map { item ->
            val pkg = item.substringBefore(':')
            val mode = runCatching { LandscapeMode.valueOf(item.substringAfter(':', "AUTO")) }.getOrDefault(LandscapeMode.AUTO)
            QuickApp(pkg, mode)
        }
        if (!prefs.getBoolean(KEY_INIT, false)) {
            list = PRESET.firstOrNull { launchComponent(ctx, it) != null }?.let { listOf(QuickApp(it)) } ?: emptyList()
            prefs.edit().putBoolean(KEY_INIT, true).apply()
        }
        // 应用被卸载：自动从栏里移除
        val kept = list.filter { launchComponent(ctx, it.pkg) != null }
        _apps.value = kept
        if (kept != list || !prefs.contains(KEY_APPS)) save(ctx, kept)
    }

    private fun save(ctx: Context, list: List<QuickApp>) {
        _apps.value = list
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_APPS, list.joinToString(",") { "${it.pkg}:${it.mode.name}" }).apply()
    }

    val default: QuickApp? get() = _apps.value.firstOrNull()

    fun find(pkg: String): QuickApp? = _apps.value.firstOrNull { it.pkg == pkg }

    fun add(ctx: Context, pkgs: List<String>) {
        val list = _apps.value.toMutableList()
        for (p in pkgs) if (list.none { it.pkg == p } && list.size < MAX) list += QuickApp(p)
        save(ctx, list)
    }

    fun remove(ctx: Context, pkg: String) = save(ctx, _apps.value.filterNot { it.pkg == pkg })

    /** 设为默认 = 移到第一个。 */
    fun setDefault(ctx: Context, pkg: String) {
        val app = find(pkg) ?: return
        save(ctx, listOf(app) + _apps.value.filterNot { it.pkg == pkg })
    }

    /** 编辑态里左右移动一格。 */
    fun move(ctx: Context, pkg: String, delta: Int) {
        val list = _apps.value.toMutableList()
        val i = list.indexOfFirst { it.pkg == pkg }
        val j = i + delta
        if (i < 0 || j !in list.indices) return
        list.add(j, list.removeAt(i))
        save(ctx, list)
    }

    fun setMode(ctx: Context, pkg: String, mode: LandscapeMode) =
        save(ctx, _apps.value.map { if (it.pkg == pkg) it.copy(mode = mode) else it })

    fun modeOf(pkg: String): LandscapeMode = find(pkg)?.mode ?: LandscapeMode.AUTO

    /**
     * 横屏仪表上「横屏铺满」设置才有意义：它决定要不要对该应用做破局（[wantsBreakoutPulse]），
     * 以及（屏够大时）要不要打开系统的兼容开关（[wantsCompat]）。
     */
    fun landscapeAvailable(spec: DisplaySpec): Boolean = spec.width > spec.height

    /**
     * 系统横屏兼容开关能不能生效：Android 16 起、且最短边 ≥ 600dp。按现在的规则（最短边 526dp）横屏仪表达不到，
     * 自动模式下就不打开它（打开会让系统结束该应用一次，却没有效果）。只有竖屏界面的应用在 720dp 时开了开关也照样是竖条（2026-12-10 实测）。
     */
    fun compatEffective(spec: DisplaySpec): Boolean =
        Build.VERSION.SDK_INT >= 36 && spec.width > spec.height && spec.smallestWidthDp >= DisplaySpec.LARGE_SCREEN_DP

    /**
     * 已实测有横屏布局、但冷启动或从手机切过来时会卡在竖条 letterbox 的应用白名单（白皮书 6.2）。
     * 其余应用在「自动」模式下不做破局，避免没有横屏布局的纯竖屏应用出现无意义闪烁；
     * 遇到未收录的同类应用，可在快捷应用中长按把横屏铺满设为「总是」。
     */
    val LETTERBOX_BREAKOUT_PACKAGES = setOf(
        "com.autonavi.minimap", // 高德地图
        "com.baidu.BaiduMap", // 百度地图：冷启动直接横屏，从手机切过来会竖条（2026-12-10 实测）
    )

    /**
     * 在 [spec] 横屏虚拟屏上是否允许对 [pkg] 做破局脉冲：
     * - 「关闭」：不脉冲
     * - 「总是」：允许脉冲（用户显式要求横屏铺满）
     * - 「自动」：仅白名单应用允许脉冲，避免纯竖屏应用出现闪烁
     */
    fun wantsBreakoutPulse(pkg: String, spec: DisplaySpec, mode: LandscapeMode = modeOf(pkg)): Boolean {
        if (spec.width < spec.height) return false
        return when (mode) {
            LandscapeMode.OFF -> false
            LandscapeMode.ALWAYS -> true
            LandscapeMode.AUTO -> pkg in LETTERBOX_BREAKOUT_PACKAGES
        }
    }

    /**
     * 在 [spec] 这块屏上打开 [pkg] 前是否要打开兼容开关。自动 = 开关能生效（[compatEffective]）就打开：
     * 判断"这个应用不开就铺不满"做不到可靠检测，开关只在大屏上生效、已开着就跳过，所以统一打开。
     */
    fun wantsCompat(pkg: String, spec: DisplaySpec): Boolean = when (modeOf(pkg)) {
        LandscapeMode.AUTO -> compatEffective(spec)
        LandscapeMode.ALWAYS -> Build.VERSION.SDK_INT >= 36
        LandscapeMode.OFF -> false
    }

    fun skipMovePrompt(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SKIP_MOVE_PROMPT, false)

    fun setSkipMovePrompt(ctx: Context, skip: Boolean) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SKIP_MOVE_PROMPT, skip).apply()

    /** 包名 → 启动 Activity 组件名；没有启动入口返回 null。 */
    fun launchComponent(ctx: Context, pkg: String): String? =
        ctx.packageManager.getLaunchIntentForPackage(pkg)?.component?.flattenToString()

    /** 桌面上能启动的全部应用（不含本 App），按名称排序。 */
    fun launchable(ctx: Context): List<String> {
        val pm = ctx.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(main, 0).map { it.activityInfo.packageName }.distinct()
            .filter { it != ctx.packageName }
    }
}
