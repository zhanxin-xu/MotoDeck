// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.video

import android.graphics.Bitmap
import dev.motodeck.cluster.vehicle.VideoSpec

/**
 * 把虚拟屏的一帧画面编成仪表要的格式（[VideoSpec.codec]）。编排层只认这个接口，不关心是 H.264 还是 JPEG。
 * 必须在同一个线程上创建、提交、取帧和关闭。
 */
interface FrameEncoder : AutoCloseable {
    /** 送入一帧；[changed] 为否表示画面和上次一样（编码器可复用上次的结果，但仍要按帧率出帧）。 */
    fun submit(bitmap: Bitmap, ptsUs: Long, changed: Boolean)

    /** 请求下一帧为关键帧；没有帧间依赖的格式忽略。 */
    fun requestKeyFrame()

    /** 取出所有已编好的帧，按顺序交给 [onFrame]。 */
    fun drain(onFrame: (ByteArray) -> Unit)

    override fun close()

    companion object {
        fun create(width: Int, height: Int, spec: VideoSpec, log: (String) -> Unit): FrameEncoder = when (spec.codec) {
            VideoSpec.Codec.H264 -> H264Encoder(width, height, spec, log)
            VideoSpec.Codec.JPEG -> JpegEncoder(width, height, spec.jpegQuality, log, spec.jpegMaxBytes)
        }
    }
}
