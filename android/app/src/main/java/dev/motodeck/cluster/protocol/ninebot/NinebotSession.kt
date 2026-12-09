// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：MirrorSession.java 的九号部分（`socket()`、`run()` 里的 UDP / KCP 分支、
// `runJpeg()`、`openJpegSockets()`）（上游 4e2ebf2 + #271~#280）。
// 时序与字节逐项保留；改动：三种画面方式成为参数 [NinebotParams.mode]；本地 / 仪表端口分开（便于回环测试）；
// 心跳、KCP 确认、更新放到一个后台线程里，编码循环只管送帧；时钟、SSRC、时间戳起点可注入；
// 4.3 寸等仪表回应有上限（上游一直等）。
package dev.motodeck.cluster.protocol.ninebot

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import dev.motodeck.cluster.video.Avc
import java.io.IOException
import java.net.BindException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.Random

/**
 * 九号仪表（手机加入仪表的 Wi‑Fi 直连组后，手机往仪表推 UDP）：
 * - [NinebotParams.Mode.H264_RTP]（5 寸）：没有握手，直接推；控制口每秒心跳，回应只记日志；
 * - [NinebotParams.Mode.H264_KCP]（7 寸）：控制口发心跳 0 和 BYE，仪表回 24 字节心跳带 KCP 会话号；之后视频报文经 KCP 可靠发送；
 * - [NinebotParams.Mode.JPEG_RTP]（4.3 寸）：每秒一个 `mpv` 心跳，收到本会话的有效回应才算就绪、才发画面；4 秒没有新回应算掉线。
 */
