// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：MirrorSession.runTailing() 的 JPEG 编码（上游 4e2ebf2 + #271~#280）。
package dev.motodeck.cluster.video

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * 每帧一张 JPEG（`Bitmap.compress`，与 CarWithin `MirrorSession.runTailing()` 相同）。
 * 画面没变时直接复用上一张，省掉重复压缩；仪表照样按帧率拿到一帧。
 *
 * 给了 [maxBytes] 时，超过上限依次降到质量 50 / 35 / 20 重压，还超过就丢掉这一帧
 * （CarWithin `MirrorSession.runShouqu()` 的做法）。
 */
class JpegEncoder(
    val width: Int, val height: Int, private val quality: Int, log: (String) -> Unit, private val maxBytes: Int? = null,
) : FrameEncoder {
    private val buffer = ByteArrayOutputStream(64 * 1024)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    /** 虚拟屏帧和目标尺寸不同时（正常不会发生）先缩放到这里。 */
    private var scaled: Bitmap? = null
    private var last: ByteArray? = null
    private var pending: ByteArray? = null

    private val qualities = if (maxBytes == null) listOf(quality) else (listOf(quality) + listOf(50, 35, 20).filter { it < quality })

    init {
        require(quality in 30..95) { "JPEG 质量须在 30~95" }
        log("编码器 JPEG：${width}×$height 质量 $quality")
    }

    override fun submit(bitmap: Bitmap, ptsUs: Long, changed: Boolean) {
        val previous = last
        if (!changed && previous != null) { pending = previous; return }
        val source = if (bitmap.width == width && bitmap.height == height) bitmap else {
            val target = scaled ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { scaled = it }
            Canvas(target).drawBitmap(bitmap, null, Rect(0, 0, width, height), paint)
            target
        }
        for (q in qualities) {
            buffer.reset()
            if (!source.compress(Bitmap.CompressFormat.JPEG, q, buffer)) throw IOException("JPEG 编码失败")
            if (maxBytes == null || buffer.size() <= maxBytes) {
                val jpeg = buffer.toByteArray()
                last = jpeg
                pending = jpeg
                return
            }
        }
        // 最低质量也超过上限：丢掉这一帧，下次画面没变也重新压
        last = null
        pending = null
    }

    override fun requestKeyFrame() {}

    override fun drain(onFrame: (ByteArray) -> Unit) {
        val frame = pending ?: return
        pending = null
        onFrame(frame)
    }

    override fun close() {
        scaled?.recycle()
        scaled = null
    }
}
