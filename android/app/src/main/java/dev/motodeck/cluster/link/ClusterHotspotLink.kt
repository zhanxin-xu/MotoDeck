// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ProjectionService.connectInstrumentAp()（上游 4e2ebf2 + #271~#280）。
// 选网规则保留：Wi‑Fi 网络、有默认路由、配置了网关时网关必须相同、只能有一个候选；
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
 * 仪表开热点，用户先在系统 Wi‑Fi 里连上，MotoDeck 找到这个网络后直接交出路由（不扫描、不配网）。
 * 仪表热点不能上网，系统一般不会把它设成默认网络，所以协议层主动连出的 socket 都绑定到它。
 */
class ClusterHotspotLink(
    private val context: Context,
    private val spec: LinkSpec.ClusterWifi.Hotspot,
    private val cb: ClusterLink.Callbacks,
) : ClusterLink {
    private val main = Handler(Looper.getMainLooper())
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var watcher: ConnectivityManager.NetworkCallback? = null
    @Volatile private var closed = false

    override fun start() {
        main.post {
            if (closed) return@post
            val candidates = connectivity.allNetworks.mapNotNull { network -> candidate(network) }
            val target = candidates.singleOrNull()
            if (target == null) {
                val reason = when {
                    candidates.size > 1 -> "同时连着多个 Wi‑Fi，认不出哪个是仪表热点"
                    spec.gateway != null -> "没找到仪表热点（网关 ${spec.gateway}），请先在系统 Wi‑Fi 里连上仪表热点"
                    else -> "没找到仪表热点，请先在系统 Wi‑Fi 里连上仪表热点"
                }
                return@post fail(reason)
            }
            val (network, route) = target
            watch(network)
            cb.onLog("仪表热点：${route.iface} ${route.local.hostAddress} → ${route.remote.hostAddress}")
            cb.onRoute(route)
        }
    }

    private fun candidate(network: Network): Pair<Network, ClusterRoute>? {
        if (connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) return null
        val props = connectivity.getLinkProperties(network) ?: return null
        val gateway = props.routes.firstNotNullOfOrNull { r ->
            (r.gateway as? Inet4Address)?.takeIf { r.isDefaultRoute && (spec.gateway == null || it.hostAddress == spec.gateway) }
        } ?: return null
        val local = props.linkAddresses.firstNotNullOfOrNull { it.address as? Inet4Address } ?: return null
        return network to ClusterRoute(props.interfaceName.orEmpty(), local, gateway, "仪表热点", bind = { network.bindSocket(it) })
    }

    private fun watch(network: Network) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(lost: Network) { if (lost == network) main.post { fail("仪表热点已断开") } }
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
        cb.onLog("仪表热点结束：$reason")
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
