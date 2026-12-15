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
import java.nio.charset.StandardCharsets

/**
 * 乐骑机车通用（尔雅方案，手机已建好 Wi‑Fi、仪表已加入），照乐骑机车 2.0.7 连接页的做法：
 * 1. 仪表有 `aaa9` 特征时先连控制口 11113（3 秒超时，失败立即重连，第 7 次失败报错）；
 * 2. 视频口 11111：仪表有 `aaaa` 特征走 TCP，否则本机也用 11111 口走 UDP；
 * 3. 每秒发一次开始投屏 0x04（当时的手机屏幕短边、长边，上限 2560），直到仪表回 `OK`；
 * 4. 收到 `OK` 后 0.5 秒按其中的横屏宽高和帧率开始编码；之后每收到一次 `OK`，都隔 0.5 秒按新参数重建编码器；
 * 5. 编码器的每段输出一个视频报文，时间戳从最近一次发开始投屏算起；出第一帧起每 2 秒发尺寸报文 0x06（手机屏幕高、宽）；
 * 6. 所有报文排进一个发送队列，积压超过 30 包时只放行带 IDR 的报文，放行后恢复。
 * 手机不发结束报文，关连接即结束；控制口只收不发，读不到也不影响投屏。
 *
 * **有意照搬、不要「改进」的地方**（见 docs/vehicles/leqi.md）：开始投屏重发和 TCP 视频口连接都不设超时；
 * 视频报文不拆包、不按 UDP 上限丢包（超限就发送失败、断开）；积压时只放行带 IDR 的报文；控制口读不到数据不重连也不断开。
 * 乐骑机车会崩溃或卡住的地方（`OK` 不完整、尺寸或帧率不可用、本机 UDP 口被占用、IDR 判断越界）抛 [ClusterProtocol.Fatal] 结束，
 * 其余断开交给会话从头重连（[dev.motodeck.cluster.vehicle.RetrySpec.relink]），和乐骑机车一样不设次数上限。
 */
