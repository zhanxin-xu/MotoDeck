// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.session

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.MotionEvent
import dev.motodeck.client.DaemonClient
import dev.motodeck.cluster.vehicle.DisplaySpec
import dev.motodeck.cluster.vehicle.ScreenInsets
import dev.motodeck.dock.LandscapeMode
import dev.motodeck.dock.QuickApps
import dev.motodeck.launch.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * 一块虚拟屏（白皮书第 5 节）：守护进程把虚拟屏画进 [GlScaler] 的输入 Surface（逻辑尺寸），
 * GPU 缩放到输出尺寸后进本进程的 ImageReader。用于手机端预览，以及（[captureFrames] 打开时）供仪表编码器取最新一帧。
 * [width]×[height]/[dpi] 是应用看到的屏幕，注入坐标也按它；帧和预览是 [DisplaySpec.outWidth]×[DisplaySpec.outHeight]。
 */
class DisplaySession(initial: DisplaySpec) {
    @Volatile var width = initial.width
        private set
    @Volatile var height = initial.height
        private set
    @Volatile var dpi = initial.dpi
        private set
    data class Stats(val frames: Long, val fps: Float)

    private val thread = HandlerThread("vd-frames").apply { start() }
    private val handler = Handler(thread.looper)
    private val scaler: GlScaler = onFrameThread { GlScaler(handler, initial.width, initial.height) }
    // 强引用：ImageReader 被 GC 会导致 BufferQueue abandoned、停帧（验证中踩过）
    @Volatile private var reader = newReader(initial.outWidth, initial.outHeight)
    private val injectExecutor = Executors.newSingleThreadExecutor()
    private val frames = AtomicLong()
    private var lastPreviewAt = 0L
    private var fpsWindowStart = SystemClock.elapsedRealtime()
    private var fpsWindowFrames = 0L

    var displayId = -1
        private set

    @Volatile private var lastPackage: String? = null
    private val breakoutGen = AtomicLong()
    private var pulsing = false
    /** 破局两次都没解开的应用（多半没有横屏布局）：本次会话不再对它脉冲，免得每次切过来都闪一下。 */
    private val breakoutGaveUp = HashSet<String>()
    /** 破局脉冲期间冻结在上一帧横屏画面并盖上提示（[freezeWithNotice]），不让仪表和预览看到画面翻转。 */
    @Volatile private var frozen = false
    /** 哪一轮破局冻结的画面：旧一轮的检查结束时不能解冻新一轮的。 */
    @Volatile private var frozenGen = -1L

