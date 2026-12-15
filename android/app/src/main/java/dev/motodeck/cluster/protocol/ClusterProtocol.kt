// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol

/** 一个协议族的一次投屏会话。实现只认自己的参数，不出现车型名（白皮书 13.5）。 */
interface ClusterProtocol : AutoCloseable {
    /** [fps] 非空表示仪表在握手里指定了帧率，编码按它来；null 用车辆配置的帧率。 */
    data class VideoSize(val width: Int, val height: Int, val fps: Int? = null)

    /** 不该从头重连的错误（乐骑：原版提示后停下、或原版会崩溃 / 卡住的情况），见 [RetrySpec.relink]。 */
    class Fatal(message: String, cause: Throwable? = null) : java.io.IOException(message, cause)

    /** 握手直到仪表准备好拉帧，返回仪表协商出的编码尺寸。失败抛 IOException。 */
    fun start(): VideoSize

    /**
     * 发一帧，格式是车辆配置的 [dev.motodeck.cluster.vehicle.VideoSpec.codec]（Annex-B H.264 或整张 JPEG）。
     * 拉帧式仪表会阻塞到仪表来要这一帧。
     */
    fun sendFrame(frame: ByteArray)

    /** 仪表刚重新接入、需要马上从关键帧开始时返回 true（读一次就清掉）。 */
    fun keyFrameWanted(): Boolean = false

    /**
     * 仪表要求按新参数重新开始编码时返回新的尺寸和帧率，编排层关掉旧编码器、建新的（读一次就清掉）。
     * 乐骑：仪表每回一次 `OK`，乐骑机车都会重建编码器。其他协议不用。
     */
    fun restartWanted(): VideoSize? = null

    /** 唤醒正阻塞在 [sendFrame] 里的读，用于停止。 */
    fun cancel()

    /**
     * [close] 之后等连接外的资源（如 ThinkerRide 的蓝牙）真正释放完，最多几秒。
     * 只在会话的后台线程、重新握手之前调用；主线程上的停止流程不等。
     */
    fun awaitReleased() {}
}
