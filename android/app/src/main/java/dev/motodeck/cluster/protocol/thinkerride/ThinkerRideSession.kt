// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ThinkerRideConnection.java 与 MirrorSession.java 的 ThinkerRide 部分
// （上游 4e2ebf2 + #271~#280），CarWithin 又移植自 MOTO-HUB ThinkerRideTransport.kt（16b14b8）：
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors（AGPL-3.0）。
// 两种模式统一主动请求版本和产品形态；端口和等待时长可配置；蓝牙在连接层处理。
package dev.motodeck.cluster.protocol.thinkerride

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import dev.motodeck.cluster.video.Avc
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 三个端口独立监听。控制握手通过且视频已接入即可投屏，蓝牙及镜像端口不参与放行。 */
class ThinkerRideSession(
    private val route: ClusterRoute,
    private val params: ThinkerRideParams,
    private val size: ClusterProtocol.VideoSize,
    private val log: (String) -> Unit,
    /** 需要骑手在仪表上操作时给用户看的状态。 */
    private val status: (String) -> Unit = {},
) : ClusterProtocol {
    private val lock = Object()
    private val sockets = ArrayList<Closeable>()
    private val channels = Executors.newScheduledThreadPool(6)
    private val deadlines = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    /** 仪表地址：连仪表 Wi‑Fi 时事先不知道，取第一条回连的地址，之后三条通道都必须来自它。 */
    private var peer: InetAddress? = route.remote
    private var video: OutputStream? = null
    private var started = false
    private var recovery: ScheduledFuture<*>? = null
    private var outputSize = size
    private var headerSent = false
    private var negotiated = false
    private var closed = false
    private var failure: IOException? = null
    private var keyFrameSeen = false
    private var framesSent = 0L

    override fun start(): ClusterProtocol.VideoSize {
        try {
            // 这些监听只在本机地址上收、经接受的 socket 回写，不需要 Network.bindSocket
            val control = listen(params.controlPort)
            val mirror = listen(params.mirrorPort)
            val media = listen(params.videoPort)
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(params.readyTimeoutMs)
            synchronized(lock) {
                checkHealth()
                channels.execute { handle(control, params.controlPort) }
                channels.execute { handle(mirror, params.mirrorPort) }
                channels.execute { handle(media, params.videoPort) }
            }
            val ports = "${params.controlPort}/${params.mirrorPort}/${params.videoPort}"
            log("ThinkerRide：已监听 $ports，等待仪表回连")
            status("等待仪表回连，请保持热点连接并在仪表上开启投屏…")
            synchronized(lock) {
                while (true) {
                    checkHealth()
                    if (negotiated && video != null) {
                        started = true
                        break
                    }
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0) {
                        val missing = listOfNotNull(
                            "控制握手".takeUnless { negotiated }, "视频".takeIf { video == null },
                        ).joinToString("、")
                        throw SocketTimeoutException("等待仪表回连超时（缺少$missing），请检查仪表热点和投屏页面")
                    }
                    TimeUnit.NANOSECONDS.timedWait(lock, remaining)
                }
            }
            log("ThinkerRide：控制和视频已就绪，推送 ${outputSize.width}×${outputSize.height}")
            return outputSize
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun listen(port: Int): ServerSocket {
        val listener = ServerSocket()
        synchronized(lock) {
            if (closed) { listener.close(); checkHealth() }
            sockets.add(listener)
        }
        listener.reuseAddress = true
        try {
            listener.bind(InetSocketAddress(route.local, port))
            return listener
        } catch (e: BindException) {
            throw IOException("ThinkerRide 无法监听 ${route.local.hostAddress}:$port：请先退出官方 App、CarWithin 等其他投屏 App", e)
        }
    }

    private fun accept(listener: ServerSocket): Socket {
        while (true) {
            val socket = listener.accept()
            synchronized(lock) {
                if (!closed && (peer == null || peer == socket.inetAddress)) {
                    peer = socket.inetAddress
                    sockets.add(socket)
                    return socket
                }
            }
            socket.close()
            checkHealth()
        }
    }

    /** 某条连接断开后只重等该端口。旧视频连接上的关键帧不能用于新连接。 */
    private fun handle(listener: ServerSocket, port: Int) {
        try {
            while (true) {
                checkHealth()
                val socket = accept(listener)
                try {
                    socket.tcpNoDelay = true
                    val output = socket.getOutputStream()
                    log("ThinkerRide：端口 $port 已接入")
                    when (port) {
                        params.controlPort -> control(socket, output)
                        params.mirrorPort -> {
                            val pulse = schedule(socket, 10, 450) { write(output, ThinkerRideFrames.KEEPALIVE) }
                            try { readPulse(socket) } finally { pulse.cancel(false) }
                        }
                        else -> stream(socket, output)
                    }
                } catch (e: ThinkerRideFrames.Inactive) {
                    shutdown(e)
                    return
                } catch (_: IOException) {
                    checkHealth()
                    log("ThinkerRide：端口 $port 断开，等待该通道重新接入")
                } finally {
                    runCatching { socket.close() }
                    synchronized(lock) {
                        sockets.remove(socket)
                        if (port == params.controlPort) negotiated = false
                        if (port == params.videoPort) video = null
                        if (port != params.mirrorPort) {
                            keyFrameSeen = false
                            connectionChanged()
                        }
                    }
                }
            }
        } catch (e: IOException) {
            shutdown(e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            shutdown(IOException("ThinkerRide 会话中断", e))
        }
    }

    /** 在 lock 中调用。重新接入沿用当前会话尺寸；重建时等待编码器的下一个 IDR。 */
    private fun connectionChanged() {
        if (closed) return
        lock.notifyAll()
        if (!started) return
        if (negotiated && video != null) {
            recovery?.cancel(false)
            recovery = null
            status("投屏中 · ${outputSize.width}×${outputSize.height}")
        } else if (recovery == null) {
            status("等待仪表重新接入…")
            recovery = deadlines.schedule({
                val expired = synchronized(lock) { !negotiated || video == null }
                if (expired) shutdown(SocketTimeoutException("等待仪表重新接入超时"))
            }, params.readyTimeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun schedule(socket: Socket, delay: Long, period: Long, action: () -> Unit) = synchronized(lock) {
        checkHealth()
        channels.scheduleWithFixedDelay({
            try { action() } catch (_: IOException) { runCatching { socket.close() } }
        }, delay, period, TimeUnit.MILLISECONDS)
    }

    private fun readPulse(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val pulse = ByteArray(6)
        while (true) {
            input.readFully(pulse)
            Thread.sleep(500)
        }
    }

    private fun stream(socket: Socket, output: OutputStream) {
        val selected = synchronized(lock) {
            while (!negotiated) {
                checkHealth()
                lock.wait()
            }
            checkHealth()
            headerSent = true
            outputSize
        }
        // 重新接入时编码线程仍在运行。先发布新输出流，写完视频头才放行同一条流上的帧。
        synchronized(output) {
            synchronized(lock) {
                checkHealth()
                video = output
                keyFrameSeen = false
            }
            write(output, ThinkerRideFrames.videoHeader(selected.width, selected.height))
            synchronized(lock) { connectionChanged() }
        }
        log("ThinkerRide：视频通道已接入，已发视频头")
        readPulse(socket)
    }

    private fun control(socket: Socket, output: OutputStream) {
        val input = DataInputStream(socket.getInputStream())
        val state = ThinkerControlState()
        write(output, ThinkerRideFrames.activationQuery())
        write(output, ThinkerRideFrames.wifiIntroduction())
        log("ThinkerRide：已主动查询版本并发送设备类型和连接名称")
        // 读取线程与轮询线程都可能完成握手。旧连接的定时器不得更改新连接的状态。
        fun updateHandshake() = synchronized(state) {
            synchronized(lock) publish@{
                if (closed || socket.isClosed || negotiated == state.ready) return@publish
                negotiated = state.ready
                val reason = when {
                    !negotiated -> "收到固件激活标记，暂停视频并等待激活确认"
                    state.activated -> "控制握手完成，已确认激活"
                    state.legacy -> "控制握手完成，旧版固件无 TUC 标记"
                    else -> "已发首版兼容握手和导航查询，等待视频通道"
                }
                log("ThinkerRide：$reason")
                if (!negotiated) keyFrameSeen = false
                if (!started && state.compatibilitySent) {
                    status(if (negotiated) "已发送兼容握手，等待仪表视频连接…" else "等待仪表确认激活…")
                }
                connectionChanged()
            }
        }

        val observed = mutableSetOf<Pair<Int, Int>>()
        var pendingAddress: ScheduledFuture<*>? = null
        val timer = schedule(socket, 10, 2000) {
            // 525X 上报形态 3 后可能不再有可识别的回复。保留定时检查，不能只在收包时触发。
            // 现场记录见 docs/validation/kove-525x-2022-thinkerride.md。
            if (state.tryCompatibility { write(output, it) }) {
                updateHandshake()
            } else {
                for (frame in state.tick()) write(output, frame)
            }
        }
        try {
            while (true) {
                checkHealth()
                val heartbeat = ThinkerRideFrames.readControl(input,
                    onFrame = { marker, length ->
                        // 每种类型和长度只记一次，避免心跳刷屏，不记录正文、设备地址或激活码。
                        if (observed.size < 16 && observed.add(marker to length)) {
                            log("ThinkerRide：控制收包 0x${marker.toString(16).padStart(4, '0')}，正文 $length 字节")
                        }
                    },
                    onScreen = ::screenInfo,
                    onProduct = {
                        state.product(it)
                        log("ThinkerRide：仪表产品形态 $it")
                    },
                    onVersion = { version ->
                        val commands = state.version(version)
                        if (!state.legacy && !state.activated) updateHandshake()
                        if (commands.isNotEmpty()) log("ThinkerRide：已收到固件版本信息，" +
                            if (state.legacy) "旧版握手" else "支持 TUC")
                        for (frame in commands) write(output, frame)
                    },
                    onRegular = {
                        if (state.regular()) write(output, ThinkerRideFrames.versionQuery())
                        if (state.missingAddress() && pendingAddress == null) {
                            pendingAddress = synchronized(lock) {
                                checkHealth()
                                channels.schedule({
                                    if (state.missingAddress()) {
                                        try { write(output, ThinkerRideFrames.addressQuery()) }
                                        catch (_: IOException) { runCatching { socket.close() } }
                                    }
                                }, 1, TimeUnit.SECONDS)
                            }
                        }
                    },
                    onAddress = {
                        pendingAddress?.cancel(false)
                        if (state.addressReceived() && !state.compatibilitySent) write(output, ThinkerRideFrames.productQuery())
                    },
                    onExit = {
                        write(output, ThinkerRideFrames.endNavigation())
                        shutdown(IOException("仪表已退出导航"))
                    },
                    onActivated = { state.activated = true },
                )
                if (heartbeat && state.compatibilitySent) write(output, ThinkerRideFrames.KEEPALIVE)
                updateHandshake()
            }
        } finally {
            timer.cancel(false)
            pendingAddress?.cancel(false)
        }
    }

    private fun screenInfo(shape: Int) {
        val value = ThinkerRideFrames.screenSize(shape) ?: return
        val applied = synchronized(lock) {
            val use = !headerSent && params.manualScreen == null
            if (use) outputSize = value
            use
        }
        val action = if (applied) "采用" else "当前尺寸已固定，仅记录"
        log("ThinkerRide：仪表报告 screenShape=$shape，$action ${value.width}×${value.height}")
    }

    private fun checkHealth() {
        synchronized(lock) {
            failure?.let { throw it }
            if (closed) throw IOException("ThinkerRide 会话已关闭")
        }
    }

    /** 推送一帧 Annex-B；仪表只能从关键帧开始解码，之前的帧丢掉。 */
    override fun sendFrame(frame: ByteArray) {
        val output = synchronized(lock) {
            checkHealth()
            if (!negotiated) return
            val active = video ?: return
            if (!keyFrameSeen) {
                if (!Avc.hasNal(frame, 5)) return
                keyFrameSeen = true
            }
            active
        }
        try {
            write(output, frame)
        } catch (e: IOException) {
            checkHealth()
            runCatching { output.close() }
            return
        }
        framesSent++
        if (framesSent <= 3 || framesSent % 300 == 0L) log("ThinkerRide：第 $framesSent 帧已推送（${frame.size} 字节）")
    }

    /** 同一通道上的报文互斥。写超时只释放该通道，其余通道继续工作。 */
    private fun write(output: OutputStream, bytes: ByteArray) {
        synchronized(output) {
            val timeout = try {
                deadlines.schedule({ runCatching { output.close() } }, 2, TimeUnit.SECONDS)
            } catch (e: RejectedExecutionException) {
                checkHealth()
                throw IOException("ThinkerRide 无法写入 TCP", e)
            }
            try {
                output.write(bytes)
            } finally {
                timeout.cancel(false)
            }
        }
    }

    /** 停止：结束正在等骑手操作的握手（最长 90 秒），关掉所有 TCP 通道。 */
    override fun cancel() = shutdown(null)

    override fun close() = shutdown(null)

    private fun shutdown(error: IOException?) {
        val resources: List<Closeable>
        synchronized(lock) {
            if (closed) return
            closed = true
            failure = error
            video = null
            resources = ArrayList(sockets)
            sockets.clear()
            lock.notifyAll()
        }
        error?.let { log("ThinkerRide：会话结束：${it.message}") }
        for (s in resources) try { s.close() } catch (_: IOException) {}
        channels.shutdownNow()
        deadlines.shutdownNow()
    }
}

/** ThinkerRide 的参数；默认值即 CarWithin 实测值。 */
data class ThinkerRideParams(
    val controlPort: Int = 17818,
    val mirrorPort: Int = 15457,
    val videoPort: Int = 15456,
    /** 从开始监听到握手就绪的最长等待（要等骑手在仪表上操作）。 */
    val readyTimeoutMs: Long = 90_000,
    val manualScreen: Int? = null,
)
