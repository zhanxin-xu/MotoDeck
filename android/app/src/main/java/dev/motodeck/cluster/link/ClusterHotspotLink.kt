// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ProjectionService.connectInstrumentAp()（上游 4e2ebf2 + #271~#280）。
// 选网规则保留，两种都由 [ClusterHotspotLink.Rule] 表达：
// - 亿连 Wi‑Fi 族：Wi‑Fi 网络、有默认路由、配置了网关时网关必须相同、只能有一个候选，仪表地址是网关；
// - ThinkerRide：Wi‑Fi 网络、不要求默认路由，优先当前活动网络、否则只能有一个候选，仪表地址事先不知道（由仪表回连）。
// 改动：不读 SSID（MotoDeck 不申请定位权限，见 docs/vehicles/easyconn-family.md），
// 主动连出的 socket 绑定到这个网络，并监听网络断开。
package dev.motodeck.cluster.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import dev.motodeck.cluster.vehicle.LinkSpec
import java.net.Inet4Address

/**
 * 用户先在系统 Wi‑Fi 里连上仪表的热点（或仪表所在的 Wi‑Fi），MotoDeck 按 [Rule] 找到这个网络后直接交出路由（不扫描、不配网）。
 * 仪表热点不能上网，系统一般不会把它设成默认网络，所以协议层主动连出的 socket 都绑定到它。
 */
class ClusterHotspotLink(
    private val context: Context,
    private val rule: Rule,
    private val cb: ClusterLink.Callbacks,
) : ClusterLink {
    /** 怎么从手机当前的 Wi‑Fi 网络里认出仪表那一个。 */
    data class Rule(
        /** 仪表热点的网关地址；null 表示不固定。 */
        val gateway: String? = null,
        /** true：网络必须有默认路由，网关就是仪表地址；false：不看路由，仪表地址由协议层等仪表回连得到。 */
        val gatewayIsCluster: Boolean = true,
        /** 有多个 Wi‑Fi 候选时优先系统当前的活动网络（ThinkerRide）；否则只接受唯一候选。 */
        val preferActive: Boolean = false,
        /** 状态和日志里怎么称呼这个网络。 */
        val label: String = "仪表热点",
        /** 找不到时提示也可以重新扫码（亿连骑行）。 */
        val scanHint: Boolean = false,
    ) {
        companion object {
            fun of(hotspot: LinkSpec.ClusterWifi.Hotspot) = Rule(gateway = hotspot.gateway)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var watcher: ConnectivityManager.NetworkCallback? = null
    @Volatile private var closed = false

    override fun start() {
        main.post {
            if (closed) return@post
            val candidates = connectivity.allNetworks.mapNotNull { network -> candidate(network) }
            val active = if (rule.preferActive) connectivity.activeNetwork else null
            val target = candidates.firstOrNull { active != null && it.first == active } ?: candidates.singleOrNull()
            if (target == null) {
                val reason = when {
                    candidates.size > 1 -> "同时连着多个 Wi‑Fi，认不出哪个是${rule.label}"
                    rule.gateway != null -> "没找到${rule.label}（网关 ${rule.gateway}），请先在系统 Wi‑Fi 里连上${rule.label}"
                    else -> "没找到${rule.label}，请先在系统 Wi‑Fi 里连上${rule.label}" + if (rule.scanHint) "，或在「重新绑定」里重新扫码" else ""
                }
                return@post fail(reason)
            }
            val (network, route) = target
            watch(network)
            cb.onLog("${rule.label}：${route.iface} ${route.local.hostAddress} → ${route.remote?.hostAddress ?: "等仪表回连"}")
            cb.onRoute(route)
        }
    }

    private fun candidate(network: Network): Pair<Network, ClusterRoute>? {
        if (connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) return null
        val props = connectivity.getLinkProperties(network) ?: return null
        val gateway = if (!rule.gatewayIsCluster) null else props.routes.firstNotNullOfOrNull { r ->
            (r.gateway as? Inet4Address)?.takeIf { r.isDefaultRoute && (rule.gateway == null || it.hostAddress == rule.gateway) }
        } ?: return null
        val local = props.linkAddresses.firstNotNullOfOrNull { it.address as? Inet4Address } ?: return null
        return network to ClusterRoute(props.interfaceName.orEmpty(), local, gateway, rule.label, bind = { network.bindSocket(it) })
    }

    private fun watch(network: Network) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(lost: Network) { if (lost == network) main.post { fail("${rule.label}已断开") } }
        }
        watcher = callback
        connectivity.registerNetworkCallback(
            android.net.NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
            callback,
        )
    }

    private fun fail(reason: String) {
        if (closed) return
        cb.onLog("${rule.label}结束：$reason")
        cleanup()
        cb.onFailed(reason)
    }

    override fun close() { main.post(::cleanup) }

    private fun cleanup() {
        if (closed) return
        closed = true
        watcher?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        watcher = null
    }
}
