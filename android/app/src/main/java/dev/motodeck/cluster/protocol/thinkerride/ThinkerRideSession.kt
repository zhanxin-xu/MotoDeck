// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ThinkerRideConnection.java 与 MirrorSession.java 的 ThinkerRide 部分
// （上游 4e2ebf2 + #271~#280），CarWithin 又移植自 MOTO-HUB ThinkerRideTransport.kt（16b14b8）：
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors（AGPL-3.0）。
// 两种模式统一主动请求版本和产品形态；放行条件、退出导航和未激活的处理按思骑 3.7.1 重写；端口和等待时长可配置；蓝牙在连接层处理。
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

internal const val THINKER_REVISION = "思骑 R4"

/**
 * 三个端口独立监听。和思骑 3.7.1 一样，仪表已激活（或版本不要求激活）且视频已接入才推流；
 * 蓝牙及镜像端口不参与放行。仪表报未激活时不断开，只是不推流，等超时或用户停止。
 *
 * 思骑还会放行「账号下已绑定、已激活的仪表」，不等版本和激活结果。MotoDeck 没有账号，
 * 改为记在本机的车辆绑定里（[ThinkerRideParams.knownActivated]）：确认过一次激活就记下；
 * 仪表一直不回话时，由用户确认「已在思骑出行激活过」（[trustActivation]）。仪表明确回未激活时不放行。
 */
