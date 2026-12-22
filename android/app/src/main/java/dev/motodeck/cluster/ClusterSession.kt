// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster

import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.SystemClock
import android.view.Display
import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.link.ClusterDevice
import dev.motodeck.cluster.link.ClusterLink
import dev.motodeck.cluster.link.ClusterLinks
import dev.motodeck.cluster.protocol.ClusterProtocol
import dev.motodeck.cluster.protocol.ninebot.NinebotSession
import dev.motodeck.cluster.protocol.shouqu.ShouquSession
import dev.motodeck.cluster.protocol.pxc.EasyRideSession
import dev.motodeck.cluster.protocol.pxc.PhoneInfo
import dev.motodeck.cluster.protocol.pxc.PrefsPxcIdentityStore
import dev.motodeck.cluster.protocol.pxc.PxcSession
import dev.motodeck.cluster.protocol.pxc.PxcVendorSession
import dev.motodeck.cluster.protocol.thinkerride.ThinkerRideFrames
import dev.motodeck.cluster.protocol.thinkerride.ThinkerRideSession
import dev.motodeck.cluster.protocol.yunmo.YunmoSession
import dev.motodeck.cluster.protocol.kovetcp.KoveTcpSession
import dev.motodeck.cluster.protocol.leqi.LeqiSession
import dev.motodeck.cluster.vehicle.DisplaySpec
import dev.motodeck.cluster.vehicle.ProtocolSpec
import dev.motodeck.cluster.vehicle.VehicleProfile
import dev.motodeck.cluster.vehicle.VideoSpec
import dev.motodeck.cluster.video.FrameEncoder
import dev.motodeck.launch.AppLog
import dev.motodeck.session.DisplaySession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * 一次"把虚拟屏投到仪表"（白皮书 13.5 的编排层）：连接 → 协议握手 → 按帧率编码最新一帧并交给协议发送。
 * 虚拟屏由调用方先建好（[display]），会话结束时虚拟屏和上面的应用保留。
 *
 * 断开分两级（交互设计 7.3）：画面推送断了、连接层还在时，按车辆配置的退避自动重新握手（E14a，待实车验证仪表是否接受）；
 * 连接层断了（如熄火、直连组 / 热点掉线）就结束会话并释放连接层，由上层提示「重新连接」（E14b）。
 */
