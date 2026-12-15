// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.debug

import android.content.Context
import dev.motodeck.cluster.vehicle.VideoSpec
import dev.motodeck.cluster.vehicle.Vehicles
import dev.motodeck.cluster.video.Avc
import dev.motodeck.cluster.video.FrameEncoder
import dev.motodeck.launch.AppLog
import dev.motodeck.session.ProjectionService
import dev.motodeck.ui.resolveComponent
import java.io.File

/**
 * 仅 debug：不接仪表，按车型配置（默认 450RR，`--es vehicle <id>` 指定）建虚拟屏、跑 App，把最新一帧按帧率送进编码器若干秒，
 * H.264 车型检查输出里有 SPS/PPS/IDR，并把码流写到 files/encoder-selftest.h264 供电脑上 ffprobe；
 * JPEG 车型检查每帧都是完整 JPEG（FFD8…FFD9），最后一帧存到 files/encoder-selftest.jpg 供目视检查。
 * [existing] 为真时不建屏、不开应用、结束后也不关屏：模拟"先在手机上设好导航、画面静止后才连仪表"。
 */
object EncoderSelfTest {
    fun run(ctx: Context, app: String, seconds: Int, existing: Boolean = false, vehicleId: String? = null) {
        val vehicle = Vehicles.byId(vehicleId) ?: Vehicles.KOVE_450RR_MAN_ISLAND_1
        val vd = vehicle.virtualDisplay
        if (!existing) {
            ProjectionService.ensureDisplay(ctx, vd)
            ProjectionService.openApp(ctx, resolveComponent(ctx, app) ?: return, true)
        }
        val display = ProjectionService.current.value ?: return AppLog.i("[enc] 没有虚拟屏")
        AppLog.i("[enc] 虚拟屏 ${display.width}x${display.height}，已有帧：${display.withLatestFrame { _, v -> v } ?: "无"}")
        val jpeg = vehicle.video.codec == VideoSpec.Codec.JPEG
        val out = File(ctx.filesDir, if (jpeg) "encoder-selftest.jpg" else "encoder-selftest.h264")
        var badJpeg = 0
        var lastJpeg: ByteArray? = null
        var frames = 0
        var keyFrames = 0
        var submitted = 0
        var sawSps = false
        var sawPps = false
        var sawIdr = false
        try {
            FrameEncoder.create(vehicle.video.width, vehicle.video.height, vehicle.video) { AppLog.i("[enc] $it") }.use { encoder ->
                out.outputStream().buffered().use { file ->
                    val interval = 1_000_000_000L / vehicle.video.fps
                    val began = System.nanoTime()
                    var next = began
                    var version = -1L
                    var nextKey = 0L
                    while (System.nanoTime() - began < seconds * 1_000_000_000L) {
                        val now = System.nanoTime()
                        if (now >= nextKey) { encoder.requestKeyFrame(); nextKey = if (vehicle.video.keyFrameRequestMs > 0) now + vehicle.video.keyFrameRequestMs * 1_000_000 else Long.MAX_VALUE }
                        display.withLatestFrame { bitmap, v ->
                            encoder.submit(bitmap, (now - began) / 1000, v != version)
                            version = v
                            submitted++
                        }
                        encoder.drain { data ->
                            frames++
                            if (jpeg) {
                                val whole = data.size >= 4 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() &&
                                    data[data.size - 2] == 0xFF.toByte() && data[data.size - 1] == 0xD9.toByte()
                                if (!whole) badJpeg++
                                if (frames == 1) AppLog.i("[enc] 第 1 帧 JPEG ${data.size} 字节，完整=$whole")
                                lastJpeg = data
                                return@drain
                            }
                            if (Avc.hasNal(data, 5)) keyFrames++
                            sawSps = sawSps || Avc.hasNal(data, 7)
                            sawPps = sawPps || Avc.hasNal(data, 8)
                            sawIdr = sawIdr || Avc.hasNal(data, 5)
                            if (frames == 1) AppLog.i("[enc] 第 1 帧 ${data.size} 字节，SPS=${Avc.hasNal(data, 7)} PPS=${Avc.hasNal(data, 8)} IDR=${Avc.hasNal(data, 5)}")
                            file.write(data)
                        }
                        next += interval
                        val wait = next - System.nanoTime()
                        if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                    }
                }
            }
            lastJpeg?.let { out.writeBytes(it) }
            if (jpeg) AppLog.i("[enc] 结束：提交 $submitted 次，输出 $frames 帧 JPEG，不完整 $badJpeg 帧，最后一帧 ${out.length()} 字节 → ${out.path}")
            else AppLog.i("[enc] 结束：提交 $submitted 次，输出 $frames 帧（关键帧 $keyFrames），SPS=$sawSps PPS=$sawPps IDR=$sawIdr，${out.length()} 字节 → ${out.path}")
        } finally {
            if (!existing) ProjectionService.closeDisplay(ctx)
        }
    }
}
