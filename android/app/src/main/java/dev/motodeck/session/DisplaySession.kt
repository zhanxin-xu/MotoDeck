// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.session

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.MotionEvent
import dev.motodeck.client.DaemonClient
import dev.motodeck.cluster.vehicle.DisplaySpec
import dev.motodeck.dock.LandscapeMode
import dev.motodeck.dock.QuickApps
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
class DisplaySession(width: Int, height: Int, dpi: Int) {
    @Volatile var width = width
        private set
    @Volatile var height = height
        private set
    @Volatile var dpi = dpi
        private set
    data class Stats(val frames: Long, val fps: Float)

    private val thread = HandlerThread("vd-frames").apply { start() }
    // 强引用：ImageReader 被 GC 会导致 BufferQueue abandoned、停帧（验证中踩过）
    @Volatile private var reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
    private val injectExecutor = Executors.newSingleThreadExecutor()
    private val frames = AtomicLong()
    private var lastPreviewAt = 0L
    private var fpsWindowStart = SystemClock.elapsedRealtime()
    private var fpsWindowFrames = 0L

    var displayId = -1
        private set

    @Volatile private var lastPackage: String? = null
    @Volatile private var lastLandscape = false
    private val breakoutGen = AtomicLong()
    private var pulsing = false

    private val _spec = MutableStateFlow(DisplaySpec(width, height, dpi))
    /** 虚拟屏当前尺寸与 dpi；[resize] 时更新，供预览区与快捷应用栏实时同步比例。 */
    val specState: StateFlow<DisplaySpec> = _spec.asStateFlow()
    val spec: DisplaySpec get() = _spec.value

    /** 预览帧：[bitmap] 可能带行尾填充，只画左上角 [width]×[height]。 */
    class Frame(val bitmap: Bitmap, val width: Int, val height: Int, val seq: Long)
    private val _preview = MutableStateFlow<Frame?>(null)
    val preview: StateFlow<Frame?> = _preview.asStateFlow()
    /** 三块位图轮流用：界面在画一块时，下一帧写另一块，不每帧分配新位图（原来每帧两次整屏分配，预览卡）。 */
    private val previewBuffers = arrayOfNulls<Bitmap>(3)
    private var previewIndex = 0
    private val _stats = MutableStateFlow(Stats(0, 0f))
    val stats: StateFlow<Stats> = _stats.asStateFlow()

    /** 预览限速，避免每帧都拷贝位图。 */
    @Volatile var previewEnabled = true

    /**
     * 打开后每帧都拷进 [withLatestFrame] 可读的位图，供仪表编码器使用。默认开着：
     * 画面静止时虚拟屏不再出帧，先在手机上设好导航、过一会儿才连仪表时，要靠这里留着的最后一帧。
     */
    @Volatile var captureFrames = true
    private val frameLock = Any()
    private var frameBitmap: Bitmap? = null
    private var frameVersion = 0L

    /** 在锁内读最新一帧（位图尺寸 = 虚拟屏尺寸）及其版本号；还没有帧时返回 null。 */
    fun <T> withLatestFrame(block: (Bitmap, Long) -> T): T? = synchronized(frameLock) {
        frameBitmap?.let { block(it, frameVersion) }
    }

    /** 建屏（只建一次，之后用 [resize] 调尺寸、用 [launch] 切应用）。 */
    fun create() {
        reader.setOnImageAvailableListener({ r -> onFrame(r) }, Handler(thread.looper))
        displayId = DaemonClient.require().createDisplay("main", width, height, dpi, reader.surface)
        AppLog.i("虚拟屏 $displayId 已建（${width}x$height/$dpi）")
    }