class LeqiSession(
    private val route: ClusterRoute,
    private val params: LeqiParams,
    /** 手机屏幕（像素，`DisplayMetrics.widthPixels` / `heightPixels`），每次发开始投屏和尺寸报文时现取。 */
    private val phone: () -> ClusterProtocol.VideoSize,
    /** 记住「头 60 个报文总长 × 3」，下次 TCP 视频口用作收发缓冲区（乐骑机车也存在本机）。 */
    private val bufferStore: BufferStore,
    private val log: (String) -> Unit,
    private val status: (String) -> Unit = {},
    /** 单调时钟（毫秒）。 */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** 仪表回第一个 `OK` 时（在读线程上）调用：乐骑机车从这时起不再因蓝牙断开而重连。 */
    private val onFirstOk: () -> Unit = {},
) : ClusterProtocol {
    interface BufferStore {
        /** 0 表示还没有记录。 */
        fun load(): Int
        fun save(bytes: Int)
    }

    private val lock = Object()
    private var control: Socket? = null
    private var video: Socket? = null
    private var videoOut: OutputStream? = null
    private var udp: DatagramSocket? = null
    private var remote: InetAddress? = null
    private var capability: KoveTcpFrames.Capability? = null
    /** 之后每个 `OK`：到点（收到后 [LeqiParams.okSettleMs]）按收到的顺序交给编码循环重建编码器。 */
    private val restarts = ArrayDeque<Pair<Long, KoveTcpFrames.Capability>>()
    private var failure: IOException? = null
    private var cancelled = false
    private var closed = false
    /** 最近一次发开始投屏的时刻，视频时间戳从这里算。 */
    @Volatile private var startedAt = 0L
    private var frames = 0L
    private var ignoredReplies = 0

    /** 发送队列（开始投屏、尺寸、视频共用），由 [lock] 保护。 */
    private val queue = ArrayDeque<ByteArray>()
    private var backlogged = false
    private var droppedPackets = 0L
    private var sampledPackets = 0
    private var sampledBytes = 0

    val transport: LeqiFrames.Transport = params.transport ?: LeqiFrames.Transport.of(route.features)

    override fun start(): ClusterProtocol.VideoSize {
        try {
            val target = route.remote ?: throw ClusterProtocol.Fatal("连接层没有给出仪表地址，乐骑仪表无法连接")
            remote = target
            log("乐骑：仪表传输方式 ${transport.label}")
            status("正在协商乐骑仪表…")
            if (transport.control) connectControl(target)
            if (transport.tcpVideo) openTcpVideo(target) else openUdpVideo()
            Thread(::sendLoop, "leqi-send").apply { isDaemon = true; start() }
            val cap = negotiate()
            pause(params.okSettleMs)
            return encoding(cap)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    /** 乐骑机车照 `OK` 的横屏宽高和帧率建编码器；尺寸为 0 或帧率不大于 0 时它会出错，这里结束会话。 */
    private fun encoding(cap: KoveTcpFrames.Capability): ClusterProtocol.VideoSize {
        if (cap.c <= 0 || cap.d <= 0 || cap.fps <= 0) {
            throw ClusterProtocol.Fatal("乐骑仪表上报的编码参数无法使用（横屏 ${cap.c}×${cap.d}，${cap.fps}fps）")
        }
        log("乐骑：按仪表横屏尺寸编码 ${cap.c}×${cap.d} @ ${cap.fps}fps")
        return ClusterProtocol.VideoSize(cap.c, cap.d, cap.fps)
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
                s.connect(InetSocketAddress(target, params.controlPort), params.controlConnectTimeoutMs)
                log("乐骑：控制口已连接 ${target.hostAddress}:${params.controlPort}（第 $attempt 次）")
                Thread({ controlLoop(s) }, "leqi-control").apply { isDaemon = true; start() }
                return
            } catch (e: IOException) {
                runCatching { s.close() }
                synchronized(lock) { checkHealth() }
                last = e
                log("乐骑：控制口第 $attempt 次连接失败：${e.message}")
            }
        }
        throw ClusterProtocol.Fatal("仪表控制口连续 ${params.controlAttempts} 次连不上，请重启仪表后再试", last)
    }

    /**
     * 控制口：两个字节一读，是 `EY` 就按大端长度读完 JSON 和附加数据并记下 `fun`，不是就丢掉这两个字节。
     * 读出错或仪表关了连接只停止读取，投屏照常（乐骑机车也不因此断开）。
     */
    private fun controlLoop(socket: Socket) {
        try {
            val input = DataInputStream(socket.getInputStream())
            while (true) {
                synchronized(lock) { if (closed) return }
                val first = input.readUnsignedByte()
                val second = input.readUnsignedByte()
                if (first != 0x45 || second != 0x59) continue
                val length = input.readInt()
                val extra = input.readInt()
                if (length < 0 || length > KoveTcpFrames.MAX_CONTROL_JSON || extra < 0 || extra > KoveTcpFrames.MAX_PAYLOAD) {
                    throw IOException("控制帧长度无效")
                }
                val json = ByteArray(length).also { input.readFully(it) }
                input.readFully(ByteArray(extra))
                val event = runCatching { JSONObject(String(json, StandardCharsets.UTF_8)).optString("fun") }.getOrDefault("")
                log("乐骑：控制口事件 ${event.ifEmpty { "（无 fun）" }}")
            }
        } catch (e: Exception) {
            synchronized(lock) { if (closed) return }
            log("乐骑：控制口不再有数据（${e.message}），投屏不受影响")
        }
    }

    private fun openTcpVideo(target: InetAddress) {
        val s = Socket()
        synchronized(lock) {
            if (closed || cancelled) { s.close(); checkHealth() }
            video = s
        }
        route.bind?.invoke(s)
        // 和乐骑机车一样不设连接超时；停止时关掉 socket 即可打断
        s.connect(InetSocketAddress(target, params.videoPort))
        val remembered = bufferStore.load()
        val buffer = if (remembered != 0) remembered else params.socketBufferBytes
        s.sendBufferSize = buffer
        s.receiveBufferSize = buffer
        s.keepAlive = true
        s.tcpNoDelay = true
        s.reuseAddress = true
        synchronized(lock) { checkHealth(); videoOut = s.getOutputStream() }
        log("乐骑：TCP 视频口已连接 ${target.hostAddress}:${params.videoPort}，缓冲区 $buffer 字节")
        reader("leqi-video") {
            val input = DataInputStream(s.getInputStream())
            while (true) {
                synchronized(lock) { if (closed) return@reader }
                val reply = ByteArray(LeqiFrames.REPLY)
                input.readFully(reply)
                onReply(reply, reply.size)
            }
        }
    }

    private fun openUdpVideo() {
        val s = DatagramSocket(null)
        synchronized(lock) {
            if (closed || cancelled) { s.close(); checkHealth() }
            udp = s
        }
        try {
            s.bind(InetSocketAddress(params.udpLocalPort))
        } catch (e: IOException) {
            throw ClusterProtocol.Fatal("本机 UDP ${params.udpLocalPort} 口被占用，无法和乐骑仪表通信", e)
        }
        s.receiveBufferSize = params.socketBufferBytes
        s.sendBufferSize = params.socketBufferBytes
        log("乐骑：UDP 视频口 本机 ${s.localPort} → 仪表 ${params.videoPort}")
        // 乐骑机车收 UDP 出错时只停止接收，不断开
        Thread({
            try {
                val buffer = ByteArray(LeqiFrames.UDP_RECEIVE)
                while (true) {
                    synchronized(lock) { if (closed) return@Thread }
                    val packet = DatagramPacket(buffer, buffer.size)
                    s.receive(packet)
                    onReply(packet.data.copyOfRange(packet.offset, packet.offset + packet.length), packet.length)
                }
            } catch (e: Exception) {
                synchronized(lock) { if (closed) return@Thread }
                log("乐骑：UDP 视频口停止接收（${e.message}）")
            }
        }, "leqi-video").apply { isDaemon = true; start() }
    }

    /** 不足 12 字节的回包丢掉；`OK` 开头的是能力报告，其他忽略。 */
    private fun onReply(reply: ByteArray, length: Int) {
        if (length < 12 || !LeqiFrames.isOk(reply, length)) {
            if (ignoredReplies++ < 3) log("乐骑：忽略仪表回包 ${KoveTcpFrames.hex(reply, minOf(length, 16))}")
            return
        }
        if (length < LeqiFrames.REPLY) {
            fail(ClusterProtocol.Fatal("乐骑仪表的 OK 回包不完整（$length 字节）"))
            return
        }
        val cap = LeqiFrames.capability(reply)
        log("乐骑：仪表回 OK：竖屏 ${cap.a}×${cap.b}，横屏 ${cap.c}×${cap.d}，${cap.fps}fps，码率 ${cap.tail}kbps")
        val first = synchronized(lock) {
            if (closed) return
            if (capability == null) {
                capability = cap
                lock.notifyAll()
                true
            } else {
                // 乐骑机车每收到一次 OK 都隔 0.5 秒按新参数重建编码器
                restarts.addLast(clock() + params.okSettleMs to cap)
                false
            }
        }
        if (first) onFirstOk()
    }

    /** 编码循环每轮都会调用：会话已出错就在这里抛出，不必等下一帧；到点的 `OK` 按顺序取出一个。 */
    override fun restartWanted(): ClusterProtocol.VideoSize? {
        val cap = synchronized(lock) {
            checkHealth()
            val due = restarts.firstOrNull()?.takeIf { clock() >= it.first } ?: return null
            restarts.removeFirst()
            due.second
        }
        return try {
            encoding(cap)
        } catch (e: IOException) {
            fail(e)
            throw e
        }
    }

    /** 每隔 [LeqiParams.startResendMs] 发一次开始投屏，直到收到 `OK`；不设上限。 */
    private fun negotiate(): KoveTcpFrames.Capability {
        while (true) {
            synchronized(lock) {
                checkHealth()
                capability?.let { return it }
            }
            val screen = phone()
            startedAt = clock()
            enqueue(LeqiFrames.start(screen.width, screen.height))
            synchronized(lock) {
                val until = clock() + params.startResendMs
                while (capability == null && !closed && !cancelled && failure == null) {
                    val remaining = until - clock()
                    if (remaining <= 0) break
                    lock.wait(remaining)
                }
            }
        }
    }

    private fun pause(ms: Long) {
        val until = clock() + ms
        synchronized(lock) {
            while (!closed && !cancelled && failure == null) {
                val remaining = until - clock()
                if (remaining <= 0) break
                lock.wait(remaining)
            }
            checkHealth()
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
        try {
            while (true) {
                val screen = phone()
                enqueue(LeqiFrames.size(screen.width, screen.height))
                val next = clock() + params.sizeReportMs
                synchronized(lock) {
                    while (!closed && !cancelled && failure == null && clock() < next) lock.wait(maxOf(1, next - clock()))
                    if (closed || cancelled || failure != null) return
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: IOException) {
            fail(e)
        }
    }

    override fun sendFrame(frame: ByteArray) {
        synchronized(lock) { checkHealth() }
        if (frames == 0L) Thread(::reportSizeLoop, "leqi-size-report").apply { isDaemon = true; start() }
        try {
            enqueue(LeqiFrames.video(frame, clock() - startedAt))
        } catch (e: IOException) {
            fail(e)
            throw e
        }
        frames++
        if (frames <= 3 || frames % 300 == 0L) log("乐骑：第 $frames 段已排队（${frame.size} 字节）")
    }

    /**
     * 排进发送队列。头 60 个报文的总长 × 3 记下来，下次 TCP 视频口用作缓冲区；
     * 队列里已有超过 [LeqiParams.backlogLimit] 包时进入积压，只放行带 IDR 的报文，放行一个后恢复。
     */
    private fun enqueue(packet: ByteArray) {
        var remember = 0
        try {
            synchronized(lock) {
                if (closed) return
                if (sampledPackets < params.sampledPackets) {
                    sampledPackets++
                    sampledBytes += packet.size
                    if (sampledPackets == params.sampledPackets) remember = sampledBytes * 3
                }
                if (queue.size > params.backlogLimit) backlogged = true
                if (!backlogged) {
                    queue.addLast(packet)
                } else if (LeqiFrames.carriesIdr(packet)) {
                    queue.addLast(packet)
                    backlogged = false
                } else if (droppedPackets++ % 100 == 0L) {
                    log("乐骑：发送积压，丢弃到下一个关键帧（累计 $droppedPackets 包）")
                }
                lock.notifyAll()
            }
        } finally {
            if (remember != 0) bufferStore.save(remember)
        }
    }

    /** 唯一的写者：按顺序取队列发出；发送出错结束会话（乐骑机车同样断开）。 */
    private fun sendLoop() {
        try {
            while (true) {
                val packet: ByteArray
                synchronized(lock) {
                    while (queue.isEmpty() && !closed && failure == null) lock.wait(params.sendIdleMs)
                    if (closed || failure != null) return
                    packet = queue.removeFirst()
                }
                send(packet)
            }
        } catch (e: IOException) {
            fail(e)
        } catch (_: InterruptedException) {
        }
    }

    private fun send(bytes: ByteArray) {
        val out: OutputStream?
        val socket: DatagramSocket?
        val target: InetAddress?
        synchronized(lock) {
            out = videoOut
            socket = udp
            target = remote
        }
        if (out != null) {
            out.write(bytes)
            out.flush()
            return
        }
        if (socket == null || target == null) throw IOException("乐骑视频口未连接")
        socket.send(DatagramPacket(bytes, bytes.size, target, params.videoPort))
    }

    private fun checkHealth() {
        failure?.let { throw it }
        if (closed || cancelled) throw IOException("乐骑会话已停止")
    }

    private fun fail(error: Exception) {
        synchronized(lock) {
            if (closed) return
            if (failure == null) {
                val reason = "乐骑会话结束：${error.message}"
                failure = if (error is ClusterProtocol.Fatal) ClusterProtocol.Fatal(reason, error) else IOException(reason, error)
                log("乐骑：会话结束：${error.message}")
            }
            queue.clear()
            lock.notifyAll()
        }
        closeSockets()
    }

    /** 停止：视频口不设连接超时，所以连同 socket 一起关，免得卡在连接上。 */
    override fun cancel() {
        synchronized(lock) {
            cancelled = true
            lock.notifyAll()
        }
        closeSockets()
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            queue.clear()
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

/** 乐骑机车通用的参数；默认值即乐骑机车 2.0.7 连接页的取值（docs/vehicles/leqi.md）。 */
data class LeqiParams(
    val controlPort: Int = 11113,
    val videoPort: Int = 11111,
    /** 手机 UDP 绑定的本机端口（乐骑机车和仪表视频口相同；测试里改成 0）。 */
    val udpLocalPort: Int = 11111,
    val controlConnectTimeoutMs: Int = 3_000,
    /** 控制口连接次数：失败立即重连，第 7 次失败报错。 */
    val controlAttempts: Int = 7,
    /** 视频口收发缓冲区（TCP 还没记下「头 60 包 × 3」时、以及 UDP）。 */
    val socketBufferBytes: Int = 512 * 1024,
    /** 开始投屏的发送间隔。 */
    val startResendMs: Long = 1_000,
    /** 收到 `OK` 到开始（重新）编码的间隔。 */
    val okSettleMs: Long = 500,
    val sizeReportMs: Long = 2_000,
    /** 队列里超过这么多包就进入积压。 */
    val backlogLimit: Int = 30,
    /** 统计头多少个报文的总长，用来定下次的 TCP 缓冲区。 */
    val sampledPackets: Int = 60,
    /** 发送线程队列空时的等待（乐骑机车每 10ms 看一次）。 */
    val sendIdleMs: Long = 10,
    /** 调试用：不看蓝牙特征，强制传输方式。 */
    val transport: LeqiFrames.Transport? = null,
)
