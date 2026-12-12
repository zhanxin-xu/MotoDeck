// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ThinkerRideConnection.java 与 MirrorSession.java 的 ThinkerRide 部分
// （上游 4e2ebf2 + #271~#280），CarWithin 又移植自 MOTO-HUB ThinkerRideTransport.kt（16b14b8）：
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors（AGPL-3.0）。
// 两种模式统一主动请求版本和产品形态；端口和等待时长可配置；蓝牙通过 [ThinkerRideSession.Signal] 注入。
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
 * ThinkerRide 会话。时序：
 * 1. 手机在本机地址监听控制 / 镜像 / 视频三个端口；
 * 2. 仅蓝牙模式通过 [Signal]与仪表配对、通知仪表开始镜像；骑手在仪表上确认配对、长按向上键；
 * 3. 仪表回连三个端口（三条必须来自同一地址）：控制通道手机先发激活查询，主动发版本查询和设备信息，首次收到版本后发产品形态、地址与导航查询；
 *    镜像通道每 200ms 发心跳；视频通道先发 69 字节视频头，之后每 2 秒心跳；
 * 4. 控制握手和视频就绪后，蓝牙模式还要配对确认，镜像通道可晚于视频接入。随后开始**由手机推送** Annex-B H.264（不是仪表拉帧），从第一个关键帧开始。
 */
class ThinkerRideSession(
    private val route: ClusterRoute,
    private val params: ThinkerRideParams,
    private val size: ClusterProtocol.VideoSize,
    private val signal: Signal?, // 仅 Wi‑Fi 模式没有蓝牙信令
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
    private val channels = Executors.newScheduledThreadPool(4)
    private val deadlines = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    /** 仪表地址：连仪表 Wi‑Fi 时事先不知道，取第一条回连的地址，之后三条通道都必须来自它。 */
    private var peer: InetAddress? = route.remote
    private var video: OutputStream? = null
    private var paired = false
    private var outputSize = size
    private var headerSent = false
    @Volatile private var versionSeen = false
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
            if (signal == null) {
                log("ThinkerRide：仅 Wi‑Fi，已监听 $ports，等待仪表回连")
                status("等待仪表回连，请保持热点连接并在仪表上开启投屏…")
            } else {
                log("ThinkerRide：已监听 $ports，开始蓝牙配对")
                status("如有配对提示请确认，在仪表上开启投屏…")
                signal.start(::paired) { message -> shutdown(IOException(message)) }
            }
            synchronized(lock) {
                while (true) {
                    checkHealth()
                    val ready = signal == null || paired
                    if (ready && negotiated && video != null) break
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0) {
                        if (signal != null) throw SocketTimeoutException("等待仪表回连超时，请检查仪表热点并开启投屏")
                        val missing = listOfNotNull(
                            "控制握手".takeUnless { negotiated }, "视频".takeIf { video == null },
                        ).joinToString("、")
                        throw SocketTimeoutException("等待仪表回连超时（缺少$missing），请检查仪表热点和投屏页面")
                    }
                    TimeUnit.NANOSECONDS.timedWait(lock, remaining)
                }
            }
            val mode = if (signal == null) "仅 Wi‑Fi，控制和视频已就绪" else "仪表已回连、蓝牙已就绪"
            log("ThinkerRide：$mode，推送 ${outputSize.width}×${outputSize.height}")
            return outputSize
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun paired() {
        synchronized(lock) {
            if (closed) return
            paired = true
            log("ThinkerRide：蓝牙辅助流程已就绪")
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
                params.mirrorPort -> {
                    log("ThinkerRide：镜像通道已接入")
                    pulse(output, 200)
                }
                else -> {
                    // 先到的视频通道等控制握手，避免在收到屏幕参数之前写死尺寸。
                    val selected = synchronized(lock) {
                        while (!negotiated) {
                            checkHealth()
                            lock.wait()
                        }
                        checkHealth()
                        headerSent = true
                        outputSize
                    }
                    write(output, ThinkerRideFrames.videoHeader(selected.width, selected.height))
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
        write(output, ThinkerRideFrames.wifiIntroduction())
        log("ThinkerRide：已主动查询版本并发送设备类型和连接名称")
        // 三个监听线程可能全部阻塞。重查在第四个线程执行，不占用写超时计时器。
        val retry = synchronized(lock) {
            checkHealth()
            channels.scheduleWithFixedDelay({
                try {
                    if (!synchronized(lock) { closed || negotiated }) {
                        write(output, if (versionSeen) ThinkerRideFrames.activationQuery() else ThinkerRideFrames.versionQuery())
                    }
                } catch (e: IOException) {
                    shutdown(e)
                }
            }, 2, 2, TimeUnit.SECONDS)
        }
        var activated = false
        var legacy = false
        while (true) {
            val heartbeat = ThinkerRideFrames.readControl(input,
                onScreen = ::screenInfo,
                onProduct = { log("ThinkerRide：仪表产品形态 $it") },
                onVersion = { version ->
                    if (!versionSeen) {
                        versionSeen = true
                        legacy = !version.contains("_TUC=")
                        log("ThinkerRide：已收到固件版本信息，" + if (legacy) "旧版握手" else "支持 TUC")
                        write(output, ThinkerRideFrames.productQuery())
                        // 与仪表约定的查询顺序一致，地址回复仅消费，不记录或保存。
                        write(output, ThinkerRideFrames.addressQuery())
                        write(output, ThinkerRideFrames.navigationQuery(2))
                        write(output, ThinkerRideFrames.navigationQuery(1))
                    }
                },
                onActivated = { activated = true },
            )
            if (heartbeat) write(output, ThinkerRideFrames.KEEPALIVE)
            synchronized(lock) {
                if (!negotiated && (activated || legacy)) {
                    retry.cancel(false)
                    negotiated = true
                    log("ThinkerRide：控制握手完成，" + if (activated) "已确认激活" else "旧版固件无 TUC 标记")
                    lock.notifyAll()
                }
            }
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

    override fun awaitReleased() { signal?.awaitClosed() }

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
        signal?.close()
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
