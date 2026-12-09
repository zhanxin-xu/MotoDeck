// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：P2pController.java 与 Target.java（上游 4e2ebf2 + #271~#280）。
// 连接流程逐项保留：查现有组 → 找目标 → PBC、组主意愿 0 发起连接 → 核对组主身份 → 交出路由；
// 改动：一个实例只连一块仪表、交出 MotoDeck 的 ClusterRoute；扫描拆成独立的 Scanner，按车辆配置的名称规则过滤。
package dev.motodeck.cluster.link

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.NetworkInfo
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.motodeck.cluster.vehicle.LinkSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/**
 * 仪表做 Wi‑Fi 直连组主，手机作为成员加入（亿连 Wi‑Fi 族的直连方式）。
 * 只认 [device] 这一块：连上后核对组主的设备地址和名称（设备名或组名）都对得上才交出路由，避免连到别的设备。
 * 所有回调和状态都在主线程。
 */
@SuppressLint("MissingPermission")
class WifiDirectClientLink(
    private val context: Context,
    private val device: ClusterDevice,
    private val cb: ClusterLink.Callbacks,
) : ClusterLink {
    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private var channel: WifiP2pManager.Channel? = null
    private var closed = false
    private var awaitingGroup = false
    private var routeDelivered = false
    private var verification = 0
    private var receiverRegistered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (closed) return
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION ->
                    if (intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) != WifiP2pManager.WIFI_P2P_STATE_ENABLED) fail("Wi‑Fi 直连不可用，请打开 Wi‑Fi 后重试")
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    @Suppress("DEPRECATION")
                    val info = intent.getParcelableExtra<NetworkInfo>(WifiP2pManager.EXTRA_NETWORK_INFO)
                    if (info != null && !info.isConnected) {
                        if (routeDelivered) fail("Wi‑Fi 直连已断开")
                    } else verify()
                }
            }
        }
    }

    override fun start() {
        main.post {
            if (closed) return@post
            if (!hasPermissions(context)) return@post fail("请先授予「附近设备」权限")
            val m = manager ?: return@post fail("这台手机不支持 Wi‑Fi 直连")
            channel = m.initialize(context, Looper.getMainLooper()) { main.post { fail("Wi‑Fi 直连系统通道已关闭") } }
            context.registerReceiver(receiver, IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            }, Context.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
            status("正在查找仪表 ${device.name}…")
            main.postDelayed({ if (!routeDelivered) fail("Wi‑Fi 直连超时，请确认仪表已打开投屏页面后重试") }, CONNECT_TIMEOUT_MS)
            m.requestGroupInfo(channel) { group ->
                if (closed) return@requestGroupInfo
                when {
                    group == null -> findTarget(SystemClock.elapsedRealtime() + FIND_TIMEOUT_MS, true)
                    matchesGroup(group) -> { awaitingGroup = true; verify() }
                    // 手机还在别的直连组里（比如上次的投屏没清掉）：先退出再找
                    else -> m.removeGroup(channel, action("清理旧的直连组") { findTarget(SystemClock.elapsedRealtime() + FIND_TIMEOUT_MS, true) })
                }
            }
        }
    }

    private fun findTarget(deadline: Long, startDiscovery: Boolean) {
        if (closed) return
        val m = manager ?: return
        m.requestPeers(channel) { list ->
            if (closed) return@requestPeers
            val peer = list.deviceList.firstOrNull { it.deviceName == device.name && it.deviceAddress.equals(device.address, true) }
            if (peer != null) return@requestPeers connect(peer.deviceAddress)
            if (SystemClock.elapsedRealtime() >= deadline) return@requestPeers fail("没找到仪表 ${device.name}，请确认仪表已打开投屏页面后重试")
            if (startDiscovery) m.discoverPeers(channel, action("扫描仪表") {})
            main.postDelayed({ findTarget(deadline, false) }, 800)
        }
    }

    private fun connect(address: String) {
        val config = WifiP2pConfig().apply {
            deviceAddress = address
            @Suppress("DEPRECATION")
            wps.setup = WpsInfo.PBC
            // 让仪表当组主，手机当成员
            groupOwnerIntent = 0
        }
        status("正在连接 ${device.name}，请留意手机上的系统提示")
        cb.onLog("Wi‑Fi 直连：向 ${device.name}（$address）发起连接")
        manager?.connect(channel, config, action("连接请求") { awaitingGroup = true; verify() })
    }

    private fun matchesGroup(group: WifiP2pGroup): Boolean {
        val owner = group.owner ?: return false
        return !group.isGroupOwner && owner.deviceAddress.equals(device.address, true) &&
            (owner.deviceName == device.name || group.networkName == device.name)
    }

    private fun verify() {
        if (closed || !awaitingGroup) return
        val m = manager ?: return
        val check = ++verification
        m.requestConnectionInfo(channel) { info ->
            if (closed || verification != check) return@requestConnectionInfo
            if (!info.groupFormed) {
                if (routeDelivered) fail("Wi‑Fi 直连已断开") else retry(check)
                return@requestConnectionInfo
            }
            m.requestGroupInfo(channel) { group ->
                if (closed || verification != check) return@requestGroupInfo
                if (group == null) return@requestGroupInfo retry(check)
                if (info.isGroupOwner || !matchesGroup(group)) return@requestGroupInfo fail("直连组的组主不是所选仪表，连接未通过核对")
                if (routeDelivered) return@requestGroupInfo
                val remote = info.groupOwnerAddress as? Inet4Address ?: return@requestGroupInfo retry(check)
                val iface = group.`interface` ?: return@requestGroupInfo retry(check)
                val local = localIpv4(iface) ?: return@requestGroupInfo retry(check)
                routeDelivered = true
                cb.onLog("Wi‑Fi 直连：已核对组主 ${device.address}，$iface ${local.hostAddress} → ${remote.hostAddress}")
                cb.onRoute(ClusterRoute(iface, local, remote, "Wi‑Fi 直连 ${device.name}", peerName = device.name))
            }
        }
    }

    private fun retry(check: Int) {
        main.postDelayed({ if (verification == check) verify() }, 500)
    }

    private fun localIpv4(iface: String): Inet4Address? = runCatching {
        Collections.list(NetworkInterface.getByName(iface)?.inetAddresses ?: return null)
            .filterIsInstance<Inet4Address>().lastOrNull { !it.isLoopbackAddress }
    }.getOrNull()

    private fun action(name: String, onSuccess: () -> Unit) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() { if (!closed) onSuccess() }
        override fun onFailure(reason: Int) { if (!closed) fail("${name}失败（$reason），请检查 Wi‑Fi 和仪表状态") }
    }

    private fun status(s: String) { cb.onStatus(s); cb.onLog(s) }

    private fun fail(reason: String) {
        if (closed) return
        cb.onLog("Wi‑Fi 直连结束：$reason")
        cleanup()
        cb.onFailed(reason)
    }

    override fun close() {
        if (Looper.myLooper() == Looper.getMainLooper()) cleanup() else main.post(::cleanup)
    }

    /** 退出仪表的直连组，释放系统通道。 */
    private fun cleanup() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        if (receiverRegistered) { receiverRegistered = false; runCatching { context.unregisterReceiver(receiver) } }
        val m = manager
        val ch = channel ?: return
        channel = null
        runCatching {
            m?.cancelConnect(ch, null)
            m?.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { runCatching { ch.close() } }
                override fun onFailure(reason: Int) { runCatching { ch.close() } }
            })
        }.onFailure { runCatching { ch.close() } }
    }

    /** 添加车辆、重新绑定时扫描附近的 Wi‑Fi 直连设备，按车辆配置的名称规则过滤。 */
    class Scanner(private val context: Context, private val spec: LinkSpec.ClusterWifi) : ClusterScanner {
        private val main = Handler(Looper.getMainLooper())
        private val manager = context.getSystemService(WifiP2pManager::class.java)
        private var channel: WifiP2pManager.Channel? = null
        private var receiverRegistered = false
        private var showAll = false
        private val mutable = MutableStateFlow(ScanState())
        override val state = mutable.asStateFlow()
        private val timeout = Runnable { finish() }

        private val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action == WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION) refresh()
            }
        }

        @SuppressLint("MissingPermission")
        override fun start(showAll: Boolean) {
            stop()
            this.showAll = showAll
            if (!hasPermissions(context)) { mutable.value = ScanState(status = "请允许「附近设备」权限"); return }
            val m = manager ?: run { mutable.value = ScanState(status = "这台手机不支持 Wi‑Fi 直连"); return }
            val ch = m.initialize(context, Looper.getMainLooper(), null)
            channel = ch
            context.registerReceiver(receiver, IntentFilter(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION), Context.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
            mutable.value = ScanState(status = "正在扫描附近的仪表…", scanning = true)
            m.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = refresh()
                override fun onFailure(reason: Int) {
                    if (channel === ch) { mutable.value = mutable.value.copy(status = "扫描失败（$reason），请确认 Wi‑Fi 已打开"); finish() }
                }
            })
            main.postDelayed(timeout, SCAN_MS)
        }

        @SuppressLint("MissingPermission")
        private fun refresh() {
            val ch = channel ?: return
            manager?.requestPeers(ch) { list ->
                if (channel !== ch) return@requestPeers
                val found = list.deviceList
                    .filter { !it.deviceName.isNullOrBlank() && (showAll || spec.matchesName(it.deviceName)) }
                    .map { ClusterDevice(it.deviceAddress, it.deviceName) }
                mutable.value = mutable.value.copy(devices = found)
            }
        }

        /** 扫描时间到：停止扫描但保留结果。 */
        private fun finish() {
            main.removeCallbacks(timeout)
            val ch = channel
            if (ch != null) runCatching { manager?.stopPeerDiscovery(ch, null) }
            mutable.value = mutable.value.copy(scanning = false)
        }

        override fun stop() {
            finish()
            if (receiverRegistered) { receiverRegistered = false; runCatching { context.unregisterReceiver(receiver) } }
            channel?.let { runCatching { it.close() } }
            channel = null
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 30_000L
        private const val FIND_TIMEOUT_MS = 10_000L
        private const val SCAN_MS = 15_000L

        fun permissions(): Array<String> = arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)

        fun hasPermissions(context: Context) =
            permissions().all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }
}
