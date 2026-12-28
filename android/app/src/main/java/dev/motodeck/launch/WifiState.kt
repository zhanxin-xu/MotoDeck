// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.launch

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import java.net.Inet4Address

/**
 * 无线调试只能在连着 Wi-Fi 时打开（白皮书 8.4），这里判断是否连着 Wi-Fi，并给当前网络一个标识（8.5）。
 */
object WifiState {
    private const val REDACTED_BSSID = "02:00:00:00:00:00"

    /** 连着的 Wi-Fi 网络；没有返回 null。 */
    fun wifiNetwork(ctx: Context): Network? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@firstOrNull false
            // VPN 网络也带 TRANSPORT_WIFI（底层是 Wi-Fi 时），要排除
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    }

    fun isConnected(ctx: Context): Boolean = wifiNetwork(ctx) != null

    /** Wi‑Fi 开关是否打开，不管有没有连上网络。 */
    fun isEnabled(ctx: Context): Boolean = ctx.getSystemService(WifiManager::class.java)?.isWifiEnabled == true

    /**
     * 当前 Wi-Fi 的标识：能读到 BSSID 就用 BSSID（系统的受信任网络也按 BSSID 记），
     * 没有定位权限时 BSSID 是占位值，改用网关地址 + 网段。读不到返回 null。
     */
    fun networkKey(ctx: Context, network: Network? = wifiNetwork(ctx)): String? {
        network ?: return null
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val bssid = (cm.getNetworkCapabilities(network)?.transportInfo as? WifiInfo)?.bssid
        if (!bssid.isNullOrEmpty() && bssid != REDACTED_BSSID) return "bssid:$bssid"
        val lp = cm.getLinkProperties(network) ?: return null
        // 固定取 IPv4 默认网关与网段；路由表里 IPv4/IPv6 的先后顺序不固定，混用会让标识变来变去
        val gw = lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
        val addr = lp.linkAddresses.firstOrNull { it.address is Inet4Address }
        if (gw == null || addr == null) return null
        return "gw4:$gw/${addr.prefixLength}"
    }
}
