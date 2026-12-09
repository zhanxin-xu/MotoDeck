// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.launch

import android.content.Context
import dev.motodeck.auto.AutoLaunch
import dev.motodeck.client.DaemonClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 是否已配对（运行检查「已配对」、引导 A2）。系统不提供查询，按结果记：配对成功或自连成功记为已配对，
 * 自连时被要求配对记为未配对。老版本升级上来没有记录时，守护进程在跑或拉起成功过（记住过网络）就算已配对。
 */
object Pairing {
    private const val PREFS = "pairing"
    private const val KEY = "paired"
    private val _paired = MutableStateFlow<Boolean?>(null)
    val paired = _paired.asStateFlow()
    /** 最近一次配对成功的时间（elapsedRealtime）：配对页据此判断「这次」配好了。 */
    private val _pairedAt = MutableStateFlow(0L)
    val pairedAt = _pairedAt.asStateFlow()

    fun isPaired(ctx: Context): Boolean {
        _paired.value?.let { return it }
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val v = if (p.contains(KEY)) p.getBoolean(KEY, false)
        else DaemonClient.isAlive() || AutoLaunch.knownNetworks(ctx).isNotEmpty()
        _paired.value = v
        return v
    }

    @JvmStatic fun markPaired(ctx: Context) = set(ctx, true)
    @JvmStatic fun onPairingSucceeded(ctx: Context) { set(ctx, true); _pairedAt.value = android.os.SystemClock.elapsedRealtime() }
    @JvmStatic fun markUnpaired(ctx: Context) = set(ctx, false)

    private fun set(ctx: Context, v: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, v).apply()
        _paired.value = v
    }
}
