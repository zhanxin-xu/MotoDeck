// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.link

import android.content.Context
import dev.motodeck.cluster.protocol.thinkerride.ThinkerNetwork
import dev.motodeck.cluster.protocol.thinkerride.ThinkerRideBle
import dev.motodeck.cluster.vehicle.LinkSpec
import kotlinx.coroutines.flow.StateFlow

/**
 * 一块仪表的标识，存进「我的车辆」用于下次直连：
 * - 亿连蓝牙配网：仪表的蓝牙地址和蓝牙名；
 * - 加入仪表的 Wi‑Fi 直连组：仪表的 Wi‑Fi 直连设备地址和设备名；
 * - 连仪表热点：没有可扫描的设备，[address] 是 [hotspot] 生成的固定值，名称只用于显示；
 * - ThinkerRide 蓝牙模式：仪表的蓝牙地址和蓝牙名，可选扫码后加密保存的热点；
 * - 亿连扫码：[address] 是由二维码里的设备名或热点名生成的固定值，连法在 [easyConn]。
 */
data class ClusterDevice(
    val address: String,
    val name: String,
    val thinkerFlags: Int? = null,
    val thinkerNetwork: ThinkerNetwork? = null,
    val easyConn: EasyConnBinding? = null,
) {
    val isHotspot get() = address.startsWith(HOTSPOT_PREFIX)

    companion object {
        private const val HOTSPOT_PREFIX = "hotspot:"

        /** 热点方式按车型区分：同一车型只能记一块热点仪表（热点没有能稳定读到的设备标识，见 docs/vehicles/easyconn-family.md）。 */
        fun hotspot(modelId: String) = ClusterDevice(HOTSPOT_PREFIX + modelId, "仪表热点")
    }
}

/** 连接层：找到仪表、建立网络，交出 [ClusterRoute]；断了调 [Callbacks.onFailed]。 */
interface ClusterLink {
    fun start()
    /** 和仪表握手成功、开始推流（乐骑：此后蓝牙断开不再结束连接）。 */
    fun onStreaming() {}
    /** 释放蓝牙、直连组、网络监听等；可重复调用。 */
    fun close()

    class Callbacks(
        val onStatus: (String) -> Unit,
        val onLog: (String) -> Unit,
        val onRoute: (ClusterRoute) -> Unit,
        val onFailed: (String) -> Unit,
        /** 连接断了、但按车辆配置应从头重连（乐骑）；连接层已自行释放。没有设置时当作 [onFailed]。 */
        val onLost: ((String) -> Unit)? = null,
    )
}

/** 连接页的扫描结果。 */
data class ScanState(
    val devices: List<ClusterDevice> = emptyList(), val status: String = "", val scanning: Boolean = false,
    /** [devices] 里不能确定是仪表的那些地址，只能由用户选，不自动连。 */
    val unsure: Set<String> = emptySet(),
)

/** 连接页用的扫描器（添加车辆、重新绑定时）。 */
interface ClusterScanner {
    val state: StateFlow<ScanState>
    /** [showAll]：不按车型的名称规则过滤，列出附近全部有名字的设备。 */
    fun start(showAll: Boolean = false)
    fun stop()
}

/** 按车辆配置的连接方式选实现。新增连接方式时在这里加一支。 */
object ClusterLinks {
    fun open(context: Context, spec: LinkSpec, device: ClusterDevice, phoneId: () -> String, callbacks: ClusterLink.Callbacks): ClusterLink =
        when (spec) {
            is LinkSpec.EasyConnBle -> when {
                device.easyConn != null -> EasyConnQrLink(context, device.easyConn, callbacks)
                // 用户没让记住热点密码：用手机当前连着的仪表热点
                device.isHotspot -> ClusterHotspotLink(context, ClusterHotspotLink.Rule(scanHint = true), callbacks)
                else -> EasyConnBleLink(
                    context, device, phoneId(), { message, _ -> callbacks.onStatus(message) },
                    callbacks.onLog, callbacks.onRoute, callbacks.onFailed,
                )
            }
            is LinkSpec.KoveBle -> KoveBleLink(context, device, callbacks)
            is LinkSpec.LeqiBle -> LeqiBleLink(context, device, callbacks)
            is LinkSpec.ClusterWifi -> if (device.isHotspot) {
                val hotspot = spec.hotspot ?: error("车辆配置没有热点方式")
                ClusterHotspotLink(context, ClusterHotspotLink.Rule.of(hotspot), callbacks)
            } else {
                WifiDirectClientLink(context, device, callbacks)
            }
            is LinkSpec.ThinkerRide -> ThinkerRideLink(context, device, callbacks)
        }

