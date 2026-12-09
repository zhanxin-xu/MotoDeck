// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：Kove450RRConnection.java 与 MirrorSession.java 的凯越部分
// （`kove.start()`、`kove.tick()`、`kove.send()`）（上游 4e2ebf2）。CarWithin 注明它基于其 iOS 1.0.8 的
// Kove450RRConnection / Kove450RRProtocol；`koveHard` 分支（EY activate、整帧封装、每 30 帧报尺寸）来自其 iOS 1.0.9 的
// Kove800XEYOutput.swift，后者改写自 xxjtong/carwithin-kove（e4c86510ca153a6c58661fb8ad434fca511242ac，AGPL-3.0）。
// 时序与字节逐项保留；改动：`koveHard` 拆成几个独立参数 [KoveTcpParams]；两个尺寸报文由车辆配置的宽高推出；
// 2 秒一次的尺寸报文放到后台线程（上游在编码循环里 tick）；时间戳从第一次送帧算起；
// 停止分成 [KoveTcpSession.cancel]（只叫醒等待）和 [KoveTcpSession.close]（关连接）；时钟可注入。
package dev.motodeck.cluster.protocol.kovetcp

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * 凯越 TCP 仪表（手机连上仪表热点后主动连两个口）：
 * 先连控制口 11113（只收 EY 事件；[KoveTcpParams.activate] 时发一条 `activate`），再连视频口 11111，
 * 在视频口发启动报文 0x04（短边、长边），等仪表回 `OK` 能力报告；之后推 H.264，并按参数周期性发尺寸报文 0x06（长边、短边）。
 * 仪表在控制口发 `mirrorControl` / `type=0` 时结束。
 */
