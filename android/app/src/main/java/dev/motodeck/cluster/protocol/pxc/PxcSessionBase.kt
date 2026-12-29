// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：TailingConnection.java 的 start()、outbound()、accept()、
// sendControl()、display()、fail()/close()（上游 4e2ebf2 + #271~#280）。两条分支共用的骨架，时序逐项保留。
package dev.motodeck.cluster.protocol.pxc

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * PXC 两条分支（亿连 [PxcSession]、厂商自家 App [PxcVendorSession]）共用的连接骨架：
 * 手机在本机地址监听控制 / 媒体 / 拉帧三个端口，连仪表的唤醒端口发 `0x70000010`，然后等仪表回连。
 * 各通道上收发什么由子类决定；这里不出现任何分支或车型的判断。
 */
abstract class PxcSessionBase(
    protected val route: ClusterRoute,
    private val ports: Ports,
    protected val log: (String) -> Unit,
    private val readyTimeoutMs: Long,
) : ClusterProtocol {
    data class Ports(val wake: Int, val control: Int, val media: Int, val video: Int)

    private val resources = CopyOnWriteArrayList<Closeable>()
    protected val threads = Executors.newCachedThreadPool()!!
    protected val videoArrived = CountDownLatch(1)

    @Volatile protected var closed = false
        private set
    @Volatile private var failure: IOException? = null
    /** 拉帧通道：仪表连上来的第一条，之后再来的关掉。 */
    @Volatile protected var video: Socket? = null
        private set

    /** 控制端口上来的一条连接（C2P 或 P2C）；在线程池里跑，抛异常即整个会话失败。 */
    protected abstract fun onControl(socket: Socket)

    /** 媒体端口上来的一条连接。 */
    protected abstract fun onMedia(socket: Socket)

    /** 先监听三个端口：所有监听都要在通知仪表之前就绪。 */
    protected fun listen() {
        for (port in intArrayOf(ports.control, ports.media, ports.video)) {
            val server = track(ServerSocket())
            server.reuseAddress = true
            try {
                server.bind(InetSocketAddress(route.local, port))
            } catch (e: BindException) {
                throw IOException("TCP $port 被占用：请先退出官方投屏 App、CarWithin 等其他投屏 App 后重试", e)
            }
            threads.execute { accept(server, port) }
        }
        log("PXC：已在 ${route.local.hostAddress} 监听 ${ports.control}/${ports.media}/${ports.video}，唤醒仪表")
    }

    /**
     * 连唤醒端口发 `0x70000010`，等仪表回 `0x70000011` 且 status 为真。失败时最多试 [attempts] 次；
     * 每次失败后 [giveUpWaking] 返回真就不再唤醒、直接继续（仪表已自己连上来）。
     * 连接层给了 [ClusterRoute.wake] 时，端口、次数和间隔以它为准。
     */
    protected fun wake(
        phoneType: String,
        packageName: String,
        attempts: Int,
        retryDelayMs: Long,
        allowInstrumentTag: Boolean,
        giveUpWaking: () -> Boolean = { false },
    ) {
        val port = route.wake?.port ?: ports.wake
        val limit = route.wake?.attempts ?: attempts
        val delayMs = route.wake?.retryDelayMs ?: retryDelayMs
        var attempt = 1
        while (true) {
            try {
                outbound(port).use { s ->
                    s.getOutputStream().write(
                        PxcFraming.message(
                            0x70000010, 0,
                            JSONObject().put("phoneType", phoneType).put("packageName", packageName).toString(),
                        ),
                    )
                    val reply = PxcFraming.read(s.getInputStream(), allowInstrumentTag)
                    if (reply.command != 0x70000011 || !json(reply).optBoolean("status"))
                        throw IOException("仪表未接受投屏连接请求")
                }
                log("PXC：$port 唤醒成功")
                return
            } catch (e: IOException) {
                log("PXC：$port 第 $attempt 次连接失败：${e.message}")
                if (giveUpWaking()) {
                    log("PXC：仪表已自行连上并报了身份，不再唤醒")
                    return
                }
                if (attempt >= limit || closed) throw e
                Thread.sleep(delayMs)
                attempt++
            }
        }
    }

    /** 等到 [ready] 为真；超时、会话失败或已关闭都抛异常。 */
    protected fun awaitReady(ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readyTimeoutMs)
        while (!closed && failure == null && !ready()) {
            if (System.nanoTime() >= deadline) throw SocketTimeoutException("仪表会话 ${readyTimeoutMs / 1000} 秒内未就绪：请退出其他投屏 App 后重试，必要时重新连接仪表")
            Thread.sleep(50)
        }
        check()
    }

    protected fun <T : Closeable> track(c: T): T {
        resources.add(c)
        if (closed) { c.close(); throw IOException("仪表会话已停止") }
        return c
    }

    /** PXC 要主动连仪表，连接层必须给出仪表地址。 */
    private val remote: java.net.InetAddress
        get() = route.remote ?: throw IOException("连接层没有给出仪表地址，PXC 无法连接")

    private fun outbound(port: Int): Socket {
        val s = track(Socket())
        route.bind?.invoke(s)
        s.bind(InetSocketAddress(route.local, 0))
        s.connect(InetSocketAddress(remote, port), 3000)
        s.soTimeout = 3000
        return s
    }

    private fun accept(server: ServerSocket, port: Int) {
        try {
            while (!closed) {
                val s = track(server.accept())
                if (remote != s.inetAddress) { s.close(); continue }
                s.tcpNoDelay = true
                s.soTimeout = 10_000
                if (port == ports.video) {
                    if (video != null) { s.close(); continue }
                    video = s
                    videoArrived.countDown()
                    log("PXC：$port 拉帧通道已接入")
                } else {
                    log("PXC：$port 通道已接入")
                    threads.execute { handle(s, port) }
                }
            }
        } catch (e: Exception) {
            if (!closed) log("PXC：$port 监听异常：${e.javaClass.simpleName} / ${e.message}")
            fail(e)
        }
    }

    private fun handle(s: Socket, port: Int) {
        try {
            if (port == ports.media) onMedia(s) else onControl(s)
        } catch (e: Exception) {
            if (!closed) log("PXC：$port 通道异常：${e.javaClass.simpleName} / ${e.message}")
            fail(e)
        }
    }

    protected fun sendControl(s: Socket, command: Int, id: Int, json: String?) {
        synchronized(s) {
            s.getOutputStream().write(PxcFraming.message(command, id, json))
            s.getOutputStream().flush()
        }
    }

    protected fun sendControlBytes(s: Socket, command: Int, id: Int, payload: ByteArray) {
        synchronized(s) {
            s.getOutputStream().write(PxcFraming.messageBytes(command, id, payload))
            s.getOutputStream().flush()
        }
    }

    protected fun json(m: PxcFraming.Message) = JSONObject(String(m.payload, Charsets.UTF_8))

    protected fun check() {
        failure?.let { throw it }
        if (closed) throw IOException("仪表会话已停止")
    }

    protected fun fail(e: Exception) {
        if (!closed) {
            failure = e as? IOException ?: IOException(e)
            close()
        }
    }

    override fun cancel() {
        // 唤醒阻塞在拉帧请求上的读
        try { video?.shutdownInput() } catch (_: IOException) {}
    }

    override fun close() {
        closed = true
        for (c in resources) try { c.close() } catch (_: IOException) {}
        threads.shutdownNow()
    }

    companion object {
        /**
         * 显示参数 JSON（`0x20020` / `0x20030` 的内容）。CarWithin 实测用的是手机真实屏幕：
         * mode 2 报竖屏尺寸、旋转 0；mode 1 报当前方向的尺寸和当前旋转。
         */
        fun display(phone: PhoneInfo, mode: Int): String {
            val portrait = mode == 2
            val w = if (portrait) minOf(phone.screenWidth, phone.screenHeight) else phone.screenWidth
            val h = if (portrait) maxOf(phone.screenWidth, phone.screenHeight) else phone.screenHeight
            return JSONObject().put("displayRotation", if (portrait) 0 else phone.rotation).put("width", w).put("height", h)
                .put("enableAccessibility", false).put("enableAOAHid", false).put("mode", mode).toString()
        }
    }
}
