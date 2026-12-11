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
 * 代理输入（白皮书 6.3）：在预览里点了虚拟屏上应用的输入框，MotoDeck 在手机主屏用一个看不见的输入框弹系统键盘，
 * 打的字由守护进程实时写进那个输入框，键盘上的搜索键由守护进程替它执行。
 *
 * 只在有预览在屏上时监听（[acquire] / [release] 计数）：监听期间系统里算有一个无障碍连接，
 * 骑行锁屏、App 在后台时不应挂着。打一个字写一次；上一次没写完时只写最新内容。
 * 每次写入、执行都带守护进程给的输入编号（fieldId）；换了输入框，排队中的旧内容直接丢掉，守护进程也会拒绝旧编号。
 */
object ProxyInput {
    /** 当前要代理的输入框。fieldId 由守护进程给；serial 每次获得焦点都变，界面据此重置隐形输入框。 */
    data class Field(val displayId: Int, val fieldId: Int, val initialText: String, val password: Boolean, val serial: Long)

    private val _field = MutableStateFlow<Field?>(null)
    val field: StateFlow<Field?> = _field.asStateFlow()

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "motodeck-proxy-input") }
    private val lock = Any()
    private var users = 0
    private var serial = 0L

    /** 还没写出去的最新内容。 */
    private class Pending(val displayId: Int, val fieldId: Int, val text: String)
    private var pending: Pending? = null

    private val listener = object : IMotoDeckInputListener.Stub() {
        override fun onTextFieldFocused(displayId: Int, fieldId: Int, text: String?, password: Boolean) {
            val f = synchronized(lock) {
                // 换了输入框：还没写出去的是上一个输入框的内容，丢掉
                pending = null
                Field(displayId, fieldId, text.orEmpty(), password, ++serial)
            }
            AppLog.i("代理输入：屏 $displayId 输入 #$fieldId 获得焦点（已有 ${f.initialText.length} 字）")
            _field.value = f
        }

        override fun onTextFieldCleared(displayId: Int, fieldId: Int) {
            _field.compareAndSet(_field.value?.takeIf { it.displayId == displayId && it.fieldId == fieldId } ?: return, null)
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

    /** 隐形输入框拿到焦点后，把窗口焦点从虚拟屏拿回 MotoDeck，键盘才弹得出来。在后台线程调用。 */
    fun returnFocusBlocking(): Boolean =
        runCatching { DaemonClient.get()?.returnInputFocus() == true }.getOrDefault(false)

    /** 隐形输入框内容变了：写进虚拟屏上的输入框。 */
    fun update(f: Field, text: String) {
        // 立即写；上一次还没写完时只留最新内容，写完接着写这一份
        synchronized(lock) { pending = Pending(f.displayId, f.fieldId, text.take(Protocol.MAX_PROXY_TEXT)) }
        worker.execute(::flush)
    }

    /** 按了键盘上的搜索键：先写完最后的内容，再让对方执行，结束这次输入。 */
    fun submit(f: Field, text: String) {
        synchronized(lock) { pending = Pending(f.displayId, f.fieldId, text.take(Protocol.MAX_PROXY_TEXT)) }
        _field.compareAndSet(f, null)
        worker.execute {
            flush()
            runCatching { DaemonClient.get()?.submitFocusedText(f.displayId, f.fieldId) }
                .onFailure { AppLog.e("代理输入：执行搜索失败", it) }
        }
    }

    /** 用户收起了键盘，或键盘一直弹不出来：结束这次输入。虚拟屏上的输入框保持原样。 */
    fun dismiss(f: Field) {
        if (!_field.compareAndSet(f, null)) return
        // 先写完还没写出去的内容，再告诉守护进程这次输入结束了（同一个输入框再获得焦点算新的输入）
        worker.execute {
            flush()
            runCatching { DaemonClient.get()?.endInput(f.displayId, f.fieldId) }
                .onFailure { AppLog.e("代理输入：结束输入失败", it) }
        }
    }

    private fun flush() {
        val p = synchronized(lock) { pending.also { pending = null } } ?: return
        runCatching { DaemonClient.get()?.setFocusedText(p.displayId, p.fieldId, p.text) }
            .onFailure { AppLog.e("代理输入：写入失败（${p.text.length} 字）", it) }
    }
}

/** 隐形输入框里的文字哪些该同步：拼音组字中的部分（还没上屏）不写过去，免得对方按拼音字母去搜。 */
object ProxyText {
    fun committed(text: String, compositionStart: Int?, compositionEnd: Int?): String {
        if (compositionStart == null || compositionEnd == null) return text
        val s = compositionStart.coerceIn(0, text.length)
        val e = compositionEnd.coerceIn(s, text.length)
        return text.removeRange(s, e)
    }
}
