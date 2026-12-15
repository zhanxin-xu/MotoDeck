// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：MirrorSession.run() 的编码器配置与输出处理、
// StreamProfile.avcLevel()（上游 4e2ebf2 + #271~#280）。
package dev.motodeck.cluster.video

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import dev.motodeck.cluster.protocol.thinkerride.ThinkerRideFrames
import dev.motodeck.cluster.vehicle.VideoSpec

/**
 * Bitmap → GL → MediaCodec 的 H.264 编码器（白皮书第 5 节的第一版路径）。
 * 必须在同一个线程上创建、提交和关闭（GL 上下文绑定线程）。
 */
class H264Encoder(val width: Int, val height: Int, private val spec: VideoSpec, log: (String) -> Unit) : FrameEncoder {
    private val codec: MediaCodec
    private val gpu: GpuEncoderSurface
    private val info = MediaCodec.BufferInfo()
    private var csd = ByteArray(0)
    private val systemDefault = spec.h264Profile == VideoSpec.H264Profile.SYSTEM_DEFAULT

    init {
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val adaptive = spec.h264Profile == VideoSpec.H264Profile.ADAPTIVE
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, spec.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, spec.iFrameIntervalSec)
            if (systemDefault) {
                if (spec.constantBitrate) setInteger(MediaFormat.KEY_BITRATE_MODE, EncoderCapabilities.BITRATE_MODE_CBR)
            } else if (adaptive) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, EncoderCapabilities.BITRATE_MODE_VBR)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, spec.fps.toFloat())
                // 仅在编码器明确列出 High 4.1 时指定，否则让系统选择。
                val high41 = codecs.codecInfos.any { info ->
                    info.isEncoder && MediaFormat.MIMETYPE_VIDEO_AVC in info.supportedTypes &&
                        runCatching {
                            info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).profileLevels.any {
                                it.profile == CodecProfileLevel.AVCProfileHigh && it.level == CodecProfileLevel.AVCLevel41
                            }
                        }.getOrDefault(false)
                }
                if (high41) {
                    setInteger(MediaFormat.KEY_PROFILE, CodecProfileLevel.AVCProfileHigh)
                    setInteger(MediaFormat.KEY_LEVEL, CodecProfileLevel.AVCLevel41)
                }
            } else {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_LATENCY, 1)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(
                    MediaFormat.KEY_PROFILE,
                    if (spec.h264Profile == VideoSpec.H264Profile.MAIN) CodecProfileLevel.AVCProfileMain else CodecProfileLevel.AVCProfileBaseline,
                )
                setInteger(
                    MediaFormat.KEY_LEVEL,
                    when (avcLevel(width, height, spec.fps)) {
                        30 -> CodecProfileLevel.AVCLevel3
                        31 -> CodecProfileLevel.AVCLevel31
                        else -> CodecProfileLevel.AVCLevel4
                    },
                )
            }
        }
        var name = if (systemDefault) "" else codecs.findEncoderForFormat(format)
        if (name == null && adaptive && format.containsKey(MediaFormat.KEY_PROFILE)) {
            format.removeKey(MediaFormat.KEY_PROFILE)
            format.removeKey(MediaFormat.KEY_LEVEL)
            name = codecs.findEncoderForFormat(format)
        }
        if (name == null) throw IllegalStateException("手机没有支持 ${width}×$height 的 H.264 Surface 编码器")
        if (adaptive) log("思骑编码配置：" + if (format.containsKey(MediaFormat.KEY_PROFILE)) "High 4.1" else "系统默认")
        codec = if (systemDefault) MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC) else MediaCodec.createByCodecName(name)
        var surface: GpuEncoderSurface? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = GpuEncoderSurface(codec.createInputSurface(), width, height)
            codec.start()
        } catch (e: Exception) {
            runCatching { surface?.close() }
            codec.release()
            throw e
        }
        gpu = surface
        log("编码器 ${codec.name}：${width}×$height ${spec.h264Profile} / ${spec.fps}fps / ${spec.bitrate / 1000}kbps，硬件=${codec.codecInfo.isHardwareAccelerated}")
    }

    /** 把一帧画面送进编码器；[changed] 为否时复用上次上传的纹理（画面不变也要按帧率出帧）。 */
    override fun submit(bitmap: Bitmap, ptsUs: Long, changed: Boolean) { gpu.submit(bitmap, ptsUs, changed) }

    override fun requestKeyFrame() {
        codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
    }

    /** 取出所有已编码好的帧；关键帧前面补上 SPS/PPS。 */
    /** 上一个 IDR 是空白帧时为 true，期间的帧都不推。只在 drain 线程上读写。 */
    private var blankIdr = false
    /** ADAPTIVE 下配置包是否已经交给协议。 */
    private var csdDelivered = false

    override fun drain(onFrame: (ByteArray) -> Unit) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val actual = codec.outputFormat
                if (systemDefault) {
                    // 输出格式确定时 SPS、PPS 各交一次
                    for (k in arrayOf("csd-0", "csd-1")) actual.getByteBuffer(k)?.let { onFrame(Avc.bytes(it)) }
                    continue
                }
                csd = ByteArray(0)
                for (k in arrayOf("csd-0", "csd-1")) if (actual.containsKey(k)) csd = Avc.join(csd, Avc.annexB(Avc.bytes(actual.getByteBuffer(k)!!)))
                continue
            }
            if (index < 0) continue
            val buffer = codec.getOutputBuffer(index)
            var data = ByteArray(info.size)
            if (buffer != null && info.size > 0) {
                buffer.position(info.offset)
                buffer.get(data, 0, info.size)
            }
            codec.releaseOutputBuffer(index, false)
            if (systemDefault) {
                // 只有标记恰好是「配置」的输出不交（配置已在输出格式里交过）；其余原样交出（空的也交），关键帧前不补 SPS/PPS
                if (info.flags != MediaCodec.BUFFER_FLAG_CODEC_CONFIG) onFrame(data)
                continue
            }
            if (info.size == 0) continue
            data = Avc.annexB(data)
            val adaptive = spec.h264Profile == VideoSpec.H264Profile.ADAPTIVE
            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                csd = data
                // 思骑把配置包单独交出，由协议决定何时写（每条视频连接一次）
                if (adaptive) { onFrame(data); csdDelivered = true }
                continue
            }
            val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
            // 和思骑 3.7.1 一样：遇到空白 IDR 后一直丢帧，到下一个正常的 IDR 再恢复推送
            if (adaptive) {
                if (key && Avc.hasNal(data, 5)) blankIdr = ThinkerRideFrames.blankIdr(data)
                if (blankIdr) continue
                // 编码器只在输出格式里给 csd、没交配置包时，补交一次
                if (!csdDelivered && csd.isNotEmpty()) { onFrame(csd); csdDelivered = true }
            } else if (key && (!Avc.hasNal(data, 7) || !Avc.hasNal(data, 8))) data = Avc.join(csd, data)
            onFrame(data)
        }
    }

    override fun close() {
        runCatching { codec.stop() }
        codec.release()
        gpu.close()
    }

    companion object {
        /** 按宏块数估算 H.264 level（3.0 / 3.1 / 4.0）。 */
        fun avcLevel(width: Int, height: Int, fps: Int): Int {
            val w = (width + 15) / 16
            val h = (height + 15) / 16
            val mb = w * h
            if (mb <= 1620 && mb * fps <= 40500 && w * w <= 1620 * 8 && h * h <= 1620 * 8) return 30
            if (mb <= 3600 && mb * fps <= 108000 && w * w <= 3600 * 8 && h * h <= 3600 * 8) return 31
            return 40
        }
    }
}