    fun scanner(context: Context, spec: LinkSpec): ClusterScanner? = when (spec) {
        is LinkSpec.EasyConnBle -> EasyConnBleLink.Scanner(context, spec)
        is LinkSpec.KoveBle -> EasyConnBleLink.Scanner(
            context, setOf(KoveBleLink.SERVICE),
            { name -> name.startsWith("KY_", ignoreCase = true) || name.startsWith("iTE", ignoreCase = true) },
            "凯越", KoveBleLink::binding,
        )
        // 乐骑机车按蓝牙名认仪表（另有服务器下发的名单，拿不到）；仪表广播 AAA0 服务时也认
        is LinkSpec.LeqiBle -> EasyConnBleLink.Scanner(context, emptySet(), LeqiBleLink::matchesName, "乐骑")
        is LinkSpec.ClusterWifi -> WifiDirectClientLink.Scanner(context, spec)
        is LinkSpec.ThinkerRide -> if (spec.wifiOnly) null else ThinkerRideBle.Scanner(context)
    }

    /**
     * 已保存的绑定决定连接方式的细节，车辆配置只给初次推荐：
     * 思骑按绑定的是热点还是蓝牙走 Wi‑Fi 连接或蓝牙辅助，记过扫码热点的下次再请求它。
     */
    fun forBinding(spec: LinkSpec, device: ClusterDevice): LinkSpec = when (spec) {
        is LinkSpec.ThinkerRide -> spec.copy(wifiOnly = device.isHotspot, requestWifi = device.thinkerNetwork != null)
        else -> spec
    }

    /** 手机 Wi‑Fi 关着时的结束原因：界面按它给出打开 Wi‑Fi 的入口。 */
    const val WIFI_OFF = "请开启手机 Wi‑Fi 后再使用"

    /**
     * 连接前是否要先确认手机 Wi‑Fi 开着。只有亿连（蓝牙配网和扫码）要：直连组和仪表热点都由系统 Wi‑Fi 管，关着时一律拒绝。
     * 其余方式不在这里拦：凯越、乐骑能改用手机热点，加入仪表直连组的和思骑有自己的提示。
     */
    fun needsWifiOn(spec: LinkSpec): Boolean = spec is LinkSpec.EasyConnBle

    /** 找仪表要不要用手机蓝牙：蓝牙关着时提示打开。 */
    fun usesBluetooth(spec: LinkSpec): Boolean = when (spec) {
        is LinkSpec.EasyConnBle, is LinkSpec.KoveBle, is LinkSpec.LeqiBle -> true
        is LinkSpec.ThinkerRide -> !spec.wifiOnly
        is LinkSpec.ClusterWifi -> false
    }

    /** 连接页需要申请的运行时权限。 */
    fun permissions(spec: LinkSpec): Array<String> = when (spec) {
        is LinkSpec.EasyConnBle, is LinkSpec.KoveBle, is LinkSpec.LeqiBle -> EasyConnBleLink.permissions(scan = true)
        is LinkSpec.ClusterWifi -> WifiDirectClientLink.permissions()
        is LinkSpec.ThinkerRide -> (if (spec.wifiOnly) emptyArray() else ThinkerRideBle.permissions()) +
            (if (spec.requestWifi) arrayOf(android.Manifest.permission.NEARBY_WIFI_DEVICES) else emptyArray())
    }

    fun hasPermissions(context: Context, spec: LinkSpec): Boolean =
        permissions(spec).all { context.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
}
