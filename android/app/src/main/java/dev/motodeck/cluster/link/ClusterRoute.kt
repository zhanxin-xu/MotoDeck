// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.link

import java.net.Inet4Address
import java.net.Socket

/**
 * 连接层的产物：手机和仪表之间已经通了的一条 IPv4 链路。协议层按 [local] 绑定、连 [remote]。
 *
 * [bind] 是否需要由连接方式决定：
 * - Wi‑Fi 直连（不论手机建组还是加入仪表的组）：不绑定 `Network`。直连组接口走系统的本地网络路由表，
 *   内核路由本身已能直达；Android 16+ 上普通 App 对手机自建组的接口调 `Network.bindSocket()` 还会 EPERM。
 * - 连仪表热点：仪表热点不能上网，系统一般不把它当默认网络，主动连出的 socket 必须绑定到这个 Wi‑Fi 网络。
 */
data class ClusterRoute(
    val iface: String,
    val local: Inet4Address,
    /**
     * 仪表地址；null 表示连接层事先不知道（如连上仪表所在的 Wi‑Fi 后由仪表回连，ThinkerRide），
     * 由协议层取第一条回连的地址。需要主动连仪表的协议拿到 null 要立刻失败。
     */
    val remote: Inet4Address?,
    val label: String,
    /** 主动连出的 socket 在 bind / connect 前调用；null 表示不需要。 */
    val bind: ((Socket) -> Unit)? = null,
    /** 用户选中、连接层已核对过的仪表设备名（Wi‑Fi 直连名或蓝牙名）；协议层有的要拿它核对仪表身份。 */
    val peerName: String? = null,
    /** 连接层读到的仪表能力标记，由对应协议解释（如乐骑：仪表是否提供 `aaa9` / `aaaa` 蓝牙特征）；多数连接方式为空。 */
    val features: Set<String> = emptySet(),
    /** 主动唤醒仪表时用的参数，只有连接方式比协议默认更清楚时才给；null 表示照协议默认。 */
    val wake: Wake? = null,
) {
    /** [port] 是仪表自己公布的唤醒端口，null 表示用协议默认端口。 */
    data class Wake(val port: Int? = null, val attempts: Int, val retryDelayMs: Long)
}
