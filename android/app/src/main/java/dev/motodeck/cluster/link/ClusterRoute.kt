// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.link

import java.net.Inet4Address

/**
 * 连接层的产物：手机和仪表之间已经通了的一条 IPv4 链路。
 * 协议层只按 [local] 绑定、连 [remote]，不调用 `Network.bindSocket()`：
 * Android 16+ 把手机自建的 Wi-Fi 直连组接口标为本地网络，普通 App 绑定会 EPERM，内核路由本身已能直达。
 */
data class ClusterRoute(val iface: String, val local: Inet4Address, val remote: Inet4Address, val label: String)
