// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.debug

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import dev.motodeck.launch.AppLog
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 仅 debug：不接仪表，单独验证手机端能否按 450RR 的方式建 5GHz Wi-Fi 直连组、在组地址上监听
 * 10920~10922、从组地址向外连，然后释放组。用来在实车前排查手机侧问题（权限、VPN、端口占用）。
 */
object P2pSelfTest {
    @SuppressLint("MissingPermission")
    fun run(ctx: Context, holdMs: Long) {
        val manager = ctx.getSystemService(WifiP2pManager::class.java) ?: return AppLog.i("[p2p] 不支持 Wi-Fi Direct")
        val channel = manager.initialize(ctx, Looper.getMainLooper(), null) ?: return AppLog.i("[p2p] 通道初始化失败")
        try {
            val existing = groupInfo(manager, channel)
            if (existing != null) {
                AppLog.i("[p2p] 已有组 ${existing.networkName}，先移除")
                action { manager.removeGroup(channel, it) }
                Thread.sleep(500)
            }
            val config = WifiP2pConfig.Builder().setNetworkName("DIRECT-EC-TEST").setPassphrase("motodeck1234")
                .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ).build()
            var result = -1
            for (attempt in 1..10) {
                result = action { manager.createGroup(channel, config, it) }
                if (result != WifiP2pManager.BUSY) break
                Thread.sleep(700)
            }
            if (result != 0) return AppLog.i("[p2p] 创建 5GHz 组失败 reason=$result")
            var group: WifiP2pGroup? = null
            var local: Inet4Address? = null
            for (i in 0 until 25) {
                Thread.sleep(400)
                group = groupInfo(manager, channel)
                val iface = group?.`interface` ?: continue
                local = NetworkInterface.getByName(iface)?.inetAddresses?.toList()?.filterIsInstance<Inet4Address>()?.firstOrNull()
                if (local != null) break
            }
            if (group == null || local == null) return AppLog.i("[p2p] 组接口未就绪")
            AppLog.i("[p2p] 组就绪 ${group.networkName} iface=${group.`interface`} ip=${local.hostAddress} freq=${group.frequency}MHz")
            val servers = intArrayOf(10922, 10921, 10920).map { port ->
                ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(local, port)) }
            }
            AppLog.i("[p2p] 已监听 10922/10921/10920")
            val began = System.nanoTime()
            val outcome = runCatching {
                Socket().use { s ->
                    s.bind(InetSocketAddress(local, 0))
                    s.connect(InetSocketAddress("192.168.49.254", 10930), 3000)
                }
                "意外连上"
            }.getOrElse { "${it.javaClass.simpleName}: ${it.message}" }
            AppLog.i("[p2p] 从组地址连 192.168.49.254:10930（无对端，预期 No route/超时）：$outcome，${(System.nanoTime() - began) / 1_000_000}ms")
            AppLog.i("[p2p] 保持 ${holdMs}ms 供 adb 检查路由")
            Thread.sleep(holdMs)
            servers.forEach { it.close() }
        } finally {
            action { manager.removeGroup(channel, it) }.let { AppLog.i("[p2p] 已移除组 reason=$it") }
            channel.close()
        }
    }

    private fun action(call: (WifiP2pManager.ActionListener) -> Unit): Int {
        val latch = CountDownLatch(1)
        var reason = -1
        call(object : WifiP2pManager.ActionListener {
            override fun onSuccess() { reason = 0; latch.countDown() }
            override fun onFailure(r: Int) { reason = r; latch.countDown() }
        })
        latch.await(5, TimeUnit.SECONDS)
        return reason
    }

    @SuppressLint("MissingPermission")
    private fun groupInfo(manager: WifiP2pManager, channel: WifiP2pManager.Channel): WifiP2pGroup? {
        val latch = CountDownLatch(1)
        var group: WifiP2pGroup? = null
        manager.requestGroupInfo(channel) { group = it; latch.countDown() }
        latch.await(3, TimeUnit.SECONDS)
        return group
    }
}
