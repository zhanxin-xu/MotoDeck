// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// Portions adapted from scrcpy (Apache-2.0): creating virtual displays through the private
// DisplayManager(Context) constructor, and injecting input via InputManager with a display id.
//   Copyright (C) 2018 Genymobile; Copyright (C) 2018-2026 Romain Vimont
package dev.motodeck.daemon

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import dev.motodeck.protocol.IMotoDeckDaemon
import dev.motodeck.protocol.IMotoDeckInputListener
import dev.motodeck.protocol.Protocol
import java.util.concurrent.TimeUnit

/**
 * IMotoDeckDaemon 的实现。安全约束（白皮书第 10 节）：
 * - 每次调用校验调用方 uid 必须是 MotoDeck；
 * - 显示相关操作只接受本守护进程建的 displayId；
 * - 启动组件、兼容开关的参数先校验再以参数数组交给 am，不拼 shell 字符串；
 * - App 进程死亡（clientToken 死亡）时释放它建的屏并恢复兼容开关。
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
internal class DaemonService(private val appUid: Int, context: Context) : IMotoDeckDaemon.Stub() {

    // DisplayManager 的 Context 构造函数是私有的；用 shell 身份的 FakeContext 建屏才能拿到 TRUSTED 等 flags
    private val displayManager: DisplayManager =
        DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(context)

    /** 强引用：VirtualDisplay 被 GC 会导致 BufferQueue abandoned、停帧。 */
    private val displays = LinkedHashMap<Int, VirtualDisplay>()
    private var client: IBinder? = null
    private var clientDeath: IBinder.DeathRecipient? = null
    private val startedAt = SystemClock.elapsedRealtime()
    /** 虚拟设备（白皮书 6.1）：屏先建在它上面，锁屏时不随手机休眠；建不成退回普通虚拟屏。 */
    private val virtualDevice = VirtualDeviceHost(context, DaemonMain.appPackage)
    /** 代理输入（白皮书 6.3）。只处理本守护进程建的屏。 */
    private val textFields = TextFieldBridge(DaemonMain.appPackage) { id -> synchronized(this) { id in displays } }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code in FIRST_CALL_TRANSACTION..LAST_CALL_TRANSACTION) {
            val caller = Binder.getCallingUid()
            if (caller != appUid) {
                Dlog.i("拒绝 uid=$caller 的调用 code=$code")
                reply?.writeException(SecurityException("caller $caller not allowed"))
                return true
            }
        }
        return try {
            super.onTransact(code, data, reply, flags)
        } catch (t: RuntimeException) {
            Dlog.e("调用 code=$code 失败", t)
            throw t
        }
    }

    // ---------------- 握手 ----------------

    @Synchronized
    override fun hello(protocolVersion: Int, clientToken: IBinder?): Bundle {
        if (clientToken != null && clientToken != client) {
            client?.let { old -> clientDeath?.let { runCatching { old.unlinkToDeath(it, 0) } } }
            val dr = IBinder.DeathRecipient { onClientDied(clientToken) }
            clientToken.linkToDeath(dr, 0)
            client = clientToken
            clientDeath = dr
        }
        Dlog.i("HELLO app protocol=$protocolVersion（守护进程 ${Protocol.VERSION}）")
        return Bundle().apply {
            putInt(Protocol.KEY_PROTOCOL, Protocol.VERSION)
            putInt(Protocol.KEY_PID, Process.myPid())
            putInt(Protocol.KEY_UID, Process.myUid())
            putString(Protocol.KEY_APK, DaemonMain.apkPath)
            putLong(Protocol.KEY_UPTIME_MS, SystemClock.elapsedRealtime() - startedAt)
            putIntArray(Protocol.KEY_DISPLAYS, displays.keys.toIntArray())
        }
    }

    private fun onClientDied(token: IBinder) {
        synchronized(this) {
            if (client != token) return
            client = null
            clientDeath = null
        }
        Dlog.i("App 进程已死亡，释放它建的屏并恢复兼容开关")
        textFields.stop()
        releaseEverything()
    }

    // ---------------- 虚拟屏 ----------------

    @Synchronized
    override fun createDisplay(name: String?, width: Int, height: Int, densityDpi: Int, surface: Surface?): Int {
        require(width in 64..8192 && height in 64..8192 && densityDpi in MIN_DPI..1000) { "bad size ${width}x$height/$densityDpi" }
        require(displays.size < MAX_DISPLAYS) { "too many displays" }
        val displayName = "motodeck-" + (name ?: "display").take(32)
        // Android 17 起一律先走虚拟设备，失败（没有配对、系统不支持、任何异常）自动退回普通虚拟屏，不加开关；16 及以下直接建普通虚拟屏
        val viaDevice = if (!VirtualDeviceHost.enabled) null else
            runCatching { virtualDevice.createDisplay(displayName, width, height, densityDpi, surface, DISPLAY_FLAGS) }
                .onFailure { Dlog.i("虚拟设备建屏失败，退回普通虚拟屏：$it") }
                .getOrNull()
        val vd = viaDevice ?: displayManager.createVirtualDisplay(displayName, width, height, densityDpi, surface, DISPLAY_FLAGS)
        val id = vd.display.displayId
        displays[id] = vd
        // 输入法弹在手机主屏：仪表上不出现键盘，虚拟屏分辨率也不用迁就键盘（白皮书 6.3）。
        // 预览里的输入由代理输入接管（TextFieldBridge）；保持 FALLBACK 而不是 HIDE：代理写字时焦点会短暂落到虚拟屏，
        // HIDE 会让系统立刻收起 MotoDeck 的键盘，FALLBACK 下实测键盘不收、不闪
        runCatching { applyImePolicy(id, 1 /* DISPLAY_IME_POLICY_FALLBACK_DISPLAY */) }.onFailure { Dlog.i("setDisplayImePolicy 失败: $it") }
        Dlog.i("建屏（${if (viaDevice != null) "虚拟设备" else "普通虚拟屏"}）id=$id ${width}x$height/$densityDpi flags=0x${Integer.toHexString(vd.display.flags)} surface=${surface != null}")
        return id
    }

    @Synchronized
    override fun setDisplaySurface(displayId: Int, surface: Surface?) {
        own(displayId).surface = surface
        Dlog.i("屏 $displayId 换 Surface（${if (surface == null) "无" else "有"}）")
    }

    @Synchronized
    override fun resizeDisplay(displayId: Int, width: Int, height: Int, densityDpi: Int) {
        require(width in 64..8192 && height in 64..8192 && densityDpi in MIN_DPI..1000)
        own(displayId).resize(width, height, densityDpi)
        Dlog.i("屏 $displayId 调整为 ${width}x$height/$densityDpi")
    }

    @Synchronized
    override fun releaseDisplay(displayId: Int) {
        own(displayId).release()
        displays.remove(displayId)
        Dlog.i("释放屏 $displayId")
        virtualDevice.onDisplayReleased(displayId)
    }

    private fun own(displayId: Int): VirtualDisplay =
        displays[displayId] ?: throw IllegalArgumentException("display $displayId is not owned by MotoDeck")

    // ---------------- 启动 App / 兼容开关 ----------------

    override fun startActivity(displayId: Int, component: String?): String {
        synchronized(this) { own(displayId) }
        require(component != null && COMPONENT.matches(component)) { "bad component $component" }
        val out = exec("am", "start", "--display", displayId.toString(), "-f", "0x10000000", "-n", component)
        Dlog.i("启动 $component 到屏 $displayId：$out")
        return out
    }

    override fun getTopActivity(displayId: Int): String {
        if (displayId != 0) synchronized(this) { own(displayId) }
        return runCatching { topActivityByReflection(displayId) }
            .getOrElse { Dlog.i("getAllRootTaskInfosOnDisplay 失败，改用 am stack list：$it"); topActivityFromStackList(displayId) }
    }

    /** IActivityTaskManager.getAllRootTaskInfosOnDisplay：按 Z 序从上到下，取第一个可见且有顶层 Activity 的任务。 */
    private fun topActivityByReflection(displayId: Int): String {
        val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
        val list = atm.javaClass.getMethod("getAllRootTaskInfosOnDisplay", Int::class.javaPrimitiveType).invoke(atm, displayId) as List<*>
        for (info in list) {
            if (info == null) continue
            val visible = info.javaClass.getField("visible").getBoolean(info)
            val top = info.javaClass.getField("topActivity").get(info) as? android.content.ComponentName
            if (visible && top != null) return top.flattenToString()
        }
        return ""
    }

    /** 兜底：解析 `am stack list`（每个 RootTask 一行 displayId=，下面每个任务一行 visible= topActivity=）。 */
    private fun topActivityFromStackList(displayId: Int): String {
        var onDisplay = false
        for (line in exec("am", "stack", "list").lineSequence()) {
            if (line.startsWith("RootTask ")) onDisplay = Regex("displayId=(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull() == displayId
            else if (onDisplay && "visible=true" in line) {
                Regex("topActivity=ComponentInfo\\{([^}]+)}").find(line)?.let { return it.groupValues[1] }
            }
        }
        return ""
    }

    override fun isDisplayLetterboxed(displayId: Int): Boolean {
        synchronized(this) { own(displayId) }
        return runCatching { parseDisplayLetterboxed(exec("dumpsys", "activity", "activities"), displayId) }
            .onFailure { Dlog.i("isDisplayLetterboxed 失败：$it") }
            .getOrDefault(false)
    }

    override fun setLandscapeCompat(packageName: String?, enable: Boolean) {
        require(packageName != null && PACKAGE.matches(packageName)) { "bad package $packageName" }
        // 打开后长期保持（白皮书 6.2）：开关只在大屏上生效，不影响手机主屏；
        // 只有第一次打开会让系统结束该应用以便生效，之后不再动它，停止投屏、守护进程退出时也不恢复。
        val out = when {
            enable && compatEnabled(packageName) -> "已开着，跳过"
            enable -> exec("am", "compat", "enable", COMPAT_CHANGE, packageName)
            else -> exec("am", "compat", "reset", COMPAT_CHANGE, packageName)
        }
        Dlog.i("兼容开关 $COMPAT_CHANGE $packageName enable=$enable：$out")
    }

    private fun compatEnabled(packageName: String): Boolean {
        val line = exec("dumpsys", "platform_compat").lineSequence().firstOrNull { "name=$COMPAT_CHANGE;" in it } ?: return false
        val overrides = line.substringAfter("packageOverrides={", "").substringBefore('}')
        return overrides.split(", ").any { it == "$packageName=true" }
    }

    // ---------------- 输入 ----------------

    override fun injectMotion(displayId: Int, event: MotionEvent?): Boolean {
        synchronized(this) { own(displayId) }
        requireNotNull(event)
        if (event.source == InputDevice.SOURCE_UNKNOWN) event.source = InputDevice.SOURCE_TOUCHSCREEN
        return Input.inject(event, displayId)
    }

    override fun injectKey(displayId: Int, event: KeyEvent?): Boolean {
        synchronized(this) { own(displayId) }
        return Input.inject(requireNotNull(event), displayId)
    }

    // ---------------- 代理输入 ----------------

    override fun setInputListener(listener: IMotoDeckInputListener?) {
        textFields.setListener(listener)
    }

    override fun setFocusedText(displayId: Int, fieldId: Int, text: String?): Boolean {
        synchronized(this) { own(displayId) }
        requireNotNull(text)
        require(text.length <= Protocol.MAX_PROXY_TEXT) { "text too long: ${text.length}" }
        return textFields.setText(displayId, fieldId, text)
    }

    override fun submitFocusedText(displayId: Int, fieldId: Int): Boolean {
        synchronized(this) { own(displayId) }
        return textFields.submit(displayId, fieldId)
    }

    override fun returnInputFocus(): Boolean = textFields.returnFocusToApp()

    override fun endInput(displayId: Int, fieldId: Int) {
        synchronized(this) { own(displayId) }
        textFields.end(displayId, fieldId)
    }

    // ---------------- 系统设置 ----------------

    override fun getGlobalSetting(key: String?): Int {
        require(key != null && Protocol.isReadableGlobalSetting(key)) { "bad setting $key" }
        // 走 settings 命令（调用方是 shell），不受 Android 17 对应用的屏蔽影响
        return parseSettingValue(exec("settings", "get", "global", key))
    }

    // ---------------- 生命周期 ----------------

    override fun shutdown() {
        Dlog.i("收到 SHUTDOWN")
        textFields.stop()
        releaseEverything()
        Thread { SystemClock.sleep(100); System.exit(0) }.start()
    }

    fun releaseEverything() {
        synchronized(this) {
            val vds = displays.values.toList()
            displays.clear()
            vds.forEach { runCatching { it.release() } }
            if (vds.isNotEmpty()) Dlog.i("已释放 ${vds.size} 块屏")
            // 屏都放掉之后再关虚拟设备、删配对
            runCatching { virtualDevice.releaseAll() }.onFailure { Dlog.i("关闭虚拟设备失败：$it") }
        }
        textFields.stop()
    }

    /** 守护进程启动时清掉上次异常退出留下的配对。 */
    @Synchronized
    fun removeStaleVirtualDevice() {
        runCatching { virtualDevice.removeStaleAssociation() }.onFailure { Dlog.i("清理旧配对失败：$it") }
    }

    @Synchronized
    override fun setImePolicy(displayId: Int, policy: Int) {
        own(displayId)
        require(policy in 0..2) { "bad ime policy $policy" }
        applyImePolicy(displayId, policy)
        Dlog.i("屏 $displayId 输入法策略 = $policy")
    }

    private fun applyImePolicy(displayId: Int, policy: Int) {
        val sm = Class.forName("android.os.ServiceManager")
        val b = sm.getMethod("getService", String::class.java).invoke(null, "window") as IBinder
        val wm = Class.forName("android.view.IWindowManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, b)
        wm.javaClass.getMethod("setDisplayImePolicy", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(wm, displayId, policy)
    }

    companion object {
        private const val MAX_DISPLAYS = 4
        private const val COMPAT_CHANGE = "UNIVERSAL_RESIZABLE_BY_DEFAULT"
        /** 守护进程允许的最低 dpi，只防误填（虚拟屏现在固定用手机 dpi，破局脉冲也不再改 dpi，见白皮书 6.2）。 */
        private const val MIN_DPI = 32
        private val COMPONENT = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+/[A-Za-z0-9_.$]+$")
        private val PACKAGE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

        // 白皮书 6.1。不加 ROTATES_WITH_CONTENT（1 shl 7）
        const val DISPLAY_FLAGS = (1 /* PUBLIC */) or (1 shl 1 /* PRESENTATION */) or (1 shl 3 /* OWN_CONTENT_ONLY */) or
            (1 shl 6 /* SUPPORTS_TOUCH */) or (1 shl 8 /* DESTROY_CONTENT_ON_REMOVAL */) or (1 shl 10 /* TRUSTED */) or
            (1 shl 11 /* OWN_DISPLAY_GROUP */) or (1 shl 12 /* ALWAYS_UNLOCKED */) or
            (1 shl 13 /* TOUCH_FEEDBACK_DISABLED */) or (1 shl 14 /* OWN_FOCUS */) or (1 shl 15 /* DEVICE_DISPLAY_GROUP */)

        private val CONFIG_BOUNDS = Regex("mBounds=Rect\\((-?\\d+), (-?\\d+) - (-?\\d+), (-?\\d+)\\)")

        /**
         * 解析 `dumpsys activity activities`，判断指定屏最顶层 Activity 是否被系统裁成竖条（letterbox）。
         * 窗口本身已经是横的不算：屏幕比应用支持的最宽比例（高德 2.5∶1）还扁时，系统会在左右各留一条细边并同样报 letterbox，
         * 这时宽高对调没有用（2026-12-22 实测，4096×1620 上高德窗口 4050×1620）。
         */
        internal fun parseDisplayLetterboxed(dumpsys: String, displayId: Int): Boolean {
            val header = "Display #$displayId ("
            var inDisplay = false
            var inTopActivity = false
            var fallbackConfigLetterboxed = false
            for (raw in dumpsys.lineSequence()) {
                val line = raw.trim()
                if (line.startsWith("Display #")) {
                    if (inDisplay) break
                    inDisplay = line.startsWith(header)
                    continue
                }
                if (!inDisplay) continue
                if (line.startsWith("* Hist ")) {
                    if (inTopActivity) break
                    inTopActivity = true
                    continue
                }
                if (!inTopActivity) continue
                if (line.startsWith("areBoundsLetterboxed=")) return line == "areBoundsLetterboxed=true"
                if (line.startsWith("CurrentConfiguration=")) {
                    val bounds = CONFIG_BOUNDS.find(line)?.groupValues?.drop(1)?.map { it.toInt() }
                    if (bounds != null && bounds[2] - bounds[0] > bounds[3] - bounds[1]) return false
                    if ("letterBoxed=true" in line) fallbackConfigLetterboxed = true
                }
            }
            return fallbackConfigLetterboxed
        }

        /** `settings get` 的输出：0 / 1 原样返回，"null"（没有这一项）或其他内容返回 -1。 */
        fun parseSettingValue(out: String): Int = when (out.trim()) { "0" -> 0; "1" -> 1; else -> -1 }

        fun exec(vararg cmd: String): String {
            val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText().trim()
            if (!p.waitFor(10, TimeUnit.SECONDS)) p.destroy()
            return out
        }
    }
}

/** 反射调用 InputManagerGlobal.injectInputEvent，并把事件指定到虚拟屏。 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
internal object Input {
    private val manager: Any by lazy {
        Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)!!
    }
    private val injectMethod by lazy {
        manager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
    }
    private val setDisplayId by lazy { InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType) }

    fun inject(event: InputEvent, displayId: Int): Boolean {
        setDisplayId.invoke(event, displayId)
        return injectMethod.invoke(manager, event, 0 /* INJECT_INPUT_EVENT_MODE_ASYNC */) as Boolean
    }
}
