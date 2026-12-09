// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ShouquConnection.java 与 MirrorSession.runShouqu() / SQ 分支
// （上游 4e2ebf2；CarWithin 注明基于其 iOS v1.0.8 的 ShouquConnection / ShouquProtocol）。
// 握手时序、各端口的处理、尺寸核对和失败条件逐项保留；四种仪表的差别改成 [ShouquParams]。
package dev.motodeck.cluster.protocol.shouqu

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import dev.motodeck.cluster.protocol.ClusterProtocol.VideoSize
import dev.motodeck.cluster.protocol.pxc.PhoneInfo
import dev.motodeck.cluster.protocol.pxc.PxcFraming
import dev.motodeck.cluster.protocol.pxc.PxcIdentityStore
import dev.motodeck.cluster.protocol.shouqu.ShouquParams.Mode
import dev.motodeck.cluster.video.Avc
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 首驱仪表的三种画面方式（CarWithin 按 `StreamProfile` 的宽和编码判断，这里写成参数）。
 * 默认端口与等待时间就是 CarWithin 的值；本地端口可改，只为回环测试。
 */
data class ShouquParams(
    val mode: Mode,
    /** 仪表上报的高允许的范围；宽必须等于车辆配置的宽。 */
    val heights: IntRange,
    /** 10711 握手时核对仪表回显的本机身份（CarWithin 只对 4.3 寸做）。 */
    val verifyViewIdentity: Boolean = false,
    /** 仪表上接收投屏请求的端口。 */
    val helloPort: Int = 10930,
    /** 以下是手机监听、等仪表回连的端口。 */
    val controlPort: Int = 10922,
    val viewPort: Int = 10711,
    val imagePort: Int = 10710,
    val mediaPort: Int = 10921,
    val videoPort: Int = 10920,
    /** 投屏请求被接受后，等仪表回连齐全的上限。 */
    val readyTimeoutMs: Long = 20_000,
    /** 投屏请求连不上 / 超时最多试几次、每次间隔。 */
    val helloAttempts: Int = 4,
    val helloRetryMs: Long = 1_200,
    /** JPEG：画面不变时，至少隔这么久才把上一帧再给仪表一次。 */
    val jpegRefreshMs: Long = 1_000,
    /** JPEG 图像通道断开后，多久重发投屏请求、多久还没回连就判失败。 */
    val jpegReprobeMs: Long = 3_000,
    val jpegRecoverMs: Long = 12_000,
    /** SQ 拉帧：上一帧还没被仪表拿走时，新帧最多等这么久。 */
    val h264PullTimeoutMs: Long = 5_000,
) {
    enum class Mode(val label: String) {
        /** 4.3 寸、5 寸 JPEG：仪表从 10710 逐帧拉整张 JPEG。 */
        JPEG_PULL("JPEG 拉帧"),

        /** 5 寸 H.264：仪表从 10710 逐帧拉 H.264；控制帧用 SQ 格式（固定 tag）。 */
        H264_PULL("H.264 拉帧（SQ）"),

        /** 6.2 寸：仪表在 10921 报媒体配置，在 10920 收手机推的 H.264。 */
        H264_PUSH("H.264 推流"),
    }
}

/**
 * 首驱会话。时序：
 * 1. 手机先监听 10922（控制）、10711（视区），再按方式监听 10710（拉帧）或 10921 + 10920（推流）；
 * 2. 连仪表 10930 发投屏请求，仪表回 `status:true`；
 * 3. 仪表回连各端口：控制通道交换身份（RSA 加密的 HUID）并在 0x20000 后开始定时初始化与心跳，
 *    视区 / 媒体通道报尺寸，图像通道接上 —— 三件事都齐了 [start] 才返回协商出的尺寸。
 *
 * 只认 [ClusterRoute.remote] 回连的连接。[cancel] 和 [close] 只关 socket、不发报文（CarWithin 也不发告别报文）。
 */
