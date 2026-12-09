// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ThinkerRideConnection.java 与 MirrorSession.java 的 ThinkerRide 部分
// （上游 4e2ebf2 + #271~#280），CarWithin 又移植自 MOTO-HUB ThinkerRideTransport.kt（16b14b8）：
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors（AGPL-3.0）。
// 时序与字节逐项保留；改动：端口、握手设备名、等待时长成为参数；蓝牙通过 [ThinkerRideSession.Signal] 注入。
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
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * ThinkerRide 会话（凯越 450R / 450 Rally / 800X 的仪表方案）。时序：
 * 1. 手机在本机地址监听控制 / 镜像 / 视频三个端口；
 * 2. 再通过蓝牙（[Signal]）与仪表配对、通知仪表开始镜像；骑手在仪表上确认配对、长按向上键；
 * 3. 仪表回连三个端口（三条必须来自同一地址）：控制通道手机先发激活查询，收到仪表第一个包后发握手和两条导航查询；
 *    镜像通道每 200ms 发心跳；视频通道先发 69 字节视频头，之后每 2 秒心跳；
 * 4. 三者齐了、蓝牙配对确认了，开始**由手机推送** Annex-B H.264（不是仪表拉帧），从第一个关键帧开始。
 */
class ThinkerRideSession(
    private val route: ClusterRoute,
    private val params: ThinkerRideParams,
    private val size: ClusterProtocol.VideoSize,
    private val signal: Signal,
    private val log: (String) -> Unit,
    /** 需要骑手在仪表上操作时给用户看的状态。 */
    private val status: (String) -> Unit = {},
) : ClusterProtocol {
    /** 蓝牙那一半：配对并通知仪表开始镜像。实现只能用一次（每次握手新建一个）。 */
    interface Signal {
        /** 开始配对；仪表确认配对并开始镜像后调 [ready]，出错调 [failed]。 */
        fun start(ready: () -> Unit, failed: (String) -> Unit)
        /** 通知仪表停止镜像并断开；不阻塞，可重复调用。 */
        fun close()
        /** 等 [close] 真正结束（最多几秒），只在后台线程调用。 */
        fun awaitClosed()
    }

    private val lock = Object()
    private val sockets = ArrayList<Closeable>()
    private val channels = Executors.newFixedThreadPool(3)
    private val deadlines = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    /** 仪表地址：连仪表 Wi‑Fi 时事先不知道，取第一条回连的地址，之后三条通道都必须来自它。 */
    private var peer: InetAddress? = route.remote
    private var video: OutputStream? = null
    private var paired = false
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
            log("ThinkerRide：已在 ${route.local.hostAddress} 监听 ${params.controlPort}/${params.mirrorPort}/${params.videoPort}，开始蓝牙配对")
            status("请在仪表上确认蓝牙配对，并长按向上键（UP）开启投屏…")
            signal.start(::paired) { message -> shutdown(IOException(message)) }
            synchronized(lock) {
                while (true) {
                    checkHealth()
                    if (paired && negotiated && video != null) break
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0) throw SocketTimeoutException("等待仪表回连超时，请在仪表上长按向上键开启投屏")
                    TimeUnit.NANOSECONDS.timedWait(lock, remaining)
                }
            }
            log("ThinkerRide：仪表已回连、蓝牙已确认，推送 ${size.width}×${size.height}")
            return size
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun paired() {
        synchronized(lock) {
            if (closed) return
            paired = true
            log("ThinkerRide：蓝牙配对已确认，仪表开始镜像")
            lock.notifyAll()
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

    private fun handle(listener: ServerSocket, port: Int) {
        try {
            val socket = accept(listener)
            listener.close()
            socket.tcpNoDelay = true
            val output = socket.getOutputStream()
            when (port) {
                params.controlPort -> { log("ThinkerRide：控制通道已接入"); control(socket, output) }
                params.mirrorPort -> { log("ThinkerRide：镜像通道已接入"); pulse(output, 200) }
                else -> {
                    write(output, ThinkerRideFrames.videoHeader(size.width, size.height))
                    synchronized(lock) {
                        checkHealth()
                        video = output
                        lock.notifyAll()
                    }
                    log("ThinkerRide：视频通道已接入，已发视频头")
                    pulse(output, 2000)
                }
            }
        } catch (e: IOException) {
            shutdown(e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            shutdown(IOException("ThinkerRide 会话中断", e))
        }
    }

    private fun control(socket: Socket, output: OutputStream) {
        socket.soTimeout = 15_000
        val input = DataInputStream(socket.getInputStream())
        write(output, ThinkerRideFrames.activationQuery())
        while (true) {
            if (ThinkerRideFrames.readControl(input)) write(output, ThinkerRideFrames.KEEPALIVE)
            synchronized(lock) { if (negotiated) continue }
            Thread.sleep(100)
            write(output, ThinkerRideFrames.handshake(params.handshakeName))
            write(output, ThinkerRideFrames.navigationQuery(2))
            write(output, ThinkerRideFrames.navigationQuery(1))
            synchronized(lock) {
                negotiated = true
                lock.notifyAll()
            }
            log("ThinkerRide：已发握手")
        }
    }

    private fun pulse(output: OutputStream, intervalMs: Long) {
        while (true) {
            Thread.sleep(intervalMs)
            write(output, ThinkerRideFrames.KEEPALIVE)
        }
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
            video
        } ?: throw IOException("ThinkerRide 视频通道尚未连接")
        if (!keyFrameSeen) {
            if (!Avc.hasNal(frame, 5)) return
            keyFrameSeen = true
        }
        write(output, frame)
        framesSent++
        if (framesSent <= 3 || framesSent % 300 == 0L) log("ThinkerRide：第 $framesSent 帧已推送（${frame.size} 字节）")
    }

    /** 同一通道上的心跳和视频帧互斥；写超过 2 秒判会话失败。 */
    private fun write(output: OutputStream, bytes: ByteArray) {
        synchronized(output) {
            val timeout = try {
                deadlines.schedule({ shutdown(SocketTimeoutException("ThinkerRide TCP 写入超时")) }, 2, TimeUnit.SECONDS)
            } catch (e: RejectedExecutionException) {
                checkHealth()
                throw IOException("ThinkerRide 无法写入 TCP", e)
            }
            try {
                output.write(bytes)
            } catch (e: IOException) {
                shutdown(e)
                checkHealth()
            } finally {
                timeout.cancel(false)
            }
        }
    }

    /** 停止：结束正在等骑手操作的握手（最长 90 秒），关掉通道和蓝牙。 */
    override fun cancel() = shutdown(null)

    override fun close() = shutdown(null)

    override fun awaitReleased() = signal.awaitClosed()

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
        signal.close()
    }
}

/** ThinkerRide 的参数；默认值即 CarWithin 实测值。 */
data class ThinkerRideParams(
    val controlPort: Int = 17818,
    val mirrorPort: Int = 15457,
    val videoPort: Int = 15456,
    /** 握手里报给仪表的手机设备名；首次实车前与 CarWithin 一致。 */
    val handshakeName: String = "CarWithin",
    /** 从开始蓝牙配对到仪表回连齐全的最长等待（要等骑手在仪表上操作）。 */
    val readyTimeoutMs: Long = 90_000,
)
