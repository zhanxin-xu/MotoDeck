// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.link

import android.content.Context
import dev.motodeck.cluster.protocol.thinkerride.ThinkerRideBle
import dev.motodeck.cluster.vehicle.LinkSpec
import kotlinx.coroutines.flow.StateFlow

/**
 * 一块仪表的标识，存进「我的车辆」用于下次直连：
 * - 亿连蓝牙配网：仪表的蓝牙地址和蓝牙名；
 * - 加入仪表的 Wi‑Fi 直连组：仪表的 Wi‑Fi 直连设备地址和设备名；
 * - 连仪表热点：没有可扫描的设备，[address] 是 [hotspot] 生成的固定值，名称只用于显示；
 * - ThinkerRide 蓝牙模式：仪表的蓝牙地址和蓝牙名（网络用手机当前连着的仪表 Wi‑Fi，不记）。
 */
data class ClusterDevice(val address: String, val name: String, val thinkerFlags: Int? = null) {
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
    /** 释放蓝牙、直连组、网络监听等；可重复调用。 */
    fun close()

    class Callbacks(
        val onStatus: (String) -> Unit,
        val onLog: (String) -> Unit,
        val onRoute: (ClusterRoute) -> Unit,
        val onFailed: (String) -> Unit,
    )
}

/** 连接页的扫描结果。 */
data class ScanState(val devices: List<ClusterDevice> = emptyList(), val status: String = "", val scanning: Boolean = false)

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
            is LinkSpec.EasyConnBle -> EasyConnBleLink(
                context, device, phoneId(), { message, _ -> callbacks.onStatus(message) },
                callbacks.onLog, callbacks.onRoute, callbacks.onFailed,
            )
            is LinkSpec.KoveBle -> KoveBleLink(context, device, callbacks)
            is LinkSpec.ClusterWifi -> if (device.isHotspot) {
                val hotspot = spec.hotspot ?: error("车辆配置没有热点方式")
                ClusterHotspotLink(context, ClusterHotspotLink.Rule.of(hotspot), callbacks)
            } else {
                WifiDirectClientLink(context, device, callbacks)
            }
            // 两种模式都用当前的仪表 Wi‑Fi。需要蓝牙时由协议层在监听后配对
            is LinkSpec.ThinkerRide -> ClusterHotspotLink(context, THINKERRIDE_WIFI, callbacks)
        }

    /** ThinkerRide 的选网规则（CarWithin connectInstrumentAp 的 usesThinkerRide 分支）。 */
    private val THINKERRIDE_WIFI = ClusterHotspotLink.Rule(gatewayIsCluster = false, preferActive = true)

    fun scanner(context: Context, spec: LinkSpec): ClusterScanner? = when (spec) {
        is LinkSpec.EasyConnBle -> EasyConnBleLink.Scanner(context, spec)
        is LinkSpec.KoveBle -> EasyConnBleLink.Scanner(
            context, KoveBleLink.SERVICE,
            { name -> name.startsWith("KY_", ignoreCase = true) || name.startsWith("iTE", ignoreCase = true) },
            "凯越", KoveBleLink::binding,
        )
        is LinkSpec.ClusterWifi -> WifiDirectClientLink.Scanner(context, spec)
        is LinkSpec.ThinkerRide -> if (spec.wifiOnly) null else ThinkerRideBle.Scanner(context)
    }

    /** 连接页需要申请的运行时权限。 */
    fun permissions(spec: LinkSpec): Array<String> = when (spec) {
        is LinkSpec.EasyConnBle, is LinkSpec.KoveBle -> EasyConnBleLink.permissions(scan = true)
        is LinkSpec.ClusterWifi -> WifiDirectClientLink.permissions()
        is LinkSpec.ThinkerRide -> if (spec.wifiOnly) emptyArray() else ThinkerRideBle.permissions()
    }

    fun hasPermissions(context: Context, spec: LinkSpec): Boolean =
        permissions(spec).all { context.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
}
