// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.debug

import android.content.Context
import dev.motodeck.cluster.vehicle.Vehicles
import dev.motodeck.cluster.video.Avc
import dev.motodeck.cluster.video.H264Encoder
import dev.motodeck.launch.AppLog
import dev.motodeck.session.ProjectionService
import dev.motodeck.ui.resolveComponent
import java.io.File

/**
 * 仅 debug：不接仪表，按 450RR 配置建虚拟屏、跑 App，把最新一帧按帧率送进编码器若干秒，
 * 检查输出里有 SPS/PPS/IDR，并把码流写到 files/encoder-selftest.h264 供电脑上 ffprobe。
 */
object EncoderSelfTest {
    fun run(ctx: Context, app: String, seconds: Int) {
        val vehicle = Vehicles.KOVE_450RR_MAN_ISLAND_1
        val vd = vehicle.virtualDisplay
        ProjectionService.start(ctx, resolveComponent(ctx, app) ?: return, true, vd.width, vd.height, vd.dpi, captureFrames = true)
        val display = ProjectionService.current.value ?: return AppLog.i("[enc] 虚拟屏没建起来")
        val out = File(ctx.filesDir, "encoder-selftest.h264")
        var frames = 0
        var keyFrames = 0
        var submitted = 0
        var sawSps = false
        var sawPps = false
        var sawIdr = false
        try {
            H264Encoder(vehicle.video.width, vehicle.video.height, vehicle.video) { AppLog.i("[enc] $it") }.use { encoder ->
                out.outputStream().buffered().use { file ->
                    val interval = 1_000_000_000L / vehicle.video.fps
                    val began = System.nanoTime()
                    var next = began
                    var version = -1L
                    var nextKey = 0L
                    while (System.nanoTime() - began < seconds * 1_000_000_000L) {
                        val now = System.nanoTime()
                        if (now >= nextKey) { encoder.requestKeyFrame(); nextKey = now + vehicle.video.keyFrameRequestMs * 1_000_000 }
                        display.withLatestFrame { bitmap, v ->
                            encoder.submit(bitmap, (now - began) / 1000, v != version)
                            version = v
                            submitted++
                        }
                        encoder.drain { data ->
                            frames++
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
            AppLog.i("[enc] 结束：提交 $submitted 次，输出 $frames 帧（关键帧 $keyFrames），SPS=$sawSps PPS=$sawPps IDR=$sawIdr，${out.length()} 字节 → ${out.path}")
        } finally {
            ProjectionService.stop(ctx)
        }
    }
}
