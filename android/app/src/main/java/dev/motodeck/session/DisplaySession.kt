// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.session

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.MotionEvent
import dev.motodeck.client.DaemonClient
import dev.motodeck.launch.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * 一块虚拟屏：App 建 ImageReader，把它的 Surface 交给守护进程建屏（白皮书第 5 节），
 * 帧直接进本进程。用于手机端预览，以及（[captureFrames] 打开时）供仪表编码器取最新一帧。
 */
class DisplaySession(val width: Int, val height: Int, val dpi: Int) {
    data class Stats(val frames: Long, val fps: Float)

    private val thread = HandlerThread("vd-frames").apply { start() }
    // 强引用：ImageReader 被 GC 会导致 BufferQueue abandoned、停帧（验证中踩过）
    private val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
    private val injectExecutor = Executors.newSingleThreadExecutor()
    private val frames = AtomicLong()
    private var lastPreviewAt = 0L
    private var fpsWindowStart = SystemClock.elapsedRealtime()
    private var fpsWindowFrames = 0L

    var displayId = -1
        private set
    var landscapePackage: String? = null
        private set

    private val _preview = MutableStateFlow<Bitmap?>(null)
    val preview: StateFlow<Bitmap?> = _preview.asStateFlow()
    private val _stats = MutableStateFlow(Stats(0, 0f))
    val stats: StateFlow<Stats> = _stats.asStateFlow()

    /** 预览限速，避免每帧都拷贝位图。 */
    @Volatile var previewEnabled = true

    /** 打开后每帧都拷进 [withLatestFrame] 可读的位图，供仪表编码器使用。 */
    @Volatile var captureFrames = false
    private val frameLock = Any()
    private var frameBitmap: Bitmap? = null
    private var frameVersion = 0L

    /** 在锁内读最新一帧（位图尺寸 = 虚拟屏尺寸）及其版本号；还没有帧时返回 null。 */
    fun <T> withLatestFrame(block: (Bitmap, Long) -> T): T? = synchronized(frameLock) {
        frameBitmap?.let { block(it, frameVersion) }
    }

    fun start(component: String, landscape: Boolean) {
        reader.setOnImageAvailableListener({ r -> onFrame(r) }, Handler(thread.looper))
        val d = DaemonClient.require()
        val pkg = component.substringBefore('/')
        if (landscape) {
            d.setLandscapeCompat(pkg, true)
            landscapePackage = pkg
        }
        displayId = d.createDisplay("main", width, height, dpi, reader.surface)
        AppLog.i("虚拟屏 $displayId 已建（${width}x$height/$dpi）")
        AppLog.i("启动 $component：" + d.startActivity(displayId, component))
    }

    private fun onFrame(r: ImageReader) {
        val img = r.acquireLatestImage() ?: return
        img.use {
            val n = frames.incrementAndGet()
            val now = SystemClock.elapsedRealtime()
            fpsWindowFrames++
            if (now - fpsWindowStart >= 1000) {
                _stats.value = Stats(n, fpsWindowFrames * 1000f / (now - fpsWindowStart))
                fpsWindowStart = now; fpsWindowFrames = 0
            }
            val plane = it.planes[0]
            val rowPixels = plane.rowStride / plane.pixelStride
            if (captureFrames) captureFrame(plane.buffer, rowPixels)
            if (!previewEnabled || now - lastPreviewAt < 66) return
            lastPreviewAt = now
            val bmp = Bitmap.createBitmap(rowPixels, height, Bitmap.Config.ARGB_8888)
            plane.buffer.rewind()
            bmp.copyPixelsFromBuffer(plane.buffer)
            _preview.value = if (rowPixels == width) bmp else Bitmap.createBitmap(bmp, 0, 0, width, height)
        }
    }

    private fun captureFrame(buffer: java.nio.ByteBuffer, rowPixels: Int) {
        buffer.rewind()
        synchronized(frameLock) {
            val target = frameBitmap ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { frameBitmap = it }
            if (rowPixels == width) {
                target.copyPixelsFromBuffer(buffer)
            } else {
                // 行尾有对齐填充：先整块拷进宽位图再裁到虚拟屏宽度
                val wide = Bitmap.createBitmap(rowPixels, height, Bitmap.Config.ARGB_8888)
                wide.copyPixelsFromBuffer(buffer)
                android.graphics.Canvas(target).drawBitmap(wide, 0f, 0f, null)
                wide.recycle()
            }
            frameVersion++
        }
    }

    /** 预览区坐标 → 虚拟屏坐标后注入。在单线程里按顺序发，不阻塞界面。 */
    fun injectFromPreview(ev: MotionEvent, viewWidth: Int, viewHeight: Int) {
        if (displayId < 0 || viewWidth <= 0 || viewHeight <= 0) return
        val copy = MotionEvent.obtain(ev)
        copy.transform(Matrix().apply { setScale(width.toFloat() / viewWidth, height.toFloat() / viewHeight) })
        val id = displayId
        injectExecutor.execute {
            try {
                DaemonClient.get()?.injectMotion(id, copy)
            } catch (t: Throwable) {
                AppLog.e("注入失败", t)
            } finally {
                copy.recycle()
            }
        }
    }

    fun tap(x: Float, y: Float) {
        val id = displayId
        injectExecutor.execute {
            val t = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
            val up = MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_UP, x, y, 0)
            val d = DaemonClient.get()
            AppLog.i("注入点击 ($x,$y) 到屏 $id：down=${d?.injectMotion(id, down)}")
            SystemClock.sleep(50)
            AppLog.i("up=${d?.injectMotion(id, up)}")
            down.recycle(); up.recycle()
        }
    }

    fun stop() {
        val d = DaemonClient.get()
        if (displayId >= 0) runCatching { d?.releaseDisplay(displayId) }.onFailure { AppLog.e("释放屏失败", it) }
        landscapePackage?.let { pkg -> runCatching { d?.setLandscapeCompat(pkg, false) } }
        AppLog.i("虚拟屏 $displayId 已结束，共 ${frames.get()} 帧")
        displayId = -1
        injectExecutor.shutdown()
        reader.close()
        thread.quitSafely()
    }
}
