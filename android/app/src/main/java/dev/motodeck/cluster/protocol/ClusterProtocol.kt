// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol

/** 一个协议族的一次投屏会话。实现只认自己的参数，不出现车型名（白皮书 13.5）。 */
interface ClusterProtocol : AutoCloseable {
    data class VideoSize(val width: Int, val height: Int)

    /** 握手直到仪表准备好拉帧，返回仪表协商出的编码尺寸。失败抛 IOException。 */
    fun start(): VideoSize

    /**
     * 发一帧，格式是车辆配置的 [dev.motodeck.cluster.vehicle.VideoSpec.codec]（Annex-B H.264 或整张 JPEG）。
     * 拉帧式仪表会阻塞到仪表来要这一帧。
     */
    fun sendFrame(frame: ByteArray)

    /** 唤醒正阻塞在 [sendFrame] 里的读，用于停止。 */
    fun cancel()
}
