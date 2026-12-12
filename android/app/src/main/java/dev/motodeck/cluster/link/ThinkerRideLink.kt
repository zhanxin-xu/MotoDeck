// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.link

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Handler
import android.os.Looper
import dev.motodeck.cluster.protocol.thinkerride.ThinkerHotspot
import dev.motodeck.cluster.protocol.thinkerride.ThinkerRideBle
import java.net.Inet4Address
import java.util.concurrent.Executors

/** 蓝牙只维护用户选择的仪表。只有扫码或用户保存过的热点才发起指定网络请求。 */
internal class ThinkerRideLink(
    private val context: Context,
    private val device: ClusterDevice,
    private val cb: ClusterLink.Callbacks,
) : ClusterLink {
    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private var watcher: ConnectivityManager.NetworkCallback? = null
    private var selected: Network? = null
    private var ble: ThinkerRideBle? = null
    private var retries = 0
    @Volatile private var closed = false

    override fun start() {
        main.post {
            if (closed) return@post
            if (!device.isHotspot) pair()
            val access = device.thinkerNetwork
            when {
                access == null -> listen(null)
                context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED ->
                    fail("请允许附近设备权限以连接指定热点，或手动连接")
                else -> {
                    cb.onStatus("正在准备仪表热点，请在系统弹窗中确认连接…")
                    // Android Keystore 可能阻塞，避免占用界面线程。
                    val worker = Executors.newSingleThreadExecutor()
                    worker.execute {
                        val ap = access.resolve()
                        main.post {
                            if (!closed) {
                                if (ap == null) fail("热点信息已失效，请重新扫码或手动连接") else listen(ap)
                            }
                        }
                    }
                    worker.shutdown()
                }
            }
        }
    }

    private fun pair() {
        if (closed) return
        val attempt = ThinkerRideBle(context, device.address, device.thinkerFlags, cb.onLog)
        ble = attempt
        attempt.start(
            ready = {
                if (!closed && ble === attempt) {
                    cb.onLog("ThinkerRide：仪表蓝牙已就绪")
                    if (selected == null && device.thinkerNetwork == null) cb.onStatus("蓝牙已连接，请连仪表热点以投屏")
                }
            },
            failed = { reason ->
                if (!closed && ble === attempt) {
                    cb.onLog("ThinkerRide：$reason")
                    if (attempt.retryable && retries < 5) {
                        retries++
                        cb.onLog("ThinkerRide：蓝牙第 $retries 次重连")
                        main.postDelayed(::pair, 500)
                    } else if (selected == null && device.thinkerNetwork == null) {
                        cb.onStatus("$reason。仍可手动连接仪表热点，或返回重试")
                    }
                }
            },
        )
    }

    private fun listen(ap: ThinkerHotspot?) {
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) {
                if (closed || selected != null) return
                // 手动模式避免在正常上网的 Wi-Fi 上开启仪表监听。
                if (ap == null && manager.getNetworkCapabilities(network)
                        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != false) return
                val local = props.linkAddresses.firstNotNullOfOrNull { it.address as? Inet4Address } ?: return
                selected = network
                main.removeCallbacks(timeout)
                cb.onLog("ThinkerRide：仪表热点已接入，准备监听")
                cb.onRoute(ClusterRoute(props.interfaceName.orEmpty(), local, null, "仪表热点", bind = { network.bindSocket(it) }))
            }

            override fun onUnavailable() = fail("系统未连接指定热点，请核对仪表二维码或手动连接")
            override fun onLost(network: Network) {
                if (network == selected) fail("仪表热点已断开，请重新连接")
            }
        }
        try {
            watcher = callback
            if (ap != null) {
                val spec = WifiNetworkSpecifier.Builder().setSsid(ap.ssid).setWpa2Passphrase(ap.password).build()
                cb.onStatus("正在连接指定的仪表热点，请确认系统提示…")
                manager.requestNetwork(request.setNetworkSpecifier(spec).build(), callback, main, 50_000)
            } else {
                cb.onStatus("等待仪表热点，请在系统 Wi‑Fi 中连接仪表…")
                manager.registerNetworkCallback(request.build(), callback, main)
            }
            main.postDelayed(timeout, 50_000)
        } catch (_: RuntimeException) {
            fail("系统无法申请仪表网络，请检查附近设备权限或手动连接")
        }
    }

    private val timeout = Runnable { fail("未取得仪表热点地址，请保持连接不提供互联网的仪表 Wi‑Fi") }

    private fun fail(reason: String) {
        if (closed) return
        close()
        cb.onFailed(reason)
    }

    override fun close() {
        closed = true
        main.post {
            main.removeCallbacksAndMessages(null)
            watcher?.let { runCatching { manager.unregisterNetworkCallback(it) } }
            watcher = null
            ble?.close()
            ble = null
        }
    }
}