class ClusterSession(
    context: Context,
    val vehicle: VehicleProfile,
    val device: ClusterDevice,
    private val display: DisplaySession,
    /** 第一次出画面（握手成功）时调用一次：连接页据此判定「成功」。 */
    private val onStreaming: () -> Unit,
    private val onFinished: (End) -> Unit,
) {
    enum class Phase { CONNECTING, STREAMING, RECOVERING, ENDED }

    /** 会话结束的原因。[everStreamed] 区分「连接失败」与「投屏中断开」；[linkLost] 表示连接层断了。 */
    data class End(val reason: String, val everStreamed: Boolean, val linkLost: Boolean)

    private val app = context.applicationContext
    private val _state = MutableStateFlow("准备连接 ${device.name}")
    val state: StateFlow<String> = _state.asStateFlow()
    private val _phase = MutableStateFlow(Phase.CONNECTING)
    val phase: StateFlow<Phase> = _phase.asStateFlow()
    /** 思骑：仪表一直不回版本和激活结果，连接页要问用户是否已在思骑出行激活过。 */
    private val _thinkerAsk = MutableStateFlow(false)
    val thinkerAsk: StateFlow<Boolean> = _thinkerAsk.asStateFlow()
    /** 思骑：本次确认过激活（仪表回复，或用户确认），连接成功后记进车辆绑定。 */
    @Volatile var thinkerActivated = false
        private set
    /** 用户确认过；重新握手新建会话时沿用。 */
    @Volatile private var thinkerTrusted = false
    /** 开始出画面的时刻（elapsedRealtime），主界面显示已连接时长。 */
    @Volatile var streamingSince = 0L
        private set

    @Volatile private var stopped = false
    /** 从头重连时开新连接和停止投屏互斥，免得停止后又开出一条连接。 */
    private val relinkLock = Any()
    /** 从头重连的次数；旧一轮的协议线程据此知道自己已经被取代。 */
    @Volatile private var relinks = 0
    @Volatile private var linkUp = false
    @Volatile private var everStreamed = false
    @Volatile private var link: ClusterLink? = null
    @Volatile private var protocol: ClusterProtocol? = null
    @Volatile private var worker: Thread? = null

    fun start() {
        // 每条连接记住自己属于第几轮；从头重连后，旧一轮的回调和线程一律作废
        val round = relinks
        val l = ClusterLinks.open(
            app, vehicle.link, device, ::blePhoneId,
            ClusterLink.Callbacks(
                onStatus = { message -> if (round == relinks) status(message) },
                onLog = { AppLog.i(it) },
                onRoute = { route -> onRoute(route, round) },
                onFailed = { reason -> if (round == relinks) { linkUp = false; finish(reason, linkLost = true) } },
                onLost = { reason -> relink(reason, round) },
            ),
        )
        link = l
        l.start()
    }

    private fun onRoute(route: ClusterRoute, round: Int) {
        val current: ClusterLink?
        synchronized(relinkLock) {
            if (stopped || round != relinks || worker != null) return
            linkUp = true
            current = link
            worker = Thread({ runProtocol(route, round, current) }, "cluster-session").also { it.start() }
        }
        status("已连上 ${route.label}（${route.remote?.hostAddress ?: "等待仪表回连"}），协商投屏…")
    }

    private fun runProtocol(route: ClusterRoute, round: Int, routeLink: ClusterLink?) {
        var attempt = 0
        var lastError = "投屏已结束"
        var lastFailure: Throwable? = null
        while (!stopped) {
            val p = when (val ps = vehicle.protocol) {
                is ProtocolSpec.Pxc -> PxcSession(route, ps.variant, PrefsPxcIdentityStore(app), phoneInfo(), { AppLog.i(it) })
                is ProtocolSpec.EasyRide -> EasyRideSession(
                    route, EasyRideSession.debugOverride ?: ps.options, PrefsPxcIdentityStore(app), phoneInfo(), { AppLog.i(it) },
                )
                is ProtocolSpec.PxcVendor -> PxcVendorSession(
                    route, ps.variant, ClusterProtocol.VideoSize(vehicle.video.width, vehicle.video.height),
                    PrefsPxcIdentityStore(app), phoneInfo(), { AppLog.i(it) },
                )
                // 思骑蓝牙属于连接层，不参与视频握手和重建。
                is ProtocolSpec.ThinkerRide -> ThinkerRideSession(
                    route, ps.params.copy(knownActivated = ps.params.knownActivated || thinkerTrusted),
                    ClusterProtocol.VideoSize(vehicle.video.width, vehicle.video.height),
                    { AppLog.i(it) }, { status(it) }, debug = dev.motodeck.BuildConfig.DEBUG,
                    askActivation = { _thinkerAsk.value = it },
                    activated = { thinkerActivated = true },
                )
                is ProtocolSpec.Ninebot -> NinebotSession(
                    route, ps.params, ClusterProtocol.VideoSize(vehicle.video.width, vehicle.video.height),
                    { AppLog.i(it) }, { status(it) },
                )
                is ProtocolSpec.Shouqu -> ShouquSession(
                    route, ps.params, ClusterProtocol.VideoSize(vehicle.video.width, vehicle.video.height),
                    PrefsPxcIdentityStore(app, "shouqu_identity"), phoneInfo(), { AppLog.i(it) },
                )
                is ProtocolSpec.Yunmo -> YunmoSession(
                    route, ps.params, ClusterProtocol.VideoSize(vehicle.video.width, vehicle.video.height),
                    { AppLog.i(it) }, { status(it) },
                )
                is ProtocolSpec.KoveTcp -> KoveTcpSession(
                    route, ps.params, ClusterProtocol.VideoSize(vehicle.video.width, vehicle.video.height),
                    { AppLog.i(it) }, { status(it) },
                )
                is ProtocolSpec.Leqi -> LeqiSession(
                    route, ps.params,
                    { app.resources.displayMetrics.let { ClusterProtocol.VideoSize(it.widthPixels, it.heightPixels) } },
                    leqiBufferStore(), { AppLog.i(it) }, { status(it) },
                    // 仪表回第一个 OK 起蓝牙断开不再结束连接（乐骑机车也是这时记为已连上）
                    onFirstOk = { routeLink?.onStreaming() },
                )
            }
            // 登记协议和判断轮次在同一把锁里：从头重连要么取得这个协议去取消，要么这里发现已作废直接退出
            synchronized(relinkLock) {
                if (stopped || round != relinks) {
                    runCatching { p.close() }
                    return
                }
                protocol = p
            }
            var encoder: FrameEncoder? = null
            var streamingAt = 0L
            try {
                val size = p.start()
                if (size.width != vehicle.video.width || size.height != vehicle.video.height) {
                    AppLog.i("仪表协商尺寸 ${size.width}×${size.height}，与配置 ${vehicle.video.width}×${vehicle.video.height} 不同，以仪表为准")
                }
                // 虚拟屏比例与输出尺寸跟随仪表实际分辨率：不同就就地调整（dpi 不变，只换比例），不重建
                // 显示区域以虚拟屏当前的为准：投屏中可能调过，vehicle 是连接时的旧值
                display.resize(DisplaySpec.forCluster(size.width, size.height, vehicle.layoutDpi, insets = display.spec.insets))
                val encoding = if (vehicle.protocol is ProtocolSpec.ThinkerRide) {
                    val memory = ActivityManager.MemoryInfo()
                    app.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)
                    val bytes = memory.totalMem.takeIf { it > 0 } ?: (10L shl 30)
                    vehicle.video.copy(
                        width = size.width, height = size.height,
                        bitrate = ThinkerRideFrames.bitrate(size.width, size.height, bytes),
                        h264Profile = VideoSpec.H264Profile.ADAPTIVE,
                    )
                } else vehicle.video
                // 仪表在握手里指定了帧率（乐骑）时按它编码、按它出帧
                    .let { v -> size.fps?.let { v.copy(fps = it) } ?: v }
                encoder = createEncoder(size.width, size.height, encoding)
                streamingSince = SystemClock.elapsedRealtime()
                streamingAt = streamingSince
                _phase.value = Phase.STREAMING
                status("投屏中 · ${route.label} · ${size.width}×${size.height}")
                if (!everStreamed) { everStreamed = true; runCatching(onStreaming).onFailure { AppLog.e("onStreaming", it) } }
                encodeLoop(p, encoding.fps, { encoder!! }) { next ->
                    // 仪表要求按新参数重新编码（乐骑）：关掉旧编码器，按新尺寸调整虚拟屏后建新的
                    runCatching { encoder?.close() }
                    encoder = null
                    AppLog.i("仪表要求重新编码：${next.width}×${next.height}" + (next.fps?.let { " @ ${it}fps" } ?: ""))
                    display.resize(DisplaySpec.forCluster(next.width, next.height, vehicle.layoutDpi, insets = display.spec.insets))
                    val again = encoding.copy(width = next.width, height = next.height, fps = next.fps ?: encoding.fps)
                    encoder = createEncoder(next.width, next.height, again)
                    status("投屏中 · ${route.label} · ${next.width}×${next.height}")
                    again.fps
                }
            } catch (t: Throwable) {
                if (!stopped) {
                    AppLog.e("仪表画面推送中断", t)
                    lastError = t.message ?: t.javaClass.simpleName
                    lastFailure = t
                }
            } finally {
                runCatching { encoder?.close() }
                runCatching { p.close() }
            }
            // 画面稳定推了一阵才算恢复成功、重试次数清零；握手一成功就清零的话，握手总能成功（如九号 5 寸）、
            // 一推就断的仪表会无限重试
            if (streamingAt > 0 && SystemClock.elapsedRealtime() - streamingAt >= STABLE_STREAM_MS) attempt = 0
            if (round != relinks) return
            if (stopped || !linkUp) break
            if (vehicle.reconnect.relink) {
                // 乐骑：全部释放后从头连接；原版提示后停下或会出错的情况才结束
                if (generateSequence(lastFailure) { it.cause }.any { it is ClusterProtocol.Fatal }) finish(lastError)
                else relink(lastError, round)
                return
            }
            if (attempt >= vehicle.reconnect.maxAttempts) {
                finish("画面推送恢复失败（$lastError）")
                return
            }
            // 只在重新握手前等蓝牙等资源放干净（首次退避只有 1 秒）；停止时不等，免得和主线程上的释放互相卡住
            runCatching { p.awaitReleased() }
            val wait = vehicle.reconnect.delayFor(attempt++)
            _phase.value = Phase.RECOVERING
            status("画面中断，正在恢复…（第 $attempt 次）")
            AppLog.i("连接还在，${wait}ms 后第 $attempt 次重新握手")
            val until = SystemClock.elapsedRealtime() + wait
            while (!stopped && SystemClock.elapsedRealtime() < until) SystemClock.sleep(100)
        }
        // 连接层已断开并在从头重连时，这一轮的结束不算会话结束
        if (round == relinks) finish(lastError)
    }

    /** 乐骑：「头 60 个报文总长 × 3」存在本机，下次 TCP 视频口用作缓冲区。 */
    private fun leqiBufferStore() = object : LeqiSession.BufferStore {
        private val prefs = app.getSharedPreferences("leqi_session", Context.MODE_PRIVATE)
        override fun load() = prefs.getInt("tcp_buffer_bytes", 0)
        override fun save(bytes: Int) { prefs.edit().putInt("tcp_buffer_bytes", bytes).apply() }
    }

    /** 仪表逐帧拉取：画面不变也按帧率重复送最后一帧，否则仪表等不到帧会超时断开。 */
    private fun encodeLoop(
        p: ClusterProtocol, fps: Int, current: () -> FrameEncoder, restart: (ClusterProtocol.VideoSize) -> Int,
    ) {
        var interval = 1_000_000_000L / fps
        val began = System.nanoTime()
        var next = began
        var nextKey = SystemClock.elapsedRealtime()
        var uploadedVersion = -1L
        var frames = 0L
        var nextStats = SystemClock.elapsedRealtime() + 5000
        var warnedNoFrame = false
        while (!stopped) {
            p.restartWanted()?.let { next ->
                interval = 1_000_000_000L / restart(next)
                uploadedVersion = -1L
            }
            val encoder = current()
            val now = SystemClock.elapsedRealtime()
            if (vehicle.protocol !is ProtocolSpec.ThinkerRide && now >= nextKey) {
                encoder.requestKeyFrame()
                // 0：只在开始时要一次（乐骑）
                nextKey = if (vehicle.video.keyFrameRequestMs > 0) now + vehicle.video.keyFrameRequestMs else Long.MAX_VALUE
            }
            if (p.keyFrameWanted()) encoder.requestKeyFrame()
            val submitted = display.withLatestFrame { bitmap, version ->
                encoder.submit(bitmap, (System.nanoTime() - began) / 1000, version != uploadedVersion)
                uploadedVersion = version
            }
            if (submitted != null) encoder.drain { data -> p.sendFrame(data); frames++ }
            else if (!warnedNoFrame && System.nanoTime() - began > 3_000_000_000L) {
                warnedNoFrame = true
                AppLog.i("⚠️ 虚拟屏 3 秒内没有出帧，仪表收不到画面：确认 App 已在虚拟屏上启动")
            }
            if (now >= nextStats) {
                AppLog.i("仪表投屏：已发送 $frames 帧")
                nextStats = now + 5000
            }
            next += interval
            val wait = next - System.nanoTime()
            if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt()) else next = System.nanoTime()
        }
    }

    /** 用户在连接页确认这台思骑仪表已在思骑出行激活过：本次立即放行，之后重新握手也沿用。 */
    fun trustThinkerActivation() {
        thinkerTrusted = true
        _thinkerAsk.value = false
        (protocol as? ThinkerRideSession)?.trustActivation()
    }

    fun stop() {
        if (stopped) return
        synchronized(relinkLock) { stopped = true }
        _phase.value = Phase.ENDED
        protocol?.cancel()
        worker?.let { if (it !== Thread.currentThread()) it.join(3000) }
        runCatching { protocol?.close() }
        release()
        status("仪表投屏已停止")
    }

    /**
     * 从头重连（[dev.motodeck.cluster.vehicle.RetrySpec.relink]）：关掉协议和连接层，等一会儿重新开始蓝牙配网和握手，
     * 不设次数上限，直到停止投屏。
     */
    private fun relink(reason: String, round: Int) {
        val oldProtocol: ClusterProtocol?
        val oldLink: ClusterLink?
        val next: Int
        // 同一轮只认领一次：轮次加一，同时取走这一轮的协议和连接
        synchronized(relinkLock) {
            if (stopped || round != relinks) return
            next = ++relinks
            linkUp = false
            oldProtocol = protocol
            protocol = null
            oldLink = link
            link = null
        }
        AppLog.i("连接断开（$reason），全部释放后从头重连")
        _phase.value = Phase.RECOVERING
        status("连接断开，正在重新连接…")
        oldProtocol?.let { p ->
            p.cancel()
            Thread({ runCatching { p.close() } }, "cluster-close").start()
        }
        oldLink?.close()
        Thread({
            SystemClock.sleep(vehicle.reconnect.delayFor(0))
            synchronized(relinkLock) {
                if (stopped || next != relinks) return@Thread
                worker = null
                start()
            }
        }, "cluster-relink").start()
    }

    /** 本机编码器按这组参数起不来，重连也没用：报错结束（乐骑机车此时也会出错）。 */
    private fun createEncoder(width: Int, height: Int, spec: VideoSpec): FrameEncoder = try {
        FrameEncoder.create(width, height, spec) { AppLog.i(it) }
    } catch (e: Exception) {
        throw ClusterProtocol.Fatal("手机编码器无法按 ${width}×$height 启动：${e.message}", e)
    }

    private fun finish(reason: String, linkLost: Boolean = false) {
        val first: Boolean
        synchronized(relinkLock) {
            first = !stopped
            stopped = true
        }
        _phase.value = Phase.ENDED
        // 连接层先断（如直连组掉线）时也要让协议和编码循环退出；close 可重复调用。
        // finish 可能在主线程（连接层回调）上跑，close 里可能还要给仪表发结束报文，放到后台线程
        protocol?.let { p ->
            p.cancel()
            Thread({ runCatching { p.close() } }, "cluster-close").start()
        }
        release()
        status(reason)
        AppLog.i("仪表会话结束：$reason")
        if (first) onFinished(End(reason, everStreamed, linkLost))
    }

    /** 释放连接层：关蓝牙、移除或退出 Wi‑Fi 直连组、停止监听仪表热点（CarWithin #276：停播时释放热点）。 */
    private fun release() {
        link?.close()
        link = null
    }

    private fun status(s: String) { _state.value = s }

    private fun blePhoneId(): String {
        val prefs = app.getSharedPreferences("cluster", Context.MODE_PRIVATE)
        return prefs.getString("easyconn_ble_phone_id", null)
            ?: UUID.randomUUID().toString().also { prefs.edit().putString("easyconn_ble_phone_id", it).apply() }
    }

    @Suppress("DEPRECATION")
    private fun phoneInfo(): PhoneInfo {
        val size = android.graphics.Point()
        val screen = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        screen.getRealSize(size)
        return PhoneInfo(Build.BRAND, Build.MODEL, Build.VERSION.RELEASE, size.x, size.y, Build.VERSION.SDK_INT, screen.rotation)
    }

    private companion object {
        /** 画面连续推了这么久才算恢复成功，重新握手次数清零。 */
        const val STABLE_STREAM_MS = 10_000L
    }
}