class NinebotSession(
    private val route: ClusterRoute,
    private val params: NinebotParams,
    private val size: ClusterProtocol.VideoSize,
    private val log: (String) -> Unit,
    private val status: (String) -> Unit = {},
    /** 单调时钟（毫秒）。 */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** 墙上时钟（毫秒），只用于 4.3 寸结束包里的 NTP 时间。 */
    private val wallClock: () -> Long = System::currentTimeMillis,
    random: Random = SecureRandom(),
) : ClusterProtocol {
    private val lock = Object()
    private var video: DatagramSocket? = null
    private var control: DatagramSocket? = null
    private var pump: Thread? = null
    private var closed = false
    /** [cancel] 只置这个、叫醒等待；关 socket、给仪表发结束报文留给 [close]（在会话的后台线程上）。 */
    private var cancelled = false
    private var failure: IOException? = null

    private val h264 = NinebotFrames.H264Packer()
    private val jpeg = NinebotFrames.JpegPacker(random.nextInt())
    private val jpegTimestampBase = random.nextInt().toLong() and 0xFFFFFFFFL
    private val heartbeat = NinebotJpegHeartbeat()
    private var kcp: Kcp? = null
    private var counter = 0
    private var began = 0L
    private var firstFrameAt = -1L
    private var lastJpegTimestamp = 0L
    private var frames = 0L
    private var replies = 0L

    override fun start(): ClusterProtocol.VideoSize {
        try {
            val remote = route.remote ?: throw IOException("连接层没有给出仪表地址，九号无法发送")
            // ClusterRoute.bind 只能绑 TCP socket；九号只走 Wi‑Fi 直连，不需要绑定网络
            if (route.bind != null) throw IOException("九号只支持 Wi‑Fi 直连，不支持需要绑定网络的连接方式")
            val v = socket(params.videoPort, remote, params.remoteVideoPort)
            val c = socket(params.controlPort, remote, params.remoteControlPort)
            began = clock()
            log("九号：UDP ${route.local.hostAddress}:${params.videoPort}/${params.controlPort} → ${remote.hostAddress}:${params.remoteVideoPort}/${params.remoteControlPort}（${params.mode.label}）")
            when (params.mode) {
                NinebotParams.Mode.H264_RTP -> {}
                NinebotParams.Mode.H264_KCP -> negotiateKcp(c, v)
                NinebotParams.Mode.JPEG_RTP -> status("等待九号仪表回应，请确认仪表已进入投屏模式…")
            }
            pump = Thread(::pumpLoop, "ninebot-pump").apply { isDaemon = true; start() }
            if (params.mode == NinebotParams.Mode.JPEG_RTP) awaitJpegReady()
            return size
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun socket(localPort: Int, remote: InetAddress, remotePort: Int): DatagramSocket {
        val s = DatagramSocket(null)
        synchronized(lock) {
            if (closed) { s.close(); checkHealth() }
            if (localPort == params.videoPort) video = s else control = s
        }
        try {
            s.bind(InetSocketAddress(route.local, localPort))
        } catch (e: BindException) {
            throw IOException("九号无法使用本机端口 $localPort：请先退出九号出行的投屏导航和其他投屏 App，再按「先连 MotoDeck、后开投屏导航」的顺序重试", e)
        }
        s.connect(remote, remotePort)
        s.soTimeout = RECEIVE_POLL_MS
        s.sendBufferSize = 256 * 1024
        return s
    }

    /** 7 寸：心跳 0 + BYE，等 3 秒内带会话号的回应。 */
    private fun negotiateKcp(control: DatagramSocket, video: DatagramSocket) {
        send(control, NinebotFrames.heartbeat(0))
        send(control, NinebotFrames.bye())
        val deadline = clock() + params.kcpNegotiateMs
        var conversation: Long? = null
        while (conversation == null && clock() < deadline) {
            checkHealth()
            val reply = receive(control) ?: continue
            if (reply.size == 24 && NinebotFrames.heartbeatReply(reply) == 0) conversation = NinebotFrames.kcpConversation(reply)
        }
        checkHealth()
        if (conversation == null) throw SocketTimeoutException("七寸未完成KCP会话协商，请检查仪表投屏模式")
        val k = Kcp(conversation) { packet, length -> video.send(DatagramPacket(packet, length)) }
        k.setNodelay(1, 10, 2, true)
        k.setMtu(1400)
        k.setWndSize(10240, 10240)
        synchronized(lock) { kcp = k }
        log("九号：七寸KCP协商完成：conv=$conversation，MTU1400，窗口10240")
    }

    private fun awaitJpegReady() {
        val deadline = clock() + params.readyTimeoutMs
        synchronized(lock) {
            while (true) {
                checkHealth()
                if (heartbeat.state(clock()) == NinebotJpegHeartbeat.State.READY) break
                val remaining = deadline - clock()
                if (remaining <= 0) throw SocketTimeoutException("等不到九号仪表回应，请确认仪表已进入投屏模式")
                lock.wait(minOf(remaining, 100))
            }
        }
        log("九号：4.3 寸仪表已回应，开始发送画面")
    }

    /** 后台：心跳收发、KCP 确认与更新。出错记下来，由 [sendFrame] / [start] 抛出。 */
    private fun pumpLoop() {
        var nextBeat = if (params.mode == NinebotParams.Mode.JPEG_RTP) began else began + 1000
        try {
            while (true) {
                synchronized(lock) { if (closed || cancelled) return }
                val c = control ?: return
                val now = clock()
                if (now >= nextBeat) {
                    beat(c, now)
                    nextBeat = now + 1000
                }
                for (n in 0 until 8) {
                    val reply = receive(c) ?: break
                    handleReply(reply)
                }
                kcpTick()
                if (params.mode == NinebotParams.Mode.JPEG_RTP &&
                    synchronized(lock) { heartbeat.state(clock()) } == NinebotJpegHeartbeat.State.LOST
                ) throw IOException("九号 4.3 寸仪表已停止回应，投屏已结束")
            }
        } catch (e: IOException) {
            shutdown(e)
        } catch (_: InterruptedException) {
            // 停止时被打断
        } catch (e: RuntimeException) {
            shutdown(IOException("九号会话出错：${e.message}", e))
        }
    }

    private fun beat(c: DatagramSocket, now: Long) {
        if (params.mode == NinebotParams.Mode.JPEG_RTP) {
            val id = counter++
            if (send(c, NinebotFrames.jpegHeartbeat(id))) synchronized(lock) { heartbeat.sent(id, now) }
        } else {
            send(c, NinebotFrames.heartbeat(++counter))
        }
    }

    private fun handleReply(reply: ByteArray) {
        val id = NinebotFrames.heartbeatReply(reply)
        if (params.mode == NinebotParams.Mode.JPEG_RTP) {
            val delay = synchronized(lock) { heartbeat.receive(id, clock()).also { lock.notifyAll() } }
            if (delay >= 0 && ++replies == 1L) log("九号：收到有效心跳回应 #$id，往返 ${delay}ms")
        } else if (id >= 0) {
            if (++replies == 1L || replies % 60 == 0L) log("九号：心跳 #$id 回应（共 $replies 次）")
        } else {
            log("九号：控制口收到 ${reply.size}B ${NinebotFrames.hex(reply, 48)}")
        }
    }

    /** 7 寸：收视频口上的 KCP 确认、推进重传。 */
    private fun kcpTick() {
        val v = video ?: return
        synchronized(lock) { kcp } ?: return
        for (n in 0 until 16) {
            val ack = receive(v, poll = false) ?: break
            synchronized(lock) { kcp?.input(ack) }
        }
        synchronized(lock) {
            val k = kcp ?: return
            k.update(clock())
            if (k.state < 0) throw IOException("九号七寸 KCP 确认超时")
            lock.notifyAll()
        }
    }

    override fun sendFrame(frame: ByteArray) {
        val v = synchronized(lock) { checkHealth(); video } ?: throw IOException("九号视频口未打开")
        val now = clock()
        when (params.mode) {
            NinebotParams.Mode.JPEG_RTP -> {
                // 上游：仪表没确认在线时不发画面
                if (synchronized(lock) { heartbeat.state(now) } != NinebotJpegHeartbeat.State.READY) return
                lastJpegTimestamp = (jpegTimestampBase + now - began) and 0xFFFFFFFFL
                jpeg.sendFrame(frame, lastJpegTimestamp) { p -> send(v, p) }
            }
            NinebotParams.Mode.H264_RTP -> h264.sendFrame(frame, timestamp(now), Avc.hasNal(frame, 5), params.repeatKeyFrames) { p ->
                if (!send(v, p)) throw IOException("九号仪表端口不可达")
            }
            NinebotParams.Mode.H264_KCP -> {
                awaitKcpWindow()
                synchronized(lock) {
                    val k = kcp ?: throw IOException("九号 KCP 未建立")
                    h264.sendFrame(frame, timestamp(now), Avc.hasNal(frame, 5), params.repeatKeyFrames) { p -> k.send(p) }
                    k.update(clock())
                }
            }
        }
        frames++
        if (frames <= 3 || frames % 300 == 0L) log("九号：第 $frames 帧已发送（${frame.size} 字节）")
    }

    /** 毫秒，从第一帧算起。 */
    private fun timestamp(now: Long): Long {
        if (firstFrameAt < 0) firstFrameAt = now
        return now - firstFrameAt
    }

    /** 上游在 KCP 待确认 ≥256 段时不再喂编码器；这里阻塞送帧，有上限。 */
    private fun awaitKcpWindow() {
        val deadline = clock() + params.kcpBackpressureMs
        synchronized(lock) {
            while ((kcp?.waitSnd() ?: 0) >= KCP_QUEUE_LIMIT) {
                checkHealth()
                val remaining = deadline - clock()
                if (remaining <= 0) throw SocketTimeoutException("九号七寸 KCP 积压过多，仪表没有确认")
                lock.wait(minOf(remaining, 10))
            }
            checkHealth()
        }
    }

    /** 发一个包；4.3 寸遇到端口暂时不可达时返回 false（上游视为暂时性错误），其余错误抛出。 */
    private fun send(socket: DatagramSocket, packet: ByteArray): Boolean = try {
        socket.send(DatagramPacket(packet, packet.size))
        true
    } catch (e: PortUnreachableException) {
        if (params.mode != NinebotParams.Mode.JPEG_RTP) throw e
        false
    }

    private fun receive(socket: DatagramSocket, poll: Boolean = true): ByteArray? {
        val packet = DatagramPacket(ByteArray(2048), 2048)
        return try {
            socket.receive(packet)
            packet.data.copyOf(packet.length)
        } catch (_: SocketTimeoutException) {
            null
        } catch (e: PortUnreachableException) {
            if (params.mode != NinebotParams.Mode.JPEG_RTP) throw e
            if (poll) Thread.sleep(RECEIVE_POLL_MS.toLong())
            null
        } catch (e: IOException) {
            checkHealth()
            throw e
        }
    }

    private fun checkHealth() {
        synchronized(lock) {
            failure?.let { throw it }
            if (closed || cancelled) throw IOException("九号会话已关闭")
        }
    }

    /** 结束正在进行的等待（4.3 寸等回应、7 寸协商与积压）；不发网络报文，可在主线程调用。 */
    override fun cancel() {
        synchronized(lock) {
            cancelled = true
            lock.notifyAll()
        }
    }

    override fun close() = shutdown(null)

    private fun shutdown(error: IOException?) {
        val v: DatagramSocket?
        val c: DatagramSocket?
        val ready: Boolean
        synchronized(lock) {
            if (closed) return
            closed = true
            failure = error
            v = video; c = control
            video = null; control = null
            ready = heartbeat.state(clock()) == NinebotJpegHeartbeat.State.READY
            lock.notifyAll()
        }
        error?.let { log("九号：会话结束：${it.message}") }
        // 告诉仪表结束：5 / 7 寸发 BYE；4.3 寸在线时发 SR + BYE
        if (c != null) {
            val goodbye = when (params.mode) {
                NinebotParams.Mode.JPEG_RTP -> if (ready) jpeg.bye(lastJpegTimestamp, wallClock()) else null
                else -> NinebotFrames.bye()
            }
            if (goodbye != null) runCatching { c.send(DatagramPacket(goodbye, goodbye.size)) }
        }
        c?.close()
        v?.close()
        pump?.takeIf { it !== Thread.currentThread() }?.interrupt()
    }

    private companion object {
        const val RECEIVE_POLL_MS = 5
        const val KCP_QUEUE_LIMIT = 256
    }
}

/** 九号的参数；默认值即 CarWithin 实测值。 */
data class NinebotParams(
    val mode: Mode,
    val videoPort: Int = 5012,
    val controlPort: Int = 5013,
    /** 仪表端口，CarWithin 与本地端口相同；单独列出只为回环测试。 */
    val remoteVideoPort: Int = videoPort,
    val remoteControlPort: Int = controlPort,
    /** 关键帧发两遍（新序号、同样数据）；CarWithin 仪表输出一直是 false。 */
    val repeatKeyFrames: Boolean = false,
    /** 4.3 寸等第一个有效心跳回应的上限（上游一直等）。 */
    val readyTimeoutMs: Long = 30_000,
    val kcpNegotiateMs: Long = 3_000,
    /** 7 寸 KCP 积压时送帧最多等多久。 */
    val kcpBackpressureMs: Long = 5_000,
) {
    enum class Mode(val label: String) {
        H264_RTP("H.264 / RTP"),
        H264_KCP("H.264 / KCP"),
        JPEG_RTP("JPEG / RTP"),
    }
}
