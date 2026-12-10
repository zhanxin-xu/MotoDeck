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

/**
 * 配对进度：配对服务（通知）和配对页共用一份状态。以前进度只写在通知里，
 * 页面从头到尾显示「正在等你输入」，用户分不清是「还没找到系统弹窗」还是「通知里没有输入框」。
 */
object PairingProgress {
    enum class Stage {
        /** 没在配对。 */
        IDLE,
        /** 在后台找系统「使用配对码配对设备」弹窗（mDNS 配对端口），这时通知里还没有输入框。 */
        SEARCHING,
        /** 找到了，等用户在通知里输入配对码。 */
        FOUND,
        /** 收到配对码，正在配对。 */
        PAIRING,
        /** 这次输入没配上（配对码不对等），弹窗还开着，可以直接重输。 */
        FAILED,
        /** 5 分钟内没找到系统弹窗，已停止寻找。 */
        NOT_FOUND,
    }

    /** [since] 是进入这个阶段的时间（elapsedRealtime）；[message] 是给用户看的补充说明，如上次失败的原因。 */
    data class State(val stage: Stage, val since: Long, val message: String? = null)

    private val _state = MutableStateFlow(State(Stage.IDLE, 0L))
    val state = _state.asStateFlow()

    @JvmStatic @JvmOverloads
    fun set(stage: Stage, message: String? = null) {
        _state.value = State(stage, android.os.SystemClock.elapsedRealtime(), message)
    }

    /** 失败的原因分两类，决定下一步：配对码不对就直接重输；连不上说明系统弹窗已经关了，要重新找。 */
    enum class Failure { WRONG_CODE, DIALOG_CLOSED, OTHER }

    @JvmStatic
    fun classify(e: Throwable?): Failure {
        // libadb 的 pair() 返回 false 或交换报文失败（SPAKE2 校验不过）都是配对码不对
        if (e == null) return Failure.WRONG_CODE
        var t: Throwable? = e
        while (t != null) {
            if (t is java.net.ConnectException || t is java.net.SocketTimeoutException || t is java.net.NoRouteToHostException) return Failure.DIALOG_CLOSED
            val msg = t.message.orEmpty()
            if (msg.contains("Exchanging message", true) || msg.contains("peer info", true)) return Failure.WRONG_CODE
            if (t is javax.net.ssl.SSLException) return Failure.WRONG_CODE
            t = t.cause
        }
        return Failure.OTHER
    }

    @JvmStatic
    fun failureMessage(f: Failure): String = when (f) {
        Failure.WRONG_CODE -> "配对码不对。请对照系统弹窗上的 6 位数字重新输入（弹窗重新打开后配对码会变）"
        Failure.DIALOG_CLOSED -> "连不上系统的配对弹窗，它可能已经关了。请重新点「使用配对码配对设备」，MotoDeck 会自动找到新弹窗"
        Failure.OTHER -> "这次没配上。请关掉系统弹窗，重新点「使用配对码配对设备」后再输入一次"
    }

    /** 从用户输入里取配对码：只留数字（全角数字转成半角），必须正好 6 位，否则返回 null。 */
    @JvmStatic
    fun normalizeCode(input: CharSequence?): String? {
        val digits = input?.mapNotNull { c -> Character.digit(c, 10).takeIf { it >= 0 } }?.joinToString("").orEmpty()
        return digits.takeIf { it.length == 6 }
    }
}
