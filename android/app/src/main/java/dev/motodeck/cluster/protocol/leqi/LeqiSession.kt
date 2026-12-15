// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 会话骨架（读线程、出错关连接、cancel / close 分开、可注入时钟）沿用 MotoDeck 的 KoveTcpSession，
// 后者部分来自 CarWithin（xmz28，AGPL-3.0）的 Kove450RRConnection.java（上游 4e2ebf2）。
// 时序与取值对照乐骑机车 2.0.7 的行为重写，见 docs/vehicles/leqi.md。
package dev.motodeck.cluster.protocol.leqi

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import dev.motodeck.cluster.protocol.kovetcp.KoveTcpFrames
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets

/**
 * 乐骑机车通用（尔雅方案，手机已建好 Wi‑Fi、仪表已加入）：
 * 1. 仪表有 `aaa9` 特征时先连控制口 11113（连不上最多试 [LeqiParams.controlAttempts] 次）；
 * 2. 视频口 11111：仪表有 `aaaa` 特征走 TCP，否则走 UDP；
 * 3. 每 [LeqiParams.startResendMs] 发一次开始投屏 0x04（手机屏幕短边、长边，上限 2560），直到仪表回 `OK`；
 * 4. 按 `OK` 里的横屏宽高和帧率编码，每段 H.264 一个视频报文（SPS、PPS 单独成包），时间戳从最近一次开始投屏算起；
 * 5. 出第一帧起每 2 秒发尺寸报文 0x06（手机屏幕高、宽）。
 * 手机不发结束报文，关连接即结束；控制口只收不发。
 */