class KoveTcpSession(
    private val route: ClusterRoute,
    private val params: KoveTcpParams,
    private val size: ClusterProtocol.VideoSize,
    private val log: (String) -> Unit,
    private val status: (String) -> Unit = {},
    /** 单调时钟（毫秒）。 */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : ClusterProtocol {
    private val lock = Object()
    private var control: Socket? = null
    private var video: Socket? = null
    private var videoOut: OutputStream? = null
    private var negotiated = false
    private var failure: IOException? = null
    /** [cancel] 只置这个、叫醒等待；关连接留给 [close]（在会话的后台线程上）。 */
    private var cancelled = false
    private var closed = false
    private var firstFrameAt = -1L
    private var frames = 0L

    private val shortSide = minOf(size.width, size.height)
    private val longSide = maxOf(size.width, size.height)

    override fun start(): ClusterProtocol.VideoSize {
        try {
            val remote = route.remote ?: throw IOException("连接层没有给出仪表地址，凯越仪表无法连接")
            status(params.negotiateHint ?: "正在协商凯越仪表…")
            val c = connect(remote, params.controlPort, isControl = true)
            log("凯越：控制口已连接 ${remote.hostAddress}:${params.controlPort}")
            reader(c, isControl = true)
            if (params.activate) c.getOutputStream().write(KoveTcpFrames.ey(KoveTcpFrames.ACTIVATE))
            val v = connect(remote, params.videoPort, isControl = false)
            log("凯越：视频口已连接 ${remote.hostAddress}:${params.videoPort}")
            reader(v, isControl = false)
            write(KoveTcpFrames.dimensions(KoveTcpFrames.CMD_START, shortSide, longSide))
            synchronized(lock) {
                val deadline = clock() + params.negotiateTimeoutMs
                while (!negotiated && !closed && !cancelled && failure == null) {
                    val remaining = deadline - clock()
                    if (remaining <= 0) break
                    lock.wait(remaining)
                }
                checkHealth()
                if (!negotiated) throw IOException("凯越仪表未返回 H.264 参数")
            }
            params.sizeReportMs?.let { period ->
                Thread({ reportSizeLoop(period) }, "kove-size-report").apply { isDaemon = true; start() }
            }
            log("凯越：仪表已协商 ${size.width}×${size.height}")
            return size
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun connect(remote: InetAddress, port: Int, isControl: Boolean): Socket {
        val s = Socket()
        synchronized(lock) {
            if (closed || cancelled) { s.close(); checkHealth() }
            if (isControl) control = s else video = s
        }
        route.bind?.invoke(s)
        s.bind(InetSocketAddress(route.local, 0))
        s.connect(InetSocketAddress(remote, port), params.connectTimeoutMs)
        s.tcpNoDelay = true
        if (!isControl) synchronized(lock) { checkHealth(); videoOut = s.getOutputStream() }
        return s
    }

    /** 后台读一个口；出错记下来、关两个口，由 [start] / [sendFrame] 抛出。 */
    private fun reader(socket: Socket, isControl: Boolean) {
        Thread({
            try {
                val input = DataInputStream(socket.getInputStream())
                while (true) {
                    synchronized(lock) { if (closed) return@Thread }
                    // 空闲时可以一直不说话；一条消息开了头，剩下的要在限时内到
                    socket.soTimeout = 0
                    val first = input.readUnsignedByte()
                    socket.soTimeout = params.messageTimeoutMs
                    val second = input.readUnsignedByte()
                    if (isControl) controlMessage(input, first, second)
                    else videoMessage(input, first, second)
                }
            } catch (e: Exception) {
                fail(e)
            }
        }, if (isControl) "kove-control" else "kove-video").apply { isDaemon = true; start() }
    }

    private fun controlMessage(input: DataInputStream, first: Int, second: Int) {
        if (first != 0x45 || second != 0x59) throw IOException("凯越控制帧头无效")
        val length = input.readInt()
        val extra = input.readInt()
        if (length <= 0 || length > KoveTcpFrames.MAX_CONTROL_JSON || extra < 0 || extra > KoveTcpFrames.MAX_PAYLOAD) {
            throw IOException("凯越控制帧长度无效")
        }
        val event = readJson(input, length)
        input.readFully(ByteArray(extra))
        log("凯越：控制口事件 ${event.optString("fun")}")
        if (event.optString("fun") == "mirrorControl" && event.optString("type") == "0") throw IOException("仪表已退出互联")
    }

    private fun videoMessage(input: DataInputStream, first: Int, second: Int) {
        if (first == 0x4f && second == 0x4b) {
            val body = ByteArray(KoveTcpFrames.OK_BODY)
            input.readFully(body)
            val cap = KoveTcpFrames.Capability.parse(body)
            when (params.okCheck) {
                KoveTcpParams.OkCheck.NONZERO_SIZE ->
                    if (cap.a == 0 || cap.b == 0) throw IOException("凯越仪表上报尺寸无效")
                KoveTcpParams.OkCheck.EXACT ->
                    if (cap.a != size.width || cap.b != size.height || cap.c != size.width || cap.d != size.height ||
                        cap.fps != params.okFps || cap.tail != params.okTail
                    ) throw IOException("凯越仪表上报的参数与车辆配置不符（${KoveTcpFrames.hex(body)}）")
            }
            synchronized(lock) {
                if (!negotiated) log("凯越：仪表回 OK：$cap")
                negotiated = true
                lock.notifyAll()
            }
        } else {
            if (first != 0xaa || second != 0xbb || input.readUnsignedByte() != 0xcc || input.readUnsignedByte() != KoveTcpFrames.CMD_EVENT) {
                throw IOException("凯越视频响应帧头无效")
            }
            input.readInt()
            val length = Integer.reverseBytes(input.readInt())
            if (length <= 0 || length > KoveTcpFrames.MAX_VIDEO_JSON) throw IOException("凯越视频响应长度无效")
            readJson(input, length)
        }
    }

    private fun readJson(input: DataInputStream, length: Int): JSONObject {
        val data = ByteArray(length)
        input.readFully(data)
        return JSONObject(String(data, StandardCharsets.UTF_8))
    }

    /** 后台：每 [period] 毫秒报一次尺寸（上游的 `tick()`）。 */
    private fun reportSizeLoop(period: Long) {
        try {
            var next = clock() + period
            while (true) {
                synchronized(lock) {
                    while (!closed && !cancelled && failure == null && clock() < next) lock.wait(maxOf(1, next - clock()))
                    if (closed || cancelled || failure != null) return
                }
                write(KoveTcpFrames.dimensions(KoveTcpFrames.CMD_SIZE, longSide, shortSide))
                next = clock() + period
            }
        } catch (e: IOException) {
            fail(e)
        } catch (_: InterruptedException) {
        }
    }

    override fun sendFrame(frame: ByteArray) {
        synchronized(lock) { checkHealth() }
        val now = clock()
        if (firstFrameAt < 0) firstFrameAt = now
        val ms = now - firstFrameAt
        val wire = when (params.packing) {
            KoveTcpParams.Packing.PER_NAL -> KoveTcpFrames.perNal(frame, ms)
            KoveTcpParams.Packing.WHOLE_ACCESS_UNIT -> KoveTcpFrames.wholeAccessUnit(frame, ms)
        }
        write(wire)
        frames++
        params.sizeReportFrames?.let { n ->
            if (frames % n == 0L) write(KoveTcpFrames.dimensions(KoveTcpFrames.CMD_SIZE, longSide, shortSide))
        }
        if (frames <= 3 || frames % 300 == 0L) log("凯越：第 $frames 帧已发送（${frame.size} 字节）")
    }

    /** 视频口只有一个写者：编码线程和尺寸报文线程串行写。 */
    private fun write(bytes: ByteArray) {
        val out = synchronized(lock) { checkHealth(); videoOut } ?: throw IOException("凯越视频口未连接")
        synchronized(out) { out.write(bytes) }
    }

    private fun checkHealth() {
        failure?.let { throw it }
        if (closed || cancelled) throw IOException("凯越会话已停止")
    }

    private fun fail(error: Exception) {
        val sockets: List<Socket?>
        synchronized(lock) {
            if (closed) return
            if (failure == null) {
                failure = IOException("凯越会话结束：${error.message}", error)
                log("凯越：会话结束：${error.message}")
            }
            lock.notifyAll()
            sockets = listOf(video, control)
        }
        // 上游出错就关两个口（在读线程上，不在主线程）
        for (s in sockets) try { s?.close() } catch (_: IOException) {}
    }

    /** 结束正在进行的等待（握手、尺寸报文线程）；不发网络报文，可在主线程调用。 */
    override fun cancel() {
        synchronized(lock) {
            cancelled = true
            lock.notifyAll()
        }
    }

    /** 关两个口（上游不发结束报文，关 TCP 即结束投屏）。 */
    override fun close() {
        val sockets: List<Socket?>
        synchronized(lock) {
            if (closed) return
            closed = true
            sockets = listOf(video, control)
            video = null; control = null; videoOut = null
            lock.notifyAll()
        }
        for (s in sockets) try { s?.close() } catch (_: IOException) {}
    }
}

/** 凯越 TCP 的参数；默认值即 CarWithin 的 450RR 曼岛二代（非 `koveHard`）取值。 */
data class KoveTcpParams(
    val controlPort: Int = 11113,
    val videoPort: Int = 11111,
    val connectTimeoutMs: Int = 4_000,
    /** 一条消息开了头之后，剩下的字节最多等多久。 */
    val messageTimeoutMs: Int = 5_000,
    /** 控制口连上后发 EY `activate`（CarWithin `koveHard`）。 */
    val activate: Boolean = false,
    /** 等仪表回 `OK` 的上限（CarWithin：8 秒；`koveHard` 20 秒，要等骑手在仪表上按键）。 */
    val negotiateTimeoutMs: Long = 8_000,
    val okCheck: OkCheck = OkCheck.EXACT,
    /** [OkCheck.EXACT] 时 OK 里的帧率和尾值（尾值 2000 的含义未证实，不从码率推）。 */
    val okFps: Int = 30,
    val okTail: Int = 2000,
    val packing: Packing = Packing.PER_NAL,
    /** 每隔多久发一次尺寸报文 0x06；null 表示不按时间发。 */
    val sizeReportMs: Long? = 2_000,
    /** 每发多少帧后发一次尺寸报文 0x06（CarWithin `koveHard`：30）；null 表示不按帧数发。 */
    val sizeReportFrames: Int? = null,
    /** 等 `OK` 时的状态提示（如要骑手在仪表上按键）；null 用通用提示。 */
    val negotiateHint: String? = null,
) {
    enum class OkCheck {
        /** 四个尺寸 = 宽、高、宽、高，帧率、尾值都要等于参数。 */
        EXACT,
        /** 只要求前两个尺寸非 0。 */
        NONZERO_SIZE,
    }

    enum class Packing {
        /** 每个 NAL 一个报文（时间戳 + 4 字节起始码 + NAL）。 */
        PER_NAL,
        /** 整帧一个报文（时间戳 + Annex-B，最多 512KiB）。 */
        WHOLE_ACCESS_UNIT,
    }
}
