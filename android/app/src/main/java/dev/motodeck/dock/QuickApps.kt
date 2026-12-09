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

    /** 系统有这个兼容开关（Android 16 起），且这块屏是横向大屏时，横屏铺满才有意义。 */
    fun landscapeAvailable(spec: DisplaySpec): Boolean =
        Build.VERSION.SDK_INT >= 36 && spec.width > spec.height && spec.smallestWidthDp >= DisplaySpec.LARGE_SCREEN_DP

    /**
     * 在 [spec] 这块屏上打开 [pkg] 前是否要打开兼容开关。自动 = 横向大屏就打开：
     * 判断"这个应用不开就铺不满"做不到可靠检测，开关只在大屏上生效、已开着就跳过，所以统一打开。
     */
    fun wantsCompat(pkg: String, spec: DisplaySpec): Boolean = when (modeOf(pkg)) {
        LandscapeMode.AUTO -> landscapeAvailable(spec)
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