class ShouquSession(
    private val route: ClusterRoute,
    private val params: ShouquParams,
    private val size: VideoSize,
    private val identityStore: PxcIdentityStore,
    private val phone: PhoneInfo,
    private val log: (String) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val wallClock: () -> Long = System::currentTimeMillis,
) : ClusterProtocol {
    private val h264 = params.mode != Mode.JPEG_PULL
    private val push = params.mode == Mode.H264_PUSH
    private val sq = params.mode == Mode.H264_PULL

    private val lock = Object()
    private val sockets = HashSet<Closeable>()
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "shouqu-timer").apply { isDaemon = true } }
    /** 控制通道就绪、尺寸协商完、图像（或推流）通道接上。 */
    private val ready = CountDownLatch(3)
    private val identityReady = CountDownLatch(1)
    private val stopped = CountDownLatch(1)

    @Volatile private var closed = false
    @Volatile private var failure: Exception? = null
    private var keys: KeyPair? = null
    private var phoneId = ""
    private var sequence = 0
    private var mediaHeight = 0
    private var huid: String? = null
    private var control: Socket? = null
    /** 拉帧时是当前 10710 连接，推流时是 10920 连接。 */
    private var image: Socket? = null
    private var imageSeen = false
    private var imageGeneration = 0
    private var configured = false
    private var pending: ByteArray? = null
    private var last: ByteArray? = null
    private var lastSentAt = Long.MIN_VALUE / 2
    private var framesSent = 0

    override fun start(): VideoSize {
        val remote = route.remote ?: throw IOException("缺少仪表地址：首驱需要先连上仪表热点或加入仪表的 Wi‑Fi 直连")
        identityStore.load(2048).let { keys = it.keys; phoneId = it.phoneId }
        listen(params.controlPort, remote)
        listen(params.viewPort, remote)
        if (push) {
            listen(params.mediaPort, remote)
            listen(params.videoPort, remote)
        } else listen(params.imagePort, remote)
        var attempt = 1
        while (true) {
            try {
                hello(remote)
                break
            } catch (e: IOException) {
                if (e !is ConnectException && e !is SocketTimeoutException) throw e
                if (attempt >= params.helloAttempts || closed) throw e
                attempt++
                if (stopped.await(params.helloRetryMs, TimeUnit.MILLISECONDS)) throw IOException("首驱会话已停止")
            }
        }
        log("首驱：仪表已接受投屏请求，等待回连（${params.mode.label}）")
        if (!ready.await(params.readyTimeoutMs, TimeUnit.MILLISECONDS))
            throw SocketTimeoutException("首驱仪表握手未完成（${params.readyTimeoutMs / 1000} 秒内没有回连齐全）")
        checkHealth()
        val height = synchronized(lock) { if (mediaHeight == 0) size.height else mediaHeight }
        log("首驱：仪表已协商 ${size.width}×$height")
        return VideoSize(size.width, height)
    }

    /** 连仪表 10930 发投屏请求；仪表回 0x70000011 且 `status` 为真才算接受。 */
    private fun hello(remote: Inet4Address) {
        val probe = track(Socket())
        try {
            route.bind?.invoke(probe)
            probe.bind(InetSocketAddress(route.local, 0))
            probe.connect(InetSocketAddress(remote, params.helloPort), 4000)
            probe.soTimeout = 4000
            probe.getOutputStream().write(ShouquFrames.hello())
            val reply = ShouquFrames.readControl(probe, sq, false)
            val accepted = try { JSONObject(reply.body).optBoolean("status") } catch (_: JSONException) { false }
            if (reply.command != 0x70000011 || !accepted) throw IOException("首驱仪表未接受投屏请求")
        } finally {
            synchronized(lock) { sockets.remove(probe) }
            runCatching { probe.close() }
        }
    }

    private fun listen(port: Int, remote: Inet4Address) {
        val server = track(ServerSocket())
        server.reuseAddress = true
        server.bind(InetSocketAddress(route.local, port))
        thread(name = "shouqu-listen-$port", isDaemon = true) {
            try {
                while (!closed) {
                    val incoming = server.accept()
                    if (incoming.inetAddress != remote) {
                        incoming.close()
                        continue
                    }
                    track(incoming)
                    incoming.tcpNoDelay = true
                    incoming.soTimeout = 15_000
                    thread(name = "shouqu-$port", isDaemon = true) { receive(incoming, port) }
                }
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    private fun receive(socket: Socket, port: Int) {
        try {
            when (port) {
                params.controlPort -> receiveControl(socket)
                params.viewPort -> receiveView(socket)
                params.imagePort -> receiveImage(socket)
                params.mediaPort -> receiveMedia(socket)
                params.videoPort -> holdVideo(socket)
            }
        } catch (e: Exception) {
            synchronized(lock) {
                if (port == params.imagePort && !h264) jpegDisconnected(socket, e)
                // 控制通道：仪表先连一次换身份再断开重连，只有正在用的那条断了才算失败
                else if (port != params.controlPort || control === socket) fail(e)
            }
        } finally {
            synchronized(lock) { sockets.remove(socket) }
            runCatching { socket.close() }
        }
    }

    // ---------------- 10922 控制 ----------------

    private fun receiveControl(socket: Socket) {
        var sentInfo = false
        while (!closed) {
            val m = ShouquFrames.readControl(socket, sq, h264)
            val id = m.id
            when (m.command) {
                0x10000, 0x10040, 0x70000000, 0x20110, 0x201e0 -> send(socket, m.command + 1, id, null)
                0x10010 -> {
                    val peer = JSONObject(m.body).optString("HUID")
                    val length = peer.toByteArray(Charsets.UTF_8).size
                    if (length == 0 || length > 128) throw IOException("首驱仪表身份无效")
                    val first = synchronized(lock) {
                        val known = huid
                        if (known != null && known != peer) throw IOException("首驱仪表身份变更")
                        huid = peer
                        identityReady.countDown()
                        known == null
                    }
                    if (first) send(socket, 0x70000020, id, null)
                    if (!sentInfo) {
                        val info = ShouquFrames.phoneInfo(peer, keys!!, phoneId, phone, wallClock())
                        send(socket, 0x10011, id, info.toString())
                        sentInfo = true
                    }
                }
                0x103e0 -> if (h264) send(socket, 0x103e1, id, null)
                0x10450 -> send(socket, 0x10451, id, ShouquFrames.timeReply(wallClock()))
                0x20000 -> {
                    send(socket, 0x20001, id, null)
                    synchronized(lock) {
                        if (control == null) {
                            control = socket
                            ready.countDown()
                            initialize(socket)
                        }
                    }
                }
                ACK, 0x70000001 -> {}
                else -> if ((m.command and 0xFFFF0000.toInt()) == 0x20000) send(socket, ACK, id, null)
            }
        }
    }

    /** 0x20000 之后按 CarWithin 的时间表发初始化消息，之后每秒一个心跳。 */
    private fun initialize(active: Socket) {
        try {
            schedule(active, 0, 0x204c0, "{\"state\":0,\"msg\":\"\"}")
            schedule(active, 500, 0x20490, "{\"status\":0}")
            schedule(active, 1300, 0x20020, "{\"height\":896,\"width\":414,\"mode\":2,\"displayRotation\":0}")
            schedule(active, 1900, 0x20210, "{\"sendPlayEvent\":false}")
            schedule(active, 1900, 0x201e0, "{\"status\":true}")
            schedule(active, 2900, 0x200e0, "{\"type\":1}")
            timer.scheduleAtFixedRate({ sendScheduled(active, 0x70000000, null) }, 1000, 1000, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            // 已关闭
        }
    }

    private fun schedule(socket: Socket, delayMs: Long, command: Int, body: String) {
        timer.schedule({ sendScheduled(socket, command, body) }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun sendScheduled(socket: Socket, command: Int, body: String?) {
        val identifier = synchronized(lock) { ++sequence }
        try {
            send(socket, command, identifier, body)
        } catch (e: IOException) {
            fail(e)
        }
    }

    private fun send(socket: Socket, command: Int, id: Int, body: String?) {
        val packet = ShouquFrames.control(sq, command, id, body)
        synchronized(socket) { socket.getOutputStream().write(packet) }
    }

    // ---------------- 10711 视区 ----------------

    private fun receiveView(socket: Socket) {
        val input = socket.getInputStream()
        val out = socket.getOutputStream()
        var accepted = false
        while (!closed) {
            val m = PxcFraming.readAuxiliary(input)
            val payload = m.payload
            if (payload.size > 4096) throw IOException("首驱视区消息过长")
            val token = if (sq) 0 else m.token
            when (m.command) {
                0x10 -> {
                    if (payload.size < 4) throw IOException("首驱媒体通道缺少握手字段")
                    if (sq) {
                        val b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
                        val w = b.short.toInt() and 0xFFFF
                        val h = b.short.toInt() and 0xFFFF
                        if (w != size.width || h !in params.heights) throw IOException("首驱 SQ 上报尺寸与车辆配置不符：${w}×$h")
                        negotiated(h, "首驱 SQ 投屏期间尺寸改变")
                    } else if (params.verifyViewIdentity) {
                        verifyViewIdentity(payload)
                    }
                    out.write(PxcFraming.auxiliary(0x11, token, ShouquFrames.viewHandshake(payload)))
                    accepted = true
                }
                0x60 -> {
                    if (!accepted) throw IOException("首驱视区未验证身份")
                    val view = JSONObject(String(payload, Charsets.UTF_8))
                    if (!h264) {
                        val area = view.getJSONObject("viewAreaConfig").getJSONArray("viewAreas").getJSONObject(0)
                        val w = area.getInt("width")
                        val h = area.getInt("height")
                        if (w != size.width || h !in params.heights) throw IOException("首驱上报尺寸与 JPEG 配置不符：${w}×$h")
                        negotiated(h, "首驱 JPEG 视区改变")
                    }
                    out.write(PxcFraming.auxiliary(0x61, token, ShouquFrames.VIEW_OK.toByteArray(Charsets.UTF_8)))
                    synchronized(lock) {
                        if (!configured && !push) {
                            configured = true
                            ready.countDown()
                        }
                    }
                }
                0x40, 0x70 -> out.write(PxcFraming.auxiliary(m.command + 1, token, null))
                else -> {}
            }
        }
    }

    private fun negotiated(height: Int, changed: String) = synchronized(lock) {
        if (mediaHeight != 0 && mediaHeight != height) throw IOException(changed)
        mediaHeight = height
    }

    private fun verifyViewIdentity(payload: ByteArray) {
        if (payload.size < 376 || !identityReady.await(4, TimeUnit.SECONDS)) throw IOException("首驱媒体通道缺少身份")
        val echoed = try {
            ShouquFrames.echoedIdentity(payload, keys!!)
        } catch (e: java.security.GeneralSecurityException) {
            throw IOException("首驱媒体通道身份校验失败（${e.message}）", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("首驱媒体通道身份校验失败（回显不是 Base64）", e)
        }
        val expected = synchronized(lock) { huid }
        if (expected == null || expected != echoed) throw IOException("首驱媒体通道身份校验失败")
    }

    // ---------------- 10921 媒体配置 + 10920 推流（6.2 寸） ----------------

    private fun receiveMedia(socket: Socket) {
        socket.soTimeout = 0
        val input = socket.getInputStream()
        while (!closed) {
            val r = PxcFraming.readAuxiliary(input)
            val response = when (r.command) {
                16 -> ShouquFrames.pushMediaReply(r.payload, size.width, params.heights)
                48 -> byteArrayOf(3, 0, 0, 0, 1, 0, 0, 0)
                64, 112 -> ByteArray(0)
                96 -> "{\"state\":0}".toByteArray(Charsets.UTF_8)
                else -> continue
            }
            socket.getOutputStream().write(PxcFraming.auxiliary(r.command + 1, r.token, response))
            if (r.command == 16) {
                negotiated(ShouquFrames.replyHeight(response), "首驱 H.264 媒体尺寸改变")
                synchronized(lock) {
                    if (!configured) {
                        configured = true
                        ready.countDown()
                    }
                }
            }
        }
    }

    /** 10920 只用第一条连接；占着它直到会话结束（帧由 [sendFrame] 直接写）。 */
    private fun holdVideo(socket: Socket) {
        synchronized(lock) {
            if (image != null) return
            image = socket
            ready.countDown()
            while (!closed) lock.wait()
        }
    }

    // ---------------- 10710 拉帧 ----------------

    private fun receiveImage(socket: Socket) {
        synchronized(lock) {
            if (image != null && h264) return
            val previous = image
            image = socket
            imageGeneration++
            previous?.let { runCatching { it.close() } }
            // 仪表换了一条拉帧连接（JPEG），先把最近一帧给它
            if (!h264 && pending == null) pending = last
            if (!imageSeen) {
                imageSeen = true
                ready.countDown()
            }
        }
        val input = socket.getInputStream()
        val out = socket.getOutputStream()
        while (!closed) {
            val request = PxcFraming.readAuxiliary(input)
            if (request.command != 0x72 || request.payload.isNotEmpty()) throw IOException("首驱拉帧请求格式无效")
            val frame = synchronized(lock) {
                var f: ByteArray? = null
                val now = clock()
                if (image === socket && configured && control != null) {
                    f = pending
                    if (!h264 && f == null && now - lastSentAt >= params.jpegRefreshMs) f = last
                    if (f != null) {
                        pending = null
                        lastSentAt = now
                        lock.notifyAll()
                    }
                }
                f
            }
            if (frame != null && !h264 && !ShouquFrames.isWholeJpeg(frame)) throw IOException("JPEG 帧不完整")
            out.write(ShouquFrames.imageResponse(frame))
            out.flush()
            if (frame != null) sent(frame)
        }
    }

    /** JPEG 拉帧连接断了：3 秒后重发投屏请求，12 秒内仪表没重新连上就判失败。调用时持有 [lock]。 */
    private fun jpegDisconnected(socket: Socket, error: Exception) {
        if (closed || image !== socket) return
        image = null
        val generation = imageGeneration
        log("首驱：JPEG 图像通道断开（${error.message}），等仪表重新拉帧")
        try {
            timer.schedule({
                if (waitingForJpeg(generation)) route.remote?.let { runCatching { hello(it) } }
            }, params.jpegReprobeMs, TimeUnit.MILLISECONDS)
            timer.schedule({
                synchronized(lock) {
                    if (waitingForJpeg(generation)) fail(IOException("首驱 JPEG 图像通道未恢复", error))
                }
            }, params.jpegRecoverMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            // 已关闭
        }
    }

    private fun waitingForJpeg(generation: Int) = synchronized(lock) { !closed && image == null && imageGeneration == generation }

    // ---------------- 送帧 ----------------

    override fun sendFrame(frame: ByteArray) {
        checkHealth()
        if (!h264) {
            // 不阻塞：交给仪表下一次拉；和上一帧相同、或超过仪表能收的大小就不换
            synchronized(lock) {
                if (frame.size <= ShouquFrames.MAX_JPEG_BYTES && !frame.contentEquals(last)) {
                    pending = frame
                    last = frame
                }
            }
            return
        }
        var f = frame
        if (Avc.startLength(f, 0) == 3) f = Avc.join(ByteArray(1), f)
        if (f.size <= 4 || f.size > ShouquFrames.MAX_H264_BYTES || Avc.startLength(f, 0) != 4)
            throw IOException("首驱 H.264 帧格式或长度无效（${f.size} 字节）")
        if (push) {
            val video = synchronized(lock) { checkHealth(); image } ?: throw IOException("首驱 10920 视频通道未连接")
            synchronized(video) {
                val out = video.getOutputStream()
                out.write(ShouquFrames.imageResponse(f))
                out.flush()
            }
            sent(f)
            return
        }
        synchronized(lock) {
            val deadline = clock() + params.h264PullTimeoutMs
            while (pending != null && !closed) {
                val remaining = deadline - clock()
                if (remaining <= 0) throw IOException("等待首驱仪表拉取视频帧超时")
                lock.wait(remaining)
            }
            checkHealth()
            pending = f
        }
    }

    private fun sent(frame: ByteArray) {
        val n = synchronized(lock) { ++framesSent }
        if (n <= 3 || n % 300 == 0) log("首驱：第 $n 帧已${if (push) "推送" else "被仪表拉走"}（${frame.size} 字节）")
    }

    // ---------------- 生命周期 ----------------

    private fun <T : Closeable> track(socket: T): T = synchronized(lock) {
        if (closed || sockets.size >= 24) {
            runCatching { socket.close() }
            throw IOException("首驱会话连接不可用")
        }
        sockets.add(socket)
        socket
    }

    private fun checkHealth() {
        failure?.let { throw IOException("首驱会话结束：${it.message}", it) }
        if (closed) throw IOException("首驱会话已停止")
    }

    private fun fail(error: Exception) = synchronized(lock) {
        if (!closed) {
            failure = error
            log("首驱：会话出错：${error.message}")
            shutdown()
        }
    }

    /** 只关 socket、叫醒所有等待，不发网络报文，可以在主线程调用。 */
    override fun cancel() = shutdown()

    override fun close() = shutdown()

    private fun shutdown() {
        synchronized(lock) {
            if (closed) return
            closed = true
            timer.shutdownNow()
            lock.notifyAll()
            for (s in sockets) runCatching { s.close() }
            sockets.clear()
            identityReady.countDown()
            while (ready.count > 0) ready.countDown()
            stopped.countDown()
        }
    }

    private companion object {
        val ACK = 0x80000010.toInt()
    }
}
