// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.yunmo

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Yunmo 的假仪表：在回环上监听，按 CarWithin `YunmoConnection` 的时序核对手机发的帧、按需回确认和尺寸。
 * 端口用系统分配的空闲端口（参数里的仪表端口）。没有实车，这是这两款车唯一的验证。
 */
class YunmoLoopbackTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val size = ClusterProtocol.VideoSize(640, 480)

    private fun route(remote: Inet4Address? = loopback) = ClusterRoute("lo0", loopback, remote, "测试")

    private inner class Dash : AutoCloseable {
        val server = ServerSocket(0, 1, loopback)
        val port get() = server.localPort
        private var peer: Socket? = null
        private var input: DataInputStream? = null

        fun accept(): Dash {
            server.soTimeout = 3000
            peer = server.accept().apply { soTimeout = 3000 }
            input = DataInputStream(peer!!.getInputStream())
            return this
        }
        fun read(n: Int) = ByteArray(n).also { input!!.readFully(it) }
        fun frame() = YunmoFrames.read(input!!)
        fun send(bytes: ByteArray) = peer!!.getOutputStream().write(bytes)
        fun sizeFrame(w: Int, h: Int) = send(YunmoFrames.simple(YunmoFrames.CMD_SIZE, 0, 0, 0, 0, w shr 8, w and 255, h shr 8, h and 255))
        fun state(vararg payload: Int) = send(YunmoFrames.simple(YunmoFrames.CMD_STATE, *payload))
        fun ack(id: Long) = state(0, (id and 255).toInt(), ((id shr 8) and 255).toInt(), ((id shr 16) and 255).toInt(), ((id shr 24) and 255).toInt())
        /** 手机这边关了连接：读到 EOF。 */
        fun awaitEof(): Boolean = try { input!!.read() == -1 } catch (_: IOException) { true }
        /** 正常握手：收查询和一个 a0 06，回确认和尺寸。 */
        fun handshake(w: Int = size.width, h: Int = size.height) {
            assertEquals(YunmoFrames.CMD_QUERY, frame().command)
            val confirm = frame()
            assertEquals(YunmoFrames.CMD_STATE, confirm.command)
            assertArrayEquals(byteArrayOf(6), confirm.payload)
            state(6)
            sizeFrame(w, h)
        }
        override fun close() { runCatching { peer?.close() }; server.close() }
    }

    private fun params(dash: Dash, base: YunmoParams = YunmoParams()) = base.copy(port = dash.port)

    private fun <T> background(block: () -> T) = FutureTask(block).also { Thread(it, "yunmo-test").start() }

    private fun jpeg(n: Int) = ByteArray(n) { (it * 7).toByte() }.also { it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte() }

    @Test fun handshakesPushesJpegAndWaitsForAcks() {
        Dash().use { dash ->
            val session = YunmoSession(route(), params(dash), size, {})
            val started = background { session.start() }
            dash.accept()
            // 查询帧字节与 CarWithin 夹具相同
            val query = dash.read(12)
            assertArrayEquals(YunmoFrames.simple(0xb0, 1, 0, 1), query)
            val confirm = dash.frame()
            assertEquals(0xa0, confirm.command)
            assertArrayEquals(byteArrayOf(6), confirm.payload)
            dash.state(6)
            dash.sizeFrame(640, 481) // 最低位去掉 → 480
            assertEquals(size, started.get(3, TimeUnit.SECONDS))

            val a = jpeg(100)
            session.sendFrame(a)
            assertArrayEquals(YunmoFrames.jpeg(a, 0), dash.read(40 + 128))
            val b = jpeg(33)
            session.sendFrame(b)
            assertArrayEquals(YunmoFrames.jpeg(b, 1), dash.read(40 + 64))
            // 两张未确认：第三张要等仪表确认
            val third = background { session.sendFrame(jpeg(10)) }
            Thread.sleep(300)
            assertTrue("未确认 2 张时不能再发", !third.isDone)
            dash.ack(0)
            third.get(3, TimeUnit.SECONDS)
            val wire = dash.read(40 + 32)
            assertEquals(2, wire[16].toInt())
            session.close()
            assertTrue(dash.awaitEof())
        }
    }

    @Test fun keepsGoingWithoutConfirmationAfterThreeTries() {
        Dash().use { dash ->
            val session = YunmoSession(route(), params(dash, YunmoParams(confirmWaitMs = 100)), size, {})
            val started = background { session.start() }
            dash.accept()
            assertEquals(YunmoFrames.CMD_QUERY, dash.frame().command)
            // 不回确认：手机发满 3 次 a0 06 后继续等尺寸
            repeat(3) { assertArrayEquals(byteArrayOf(6), dash.frame().payload) }
            dash.sizeFrame(640, 480)
            assertEquals(size, started.get(3, TimeUnit.SECONDS))
            session.close()
        }
    }

    @Test fun sizeMismatchFails() {
        Dash().use { dash ->
            val session = YunmoSession(route(), params(dash), size, {})
            val started = background { session.start() }
            dash.accept().handshake(1024, 464)
            val e = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
            assertTrue(e.cause?.message, e.cause?.message!!.contains("1024×464"))
            assertTrue(dash.awaitEof())
        }
    }

    @Test fun noSizeTimesOut() {
        Dash().use { dash ->
            val session = YunmoSession(route(), params(dash, YunmoParams(confirmWaitMs = 50, sizeWaitMs = 200)), size, {})
            val started = background { session.start() }
            dash.accept()
            dash.state(6)
            val e = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
            assertTrue(e.cause?.message, e.cause?.message!!.contains("未上报画面尺寸"))
        }
    }

    @Test fun refusedOrExitedClusterEndsSession() {
        Dash().use { dash ->
            val session = YunmoSession(route(), params(dash), size, {})
            val started = background { session.start() }
            dash.accept()
            dash.send(YunmoFrames.simple(YunmoFrames.CMD_REFUSED))
            val e = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
            assertTrue(e.cause?.message, e.cause?.message!!.contains("拒绝"))
        }
        Dash().use { dash ->
            val session = YunmoSession(route(), params(dash), size, {})
            val started = background { session.start() }
            dash.accept().handshake()
            started.get(3, TimeUnit.SECONDS)
            session.sendFrame(jpeg(10))
            dash.state(5)
            // 仪表退出后，下一次送帧（或等确认）抛出
            val e = assertThrows(IOException::class.java) {
                val deadline = System.currentTimeMillis() + 3000
                while (System.currentTimeMillis() < deadline) { session.sendFrame(jpeg(10)); Thread.sleep(20) }
            }
            assertTrue(e.message, e.message!!.contains("退出互联"))
            session.close()
        }
    }

    @Test fun missingAcksTimeOut() {
        Dash().use { dash ->
            val session = YunmoSession(route(), params(dash, YunmoParams(ackWaitMs = 300)), size, {})
            val started = background { session.start() }
            dash.accept().handshake()
            started.get(3, TimeUnit.SECONDS)
            session.sendFrame(jpeg(10))
            session.sendFrame(jpeg(10))
            val t = System.nanoTime()
            assertThrows(SocketTimeoutException::class.java) { session.sendFrame(jpeg(10)) }
            assertTrue((System.nanoTime() - t) / 1_000_000 >= 250)
            session.close()
        }
    }

    @Test fun cancelWakesHandshakeAndPendingSend() {
        Dash().use { dash ->
            val session = YunmoSession(route(), params(dash, YunmoParams(confirmWaitMs = 10_000)), size, {})
            val started = background { session.start() }
            dash.accept()
            dash.frame(); dash.frame()
            val t = System.nanoTime()
            session.cancel()
            assertThrows(ExecutionException::class.java) { started.get(2, TimeUnit.SECONDS) }
            assertTrue((System.nanoTime() - t) / 1_000_000 < 1500)
            assertTrue(dash.awaitEof())
        }
        Dash().use { dash ->
            val session = YunmoSession(route(), params(dash), size, {})
            val started = background { session.start() }
            dash.accept().handshake()
            started.get(3, TimeUnit.SECONDS)
            session.sendFrame(jpeg(10)); session.sendFrame(jpeg(10))
            val blocked = background { session.sendFrame(jpeg(10)) }
            Thread.sleep(200)
            session.cancel()
            assertThrows(ExecutionException::class.java) { blocked.get(2, TimeUnit.SECONDS) }
            // cancel 不关连接；close 才关
            session.close()
            dash.read(2 * (40 + 32))
            assertTrue(dash.awaitEof())
        }
    }

    @Test fun missingClusterAddressFailsImmediately() {
        val e = assertThrows(IOException::class.java) { YunmoSession(route(remote = null), YunmoParams(port = 1), size, {}).start() }
        assertTrue(e.message!!.contains("仪表地址"))
    }

    @Test fun connectRefusedFails() {
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        assertThrows(IOException::class.java) { YunmoSession(route(), YunmoParams(port = port), size, {}).start() }
    }

    @Test fun silentClusterTimesOut() {
        Dash().use { dash ->
            val session = YunmoSession(route(), params(dash, YunmoParams(readTimeoutMs = 300)), size, {})
            val started = background { session.start() }
            dash.accept().handshake()
            started.get(3, TimeUnit.SECONDS)
            // 仪表 300ms 不说话：读超时，会话失败
            Thread.sleep(600)
            assertThrows(IOException::class.java) { session.sendFrame(jpeg(10)) }
            session.close()
        }
    }
}
