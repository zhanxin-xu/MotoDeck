// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 按亿连骑行 5.4.1（versionCode 42）的 Wi‑Fi 直连行为写，没有使用其代码。见 docs/vehicles/easyride.md。
package dev.motodeck.cluster.link

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.NetworkInfo
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.motodeck.launch.WifiState
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections

/**
 * 按二维码（或蓝牙配网）给的设备名找到仪表，和它建 Wi‑Fi 直连组。
 *
 * 和 [WifiDirectClientLink] 的区别：设备是按名字认的，不是用户从列表里选的；谁当组主由系统协商，
 * 手机当了组主就要另外找仪表的地址（二维码写了就用它，否则问系统，再不行用 mDNS）。
 * 所有回调和状态都在主线程。
 */
@SuppressLint("MissingPermission")
internal class EasyConnP2pLink(
    private val context: Context,
    private val target: EasyConnQr.P2p,
    private val cb: ClusterLink.Callbacks,
) : ClusterLink {
    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private var channel: WifiP2pManager.Channel? = null
    private var receiverRegistered = false
    private var closed = false
    private var connecting = false
    private var delivered = false
    private var busyRetries = 0
    private var check = 0
    private var discovery: EasyConnDiscovery? = null
    private var discovered: EasyConnDiscovery.Found? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (closed) return
            @Suppress("DEPRECATION")
            val info = intent.getParcelableExtra<NetworkInfo>(WifiP2pManager.EXTRA_NETWORK_INFO)
            if (info != null && !info.isConnected) {
                if (delivered) fail("Wi‑Fi 直连已断开")
            } else verify()
        }
    }
    private val timeout = Runnable { fail("Wi‑Fi 直连超时：请在仪表和手机的连接提示上点允许，再重试") }

    override fun start() {
        main.post {
            if (closed) return@post
            if (!WifiDirectClientLink.hasPermissions(context)) return@post fail("请先授予「附近设备」权限")
            if (!WifiState.isEnabled(context)) return@post fail(ClusterLinks.WIFI_OFF)
            val m = manager ?: return@post fail("这台手机不支持 Wi‑Fi 直连")
            channel = m.initialize(context, Looper.getMainLooper()) { main.post { fail("Wi‑Fi 直连系统通道已关闭") } }
            context.registerReceiver(receiver, IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION), Context.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
            status("正在查找仪表 ${target.name}…")
            m.requestGroupInfo(channel) { group ->
                if (closed) return@requestGroupInfo
                when {
                    group == null -> find(SystemClock.elapsedRealtime() + FIND_TIMEOUT_MS, 0)
                    peerOf(group)?.let(::isTarget) == true -> {
                        cb.onLog("亿连直连：已经和仪表在同一个直连组里")
                        connecting = true
                        main.postDelayed(timeout, CONNECT_TIMEOUT_MS)
                        verify()
                    }
                    // 还在别的直连组里：先退出再找，退不掉也继续
                    else -> m.removeGroup(channel, listener { main.postDelayed({ find(SystemClock.elapsedRealtime() + FIND_TIMEOUT_MS, 0) }, 100) })
                }
            }
        }
    }

    private fun find(deadline: Long, round: Int) {
        if (closed || connecting) return
        val m = manager ?: return
        // 系统扫一阵会自己停，每隔几秒重新要求一次
        if (round % REDISCOVER_EVERY == 0) m.discoverPeers(channel, listener { reason -> if (reason != null) cb.onLog("亿连直连：扫描请求失败（$reason）") })
        m.requestPeers(channel) { list ->
            if (closed || connecting) return@requestPeers
            val peer = list.deviceList.firstOrNull { it.deviceName == target.name && target.name.isNotEmpty() } ?: list.deviceList.firstOrNull(::isTarget)
            if (peer != null) return@requestPeers connect(peer)
            if (SystemClock.elapsedRealtime() >= deadline)
                return@requestPeers fail("Wi‑Fi 直连没找到仪表 ${target.name}：请确认仪表停在二维码页面、手机没开个人热点，再重试")
            main.postDelayed({ find(deadline, round + 1) }, FIND_INTERVAL_MS)
        }
    }

    private fun isTarget(device: WifiP2pDevice) =
        (target.name.isNotEmpty() && device.deviceName == target.name) ||
            (target.mac != null && target.mac.equals(device.deviceAddress, ignoreCase = true))

    private fun connect(peer: WifiP2pDevice) {
        connecting = true
        val config = WifiP2pConfig().apply {
            deviceAddress = peer.deviceAddress
            // 组主由双方协商（系统默认）
            groupOwnerIntent = WifiP2pConfig.GROUP_OWNER_INTENT_AUTO
            @Suppress("DEPRECATION")
            wps.setup = when {
                peer.wpsPbcSupported() -> WpsInfo.PBC
                peer.wpsKeypadSupported() -> WpsInfo.KEYPAD
                peer.wpsDisplaySupported() -> WpsInfo.DISPLAY
                else -> WpsInfo.PBC
            }
        }
        status("正在连接 ${target.name}，请留意仪表和手机上的提示")
        cb.onLog("亿连直连：找到仪表，发起连接")
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, CONNECT_TIMEOUT_MS)
        manager?.connect(channel, config, listener { reason ->
            when {
                reason == null -> verify()
                reason == WifiP2pManager.BUSY && ++busyRetries <= 3 -> {
                    cb.onLog("亿连直连：系统忙，稍后重试（第 $busyRetries 次）")
                    manager.cancelConnect(channel, null)
                    main.postDelayed({ if (!closed) connect(peer) }, 700)
                }
                else -> fail("Wi‑Fi 直连请求失败（$reason），请关掉手机个人热点后重试")
            }
        })
    }

    private fun peerOf(group: WifiP2pGroup): WifiP2pDevice? = if (group.isGroupOwner) group.clientList.firstOrNull() else group.owner

    /** 组建好后取两端地址；仪表的地址可能晚一点才有，反复查到超时。 */
    private fun verify() {
        if (closed || !connecting || delivered) return
        val m = manager ?: return
        val current = ++check
        m.requestConnectionInfo(channel) { info ->
            if (closed || delivered || check != current) return@requestConnectionInfo
            if (info?.groupFormed != true) return@requestConnectionInfo again(current)
            m.requestGroupInfo(channel) { group ->
                if (closed || delivered || check != current) return@requestGroupInfo
                if (group == null || !deliver(info, group)) again(current)
            }
        }
    }

    private fun deliver(info: WifiP2pInfo, group: WifiP2pGroup): Boolean {
        val iface = group.`interface` ?: return false
        val local = localIpv4(iface) ?: return false
        val peer = peerOf(group)
        // 系统有时不给名字，只有明确是别的设备才拒绝
        if (peer != null && !peer.deviceName.isNullOrEmpty() && !isTarget(peer)) {
            fail("Wi‑Fi 直连连上的不是二维码里的仪表，请重试")
            return true
        }
        val remote: Inet4Address
        var wake = ClusterRoute.Wake(attempts = WAKE_ATTEMPTS, retryDelayMs = WAKE_RETRY_MS)
        val fixed = target.ip?.let { InetAddress.getByName(it) as? Inet4Address }
        if (fixed != null) remote = fixed
        else if (!info.isGroupOwner) remote = info.groupOwnerAddress as? Inet4Address ?: return false
        else {
            val assigned = if (Build.VERSION.SDK_INT >= 35) peer?.ipAddress as? Inet4Address else null
            val lan = discovered
            when {
                assigned != null -> remote = assigned
                lan != null -> { remote = lan.address; wake = wake.copy(port = lan.port) }
                else -> { discover(); return false }
            }
        }
        delivered = true
        main.removeCallbacks(timeout)
        stopDiscovery()
        cb.onLog("亿连直连：${if (info.isGroupOwner) "手机" else "仪表"}是组主，$iface ${local.hostAddress} → ${remote.hostAddress}")
        // 仪表刚入组时还没开始监听，等一下再唤醒
        main.postDelayed({
            if (!closed) cb.onRoute(ClusterRoute(iface, local, remote, "Wi‑Fi 直连 ${target.name}", peerName = target.name, wake = wake))
        }, 400)
        return true
    }

    private fun discover() {
        if (discovery != null) return
        cb.onLog("亿连直连：手机是组主，等待仪表地址")
        discovery = EasyConnDiscovery(context, null, cb.onLog) { hit ->
            // 只要直连组里的，不要家里 Wi‑Fi 上别的亿连设备
            if (EasyConnDiscovery.localFor(hit.address)?.first?.startsWith("p2p") == true) { discovered = hit; verify() }
        }.also { it.start() }
    }

    private fun stopDiscovery() { discovery?.close(); discovery = null }

    private fun again(current: Int) { main.postDelayed({ if (check == current) verify() }, 500) }

    private fun localIpv4(iface: String): Inet4Address? = runCatching {
        Collections.list(NetworkInterface.getByName(iface)?.inetAddresses ?: return null)
            .filterIsInstance<Inet4Address>().lastOrNull { !it.isLoopbackAddress }
    }.getOrNull()

    /** 成功时传 null，失败时传系统给的原因。 */
    private fun listener(done: (Int?) -> Unit) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() { if (!closed) done(null) }
        override fun onFailure(reason: Int) { if (!closed) done(reason) }
    }

    private fun status(message: String) { cb.onStatus(message); cb.onLog(message) }

    private fun fail(reason: String) {
        if (closed) return
        cb.onLog("亿连直连结束：$reason")
        cleanup()
        cb.onFailed(reason)
    }

    override fun close() { if (Looper.myLooper() == Looper.getMainLooper()) cleanup() else main.post(::cleanup) }

    private fun cleanup() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        stopDiscovery()
        if (receiverRegistered) { receiverRegistered = false; runCatching { context.unregisterReceiver(receiver) } }
        val ch = channel ?: return
        channel = null
        val release = object : WifiP2pManager.ActionListener {
            override fun onSuccess() { runCatching { ch.close() } }
            override fun onFailure(reason: Int) { runCatching { ch.close() } }
        }
        runCatching {
            manager?.stopPeerDiscovery(ch, null)
            manager?.cancelConnect(ch, null)
            manager?.removeGroup(ch, release)
        }.onFailure { runCatching { ch.close() } }
    }

    private companion object {
        const val FIND_TIMEOUT_MS = 20_000L
        const val FIND_INTERVAL_MS = 800L
        const val REDISCOVER_EVERY = 6
        const val CONNECT_TIMEOUT_MS = 40_000L
        const val WAKE_ATTEMPTS = 10
        const val WAKE_RETRY_MS = 1_000L
    }
}
