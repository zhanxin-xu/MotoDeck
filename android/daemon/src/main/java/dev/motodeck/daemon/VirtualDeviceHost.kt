// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 思路参考 NectarLink #365（thtbee/nectarlink，GPL-3.0-or-later）和同一作者的 Scrcpy Launcher：
// 以 shell 身份建 CDM 应用串流配对，再建「始终解锁」的虚拟设备承载虚拟屏。本文件按 AOSP 接口独立实现，未复制其代码。
package dev.motodeck.daemon

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import dev.motodeck.protocol.Protocol
import java.util.concurrent.Executor

/**
 * 把虚拟屏建在 VirtualDeviceManager 的虚拟设备上（白皮书 6.1、13.5）。
 *
 * 为什么：Android 17 起普通虚拟屏归默认电源组，手机锁屏 / 息屏时跟着进入休眠，画面停住（issue #13，PixelOS 17）。
 * 虚拟设备的屏在自己的显示组和电源组里，锁状态设为 ALWAYS_UNLOCKED，不随手机锁屏休眠。
 *
 * 只在 Android 17（API 37）及以上启用（用户决定）：锁屏黑屏只在 17 上出现；14 会被系统强加 ROTATES_WITH_CONTENT
 * 且检测不到；14～16 没有实测。16 及以下完全不碰这里（不建配对、不查配对），保持原来的普通虚拟屏。
 *
 * 做法：
 * 1. 以 shell 身份建一个 CDM 配对（包名 com.android.shell，设备配置 COMPANION_DEVICE_APP_STREAMING），
 *    MAC 用 MotoDeck 自己的本地管理地址，正式版和 debug 版各一个，删配对时不会删到别的工具或另一个版本的；
 * 2. 用这个配对建虚拟设备（setLockState(LOCK_STATE_ALWAYS_UNLOCKED)），在它上面建屏；
 * 3. 最后一块屏释放后关闭虚拟设备、删除配对；守护进程启动时清掉上次异常退出留下的配对。
 *
 * 任何一步失败都抛异常，由 DaemonService 退回普通虚拟屏。调用方持有 DaemonService 的锁。
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
internal class VirtualDeviceHost(private val context: Context, appPackage: String) {
    private val address = addressFor(appPackage)
    private val userId = Process.myUid() / 100000

    /** VirtualDeviceManager.VirtualDevice；强引用，没屏时为 null。 */
    private var device: Any? = null
    /** 建在虚拟设备上的屏。 */
    private val displayIds = HashSet<Int>()

    fun owns(displayId: Int): Boolean = displayId in displayIds

    /** 在虚拟设备上建屏；失败抛异常（调用方退回普通虚拟屏），并且不留下空的虚拟设备和配对。 */
    fun createDisplay(name: String, width: Int, height: Int, densityDpi: Int, surface: Surface?, flags: Int): VirtualDisplay {
        if (!enabled) throw UnsupportedOperationException("系统 API ${Build.VERSION.SDK_INT} 低于 $MIN_SDK")
        try {
            val dev = device ?: openDevice().also { device = it }
            val config = VirtualDisplayConfig.Builder(name, width, height, densityDpi)
                .setFlags(virtualDeviceFlags(flags))
                .apply { if (surface != null) setSurface(surface) }
                .build()
            val vd = dev.javaClass.getMethod(
                "createVirtualDisplay", VirtualDisplayConfig::class.java, Executor::class.java, VirtualDisplay.Callback::class.java
            ).invoke(dev, config, null, null) as VirtualDisplay? ?: throw IllegalStateException("createVirtualDisplay 返回 null")
            // 保险：Android 14、15（consistentDisplayFlags 关闭时）系统会给虚拟设备的屏强加 ROTATES_WITH_CONTENT，客户端去不掉；
            // 带上它手机版高德请求竖屏时整块屏跟着转（白皮书 6.1）。17 上按 AOSP 源码不会再加，万一厂商系统加了就退回
            if (vd.display.flags and DISPLAY_FLAG_ROTATES_WITH_CONTENT != 0) {
                vd.release()
                throw IllegalStateException("系统给虚拟设备的屏加了 ROTATES_WITH_CONTENT")
            }
            displayIds += vd.display.displayId
            return vd
        } catch (t: Throwable) {
            if (displayIds.isEmpty()) closeDevice()
            throw (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        }
    }

    /** 屏已 release 之后调用：最后一块屏没了就关虚拟设备、删配对（先关设备再删配对，删配对会让系统关掉设备）。 */
    fun onDisplayReleased(displayId: Int) {
        if (displayIds.remove(displayId) && displayIds.isEmpty()) closeDevice()
    }

    /** 所有屏都已 release 后调用。 */
    fun releaseAll() {
        displayIds.clear()
        closeDevice()
    }

    /** 守护进程启动时：删掉上次异常退出留下的、本版本地址的配对（虚拟设备本身随旧进程的 Binder 死亡已被系统关闭）。 */
    fun removeStaleAssociation() {
        if (!enabled) return
        val id = findAssociation() ?: return
        disassociate()
        Dlog.i("已删除上次留下的虚拟设备配对 id=$id")
    }

    private fun openDevice(): Any {
        val associationId = findAssociation() ?: associate()
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "virtualdevice") as IBinder?
            ?: throw UnsupportedOperationException("没有 virtualdevice 服务")
        val iface = Class.forName("android.companion.virtual.IVirtualDeviceManager")
        val service = Class.forName("android.companion.virtual.IVirtualDeviceManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        val vdmClass = Class.forName("android.companion.virtual.VirtualDeviceManager")
        // 隐藏构造函数传 FakeContext：系统据此认定调用方是 com.android.shell（同 DisplayManager 的做法）
        val vdm = vdmClass.getDeclaredConstructor(iface, Context::class.java).apply { isAccessible = true }.newInstance(service, context)
        val paramsClass = Class.forName("android.companion.virtual.VirtualDeviceParams")
        val builder = Class.forName("android.companion.virtual.VirtualDeviceParams\$Builder").getConstructor().newInstance()
        builder.javaClass.getMethod("setLockState", Int::class.javaPrimitiveType).invoke(builder, LOCK_STATE_ALWAYS_UNLOCKED)
        runCatching { builder.javaClass.getMethod("setName", String::class.java).invoke(builder, "MotoDeck") }
        // 息屏超时、变暗时长不设：默认 0 表示这块设备的屏永不因无操作息屏
        val params = builder.javaClass.getMethod("build").invoke(builder)
        val dev = vdmClass.getMethod("createVirtualDevice", Int::class.javaPrimitiveType, paramsClass).invoke(vdm, associationId, params)!!
        val deviceId = runCatching { dev.javaClass.getMethod("getDeviceId").invoke(dev) }.getOrNull()
        Dlog.i("已建虚拟设备 deviceId=$deviceId（配对 id=$associationId）")
        return dev
    }

    private fun closeDevice() {
        if (!enabled) return
        val dev = device
        device = null
        if (dev != null) {
            runCatching { dev.javaClass.getMethod("close").invoke(dev) }.onFailure { Dlog.i("关闭虚拟设备失败：$it") }
        }
        if (findAssociation() != null) disassociate()
        if (dev != null) Dlog.i("已关闭虚拟设备并删除配对")
    }

    /** 建配对：先用位置参数（AOSP 14 和 main 源码、小米 17 Pro 实测都是位置参数），查不到再试帮助里写的选项格式。 */
    private fun associate(): Int {
        for (args in listOf(associateArgs(userId, address), associateOptionArgs(userId, address))) {
            val out = DaemonService.exec(*args)
            // 配对建好后要过一会儿才查得到
            repeat(ASSOCIATION_POLL_TIMES) {
                findAssociation()?.let { return it }
                SystemClock.sleep(ASSOCIATION_POLL_MS)
            }
            Dlog.i("建配对未生效（${args.joinToString(" ", limit = 6)}）：${out.lineSequence().firstOrNull().orEmpty()}")
        }
        throw IllegalStateException("建 CDM 配对失败")
    }

    private fun disassociate() {
        val out = DaemonService.exec(*disassociateArgs(userId, address))
        if (out.isNotEmpty()) Dlog.i("删除配对：${out.lineSequence().first()}")
    }

    private fun findAssociation(): Int? = parseAssociationId(DaemonService.exec(*listArgs(userId)), SHELL_PACKAGE, address)

    companion object {
        /** 只在 Android 17（API 37，CINNAMON_BUN）及以上启用；接口本身 14 起就有，见类注释。 */
        const val MIN_SDK = 37
        val enabled: Boolean get() = isEnabled(Build.VERSION.SDK_INT)
        fun isEnabled(sdk: Int): Boolean = sdk >= MIN_SDK
        private const val SHELL_PACKAGE = "com.android.shell"
        private const val PROFILE = "android.app.role.COMPANION_DEVICE_APP_STREAMING"
        private const val LOCK_STATE_ALWAYS_UNLOCKED = 1
        private const val ASSOCIATION_POLL_TIMES = 20
        private const val ASSOCIATION_POLL_MS = 100L
        /** Display.FLAG_ROTATES_WITH_CONTENT（Android 15 起有）。 */
        const val DISPLAY_FLAG_ROTATES_WITH_CONTENT = 1 shl 14
        private const val VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP = 1 shl 11

        /** 本地管理（02 开头）地址，「MD」+ 版本序号：正式版 01，debug 版 02。 */
        fun addressFor(appPackage: String): String =
            if (appPackage == Protocol.APP_PACKAGE) "02:00:00:4d:44:01" else "02:00:00:4d:44:02"

        /**
         * 虚拟设备上的屏不能带 OWN_DISPLAY_GROUP：带了会自成一组，不进虚拟设备的显示组（也就不在它的电源组里）。
         * 其余保持普通虚拟屏的标记；TRUSTED 必须留着，系统只把受信任的屏放进设备显示组。
         */
        fun virtualDeviceFlags(base: Int): Int = base and VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP.inv()

        fun listArgs(userId: Int) = arrayOf("cmd", "companiondevice", "list", userId.toString())

        fun associateArgs(userId: Int, address: String) =
            arrayOf("cmd", "companiondevice", "associate", userId.toString(), SHELL_PACKAGE, address, PROFILE)

        fun associateOptionArgs(userId: Int, address: String) =
            arrayOf("cmd", "companiondevice", "associate", userId.toString(), SHELL_PACKAGE, "--mac-address", address, "--profile", PROFILE)

        fun disassociateArgs(userId: Int, address: String) =
            arrayOf("cmd", "companiondevice", "disassociate", userId.toString(), SHELL_PACKAGE, address)

        /**
         * 从 `cmd companiondevice list` 里找指定包名 + 地址的配对 id。各版本格式不同：
         * - Android 14：`com.android.shell 02:00:00:4d:44:01 3`
         * - AOSP main：`3 | com.android.shell | 02:00:00:4d:44:01`
         * - 小米 HyperOS 4（Android 17）：`Association{mId=3, mUserId=0, mPackageName='com.android.shell', mDeviceMacAddress=02:00:00:4d:44:01, …}`
         */
        fun parseAssociationId(list: String, packageName: String, address: String): Int? {
            for (raw in list.lineSequence()) {
                val line = raw.trim()
                if (!line.contains(address, ignoreCase = true)) continue
                val mId = Regex("mId=(\\d+)").find(line)
                if (mId != null) {
                    if ("mPackageName='$packageName'" in line) return mId.groupValues[1].toInt()
                    continue
                }
                val bars = line.split('|').map { it.trim() }
                if (bars.size >= 3) {
                    if (bars[1] == packageName && bars[2].equals(address, true)) bars[0].toIntOrNull()?.let { return it }
                    continue
                }
                val parts = line.split(Regex("\\s+"))
                if (parts.size >= 3 && parts[0] == packageName && parts[1].equals(address, true)) parts[2].toIntOrNull()?.let { return it }
            }
            return null
        }
    }
}
