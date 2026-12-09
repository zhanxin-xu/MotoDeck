// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.SystemClock
import android.view.Display
import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.link.EasyConnBleLink
import dev.motodeck.cluster.protocol.ClusterProtocol
import dev.motodeck.cluster.protocol.pxc.PhoneInfo
import dev.motodeck.cluster.protocol.pxc.PrefsPxcIdentityStore
import dev.motodeck.cluster.protocol.pxc.PxcSession
import dev.motodeck.cluster.vehicle.DisplaySpec
import dev.motodeck.cluster.vehicle.LinkSpec
import dev.motodeck.cluster.vehicle.ProtocolSpec
import dev.motodeck.cluster.vehicle.VehicleProfile
import dev.motodeck.cluster.video.H264Encoder
import dev.motodeck.launch.AppLog
import dev.motodeck.session.DisplaySession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * 一次"把虚拟屏投到仪表"（白皮书 13.5 的编排层）：连接 → 协议握手 → 按帧率编码最新一帧并交给协议发送。
 * 虚拟屏由调用方先建好（[display]），这里只开它的帧拷贝。任一环节失败整体结束，并释放蓝牙与 Wi-Fi 直连组。
 */
class ClusterSession(
    context: Context,
    val vehicle: VehicleProfile,
    private val device: EasyConnBleLink.Device,
    private val display: DisplaySession,
    private val onFinished: (String) -> Unit,
) {
    private val app = context.applicationContext
    private val _state = MutableStateFlow("准备连接 ${device.name}")
    val state: StateFlow<String> = _state.asStateFlow()

    @Volatile private var stopped = false
    @Volatile private var link: EasyConnBleLink? = null
    @Volatile private var protocol: ClusterProtocol? = null
    @Volatile private var worker: Thread? = null

    fun start() {
        val spec = vehicle.link as? LinkSpec.EasyConnBle ?: return finish("${vehicle.title} 的连接方式尚未支持")
        if (spec.namePrefixes.isEmpty()) return finish("车辆配置缺少蓝牙名前缀")
        display.captureFrames = true
        val l = EasyConnBleLink(
            context = app,
            device = device,
            phoneId = blePhoneId(),
            onStatus = { message, _ -> status(message) },
            onLog = { AppLog.i(it) },
            onRoute = { route -> onRoute(route) },
            onFailed = { reason -> finish(reason) },
        )
        link = l
        l.start()
    }

    private fun onRoute(route: ClusterRoute) {
        if (stopped || worker != null) return
        status("已连上 ${route.label}（${route.remote.hostAddress}），协商投屏…")
        worker = Thread({ runProtocol(route) }, "cluster-session").also { it.start() }
    }

    private fun runProtocol(route: ClusterRoute) {
        var reason = "投屏已结束"
        val p = when (val ps = vehicle.protocol) {
            is ProtocolSpec.Pxc -> PxcSession(route, ps.variant, PrefsPxcIdentityStore(app), phoneInfo(), { AppLog.i(it) })
        }
        protocol = p
        var encoder: H264Encoder? = null
        try {
            val size = p.start()
            if (size.width != vehicle.video.width || size.height != vehicle.video.height) {
                AppLog.i("仪表协商尺寸 ${size.width}×${size.height}，与配置 ${vehicle.video.width}×${vehicle.video.height} 不同，以仪表为准")
            }
            // 虚拟屏始终等于仪表实际分辨率：不同就就地调整，不重建、不缩放
            val vd = DisplaySpec.forCluster(size.width, size.height, vehicle.layoutDpi)
            display.resize(vd.width, vd.height, vd.dpi)
            encoder = H264Encoder(size.width, size.height, vehicle.video) { AppLog.i(it) }
            status("投屏中 · ${route.label} · ${size.width}×${size.height}")
            encodeLoop(encoder, p)
        } catch (t: Throwable) {
            if (!stopped) {
                AppLog.e("仪表投屏中断", t)
                reason = "仪表投屏中断：${t.message ?: t.javaClass.simpleName}"
            }
        } finally {
            runCatching { encoder?.close() }
            runCatching { p.close() }
            finish(reason)
        }
    }

    /** 仪表逐帧拉取：画面不变也按帧率重复送最后一帧，否则仪表等不到帧会超时断开。 */
    private fun encodeLoop(encoder: H264Encoder, p: ClusterProtocol) {
        val interval = 1_000_000_000L / vehicle.video.fps
        val began = System.nanoTime()
        var next = began
        var nextKey = SystemClock.elapsedRealtime()
        var uploadedVersion = -1L
        var frames = 0L
        var nextStats = SystemClock.elapsedRealtime() + 5000
        var warnedNoFrame = false
        while (!stopped) {
            val now = SystemClock.elapsedRealtime()
            if (now >= nextKey) { encoder.requestKeyFrame(); nextKey = now + vehicle.video.keyFrameRequestMs }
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

    fun stop() {
        if (stopped) return
        stopped = true
        protocol?.cancel()
        worker?.let { if (it !== Thread.currentThread()) it.join(3000) }
        runCatching { protocol?.close() }
        release()
        status("仪表投屏已停止")
    }

    private fun finish(reason: String) {
        val first = !stopped
        stopped = true
        // 连接层先断（如直连组掉线）时也要让协议和编码循环退出；close 可重复调用
        protocol?.cancel()
        runCatching { protocol?.close() }
        release()
        status(reason)
        AppLog.i("仪表会话结束：$reason")
        if (first) onFinished(reason)
    }

    /** 关蓝牙并移除 Wi-Fi 直连组（CarWithin #276：停播时释放热点）。 */
    private fun release() {
        display.captureFrames = false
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
        app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(size)
        return PhoneInfo(Build.BRAND, Build.MODEL, Build.VERSION.RELEASE, size.x, size.y)
    }
}