class LeqiSession(
    private val route: ClusterRoute,
    private val params: LeqiParams,
    /** 手机屏幕（像素，`DisplayMetrics.widthPixels` / `heightPixels`），开始投屏和尺寸报文要用。 */
    private val phone: ClusterProtocol.VideoSize,
    /** 仪表上报的帧率不可用时的帧率。 */
    private val fallbackFps: Int,
    private val log: (String) -> Unit,
    private val status: (String) -> Unit = {},
    /** 单调时钟（毫秒）。 */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : ClusterProtocol {
    private val lock = Object()
    private var control: Socket? = null
    private var video: Socket? = null
    private var videoOut: OutputStream? = null
    private var udp: DatagramSocket? = null
    private var remote: InetAddress? = null
    private var capability: KoveTcpFrames.Capability? = null
    private var failure: IOException? = null
    private var cancelled = false
    private var closed = false
    /** 最近一次发开始投屏的时刻，视频时间戳从这里算。 */
    @Volatile private var startedAt = 0L
    private var frames = 0L
    private var dropped = 0L
    private var ignoredReplies = 0

    val transport: LeqiFrames.Transport = params.transport ?: LeqiFrames.Transport.of(route.features)

    override fun start(): ClusterProtocol.VideoSize {
        try {
            val target = route.remote ?: throw IOException("连接层没有给出仪表地址，乐骑仪表无法连接")
            remote = target
            log("乐骑：仪表传输方式 ${transport.label}")
            status("正在协商乐骑仪表…")
            if (transport.control) connectControl(target)
            if (transport.tcpVideo) openTcpVideo(target) else openUdpVideo()
            val cap = negotiate()
            val fps = cap.fps.takeIf { it in 1..60 } ?: fallbackFps.also { log("乐骑：仪表上报帧率 ${cap.fps} 不可用，改用 $it") }
            // 乐骑机车用横屏尺寸；仪表没报横屏（为 0）时退到竖屏尺寸
            val (width, height) = when {
                cap.c > 0 && cap.d > 0 -> cap.c to cap.d
                cap.a > 0 && cap.b > 0 -> (cap.a to cap.b).also { log("乐骑：仪表没报横屏尺寸，改用竖屏 ${cap.a}×${cap.b}") }
                else -> throw IOException("乐骑仪表上报的尺寸无效（${cap.a}×${cap.b}、${cap.c}×${cap.d}）")
            }
            log("乐骑：按仪表尺寸编码 ${width}×$height @ ${fps}fps")
            return ClusterProtocol.VideoSize(width, height, fps)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun connectControl(target: InetAddress) {
        var last: IOException? = null
        for (attempt in 1..params.controlAttempts) {
            val s = Socket()
            synchronized(lock) {
                if (closed || cancelled) { s.close(); checkHealth() }
                control = s
            }
            try {
                route.bind?.invoke(s)
                s.bind(InetSocketAddress(route.local, 0))
                s.connect(InetSocketAddress(target, params.controlPort), params.controlConnectTimeoutMs)
                log("乐骑：控制口已连接 ${target.hostAddress}:${params.controlPort}（第 $attempt 次）")
                reader("leqi-control") { controlLoop(s) }
                return
            } catch (e: IOException) {
                runCatching { s.close() }
                synchronized(lock) { checkHealth() }
                last = e
                log("乐骑：控制口第 $attempt 次连接失败：${e.message}")
            }
        }
        throw IOException("仪表控制口连不上，请重启仪表后再试", last)
    }

    /** 控制口：只认 `EY` 帧（大端长度）并记下 `fun`，其他字节两两跳过。 */
    private fun controlLoop(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        while (true) {
            synchronized(lock) { if (closed) return }
            val first = input.readUnsignedByte()
            val second = input.readUnsignedByte()
            if (first != 0x45 || second != 0x59) continue
            val length = input.readInt()
            val extra = input.readInt()
            if (length < 0 || length > KoveTcpFrames.MAX_CONTROL_JSON || extra < 0 || extra > KoveTcpFrames.MAX_PAYLOAD) {
                throw IOException("乐骑控制帧长度无效")
            }
            val json = ByteArray(length).also { input.readFully(it) }
            input.readFully(ByteArray(extra))
            val event = runCatching { JSONObject(String(json, StandardCharsets.UTF_8)).optString("fun") }.getOrDefault("")
            log("乐骑：控制口事件 ${event.ifEmpty { "（无 fun）" }}")
        }
    }

    private fun openTcpVideo(target: InetAddress) {
        val s = Socket()
        synchronized(lock) {
            if (closed || cancelled) { s.close(); checkHealth() }
            video = s
        }
        route.bind?.invoke(s)
        s.reuseAddress = true
        s.sendBufferSize = params.socketBufferBytes
        s.receiveBufferSize = params.socketBufferBytes
        s.bind(InetSocketAddress(route.local, 0))
        s.connect(InetSocketAddress(target, params.videoPort), params.videoConnectTimeoutMs)
        s.keepAlive = true
        s.tcpNoDelay = true
        synchronized(lock) { checkHealth(); videoOut = s.getOutputStream() }
        log("乐骑：TCP 视频口已连接 ${target.hostAddress}:${params.videoPort}")
        reader("leqi-video") { tcpReplies(DataInputStream(s.getInputStream())) }
    }

    /**
     * TCP 视频口的仪表回包。乐骑机车按 13 字节一块读、只认 `OK`；凯越 TCP 族的仪表还会在这里发
     * `AA BB CC 0F` + JSON 事件，所以这里按报文头跳过整条报文，其他字节逐个跳过，免得错位后再也认不出 `OK`。
     */
    private fun tcpReplies(input: DataInputStream) {
        var first = input.readUnsignedByte()
        while (true) {
            synchronized(lock) { if (closed) return }
            val second = input.readUnsignedByte()
            if (first == 'O'.code && second == 'K'.code) {
                val reply = ByteArray(LeqiFrames.REPLY)
                reply[0] = first.toByte(); reply[1] = second.toByte()
                input.readFully(reply, 2, LeqiFrames.REPLY - 2)
                onReply(reply, reply.size)
                first = input.readUnsignedByte()
            } else if (first == 0xaa && second == 0xbb) {
                val third = input.readUnsignedByte()
                if (third != 0xcc) { first = third; continue }
                val command = input.readUnsignedByte()
                input.readInt()
                val length = Integer.reverseBytes(input.readInt())
                if (length < 0 || length > KoveTcpFrames.MAX_PAYLOAD) throw IOException("乐骑视频口报文长度无效")
                input.readFully(ByteArray(length))
                if (ignoredReplies++ < 3) log("乐骑：忽略仪表视频口报文 0x%02x（%d 字节）".format(command, length))
                first = input.readUnsignedByte()
            } else {
                first = second
            }
        }
    }

    private fun openUdpVideo() {
        val s = DatagramSocket(null)
        synchronized(lock) {
            if (closed || cancelled) { s.close(); checkHealth() }
            udp = s
        }
        s.reuseAddress = true
        try {
            s.bind(InetSocketAddress(route.local, params.udpLocalPort))
        } catch (e: SocketException) {
            // 乐骑机车固定用本机 11111 口；被占用时退到系统分配的端口，仪表按来源端口回包时照样能收到
            log("乐骑：本机 UDP ${params.udpLocalPort} 口不可用（${e.message}），改用系统分配的端口")
            s.bind(InetSocketAddress(route.local, 0))
        }
        s.sendBufferSize = params.socketBufferBytes
        s.receiveBufferSize = params.socketBufferBytes
        log("乐骑：UDP 视频口 本机 ${s.localPort} → 仪表 ${params.videoPort}")
        reader("leqi-video") {
            val buffer = ByteArray(LeqiFrames.UDP_RECEIVE)
            while (true) {
                synchronized(lock) { if (closed) return@reader }
                val packet = DatagramPacket(buffer, buffer.size)
                s.receive(packet)
                onReply(packet.data.copyOfRange(packet.offset, packet.offset + packet.length), packet.length)
            }
        }
    }

    private fun onReply(reply: ByteArray, length: Int) {
        if (!LeqiFrames.isOk(reply, length)) {
            if (ignoredReplies++ < 3) log("乐骑：忽略仪表回包 ${KoveTcpFrames.hex(reply, minOf(length, 16))}")
            return
        }
        val cap = LeqiFrames.capability(reply)
        synchronized(lock) {
            val known = capability
            if (known == null) {
                capability = cap
                log("乐骑：仪表回 OK：竖屏 ${cap.a}×${cap.b}，横屏 ${cap.c}×${cap.d}，${cap.fps}fps，码率 ${cap.tail}kbps")
                lock.notifyAll()
            } else if (known != cap) {
                log("乐骑：仪表再次回 OK 且参数不同（$cap），本次投屏沿用第一次的参数")
            }
        }
    }

    /** 每隔 [LeqiParams.startResendMs] 重发开始投屏，直到收到 `OK`。 */
    private fun negotiate(): KoveTcpFrames.Capability {
        val start = LeqiFrames.start(phone.width, phone.height)
        val deadline = clock() + params.negotiateTimeoutMs
        while (true) {
            synchronized(lock) {
                checkHealth()
                capability?.let { return it }
            }
            if (clock() >= deadline) throw IOException("乐骑仪表没有回应投屏请求（未收到 OK）")
            startedAt = clock()
            send(start)
            synchronized(lock) {
                val until = minOf(clock() + params.startResendMs, deadline)
                while (capability == null && !closed && !cancelled && failure == null) {
                    val remaining = until - clock()
                    if (remaining <= 0) break
                    lock.wait(remaining)
                }
            }
        }
    }

    private fun reader(name: String, body: () -> Unit) {
        Thread({
            try {
                body()
            } catch (e: Exception) {
                fail(e)
            }
        }, name).apply { isDaemon = true; start() }
    }

    /** 出第一帧起：立刻报一次尺寸，之后每 [LeqiParams.sizeReportMs] 一次。 */
    private fun reportSizeLoop() {
        val report = LeqiFrames.size(phone.width, phone.height)
        try {
            while (true) {
                send(report)
                val next = clock() + params.sizeReportMs
                synchronized(lock) {
                    while (!closed && !cancelled && failure == null && clock() < next) lock.wait(maxOf(1, next - clock()))
                    if (closed || cancelled || failure != null) return
                }
            }
        } catch (e: IOException) {
            fail(e)
        } catch (_: InterruptedException) {
        }
    }

    override fun sendFrame(frame: ByteArray) {
        synchronized(lock) { checkHealth() }
        if (frames == 0L) Thread(::reportSizeLoop, "leqi-size-report").apply { isDaemon = true; start() }
        val ms = clock() - startedAt
        for (part in LeqiFrames.split(frame)) send(LeqiFrames.video(part, ms))
        frames++
        if (frames <= 3 || frames % 300 == 0L) log("乐骑：第 $frames 帧已发送（${frame.size} 字节）")
    }

    /** 视频口只有一个写者：编码线程、握手和尺寸报文线程串行写。 */
    private fun send(bytes: ByteArray) {
        val out: OutputStream?
        val socket: DatagramSocket?
        val target: InetAddress?
        synchronized(lock) {
            checkHealth()
            out = videoOut
            socket = udp
            target = remote
        }
        if (out != null) {
            synchronized(out) { out.write(bytes); out.flush() }
            return
        }
        if (socket == null || target == null) throw IOException("乐骑视频口未连接")
        if (bytes.size > LeqiFrames.MAX_DATAGRAM) {
            // 乐骑机车遇到这种帧会发送失败并断开；这里丢掉这一包，等下一帧
            if (dropped++ % 100 == 0L) log("乐骑：一包 ${bytes.size} 字节超过 UDP 上限，已丢弃（累计 $dropped 包）")
            return
        }
        synchronized(socket) { socket.send(DatagramPacket(bytes, bytes.size, target, params.videoPort)) }
    }

    private fun checkHealth() {
        failure?.let { throw it }
        if (closed || cancelled) throw IOException("乐骑会话已停止")
    }

    private fun fail(error: Exception) {
        synchronized(lock) {
            if (closed) return
            if (failure == null) {
                failure = IOException("乐骑会话结束：${error.message}", error)
                log("乐骑：会话结束：${error.message}")
            }
            lock.notifyAll()
        }
        closeSockets()
    }

    override fun cancel() {
        synchronized(lock) {
            cancelled = true
            lock.notifyAll()
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            lock.notifyAll()
        }
        closeSockets()
    }

    private fun closeSockets() {
        val sockets: List<AutoCloseable?>
        synchronized(lock) {
            sockets = listOf(video, udp, control)
            video = null; udp = null; control = null; videoOut = null
        }
        for (s in sockets) runCatching { s?.close() }
    }
}

/** 乐骑机车通用的参数；默认值即乐骑机车 2.0.7 的取值（docs/vehicles/leqi.md）。 */
data class LeqiParams(
    val controlPort: Int = 11113,
    val videoPort: Int = 11111,
    /** 手机 UDP 绑定的本机端口（乐骑机车和仪表视频口相同）。 */
    val udpLocalPort: Int = 11111,
    val controlConnectTimeoutMs: Int = 3_000,
    /** 控制口最多连几次（乐骑机车：失败后重连，第 7 次失败才报错）。 */
    val controlAttempts: Int = 7,
    /** 乐骑机车用系统默认的连接超时；这里给个上限，免得仪表不回时卡很久。 */
    val videoConnectTimeoutMs: Int = 4_000,
    /** 视频口收发缓冲区。 */
    val socketBufferBytes: Int = 512 * 1024,
    /** 开始投屏的重发间隔（乐骑机车连接页：1 秒）。 */
    val startResendMs: Long = 1_000,
    /** 乐骑机车一直重发、不设上限；这里到时就结束这次握手，交给会话的自动重试。 */
    val negotiateTimeoutMs: Long = 30_000,
    val sizeReportMs: Long = 2_000,
    /** 调试用：不看蓝牙特征，强制传输方式。 */
    val transport: LeqiFrames.Transport? = null,
)
