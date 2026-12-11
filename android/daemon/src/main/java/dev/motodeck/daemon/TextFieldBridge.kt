// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.daemon

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.os.Bundle
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.motodeck.protocol.IMotoDeckInputListener
import dev.motodeck.protocol.Protocol

/**
 * 代理输入（白皮书 6.3）：虚拟屏上应用的输入框获得焦点时通知 App，App 在手机主屏用自己的输入框弹系统键盘，
 * 用户打的字由这里实时写进虚拟屏上的输入框。
 *
 * 为什么不直接让系统把键盘给虚拟屏上的应用：键盘显示在手机主屏（FALLBACK_DISPLAY）时，这台小米上弹不弹得出来
 * 取决于主屏的键盘控制目标是谁，是遗留状态，时有时无（docs/validation/vd-ime-proxy.md）。
 *
 * 用 shell 身份的 UiAutomation（和 uiautomator 同一套）读写别的应用的界面：
 * - 连接时带 FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES，不暂停用户已开的无障碍服务；
 * - 只处理本守护进程建的屏，只写当前获得焦点的可编辑节点；每次获得焦点给一个编号（fieldId），
 *   写入和执行都要带上，对不上就不做：切换输入框时还在排队的旧内容不会写进新输入框；
 * - 密码框不把现有内容发给 App（读到的多半是圆点），用户从空白开始重新输入；
 * - 系统对每个无障碍动作都会先把目标窗口设为焦点（AOSP AbstractAccessibilityServiceConnection
 *   .performAccessibilityActionInternal → requestWindowFocus），写完必须立刻把焦点还给 MotoDeck 的输入框，
 *   否则主屏的键盘会跟着焦点走。实测焦点 12~35ms 回来，键盘不收、不闪；
 * - 日志只记长度，不记内容（输入的多半是要去的地址）。
 *
 * 同一时间系统只允许一个 UiAutomation：监听期间后来的 uiautomator 会被系统杀掉。所以只在 App 显示预览时连接。
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
internal class TextFieldBridge(
    private val appPackage: String,
    private val ownsDisplay: (Int) -> Boolean,
) {
    private var thread: HandlerThread? = null
    private var ua: UiAutomation? = null
    private var listener: IMotoDeckInputListener? = null
    /** 最近一次报告给 App 的焦点输入框所在的屏，-1 表示没有。 */
    private var focusedDisplay = -1
    /** 最近一次报告给 App 的输入编号，0 表示没有。每次报告都换新的。 */
    private var fieldId = 0
    private var nextFieldId = 1
    /**
     * 刚结束的那次输入的输入框和结束时间。结束后这个输入框紧接着报的「获得焦点」是写入、执行搜索带来的
     * 焦点来回，不是用户又点了它，[QUIET_MS] 内不当作新的输入。
     */
    private var ended: AccessibilityNodeInfo? = null
    private var endedAt = 0L
    /** 这次输入的目标输入框（虚拟屏上）和 MotoDeck 自己的输入框（主屏上）。提前拿好，写入和拉回焦点才能紧挨着。 */
    private var target: AccessibilityNodeInfo? = null
    private var mine: AccessibilityNodeInfo? = null

    @Synchronized
    fun setListener(l: IMotoDeckInputListener?) {
        listener = l
        if (l == null) disconnect() else if (ua == null) connect()
    }

    @Synchronized
    fun stop() {
        listener = null
        disconnect()
    }

    /** 编号是不是当前这次输入的；不是就记一笔，调用方放弃。 */
    private fun isCurrent(displayId: Int, id: Int, what: String): Boolean {
        if (id != 0 && id == fieldId && displayId == focusedDisplay) return true
        Dlog.i("代理输入：屏 $displayId 输入 #$id 已不是当前输入（当前 #$fieldId），不$what")
        return false
    }

    @Synchronized
    fun setText(displayId: Int, id: Int, text: String): Boolean {
        if (!isCurrent(displayId, id, "写入")) return false
        val t0 = SystemClock.uptimeMillis()
        val node = target ?: focusedEditable(displayId)?.also { target = it }
            ?: return false.also { Dlog.i("代理输入：屏 $displayId 没有获得焦点的输入框") }
        if (mine == null) mine = findMine()
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        var ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) {
            // 缓存的节点失效了（对方重建了输入框）：重新找一次
            target = focusedEditable(displayId)
            ok = target?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) == true
        }
        returnFocus()
        Dlog.i("代理输入：屏 $displayId 写入 ${text.length} 字 ok=$ok 用时 ${SystemClock.uptimeMillis() - t0}ms")
        return ok
    }

    @Synchronized
    fun submit(displayId: Int, id: Int): Boolean {
        if (!isCurrent(displayId, id, "执行")) return false
        val node = focusedEditable(displayId) ?: target ?: return false
        // 执行完焦点留在虚拟屏上的应用：用户点了「搜索」，键盘本来就该收起
        val ok = node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        Dlog.i("代理输入：屏 $displayId 执行输入法动作 ok=$ok")
        finish()
        return ok
    }

    /** App 结束了这次输入：忘掉它，同一个输入框之后再获得焦点算新的输入。 */
    @Synchronized
    fun end(displayId: Int, id: Int) {
        if (id == 0 || id != fieldId || displayId != focusedDisplay) return
        Dlog.i("代理输入：屏 $displayId 输入 #$id 结束")
        finish()
    }

    private fun finish() {
        ended = target
        endedAt = SystemClock.uptimeMillis()
        forget()
    }

    @Synchronized
    fun returnFocusToApp(): Boolean = automation() != null && returnFocus()

    // ---------------- 连接 ----------------

    private fun connect() {
        runCatching {
            val t = HandlerThread("motodeck-a11y").also { it.start() }
            val conn = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance()
            val iconn = Class.forName("android.app.IUiAutomationConnection")
            val u = runCatching {
                UiAutomation::class.java.getDeclaredConstructor(Looper::class.java, iconn)
                    .apply { isAccessible = true }.newInstance(t.looper, conn)
            }.getOrElse {
                UiAutomation::class.java.getDeclaredConstructor(android.content.Context::class.java, iconn)
                    .apply { isAccessible = true }.newInstance(Workarounds.systemContext(), conn)
            }
            UiAutomation::class.java.getDeclaredMethod("connect", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(u, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            u.serviceInfo = u.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                // 事件类型保持默认（全部）：无障碍客户端靠窗口、内容变化事件刷新节点缓存，收窄了会读到旧节点
            }
            u.setOnAccessibilityEventListener(::onEvent)
            thread = t
            ua = u
            forget()
            Dlog.i("代理输入：已开始监听输入框")
        }.onFailure { Dlog.e("代理输入：连接无障碍失败", it) }
    }

    private fun disconnect() {
        val u = ua ?: return
        ua = null
        forget()
        runCatching { UiAutomation::class.java.getDeclaredMethod("disconnect").apply { isAccessible = true }.invoke(u) }
        thread?.quitSafely()
        thread = null
        Dlog.i("代理输入：已停止监听")
    }

    /** 拿可用的连接；被后来的 UiAutomation 挤掉过就重连一次。 */
    private fun automation(): UiAutomation? {
        val u = ua ?: return null
        if (runCatching { u.serviceInfo }.isSuccess) return u
        Dlog.i("代理输入：无障碍连接已断开，重连")
        disconnect()
        if (listener != null) connect()
        return ua
    }

    // ---------------- 事件 ----------------

    private fun onEvent(e: AccessibilityEvent) {
        val type = e.eventType
        if (type != AccessibilityEvent.TYPE_VIEW_FOCUSED && type != AccessibilityEvent.TYPE_VIEW_CLICKED) return
        val display = e.displayId
        if (!ownsDisplay(display)) return
        val node = e.source ?: return
        synchronized(this) {
            val l = listener ?: return
            if (node.isEditable && node.isFocused) {
                // 同一个输入框再次报告获得焦点（每次写入后焦点来回一次，窗口重新获得焦点时也会报）不算新的输入，
                // 否则 App 会重置输入、打断正在组字的拼音。再次被点击则算：用户收起键盘后想接着输入
                if (type == AccessibilityEvent.TYPE_VIEW_FOCUSED) {
                    if (focusedDisplay == display && node == target) return
                    if (node == ended && SystemClock.uptimeMillis() - endedAt < QUIET_MS) return
                }
                val text = if (node.isShowingHintText || node.isPassword) "" else node.text?.toString().orEmpty()
                focusedDisplay = display
                fieldId = nextFieldId++
                target = node
                mine = null
                Dlog.i("代理输入：屏 $display 输入 #$fieldId 获得焦点（已有 ${text.length} 字）")
                runCatching { l.onTextFieldFocused(display, fieldId, text.take(Protocol.MAX_PROXY_TEXT), node.isPassword) }
            } else if (type == AccessibilityEvent.TYPE_VIEW_FOCUSED && focusedDisplay == display) {
                // 窗口重新获得焦点时根视图也会报 FOCUSED；输入框其实还拿着焦点就不算离开
                if (focusedEditable(display) != null) return
                val id = fieldId
                forget()
                Dlog.i("代理输入：屏 $display 输入 #$id 焦点离开输入框")
                runCatching { l.onTextFieldCleared(display, id) }
            }
        }
    }

    private companion object {
        /** 结束输入后，写入、执行搜索带来的焦点来回都在几十毫秒内；留足余量。 */
        const val QUIET_MS = 1000L
    }

    private fun forget() {
        focusedDisplay = -1
        fieldId = 0
        target = null
        mine = null
    }

    // ---------------- 节点 ----------------

    private fun focusedEditable(displayId: Int): AccessibilityNodeInfo? {
        val u = automation() ?: return null
        val windows = u.windowsOnAllDisplays.get(displayId) ?: return null
        for (w in windows) {
            val f = w.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: continue
            if (f.isEditable) return f
        }
        return null
    }

    /**
     * 把焦点还给手机主屏上 MotoDeck 自己获得焦点的输入框（ACTION_FOCUS 同样会让系统把它的窗口设为焦点）。
     * 隔 30ms 再做一次：第一次偶尔赶在系统处理完上一次焦点变化之前，不生效。
     */
    private fun returnFocus(): Boolean {
        var my = mine ?: findMine()
        if (my != null && !my.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
            // 隐形输入框重建过，旧节点失效
            my = findMine()
            my?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        mine = my
        if (my == null) return false.also { Dlog.i("代理输入：主屏上没有 MotoDeck 的输入框，焦点留在虚拟屏") }
        SystemClock.sleep(30)
        return my.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    }

    private fun findMine(): AccessibilityNodeInfo? =
        ua?.windowsOnAllDisplays?.get(0)?.firstNotNullOfOrNull { w ->
            val root = w.root ?: return@firstNotNullOfOrNull null
            if (root.packageName?.toString() != appPackage) return@firstNotNullOfOrNull null
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
        }
}
