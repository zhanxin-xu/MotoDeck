// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 按亿连骑行 5.4.1（versionCode 42）的局域网发现行为写，没有使用其代码。见 docs/vehicles/easyride.md。
package dev.motodeck.cluster.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.util.Collections

/**
 * 在手机所在的网络里用 mDNS 找亿连仪表（服务 `_EasyConn._tcp`，名称 `EasyConn`）。
 * 仪表和手机在同一个 Wi‑Fi 里，或手机当直连组主、不知道仪表地址时用。回调都在主线程。
 */
internal class EasyConnDiscovery(
    private val context: Context,
    /** 只在这个网络里找；null 表示全部网络（包括手机自己的直连组和热点）。 */
    private val network: Network?,
    private val log: (String) -> Unit,
    private val found: (Found) -> Unit,
) {
    data class Found(val address: Inet4Address, val port: Int)

    private val main = Handler(Looper.getMainLooper())
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val lock = context.applicationContext.getSystemService(WifiManager::class.java)?.createMulticastLock("motodeck-easyconn")
    private val resolving = ArrayList<NsdManager.ServiceInfoCallback>()
    private var listener: NsdManager.DiscoveryListener? = null
    private var closed = false

    fun start() {
        val manager = nsd ?: return log("亿连局域网发现：系统不支持 mDNS")
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) { log("亿连局域网发现：启动失败（$code）") }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                if (!closed && matches(info.serviceName)) resolve(manager, info)
            }
        }
        try {
            runCatching { lock?.acquire() }
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, network, main::post, l)
            listener = l
        } catch (e: RuntimeException) {
            log("亿连局域网发现：启动失败（${e.javaClass.simpleName}）")
        }
    }

    private fun resolve(manager: NsdManager, info: NsdServiceInfo) {
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(code: Int) { resolving.remove(this); log("亿连局域网发现：解析失败（$code）") }
            override fun onServiceInfoCallbackUnregistered() {}
            override fun onServiceLost() {}
            override fun onServiceUpdated(service: NsdServiceInfo) {
                if (closed) return
                val address = service.hostAddresses.firstNotNullOfOrNull { it as? Inet4Address } ?: return
                log("亿连局域网发现：找到仪表 ${address.hostAddress}:${service.port}")
                found(Found(address, service.port))
            }
        }
        resolving += callback
        runCatching { manager.registerServiceInfoCallback(info, main::post, callback) }.onFailure { resolving.remove(callback) }
    }

    fun close() {
        if (closed) return
        closed = true
        listener?.let { runCatching { nsd?.stopServiceDiscovery(it) } }
        listener = null
        resolving.forEach { runCatching { nsd?.unregisterServiceInfoCallback(it) } }
        resolving.clear()
        runCatching { if (lock?.isHeld == true) lock.release() }
    }

    companion object {
        private const val SERVICE_TYPE = "_EasyConn._tcp"
        private val COPY_SUFFIX = Regex(" \\(\\d+\\)")

        /** 同一网络里有重名服务时系统会加 ` (2)` 这样的后缀。 */
        fun matches(serviceName: String?): Boolean = serviceName?.replace(COPY_SUFFIX, "").equals("EasyConn", ignoreCase = true)

        /** 手机上和 [remote] 同一网段的接口；找不到时返回 null。 */
        fun localFor(remote: Inet4Address): Pair<String, Inet4Address>? = runCatching {
            Collections.list(NetworkInterface.getNetworkInterfaces()).firstNotNullOfOrNull { nic ->
                nic.interfaceAddresses.firstOrNull { sameSubnet(it, remote) }?.let { nic.name to it.address as Inet4Address }
            }
        }.getOrNull()

        private fun sameSubnet(own: InterfaceAddress, remote: Inet4Address): Boolean {
            val local = own.address as? Inet4Address ?: return false
            return !local.isLoopbackAddress && sameSubnet(local, remote, own.networkPrefixLength.toInt())
        }

        internal fun sameSubnet(a: Inet4Address, b: Inet4Address, prefix: Int): Boolean {
            if (prefix !in 1..32) return false
            val mask = -1 shl (32 - prefix)
            fun bits(x: Inet4Address) = x.address.fold(0) { acc, v -> (acc shl 8) or (v.toInt() and 0xFF) }
            return bits(a) and mask == bits(b) and mask
        }

        /**
         * 局域网里找到仪表后的路由。手机连着的 Wi‑Fi 不一定是默认网络，主动连出的 socket 要绑定到它；
         * 直连组和手机热点走本地路由表，不绑定（见 [ClusterRoute]）。
         */
        fun route(context: Context, target: Found, label: String, wake: ClusterRoute.Wake): ClusterRoute? {
            val (iface, local) = localFor(target.address) ?: return null
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            @Suppress("DEPRECATION")
            val wifi = connectivity.allNetworks.firstOrNull { n ->
                connectivity.getLinkProperties(n)?.interfaceName == iface && !iface.startsWith("p2p") &&
                    connectivity.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            return ClusterRoute(
                iface, local, target.address, label, bind = wifi?.let { n -> { socket -> n.bindSocket(socket) } },
                wake = wake.copy(port = target.port),
            )
        }
    }
}