class ThinkerRideSession(
    private val route: ClusterRoute,
    private val params: ThinkerRideParams,
    private val size: ClusterProtocol.VideoSize,
    private val log: (String) -> Unit,
    /** 需要骑手在仪表上操作时给用户看的状态。 */
    private val status: (String) -> Unit = {},
    private val debug: Boolean = false,
    /** 控制已接入 [ThinkerRideParams.askActivationAfterMs] 仍没等到版本或激活结果时为 true，界面据此询问用户；放行、拒绝或断开后为 false。 */
    private val askActivation: (Boolean) -> Unit = {},
    /** 放行时调用：仪表确认了激活，或者本来就按已激活的仪表放行。调用方据此记进车辆绑定。 */
    private val activated: () -> Unit = {},
) : ClusterProtocol {
    /** 按已激活的仪表放行，不等版本和激活结果（仍要控制连接在、仪表没有明确回未激活）。 */
    @Volatile private var trusted = params.knownActivated
    /** 当前控制连接上重新计算握手状态；没有控制连接时为 null。 */
    @Volatile private var refreshHandshake: (() -> Unit)? = null
    private val began = System.nanoTime()
    private fun detail(message: String) {
        if (debug) log("ThinkerRide：+${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)} ms $message")
    }

    private val lock = Object()
    private val sockets = ArrayList<Closeable>()
    private val channels = Executors.newScheduledThreadPool(6)
    private val deadlines = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    /** 仪表地址：连仪表 Wi‑Fi 时事先不知道，取第一条回连的地址，之后三条通道都必须来自它。 */
    private var peer: InetAddress? = route.remote
    // 15456 已接入不代表已写视频头。控制回复和视频接入可以任意先后到达。
    private var mediaConnected = false
    private enum class Control(val label: String, val allowsVideo: Boolean = false) {
        DISCONNECTED("等待仪表控制连接"),
        CONNECTED("等待仪表回复版本"),
        ACTIVATION("等待仪表确认激活"),
        REFUSED("仪表互联尚未激活"),
        READY("控制握手完成", true),
    }
    private var controlPhase = Control.DISCONNECTED
    private val negotiated get() = controlPhase.allowsVideo
    private var video: OutputStream? = null
    private var started = false
    private var recovery: ScheduledFuture<*>? = null
    private val outputSize = size
    private var headerSent = false
    private var closed = false
    private var failure: IOException? = null
    private var keyFrameSeen = false
    /** 编码器的 SPS/PPS。思骑每条视频连接在视频头后单独发一次，之后的 IDR 不再带。 */
    private var codecConfig: ByteArray? = null
    /** 刚写完视频头：思骑此时会新建编码器，头后紧跟 SPS/PPS 和 IDR，这里改为马上要一个关键帧。 */
    private var keyFrameWanted = false
    /** 已接入的视频和镜像连接。控制连接断开时一起关掉，仪表要重连并重新收视频头（思骑会重启全部端口）。 */
    private val channelSockets = HashMap<Int, Socket>()
    private var framesSent = 0L

    override fun start(): ClusterProtocol.VideoSize {
        try {
            // 这些监听只在本机地址上收、经接受的 socket 回写，不需要 Network.bindSocket
            val control = listen(params.controlPort)
            val mirror = listen(params.mirrorPort)
            val media = listen(params.videoPort)
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(params.readyTimeoutMs)
            val ports = "${params.controlPort}/${params.mirrorPort}/${params.videoPort}"
            synchronized(lock) {
                checkHealth()
                detail("初始输出 ${size.width}×${size.height}，等待上限 ${params.readyTimeoutMs} ms")
                log("ThinkerRide：已监听 $ports，等待仪表回连（$THINKER_REVISION）")
                showProgress()
                channels.execute { handle(control, params.controlPort) }
                channels.execute { handle(mirror, params.mirrorPort) }
                channels.execute { handle(media, params.videoPort) }
            }
            synchronized(lock) {
                while (true) {
                    checkHealth()
                    if (negotiated && video != null) {
                        started = true
                        break
                    }
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0) {
                        if (controlPhase == Control.REFUSED) throw IOException(INACTIVE)
                        val missing = listOfNotNull(
                            "控制握手".takeUnless { negotiated },
                            "视频连接".takeUnless { mediaConnected },
                            "视频头".takeIf { mediaConnected && negotiated && video == null },
                        ).joinToString("、")
                        detail("超时，缺少$missing，${controlPhase.label}")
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
                    // 与思骑相同的 socket 选项
                    socket.tcpNoDelay = true
                    socket.sendBufferSize = 32768
                    socket.keepAlive = true
                    if (port != params.controlPort) synchronized(lock) { channelSockets[port] = socket }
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
                } catch (e: IOException) {
                    checkHealth()
                    detail("端口 $port 读写中断（${e.javaClass.simpleName}）")
                    log("ThinkerRide：端口 $port 断开，等待该通道重新接入")
                } finally {
                    runCatching { socket.close() }
                    synchronized(lock) {
                        sockets.remove(socket)
                        if (channelSockets[port] === socket) channelSockets.remove(port)
                        if (port == params.controlPort) {
                            controlPhase = Control.DISCONNECTED
                            // 思骑在控制连接断开时重启全部监听端口，视频、镜像连接随之断开
                            for (other in channelSockets.values) runCatching { other.close() }
                        }
                        if (port == params.videoPort) {
                            mediaConnected = false
                            video = null
                        }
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

    /** 在 lock 中调用。调试录屏只看连接页也能区分是哪一路尚未就绪。 */
    private fun showProgress() {
        if (closed || started) return
        val control = controlPhase.label
        status(when {
            controlPhase == Control.DISCONNECTED && !mediaConnected -> "等待仪表回连，请保持热点连接并在仪表上开启投屏…"
            controlPhase == Control.DISCONNECTED -> "视频端口已接入，等待仪表控制连接…"
            !negotiated -> (if (mediaConnected) "视频端口已接入" else "控制端口已接入") + "，$control…"
            !mediaConnected -> "$control，等待仪表视频连接…"
            else -> "控制和视频均已接入，准备发送画面…"
        })
    }

    /** 在 lock 中调用。重新接入沿用当前会话尺寸；重建时等待编码器的下一个 IDR。 */
    private fun connectionChanged() {
        if (closed) return
        lock.notifyAll()
        if (!started) return showProgress()
        if (negotiated && video != null) {
            recovery?.cancel(false)
            recovery = null
            status("投屏中 · ${outputSize.width}×${outputSize.height}")
        } else if (recovery == null) {
            status(if (controlPhase == Control.REFUSED) "$INACTIVE…" else "等待仪表重新接入…")
            recovery = deadlines.schedule({
                val refused = synchronized(lock) { if (!negotiated || video == null) controlPhase == Control.REFUSED else null }
                    ?: return@schedule
                shutdown(if (refused) IOException(INACTIVE) else SocketTimeoutException("等待仪表重新接入超时"))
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
            mediaConnected = true
            if (!negotiated) {
                log("ThinkerRide：视频端口已接入，等待控制握手后发送视频头")
                showProgress()
            }
            while (!negotiated) {
                checkHealth()
                if (socket.isClosed) throw IOException("视频连接已关闭")
                lock.wait()
            }
            checkHealth()
            outputSize
        }
        // 重接时编码线程仍在运行。先发布新流，持有流锁写头，避免对端刚读完头时首个 IDR 被丢弃。
        synchronized(output) {
            synchronized(lock) {
                checkHealth()
                video = output
                keyFrameSeen = false
            }
            write(output, ThinkerRideFrames.videoHeader(selected.width, selected.height))
            synchronized(lock) {
                headerSent = true
                keyFrameWanted = true
                connectionChanged()
            }
        }
        log("ThinkerRide：视频通道已接入，已发视频头（69 字节，${selected.width}×${selected.height}）")
        readPulse(socket)
    }

    private fun control(socket: Socket, output: OutputStream) {
        val input = DataInputStream(socket.getInputStream())
        val state = ThinkerControlState()
        synchronized(lock) {
            controlPhase = Control.CONNECTED
            showProgress()
        }
        // 轮询和读包回调共用此函数。相同报文只记录首次和每 10 次，不打印正文。
        val sent = mutableMapOf<String, Int>()
        fun send(bytes: ByteArray) = synchronized(output) {
            write(output, bytes)
            if (debug) {
                val summary = ThinkerRideFrames.commandSummary(bytes)
                val count = (sent[summary] ?: 0) + 1
                sent[summary] = count
                if (count == 1 || count % 10 == 0) detail("控制发包 $summary（${bytes.size} 字节，第 $count 次）")
            }
        }
        send(ThinkerRideFrames.activationQuery())
        for (packet in ThinkerRideFrames.wifiIntroductionPackets()) send(packet)
        log("ThinkerRide：已主动查询版本并发送设备类型和连接名称")
        // 读取线程与轮询线程都可能改变握手状态。旧连接的定时器不得更改新连接的状态。
        fun updateHandshake() = synchronized(state) {
            synchronized(lock) publish@{
                if (closed || socket.isClosed) return@publish
                val next = when {
                    state.ready -> Control.READY
                    state.refused -> Control.REFUSED
                    trusted -> Control.READY
                    state.awaitingActivation -> Control.ACTIVATION
                    else -> Control.CONNECTED
                }
                if (controlPhase == next) return@publish
                controlPhase = next
                if (next == Control.READY || next == Control.REFUSED) askActivation(false)
                if (next == Control.READY) activated()
                val reason = when (next) {
                    Control.READY -> when {
                        state.activation == true -> "控制握手完成，已确认激活"
                        state.ready -> "控制握手完成，固件版本不要求激活"
                        else -> "控制握手完成，按已激活的仪表放行，不等版本和激活结果"
                    }
                    Control.REFUSED -> "仪表回复未激活，不推送画面"
                    Control.ACTIVATION -> "固件版本要求激活，等待激活确认"
                    else -> next.label
                }
                log("ThinkerRide：$reason")
                if (!negotiated) keyFrameSeen = false
                connectionChanged()
            }
        }

        val refresh = { updateHandshake() }
        refreshHandshake = refresh
        updateHandshake()
        // 仪表一直不回版本和激活结果：询问用户是否已在思骑出行激活过（明确回未激活时不问）
        val ask = synchronized(lock) {
            checkHealth()
            deadlines.schedule({
                val waiting = synchronized(lock) {
                    !closed && !socket.isClosed && (controlPhase == Control.CONNECTED || controlPhase == Control.ACTIVATION)
                }
                if (waiting) {
                    log("ThinkerRide：控制接入 ${params.askActivationAfterMs / 1000} 秒仍未收到版本或激活结果，询问是否已在思骑出行激活")
                    askActivation(true)
                }
            }, params.askActivationAfterMs, TimeUnit.MILLISECONDS)
        }

        val observed = mutableMapOf<Pair<Int, Int>, Int>()
        var received = 0L
        var pendingAddress: ScheduledFuture<*>? = null
        val polls = java.util.concurrent.atomic.AtomicInteger()
        val timer = schedule(socket, 10, 2000) {
            polls.incrementAndGet()
            for (frame in state.tick()) send(frame)
        }
        try {
            while (true) {
                checkHealth()
                ThinkerRideFrames.readControl(input,
                    onFrame = { marker, length ->
                        received++
                        val key = marker to length
                        if (observed.size < 16 || key in observed) {
                            val count = (observed[key] ?: 0) + 1
                            observed[key] = count
                            if (count == 1 || (debug && count % 50 == 0)) {
                                log("ThinkerRide：控制收包 0x${marker.toString(16).padStart(4, '0')}，正文 $length 字节，第 $count 次")
                            }
                        }
                    },
                    onProduct = { log("ThinkerRide：仪表产品形态 $it") },
                    onVersion = { version ->
                        val commands = state.version(version)
                        if (commands.isNotEmpty()) log("ThinkerRide：已收到固件版本信息，" +
                            if ("_TUC=" in version) "要求激活" else "不要求激活")
                        for (frame in commands) send(frame)
                    },
                    onRegular = {
                        if (state.regular()) send(ThinkerRideFrames.versionQuery())
                        if (state.missingAddress() && pendingAddress == null) {
                            pendingAddress = synchronized(lock) {
                                checkHealth()
                                channels.schedule({
                                    if (state.missingAddress()) {
                                        try { send(ThinkerRideFrames.addressQuery()) }
                                        catch (_: IOException) { runCatching { socket.close() } }
                                    }
                                }, 1, TimeUnit.SECONDS)
                            }
                        }
                    },
                    onAddress = {
                        pendingAddress?.cancel(false)
                        for (frame in state.address()) send(frame)
                    },
                    // 仪表退出导航：回复确认，投屏继续
                    onExit = {
                        send(ThinkerRideFrames.endNavigation())
                        log("ThinkerRide：仪表退出导航，已回复确认")
                    },
                    onActivation = { state.activation = it },
                )
                updateHandshake()
            }
        } finally {
            detail("控制连接结束，累计接收 $received 包，轮询 $polls 次")
            ask.cancel(false)
            askActivation(false)
            if (refreshHandshake === refresh) refreshHandshake = null
            timer.cancel(false)
            pendingAddress?.cancel(false)
        }
    }

    private fun checkHealth() {
        synchronized(lock) {
            failure?.let { throw it }
            if (closed) throw IOException("ThinkerRide 会话已关闭")
        }
    }

    /** 用户确认这台仪表已在思骑出行激活过：本次立即放行（仪表明确回未激活时仍不放行）。 */
    fun trustActivation() {
        if (trusted) return
        trusted = true
        log("ThinkerRide：用户确认已在思骑出行激活，按已激活的仪表放行")
        refreshHandshake?.invoke()
    }

    override fun keyFrameWanted(): Boolean = synchronized(lock) {
        keyFrameWanted.also { keyFrameWanted = false }
    }

    /**
     * 推送一帧 Annex-B；仪表只能从关键帧开始解码，之前的帧丢掉。
     * 只含 SPS/PPS 的配置包先存着，每条视频连接在第一个 IDR 前单独写一次（和思骑一样）。
     */
    override fun sendFrame(frame: ByteArray) {
        var config: ByteArray? = null
        val output = synchronized(lock) {
            checkHealth()
            if (Avc.hasNal(frame, 7) && !Avc.hasNal(frame, 5)) {
                codecConfig = frame
                return
            }
            if (!negotiated) return
            val active = video ?: return
            if (!keyFrameSeen) {
                if (!Avc.hasNal(frame, 5)) return
                keyFrameSeen = true
                if (!Avc.hasNal(frame, 7)) config = codecConfig
            }
            active
        }
        try {
            config?.let { write(output, it) }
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
        detail("会话结束，${controlPhase.label}，${if (headerSent) "已发视频头" else "未发视频头"}，已推送 $framesSent 帧，${error?.javaClass?.simpleName ?: "主动关闭"}")
        error?.let { log("ThinkerRide：会话结束：${it.message}") }
        for (s in resources) try { s.close() } catch (_: IOException) {}
        channels.shutdownNow()
        deadlines.shutdownNow()
    }
}

internal const val INACTIVE = "仪表互联尚未激活，请先用思骑出行 App 激活仪表"

/** ThinkerRide 的参数；默认值即 CarWithin 实测值。 */
data class ThinkerRideParams(
    val controlPort: Int = 17818,
    val mirrorPort: Int = 15457,
    val videoPort: Int = 15456,
    /** 从开始监听到握手就绪的最长等待（要等骑手在仪表上操作）。 */
    val readyTimeoutMs: Long = 90_000,
    val manualScreen: Int? = null,
    /** 控制接入后等这么久还没有版本或激活结果，就询问用户。思骑每 2 秒查一次版本，10 秒已查五六次。 */
    val askActivationAfterMs: Long = 10_000,
    /** 这台车在本机确认过激活（或用户确认已在思骑出行激活过）：不等版本和激活结果就放行。 */
    val knownActivated: Boolean = false,
)