    private val _spec = MutableStateFlow(initial)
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
    /** 下一帧预览不受限速（只在出帧线程上读写）：主动重画的那一帧之后可能不再有新帧，丢了预览就停在旧画面。 */
    private var forcePreview = false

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
        val out = spec
        reader.setOnImageAvailableListener({ r -> onFrame(r) }, handler)
        onFrameThread { scaler.insets = out.insets; scaler.setOutput(reader.surface, out.outWidth, out.outHeight) }
        displayId = DaemonClient.require().createDisplay("main", width, height, dpi, scaler.inputSurface)
        AppLog.i("虚拟屏 $displayId 已建（${width}x$height/$dpi，输出 ${out.outWidth}x${out.outHeight}）")
    }

    private fun newReader(w: Int, h: Int): ImageReader = ImageReader.newInstance(
        w, h, PixelFormat.RGBA_8888, 3, HardwareBuffer.USAGE_CPU_READ_OFTEN or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
    )

    /** 在出帧线程上同步执行（GL 上下文和 ImageReader 都属于这个线程）。 */
    private fun <T> onFrameThread(block: () -> T): T {
        if (Thread.currentThread() === thread) return block()
        val latch = CountDownLatch(1)
        var result: Result<T>? = null
        if (!handler.post { result = runCatching(block); latch.countDown() }) throw IllegalStateException("出帧线程已结束")
        latch.await()
        return result!!.getOrThrow()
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
            if (frozen) return
            val w = it.width
            val h = it.height
            val plane = it.planes[0]
            val rowPixels = plane.rowStride / plane.pixelStride
            if (captureFrames) captureFrame(plane.buffer, rowPixels, w, h)
            // 预览最多 30fps
            if (!previewEnabled || (now - lastPreviewAt < 30 && !forcePreview)) return
            forcePreview = false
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
     * 调整虚拟屏而不重建。逻辑尺寸变了就改屏的尺寸（dpi 正常情况下不变，见 [DisplaySpec.hostDpi]）；
     * 输出尺寸变了就换一个新尺寸的 ImageReader（例如仪表协商出的尺寸与车辆配置不同）。屏上的应用不会被关掉。
     */
    @Synchronized
    fun resize(target: DisplaySpec) {
        if (displayId < 0) return
        val old = spec
        if (target == old) {
            if (pulsing) restoreIfPulsing()
            return
        }
        breakoutGen.incrementAndGet()
        // 破局脉冲期间虚拟屏是竖的，就算目标尺寸和原来一样也要改回去
        val wasPulsing = pulsing
        if (wasPulsing) {
            pulsing = false
            unfreeze()
        }
        val d = DaemonClient.require()
        if (target.outWidth != old.outWidth || target.outHeight != old.outHeight) {
            val next = newReader(target.outWidth, target.outHeight)
            next.setOnImageAvailableListener({ r -> onFrame(r) }, handler)
            val previous = reader
            onFrameThread {
                scaler.setOutput(next.surface, target.outWidth, target.outHeight)
                // 旧的 ImageReader 必须在出帧线程上关：onFrame 可能正在从它的缓冲区拷像素，
                // 在别的线程 close 会把这块内存释放掉，拷贝读到已释放内存直接崩溃（SIGSEGV，整个 App 退出、虚拟屏跟着没了）
                previous.setOnImageAvailableListener(null, null)
                previous.close()
            }
            reader = next
        }
        if (wasPulsing || target.width != old.width || target.height != old.height || target.dpi != old.dpi) {
            val (w, h) = target.resizeSizeFrom(width, height)
            scaler.setInputSize(w, h)
            d.resizeDisplay(displayId, w, h, target.dpi)
            width = w; height = h; dpi = target.dpi
        }
        _spec.value = target
        if (target.insets != old.insets) {
            // 虚拟屏改成功了才换画面区域；只挪了位置、虚拟屏尺寸没变时系统不会送新帧，要自己重画
            handler.post { scaler.insets = target.insets }
            redraw()
        }
        AppLog.i("虚拟屏 $displayId 调整为 ${width}x$height/$dpi，输出 ${target.outWidth}x${target.outHeight}" +
            if (target.insets == ScreenInsets.NONE) "" else target.insets.run { "，四边各收 左$left% 上$top% 右$right% 下$bottom%" })
        if (shouldBreakout()) scheduleBreakoutCheck()
    }

    /**
     * 正在调整显示区域：仪表和预览上盖出 [draft] 的黑边和四条橙线，null 表示撤掉。
     * 只改合成，不动虚拟屏，拖动时可以连续调用；松手后用 [applyInsets] 让新的区域生效。
     */
    fun showDraft(draft: ScreenInsets?) = inOrder {
        handler.post { scaler.draft = draft }
        redraw()
    }

    @Volatile private var wantedInsets: ScreenInsets? = null

    /** 按新的显示区域改虚拟屏尺寸，输出尺寸和 dpi 不变。连着调时只做最后一次，中间的跳过。 */
    fun applyInsets(insets: ScreenInsets, layoutDpi: Int?) {
        wantedInsets = insets
        inOrder {
            val cur = spec
            if (wantedInsets == insets) resize(DisplaySpec.forCluster(cur.outWidth, cur.outHeight, layoutDpi, insets = insets))
        }
    }

    /**
     * 不阻塞界面，按调用顺序执行：撤掉橙线要排在改尺寸后面，否则会闪一下没收边的画面。
     * 借用注入触摸的单线程；调整时触摸本来就不传给应用，互不影响。
     */
    private fun inOrder(block: () -> Unit) {
        if (displayId < 0) return
        runCatching { injectExecutor.execute { runCatching(block).onFailure { AppLog.e("调整显示区域失败", it) } } }
    }

    /** 画面静止时虚拟屏不出新帧，改了合成方式要主动把最近一帧重画一次。 */
    private fun redraw() {
        handler.post { forcePreview = true; scaler.redraw() }
    }

    /**
     * 仅对白名单应用（自动模式）或用户显式设为「总是」的应用启用破局脉冲，避免纯竖屏应用无意义闪烁；
     * 本次会话里破局失败过的应用也不再脉冲（[breakoutGaveUp]）。
     */
    private fun shouldBreakout(): Boolean {
        val pkg = lastPackage ?: return false
        if (synchronized(breakoutGaveUp) { pkg in breakoutGaveUp }) return false
        return QuickApps.wantsBreakoutPulse(pkg, spec, QuickApps.modeOf(pkg))
    }

    @Synchronized
    private fun restoreIfPulsing() {
        if (!pulsing || displayId < 0) return
        breakoutGen.incrementAndGet()
        scaler.setInputSize(width, height)
        runCatching { DaemonClient.get()?.resizeDisplay(displayId, width, height, dpi) }
        pulsing = false
        unfreeze()
    }

    /**
     * 破局开始前：把当前最后一帧复制一份、压暗并盖上「正在自动调整画面比例…」，作为仪表和预览的画面，
     * 之后到 [unfreeze] 之前不再更新帧（脉冲期间虚拟屏是竖的，不冻结的话仪表上会看到画面翻转、像出了问题）。
     */
    private fun freezeWithNotice() {
        frozen = true
        synchronized(frameLock) {
            val src = frameBitmap ?: return
            val noticed = src.copy(Bitmap.Config.ARGB_8888, true)
            drawNotice(noticed)
            frameBitmap = noticed
            frameVersion++
            _preview.value = Frame(noticed.copy(Bitmap.Config.ARGB_8888, false), noticed.width, noticed.height, frames.get())
        }
    }

    private fun unfreeze() {
        if (!frozen) return
        frozen = false
        // 冻结期间丢掉了帧；画面静止时不会再有新帧，主动把最近一帧重画一次，仪表和预览才会离开提示画面
        redraw()
    }

    private fun drawNotice(b: Bitmap) {
        val c = Canvas(b)
        c.drawColor(0x8C000000.toInt())
        val text = BREAKOUT_NOTICE
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = maxOf(b.height / 11f, 12f)
            textAlign = Paint.Align.CENTER
        }
        val textWidth = paint.measureText(text)
        val pad = paint.textSize * 0.9f
        val cx = b.width / 2f
        val cy = b.height / 2f
        val box = RectF(cx - textWidth / 2 - pad, cy - paint.textSize * 0.5f - pad * 0.6f, cx + textWidth / 2 + pad, cy + paint.textSize * 0.5f + pad * 0.6f)
        c.drawRoundRect(box, paint.textSize * 0.6f, paint.textSize * 0.6f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6202124.toInt() })
        c.drawText(text, cx, cy - (paint.descent() + paint.ascent()) / 2, paint)
    }

    /**
     * 破除横屏虚拟屏上的竖条 letterbox（白皮书 6.2）：高德等应用冷启动、或从手机主屏切过来时，
     * 会带着竖屏请求被系统裁成竖条，之后不会自己切回横屏（2026-12-10 实测，百度从手机切过来也会）。
     * 检测到 letterbox 时做一次「宽高对调」的尺寸脉冲：dpi 不变，约 0.8 秒后换回来，应用就会切到横屏布局。
     * 只改尺寸不改 dpi，所以正在进行的导航不会被结束（改 dpi 会）；脉冲期间画面冻结并提示（[freezeWithNotice]）。
     * 已铺满的应用不会触发脉冲。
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
        val pkg = lastPackage
        try {
            for (attempt in 1..MAX_BREAKOUT_ATTEMPTS) {
                val started = synchronized(this) {
                    if (displayId != id || breakoutGen.get() != gen || !shouldBreakout()) return
                    val (pw, ph) = spec.breakoutPulseSize() ?: return
                    val d = DaemonClient.get() ?: return
                    if (attempt == 1) { frozenGen = gen; freezeWithNotice() }
                    runCatching {
                        scaler.setInputSize(pw, ph)
                        d.resizeDisplay(id, pw, ph, dpi)
                        pulsing = true
                        AppLog.i("虚拟屏 $id 检测到竖屏 letterbox，破局脉冲#$attempt：${width}x$height → ${pw}x$ph（dpi $dpi 不变）")
                    }.onFailure { AppLog.e("破局脉冲调整尺寸失败", it) }.isSuccess
                }
                if (!started) return
                SystemClock.sleep(PULSE_HOLD_MS)
                synchronized(this) {
                    if (displayId == id && pulsing) {
                        scaler.setInputSize(width, height)
                        runCatching { DaemonClient.get()?.resizeDisplay(id, width, height, dpi) }
                            .onFailure { AppLog.e("破局脉冲恢复尺寸失败", it) }
                        pulsing = false
                    }
                }
                if (displayId != id || breakoutGen.get() != gen) return
                SystemClock.sleep(400L)
                if (displayId != id || breakoutGen.get() != gen) return
                val still = runCatching { DaemonClient.get()?.isDisplayLetterboxed(id) == true }.getOrDefault(false)
                AppLog.i("虚拟屏 $id 破局脉冲#$attempt 结果：letterbox=$still")
                if (!still) {
                    // 恢复后系统可能还会送来一两帧旧尺寸的画面，稍等再解冻
                    SystemClock.sleep(250L)
                    return
                }
            }
            if (pkg != null) {
                synchronized(breakoutGaveUp) { breakoutGaveUp += pkg }
                AppLog.i("$pkg 破局 $MAX_BREAKOUT_ATTEMPTS 次仍是竖条，可能没有横屏布局，本次投屏不再对它破局")
            }
        } finally {
            synchronized(this) { if (frozenGen == gen && !pulsing) unfreeze() }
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
        unfreeze()
        val d = DaemonClient.get()
        if (displayId >= 0) runCatching { d?.releaseDisplay(displayId) }.onFailure { AppLog.e("释放屏失败", it) }
        AppLog.i("虚拟屏 $displayId 已结束，共 ${frames.get()} 帧")
        displayId = -1
        injectExecutor.shutdown()
        // 同 resize：在出帧线程上关，排在正在处理的那一帧之后
        val r = reader
        handler.post {
            r.setOnImageAvailableListener(null, null)
            r.close()
            scaler.release()
        }
        thread.quitSafely()
    }

    companion object {
        const val BREAKOUT_NOTICE = "正在自动调整画面比例…"
        /** 宽高对调保持多久再换回来（2026-12-10 实测 0.8 秒一次成功）。 */
        const val PULSE_HOLD_MS = 800L
        const val MAX_BREAKOUT_ATTEMPTS = 2
    }
}