    /**
     * 在这块屏上打开（或切到）一个应用。[landscape] 为真时先打开横屏铺满的兼容开关：
     * 已开着就跳过；第一次打开会让系统结束该应用一次，之后长期保持，结束投屏时不恢复（白皮书 6.2）。
     */
    fun launch(component: String, landscape: Boolean) {
        val d = DaemonClient.require()
        val pkg = component.substringBefore('/')
        if (landscape) d.setLandscapeCompat(pkg, true)
        restoreIfPulsing()
        AppLog.i("启动 $component：" + d.startActivity(displayId, component))
        lastPackage = pkg
        lastLandscape = landscape
        if (shouldBreakout()) {
            scheduleBreakoutCheck()
        } else {
            breakoutGen.incrementAndGet()
        }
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
            // 用这一帧自己的尺寸：调整尺寸（resize）前后可能还有旧尺寸的帧
            val w = it.width
            val h = it.height
            val plane = it.planes[0]
            val rowPixels = plane.rowStride / plane.pixelStride
            if (captureFrames) captureFrame(plane.buffer, rowPixels, w, h)
            // 预览最多 30fps
            if (!previewEnabled || now - lastPreviewAt < 30) return
            lastPreviewAt = now
            previewIndex = (previewIndex + 1) % previewBuffers.size
            val bmp = previewBuffers[previewIndex]?.takeIf { it.width == rowPixels && it.height == h }
                ?: Bitmap.createBitmap(rowPixels, h, Bitmap.Config.ARGB_8888).also { previewBuffers[previewIndex] = it }
            plane.buffer.rewind()
            bmp.copyPixelsFromBuffer(plane.buffer)
            _preview.value = Frame(bmp, w, h, n)
        }
    }

    private fun captureFrame(buffer: java.nio.ByteBuffer, rowPixels: Int, width: Int, height: Int) {
        buffer.rewind()
        synchronized(frameLock) {
            val current = frameBitmap?.takeIf { it.width == width && it.height == height }
            val target = current ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { frameBitmap = it }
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

    /**
     * 调整虚拟屏尺寸而不重建：换一个新尺寸的 ImageReader 交给守护进程，再改屏的尺寸和 dpi。
     * 屏上的应用不会被关掉，只会收到一次配置变化（例如仪表协商出的尺寸与车辆配置不同时）。
     */
    @Synchronized
    fun resize(newWidth: Int, newHeight: Int, newDpi: Int) {
        if (displayId < 0) return
        if (newWidth == width && newHeight == height && newDpi == dpi) {
            if (pulsing) {
                breakoutGen.incrementAndGet()
                runCatching { DaemonClient.get()?.resizeDisplay(displayId, width, height, dpi) }
                pulsing = false
            }
            return
        }
        breakoutGen.incrementAndGet()
        pulsing = false
        val d = DaemonClient.require()
        val next = ImageReader.newInstance(newWidth, newHeight, PixelFormat.RGBA_8888, 3)
        next.setOnImageAvailableListener({ r -> onFrame(r) }, Handler(thread.looper))
        d.setDisplaySurface(displayId, next.surface)
        d.resizeDisplay(displayId, newWidth, newHeight, newDpi)
        val old = reader
        reader = next
        width = newWidth; height = newHeight; dpi = newDpi
        _spec.value = DisplaySpec(newWidth, newHeight, newDpi)
        // 旧的 ImageReader 必须在出帧线程上关：onFrame 可能正在从它的缓冲区拷像素，
        // 在别的线程 close 会把这块内存释放掉，拷贝读到已释放内存直接崩溃（SIGSEGV，整个 App 退出、虚拟屏跟着没了）
        Handler(thread.looper).post {
            old.setOnImageAvailableListener(null, null)
            old.close()
        }
        AppLog.i("虚拟屏 $displayId 调整为 ${newWidth}x$newHeight/$newDpi")
        if (shouldBreakout()) scheduleBreakoutCheck()
    }

    /** 仅对白名单应用（自动模式）或用户显式设为「总是」的应用启用破局脉冲，避免纯竖屏应用无意义闪烁。 */
    private fun shouldBreakout(): Boolean {
        val pkg = lastPackage ?: return false
        val mode = QuickApps.modeOf(pkg)
        if (mode == LandscapeMode.OFF) return false
        if (Build.VERSION.SDK_INT >= 36 && !lastLandscape && mode != LandscapeMode.ALWAYS) return false
        return QuickApps.wantsBreakoutPulse(pkg, spec, mode)
    }

    @Synchronized
    private fun restoreIfPulsing() {
        if (!pulsing || displayId < 0) return
        breakoutGen.incrementAndGet()
        runCatching { DaemonClient.get()?.resizeDisplay(displayId, width, height, dpi) }
        pulsing = false
    }

    /**
     * 破除横屏虚拟屏上的竖条 letterbox 死锁（白皮书 6.2）：
     * 高德从手机主屏切到虚拟屏，或虚拟屏改尺寸后，可能带着竖屏请求被系统按 1.22 裁成竖条，
     * 裁后最短边降到 ~590dp（< 686dp），导致高德认为自己在手机上、永不切回横屏。
     * 检测到 letterbox 时，仅改 dpi 不换 Surface（编码器不重启），瞬时压低 dpi 让最短边 ≥ 880dp，
     * 触发高德解锁横屏后再恢复原 dpi。正常已铺满的应用不会触发脉冲，零闪烁。
     */
    private fun scheduleBreakoutCheck() {
        val gen = breakoutGen.incrementAndGet()
        val id = displayId
        if (id < 0) return
        Thread({ runBreakoutCheck(id, gen) }, "vd-breakout-$gen").apply { isDaemon = true; start() }
    }

    private fun runBreakoutCheck(id: Int, gen: Long) {
        val checkDelays = longArrayOf(600L, 900L)
        var detected = false
        for (delay in checkDelays) {
            SystemClock.sleep(delay)
            if (displayId != id || breakoutGen.get() != gen) return
            val d = DaemonClient.get() ?: return
            if (runCatching { d.isDisplayLetterboxed(id) }.getOrDefault(false)) {
                detected = true
                break
            }
        }
        if (!detected) return

        val holdDelays = longArrayOf(650L, 900L)
        for ((idx, holdMs) in holdDelays.withIndex()) {
            if (displayId != id || breakoutGen.get() != gen) return
            val started = synchronized(this) {
                if (displayId != id || breakoutGen.get() != gen || !shouldBreakout()) return
                val pulseDpi = DisplaySpec.breakoutDpi(width, height, dpi) ?: return
                val d = DaemonClient.get() ?: return
                runCatching {
                    d.resizeDisplay(id, width, height, pulseDpi)
                    pulsing = true
                    AppLog.i("虚拟屏 $id 检测到竖屏 letterbox，瞬时破局脉冲 ${dpi}→${pulseDpi}dpi（${width}x$height）")
                }.onFailure { AppLog.e("破局脉冲调整 dpi 失败", it) }.isSuccess
            }
            if (!started) return

            SystemClock.sleep(holdMs)

            synchronized(this) {
                if (displayId == id && pulsing) {
                    runCatching { DaemonClient.get()?.resizeDisplay(id, width, height, dpi) }
                        .onFailure { AppLog.e("破局脉冲恢复 dpi 失败", it) }
                    pulsing = false
                    if (breakoutGen.get() == gen) {
                        AppLog.i("虚拟屏 $id 破局脉冲恢复为 ${width}x$height/$dpi")
                    }
                }
            }
            if (displayId != id || breakoutGen.get() != gen) return
            SystemClock.sleep(400L)
            if (displayId != id || breakoutGen.get() != gen) return
            val still = runCatching { DaemonClient.get()?.isDisplayLetterboxed(id) == true }.getOrDefault(false)
            AppLog.i("虚拟屏 $id 破局脉冲#${idx + 1} 结果：letterbox=$still")
            if (!still) return
        }
    }

    /** 预览区坐标 → 虚拟屏坐标后注入。在单线程里按顺序发，不阻塞界面。 */
    fun injectFromPreview(ev: MotionEvent, viewWidth: Int, viewHeight: Int, offsetX: Float = 0f, offsetY: Float = 0f) {
        if (displayId < 0 || viewWidth <= 0 || viewHeight <= 0) return
        val copy = MotionEvent.obtain(ev)
        copy.transform(Matrix().apply {
            postTranslate(-offsetX, -offsetY)
            postScale(width.toFloat() / viewWidth, height.toFloat() / viewHeight)
        })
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

    /** 虚拟屏上的「返回」。 */
    fun back() {
        val id = displayId
        if (id < 0) return
        injectExecutor.execute {
            val t = SystemClock.uptimeMillis()
            runCatching {
                val d = DaemonClient.require()
                d.injectKey(id, android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_BACK, 0))
                d.injectKey(id, android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_BACK, 0))
            }.onFailure { AppLog.e("返回键注入失败", it) }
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

    @Synchronized
    fun stop() {
        breakoutGen.incrementAndGet()
        pulsing = false
        val d = DaemonClient.get()
        if (displayId >= 0) runCatching { d?.releaseDisplay(displayId) }.onFailure { AppLog.e("释放屏失败", it) }
        AppLog.i("虚拟屏 $displayId 已结束，共 ${frames.get()} 帧")
        displayId = -1
        injectExecutor.shutdown()
        // 同 resize：在出帧线程上关，排在正在处理的那一帧之后
        val r = reader
        Handler(thread.looper).post { r.setOnImageAvailableListener(null, null); r.close() }
        thread.quitSafely()
    }
}
