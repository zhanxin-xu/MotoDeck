// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 按亿连骑行 5.4.1（versionCode 42）扫码连仪表热点的行为写，没有使用其代码。见 docs/vehicles/easyride.md。
package dev.motodeck.cluster.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Handler
import android.os.Looper
import dev.motodeck.launch.WifiState
import java.net.Inet4Address
import java.net.InetAddress

/**
 * 用二维码里的热点名和密码请求系统连上仪表热点（首次会弹系统确认）。
 * 仪表地址按这个顺序取：二维码里的 `ip` → 在热点里用 mDNS 找到的 → 热点的网关。
 */
internal class EasyConnApLink(
    private val context: Context,
    private val target: () -> EasyConnQr.Hotspot?,
    private val cb: ClusterLink.Callbacks,
) : ClusterLink {
    private val main = Handler(Looper.getMainLooper())
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var discovery: EasyConnDiscovery? = null
    private var network: Network? = null
    private var properties: LinkProperties? = null
    private var delivered = false
    @Volatile private var closed = false
    private val timeout = Runnable { fail("没连上仪表热点：请在系统弹窗里点「连接」，并确认仪表停在二维码页面") }

    override fun start() {
        main.post {
            if (closed) return@post
            if (!WifiDirectClientLink.hasPermissions(context)) return@post fail("请先授予「附近设备」权限")
            if (!WifiState.isEnabled(context)) return@post fail(ClusterLinks.WIFI_OFF)
            cb.onStatus("正在准备仪表热点…")
            // 取已保存的密码要用系统密钥库，可能阻塞
            Thread({
                val ap = target()
                main.post { if (!closed) { if (ap == null) fail("保存的仪表热点信息已失效，请重新扫码") else request(ap) } }
            }, "easyconn-ap").start()
        }
    }

    private fun request(ap: EasyConnQr.Hotspot) {
        val watcher = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(n: Network, props: LinkProperties) {
                if (closed || delivered) return
                val first = network != n
                network = n
                properties = props
                if (local() == null) return
                when {
                    ap.ip != null -> deliver(InetAddress.getByName(ap.ip) as Inet4Address, null, fromCode = true)
                    first || discovery == null -> discover(n)
                }
            }

            override fun onLost(n: Network) { if (n == network) fail("仪表热点已断开") }
            override fun onUnavailable() = fail("系统没有连上仪表热点：请在系统弹窗里点「连接」，并确认仪表停在二维码页面")
        }
        try {
            val spec = WifiNetworkSpecifier.Builder().setSsid(ap.ssid)
                .apply { if (ap.password.isNotEmpty()) setWpa2Passphrase(ap.password) }.build()
            val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(spec).build()
            cb.onStatus("正在连接仪表热点，请在系统弹窗里点「连接」…")
            cb.onLog("亿连热点：请求系统连接二维码里的仪表热点")
            callback = watcher
            connectivity.requestNetwork(request, watcher, main)
            main.postDelayed(timeout, TIMEOUT_MS)
        } catch (e: RuntimeException) {
            callback = null
            fail("系统无法连接仪表热点（${e.javaClass.simpleName}），请重新扫码")
        }
    }

    private fun discover(n: Network) {
        discovery?.close()
        discovery = EasyConnDiscovery(context, n, cb.onLog) { deliver(it.address, it.port) }.also { it.start() }
        main.postDelayed({ if (!closed && !delivered && network == n) gateway()?.let { deliver(it, null) } }, GATEWAY_AFTER_MS)
    }

    private fun local() = properties?.linkAddresses?.firstNotNullOfOrNull { it.address as? Inet4Address }

    private fun gateway(): Inet4Address? = properties?.dhcpServerAddress
        ?: properties?.routes?.firstNotNullOfOrNull { r -> (r.gateway as? Inet4Address)?.takeIf { r.isDefaultRoute && !it.isAnyLocalAddress } }

    private fun deliver(remote: Inet4Address, port: Int?, fromCode: Boolean = false) {
        val n = network ?: return
        val local = local() ?: return
        if (closed || delivered) return
        delivered = true
        main.removeCallbacks(timeout)
        discovery?.close()
        discovery = null
        val iface = properties?.interfaceName.orEmpty()
        cb.onLog("亿连热点：已连上（$iface），仪表地址来自${if (fromCode) "二维码" else if (port != null) "局域网发现" else "网关"}")
        cb.onRoute(
            ClusterRoute(
                iface, local, remote, "仪表热点", bind = { n.bindSocket(it) },
                wake = ClusterRoute.Wake(port = port, attempts = 5, retryDelayMs = 1_000),
            ),
        )
    }

    private fun fail(reason: String) {
        if (closed) return
        cb.onLog("亿连热点结束：$reason")
        cleanup()
        cb.onFailed(reason)
    }

    override fun close() { if (Looper.myLooper() == Looper.getMainLooper()) cleanup() else main.post(::cleanup) }

    private fun cleanup() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        discovery?.close()
        discovery = null
        callback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        callback = null
    }

    private companion object {
        const val TIMEOUT_MS = 60_000L
        const val GATEWAY_AFTER_MS = 4_000L
    }
}
