// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.session

import dev.motodeck.client.DaemonClient
import dev.motodeck.launch.AppLog
import dev.motodeck.protocol.IMotoDeckInputListener
import dev.motodeck.protocol.Protocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/**
 * 代理输入（白皮书 6.3）：在预览里点了虚拟屏上应用的输入框，手机主屏底部出现 MotoDeck 自己的输入栏并弹系统键盘，
 * 打的字由守护进程实时写进那个输入框，点「搜索」由守护进程替它执行。
 *
 * 只在有预览在屏上时监听（[acquire] / [release] 计数）：监听期间系统里算有一个无障碍连接，
 * 骑行锁屏、App 在后台时不应挂着。打一个字写一次；上一次没写完时只写最新内容。
 */
object ProxyInput {
    /** 当前要代理的输入框。serial 每次获得焦点都变，界面据此重置输入栏。 */
    data class Field(val displayId: Int, val initialText: String, val password: Boolean, val serial: Long)

    private val _field = MutableStateFlow<Field?>(null)
    val field: StateFlow<Field?> = _field.asStateFlow()

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "motodeck-proxy-input") }
    private val lock = Any()
    private var users = 0
    private var serial = 0L
    /** 还没写出去的最新内容（displayId 到文字）。 */
    private var pending: Pair<Int, String>? = null

    private val listener = object : IMotoDeckInputListener.Stub() {
        override fun onTextFieldFocused(displayId: Int, text: String?, password: Boolean) {
            val f = Field(displayId, text.orEmpty(), password, synchronized(lock) { ++serial })
            AppLog.i("代理输入：屏 $displayId 输入框获得焦点（已有 ${f.initialText.length} 字）")
            _field.value = f
        }

        override fun onTextFieldCleared(displayId: Int) {
            if (_field.value?.displayId == displayId) _field.value = null
        }
    }

    /** 预览出现时调用。 */
    fun acquire() {
        val first = synchronized(lock) { ++users == 1 }
        if (first) worker.execute { register(true) }
    }

    /** 预览消失时调用。 */
    fun release() {
        val last = synchronized(lock) { users = (users - 1).coerceAtLeast(0); users == 0 }
        if (last) {
            _field.value = null
            worker.execute { register(false) }
        }
    }

    /** 守护进程重启后（握手成功）补注册。 */
    fun onDaemonReady() {
        if (synchronized(lock) { users > 0 }) worker.execute { register(true) }
    }

    private fun register(on: Boolean) {
        val d = DaemonClient.get() ?: return
        runCatching { d.setInputListener(if (on) listener else null) }
            .onFailure { AppLog.e("代理输入：${if (on) "开始" else "停止"}监听失败", it) }
    }

    /** 输入栏出现后，把焦点从虚拟屏拿回 MotoDeck，键盘才弹得出来。在后台线程调用。 */
    fun returnFocusBlocking(): Boolean =
        runCatching { DaemonClient.get()?.returnInputFocus() == true }.getOrDefault(false)

    /** 输入栏内容变了：写进虚拟屏上的输入框。只写最新的内容。 */
    fun update(displayId: Int, text: String) {
        // 立即写；上一次还没写完时只留最新内容，写完接着写这一份
        synchronized(lock) { pending = displayId to text.take(Protocol.MAX_PROXY_TEXT) }
        worker.execute(::flush)
    }

    /** 点了「搜索」：先写完最后的内容，再让对方执行，结束这次输入。 */
    fun submit(displayId: Int, text: String) {
        synchronized(lock) { pending = displayId to text.take(Protocol.MAX_PROXY_TEXT) }
        _field.value = null
        worker.execute {
            flush()
            runCatching { DaemonClient.get()?.submitFocusedText(displayId) }
                .onFailure { AppLog.e("代理输入：执行搜索失败", it) }
        }
    }

    /** 用户收起了输入栏或键盘。虚拟屏上的输入框保持原样。 */
    fun dismiss() {
        _field.value = null
    }

    private fun flush() {
        val p = synchronized(lock) { pending.also { pending = null } } ?: return
        runCatching { DaemonClient.get()?.setFocusedText(p.first, p.second) }
            .onFailure { AppLog.e("代理输入：写入失败（${p.second.length} 字）", it) }
    }
}

/** 输入栏文字里哪些该同步：拼音组字中的部分（还没上屏）不写过去，免得对方按拼音字母去搜。 */
object ProxyText {
    fun committed(text: String, compositionStart: Int?, compositionEnd: Int?): String {
        if (compositionStart == null || compositionEnd == null) return text
        val s = compositionStart.coerceIn(0, text.length)
        val e = compositionEnd.coerceIn(s, text.length)
        return text.removeRange(s, e)
    }
}
