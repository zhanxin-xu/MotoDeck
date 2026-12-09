// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：YunmoConnection.java 与 MirrorSession.runYunmo()（上游 4e2ebf2）。
// CarWithin 注明它是 iOS 1.0.8 YunmoConnection / YunmoProtocol 的 Android 移植，上游为 MOTO-HUB YunmoTransport.kt（16b14b8）：
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors（AGPL-3.0）。
// 时序与字节逐项保留；改动：端口和各种等待时长成为参数 [YunmoParams]；仪表尺寸改由车辆配置传入；
// 停止分成 [YunmoSession.cancel]（只叫醒等待）和 [YunmoSession.close]（关连接）；时钟可注入。
package dev.motodeck.cluster.protocol.yunmo

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Yunmo 仪表（CarWithin 移植自 MOTO-HUB）：手机连仪表的 TCP 8200，推 JPEG。
 * 握手：发查询 `b0 01 00 01`，再发 `a0 06` 等仪表确认（最多 3 次、每次 2 秒，等不到也继续），
 * 然后等仪表报画面尺寸（3 秒），尺寸要和车辆配置相同。
 * 推送：每张 JPEG 带递增帧序号，仪表逐张确认；未确认的超过 2 张就等，6 秒没确认判失败。
 */
class YunmoSession(
    private val route: ClusterRoute,
    private val params: YunmoParams,
    private val size: ClusterProtocol.VideoSize,
    private val log: (String) -> Unit,
    private val status: (String) -> Unit = {},
    /** 单调时钟（毫秒）。 */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : ClusterProtocol {
    private val lock = Object()
    private var socket: Socket? = null
    private var output: OutputStream? = null
    private var width = 0
    private var height = 0
    private var sent = -1L
    private var acknowledged = -1L
    private var confirmed = false
    private var failure: IOException? = null
    /** [cancel] 只置这个、叫醒等待；关连接留给 [close]（在会话的后台线程上）。 */
    private var cancelled = false
    private var closed = false
    private var frames = 0L

    override fun start(): ClusterProtocol.VideoSize {
        try {
            val remote = route.remote ?: throw IOException("连接层没有给出仪表地址，Yunmo 无法连接")
            val s = Socket()
            synchronized(lock) {
                if (closed || cancelled) { s.close(); checkHealth() }
                socket = s
            }
            route.bind?.invoke(s)
            s.bind(InetSocketAddress(route.local, 0))
            s.connect(InetSocketAddress(remote, params.port), params.connectTimeoutMs)
            s.soTimeout = params.readTimeoutMs
            s.tcpNoDelay = true
            val input = DataInputStream(BufferedInputStream(s.getInputStream()))
            synchronized(lock) { checkHealth(); output = s.getOutputStream() }
            log("Yunmo：已连接 ${remote.hostAddress}:${params.port}")
            status("正在协商 Yunmo 仪表…")
            Thread({ readLoop(input) }, "yunmo-reader").apply { isDaemon = true; start() }
            write(YunmoFrames.simple(YunmoFrames.CMD_QUERY, 1, 0, 1))
            for (attempt in 0 until params.confirmAttempts) {
                write(YunmoFrames.simple(YunmoFrames.CMD_STATE, YunmoFrames.STATE_CONFIRMED))
                val ok = synchronized(lock) { await(params.confirmWaitMs) { confirmed }; confirmed }
                if (ok) break
            }
            synchronized(lock) {
                // 上游：确认等不到也继续，只要仪表报了尺寸
                if (!confirmed) log("Yunmo：仪表没有确认 a0 06，继续等尺寸")
                await(params.sizeWaitMs) { width > 0 }
                if (width != size.width || height != size.height) {
                    throw IOException(
                        if (width == 0) "仪表未上报画面尺寸，请打开互联页面"
                        else "仪表尺寸为 ${width}×${height}，与车辆配置 ${size.width}×${size.height} 不符",
                    )
                }
            }
            log("Yunmo：仪表已协商 ${size.width}×${size.height}")
            return size
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    override fun sendFrame(frame: ByteArray) {
        val id: Long
        synchronized(lock) {
            await(params.ackWaitMs) { sent - acknowledged < params.maxUnacked }
            if (sent - acknowledged >= params.maxUnacked) throw SocketTimeoutException("仪表未确认 JPEG")
            if (sent == 0xFFFFFFFFL) throw IOException("帧序号已用尽")
            id = ++sent
        }
        write(YunmoFrames.jpeg(frame, id))
        frames++
        if (frames == 1L) status("Yunmo 仪表已开始接收 JPEG")
        if (frames <= 3 || frames % 300 == 0L) log("Yunmo：第 $frames 帧已发送（${frame.size} 字节）")
    }

    private fun write(bytes: ByteArray) {
        val out = synchronized(lock) { checkHealth(); output } ?: throw IOException("Yunmo 连接未建立")
        out.write(bytes)
    }

    /** 在 [lock] 里等 [ready] 成立，最多 [timeoutMs]；超时直接返回，出错、取消或关闭时抛出。 */
    private fun await(timeoutMs: Long, ready: () -> Boolean) {
        val deadline = clock() + timeoutMs
        while (!ready() && !closed && !cancelled && failure == null) {
            val remaining = deadline - clock()
            if (remaining <= 0) break
            lock.wait(remaining)
        }
        checkHealth()
    }

    /** 后台：收仪表帧。出错记下来，由 [start] / [sendFrame] 抛出。 */
    private fun readLoop(input: DataInputStream) {
        try {
            while (true) {
                synchronized(lock) { if (closed) return }
                val frame = YunmoFrames.read(input)
                synchronized(lock) {
                    handle(frame)
                    lock.notifyAll()
                }
            }
        } catch (e: IOException) {
            synchronized(lock) {
                if (!closed) failure = e
                lock.notifyAll()
            }
            if (!closed) log("Yunmo：会话结束：${e.message}")
        }
    }

    private fun handle(frame: YunmoFrames.Frame) {
        val data = frame.payload
        when (frame.command) {
            YunmoFrames.CMD_SIZE, YunmoFrames.CMD_SIZE_ALT -> {
                val (w, h) = YunmoFrames.dimensions(data) ?: return
                if (width > 0 && (w != width || h != height)) throw IOException("仪表尺寸发生变化")
                if (width == 0) log("Yunmo：仪表上报尺寸 ${w}×${h}")
                width = w
                height = h
            }
            YunmoFrames.CMD_REFUSED -> throw IOException("仪表拒绝显示请求")
            YunmoFrames.CMD_STATE -> if (data.isNotEmpty()) {
                when (data[0].toInt()) {
                    YunmoFrames.STATE_CONFIRMED -> confirmed = true
                    YunmoFrames.STATE_LEFT, YunmoFrames.STATE_EXIT -> throw IOException("仪表已退出互联")
                    YunmoFrames.STATE_ACK -> YunmoFrames.ack(data)?.let { id ->
                        if (id <= sent && id > acknowledged) acknowledged = id
                    }
                }
            }
        }
    }

    private fun checkHealth() {
        failure?.let { throw it }
        if (closed || cancelled) throw IOException("Yunmo 会话已关闭")
    }

    /** 结束正在进行的等待（握手、等确认）；不发网络报文，可在主线程调用。 */
    override fun cancel() {
        synchronized(lock) {
            cancelled = true
            lock.notifyAll()
        }
    }

    /** 关连接（上游不给仪表发结束报文，关 TCP 即结束）。 */
    override fun close() {
        val s: Socket?
        synchronized(lock) {
            if (closed) return
            closed = true
            s = socket
            socket = null
            output = null
            lock.notifyAll()
        }
        try { s?.close() } catch (_: IOException) {}
    }
}

/** Yunmo 的参数；默认值即 CarWithin 的值。 */
data class YunmoParams(
    /** 仪表 TCP 端口。 */
    val port: Int = 8200,
    val connectTimeoutMs: Int = 4_000,
    /** 仪表这么久一个字节都不发，判掉线。 */
    val readTimeoutMs: Int = 15_000,
    /** `a0 06` 最多发几次。 */
    val confirmAttempts: Int = 3,
    val confirmWaitMs: Long = 2_000,
    /** 等仪表报尺寸的上限。 */
    val sizeWaitMs: Long = 3_000,
    /** 未确认的 JPEG 达到 [maxUnacked] 张时，送下一张最多等多久。 */
    val ackWaitMs: Long = 6_000,
    val maxUnacked: Int = 2,
)
