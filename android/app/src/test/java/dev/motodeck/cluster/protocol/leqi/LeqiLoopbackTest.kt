// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.leqi

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * 乐骑机车的假仪表：按仪表蓝牙特征的四种组合（控制口有无 × 视频 TCP / UDP）在回环上开口，
 * 核对手机发的开始投屏、尺寸报文和视频报文，回 OK。没有实车，这是乐骑机车通用唯一的验证。
 */
class LeqiLoopbackTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    /** 手机屏幕 1200×2670：开始投屏发 1150、2560，尺寸报文发 2670、1200。 */
    private val phone = ClusterProtocol.VideoSize(1200, 2670)
    private val start = hex("AA BB CC 04 00 00 00 00 04 00 00 00 7E 04 00 0A")
    private val size = hex("AA BB CC 06 00 00 00 00 04 00 00 00 6E 0A B0 04")
    /** 竖屏 470×1024，横屏 1024×470，30fps，2000kbps。 */
    private val ok = hex("4F 4B D6 01 00 04 00 04 D6 01 1E D0 07")
    private val sps = hex("00 00 00 01 67 42 C0 1E 8C 8D")
    private val pps = hex("00 00 00 01 68 CE 3C 80")
    private val idr = hex("00 00 00 01 65 88 84 00")

    private fun hex(s: String) = s.split(" ").filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    private fun route(vararg features: String) = ClusterRoute("lo0", loopback, loopback, "测试", features = features.toSet())
    private fun <T> background(block: () -> T) = FutureTask(block).also { Thread(it, "leqi-test").start() }

    /** 手机侧不用 11111（假仪表也在本机），其余照默认值，只缩短重发间隔和等待。 */
    private fun params(control: Int, video: Int) = LeqiParams(
        controlPort = control, videoPort = video, udpLocalPort = 0,
        controlConnectTimeoutMs = 1_000, startResendMs = 150, negotiateTimeoutMs = 3_000,
    )

    private fun packet(input: DataInputStream): ByteArray {
        val head = ByteArray(12).also { input.readFully(it) }
        val length = ByteBuffer.wrap(head, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
        return head + ByteArray(length).also { input.readFully(it) }
    }

    private fun ey(json: String): ByteArray {
        val payload = json.toByteArray()
        return ByteBuffer.allocate(10 + payload.size).put(0x45).put(0x59).putInt(payload.size).putInt(0).put(payload).array()
    }

    /** 读完对端已发出的字节，最后看到连接关闭。 */
    private fun eof(s: Socket): Boolean = try {
        s.soTimeout = 3000
        val buffer = ByteArray(4096)
        while (s.getInputStream().read(buffer) >= 0) Unit
        true
    } catch (_: SocketTimeoutException) {
        false
    } catch (_: IOException) {
        true
    }

    /** 尺寸报文由单独的线程在第一帧时发，和视频报文的先后不固定：分开核对。 */
    private fun assertFirstFrame(packets: List<ByteArray>, ms: Long) {
        assertEquals(4, packets.size)
        assertEquals(1, packets.count { it.contentEquals(size) })
        val video = packets.filterNot { it.contentEquals(size) }
        assertArrayEquals(LeqiFrames.video(sps, ms), video[0])
        assertArrayEquals(LeqiFrames.video(pps, ms), video[1])
        assertArrayEquals(LeqiFrames.video(idr, ms), video[2])
    }

    @Test fun controlAndTcpVideoHandshakeResendsStartAndPushes() {
        ServerSocket(0, 1, loopback).use { controlServer ->
            ServerSocket(0, 1, loopback).use { videoServer ->
                controlServer.soTimeout = 3000
                videoServer.soTimeout = 3000
                var now = 10_000L
                val session = LeqiSession(
                    route("aaa9", "aaaa"), params(controlServer.localPort, videoServer.localPort), phone, 25, {},
                    clock = { now },
                ).also { assertEquals(LeqiFrames.Transport(control = true, tcpVideo = true), it.transport) }
                // 冻结的时钟只用来核对时间戳；重发间隔另用真实时钟的会话测
                val started = background { session.start() }
                val control = controlServer.accept()
                val video = videoServer.accept().apply { soTimeout = 3000 }
                val input = DataInputStream(video.getInputStream())
                assertArrayEquals(start, packet(input))
                // 控制口：EY 事件照收，开头不是 EY 的字节跳过
                control.getOutputStream().write(hex("00 00") + ey("{\"fun\":\"funSwitch\",\"data\":[]}"))
                // 非 OK 的回包忽略，OK 分两段到
                video.getOutputStream().write(hex("AA BB CC 0F 00 00 00 00 00 00 00 00 00"))
                video.getOutputStream().write(ok.copyOf(5))
                video.getOutputStream().write(ok.copyOfRange(5, ok.size))
                assertEquals(ClusterProtocol.VideoSize(1024, 470, 30), started.get(3, TimeUnit.SECONDS))
                // 再回一次参数不同的 OK：不影响
                video.getOutputStream().write(hex("4F 4B 00 02 00 01 00 02 00 01 0F D0 07"))

                now += 40
                session.sendFrame(sps + pps + idr)
                assertFirstFrame(List(4) { packet(input) }, 40)
                now += 33
                session.sendFrame(idr)
                assertArrayEquals(LeqiFrames.video(idr, 73), packet(input))
                // 控制口只收不发
                control.soTimeout = 200
                assertThrows(SocketTimeoutException::class.java) { control.getInputStream().read() }
                // 控制口断了，整个会话结束（由会话自动重试）
                control.close()
                val deadline = System.currentTimeMillis() + 3000
                while (System.currentTimeMillis() < deadline) {
                    try { session.sendFrame(idr); Thread.sleep(20) } catch (_: IOException) { break }
                }
                assertThrows(IOException::class.java) { session.sendFrame(idr) }
                assertTrue(eof(video))
                session.close()
            }
        }
    }

    @Test fun startIsResentEverySecondUntilOk() {
        ServerSocket(0, 1, loopback).use { videoServer ->
            videoServer.soTimeout = 3000
            val session = LeqiSession(route("aaaa"), params(1, videoServer.localPort), phone, 25, {})
            val started = background { session.start() }
            val video = videoServer.accept().apply { soTimeout = 3000 }
            val input = DataInputStream(video.getInputStream())
            val first = System.nanoTime()
            repeat(3) { assertArrayEquals(start, packet(input)) }
            assertTrue((System.nanoTime() - first) / 1_000_000 >= 2 * 150 - 50)
            video.getOutputStream().write(ok)
            assertEquals(ClusterProtocol.VideoSize(1024, 470, 30), started.get(3, TimeUnit.SECONDS))
            session.close()
            assertTrue(eof(video))
        }
    }

    @Test fun tcpVideoWithoutControlPortNeverDialsIt() {
        ServerSocket(0, 1, loopback).use { controlServer ->
            ServerSocket(0, 1, loopback).use { videoServer ->
                controlServer.soTimeout = 300
                videoServer.soTimeout = 3000
                val session = LeqiSession(route("aaaa"), params(controlServer.localPort, videoServer.localPort), phone, 25, {})
                val started = background { session.start() }
                val video = videoServer.accept()
                assertArrayEquals(start, packet(DataInputStream(video.getInputStream())))
                // 帧率 0 不可用：用车辆配置的帧率
                video.getOutputStream().write(hex("4F 4B D6 01 00 04 00 04 D6 01 00 D0 07"))
                assertEquals(ClusterProtocol.VideoSize(1024, 470, 25), started.get(3, TimeUnit.SECONDS))
                assertThrows(SocketTimeoutException::class.java) { controlServer.accept() }
                session.close()
            }
        }
    }

    @Test fun tcpVideoSkipsClusterEventsAndFallsBackToPortraitSize() {
        ServerSocket(0, 1, loopback).use { videoServer ->
            videoServer.soTimeout = 3000
            val session = LeqiSession(route("aaaa"), params(1, videoServer.localPort), phone, 25, {})
            val started = background { session.start() }
            val video = videoServer.accept()
            assertArrayEquals(start, packet(DataInputStream(video.getInputStream())))
            // 凯越 TCP 族仪表在视频口发的 JSON 事件（长度不是 13）、一个杂字节，之后才是 OK
            val json = "{\"fun\":\"status\"}".toByteArray()
            val event = ByteBuffer.allocate(12 + json.size).order(ByteOrder.LITTLE_ENDIAN)
                .put(hex("AA BB CC 0F")).putInt(0).putInt(json.size).put(json).array()
            // 横屏尺寸为 0：退到竖屏 470×1024
            video.getOutputStream().write(event + hex("00") + hex("4F 4B D6 01 00 04 00 00 00 00 1E D0 07"))
            assertEquals(ClusterProtocol.VideoSize(470, 1024, 30), started.get(3, TimeUnit.SECONDS))
            session.close()
        }
    }

    @Test fun udpLocalPortInUseFallsBackToAnyPort() {
        DatagramSocket(InetSocketAddress(loopback, 0)).use { taken ->
            DatagramSocket(InetSocketAddress(loopback, 0)).use { dash ->
                dash.soTimeout = 3000
                val logs = mutableListOf<String>()
                val session = LeqiSession(
                    route(), params(1, dash.localPort).copy(udpLocalPort = taken.localPort), phone, 25,
                    { synchronized(logs) { logs += it } },
                )
                val started = background { session.start() }
                val first = receive(dash)
                assertArrayEquals(start, first.second)
                assertTrue((first.first as InetSocketAddress).port != taken.localPort)
                dash.send(DatagramPacket(ok, ok.size, first.first))
                assertEquals(ClusterProtocol.VideoSize(1024, 470, 30), started.get(3, TimeUnit.SECONDS))
                assertTrue(synchronized(logs) { logs.any { "改用系统分配的端口" in it } })
                session.close()
            }
        }
    }

    @Test fun udpVideoWithControlPort() {
        ServerSocket(0, 1, loopback).use { controlServer ->
            DatagramSocket(InetSocketAddress(loopback, 0)).use { dash ->
                controlServer.soTimeout = 3000
                dash.soTimeout = 3000
                var now = 5_000L
                val session = LeqiSession(
                    route("aaa9"), params(controlServer.localPort, dash.localPort), phone, 25, {}, clock = { now },
                )
                val started = background { session.start() }
                val control = controlServer.accept()
                val first = receive(dash)
                assertArrayEquals(start, first.second)
                // 仪表按来源地址回 OK
                dash.send(DatagramPacket(ok, ok.size, first.first))
                assertEquals(ClusterProtocol.VideoSize(1024, 470, 30), started.get(3, TimeUnit.SECONDS))
                now += 20
                session.sendFrame(sps + pps + idr)
                assertFirstFrame(List(4) { receive(dash).second }, 20)
                // 超过 UDP 上限的一包丢掉，不结束会话
                session.sendFrame(byteArrayOf(0, 0, 0, 1, 0x65) + ByteArray(LeqiFrames.MAX_DATAGRAM))
                session.sendFrame(idr)
                assertArrayEquals(LeqiFrames.video(idr, 20), receive(dash).second)
                session.close()
                assertTrue(eof(control))
            }
        }
    }

    @Test fun udpVideoOnly() {
        DatagramSocket(InetSocketAddress(loopback, 0)).use { dash ->
            dash.soTimeout = 3000
            val session = LeqiSession(route(), params(1, dash.localPort), phone, 25, {})
            assertEquals(LeqiFrames.Transport(control = false, tcpVideo = false), session.transport)
            val started = background { session.start() }
            val first = receive(dash)
            assertArrayEquals(start, first.second)
            // 短于 13 字节的不算 OK
            dash.send(DatagramPacket(ok, 12, first.first))
            val again = receive(dash)
            assertArrayEquals(start, again.second)
            dash.send(DatagramPacket(ok, ok.size, again.first))
            assertEquals(ClusterProtocol.VideoSize(1024, 470, 30), started.get(3, TimeUnit.SECONDS))
            session.close()
        }
    }

    @Test fun noOkEndsTheHandshake() {
        DatagramSocket(InetSocketAddress(loopback, 0)).use { dash ->
            val session = LeqiSession(route(), params(1, dash.localPort).copy(negotiateTimeoutMs = 500), phone, 25, {})
            val error = assertThrows(ExecutionException::class.java) { background { session.start() }.get(3, TimeUnit.SECONDS) }
            assertTrue(error.cause is IOException)
            assertTrue(error.cause!!.message!!.contains("OK"))
        }
    }

    @Test fun controlPortRefusedGivesUpAfterTheConfiguredAttempts() {
        val closedPort = ServerSocket(0, 1, loopback).use { it.localPort }
        var attempts = 0
        val session = LeqiSession(
            route("aaa9", "aaaa"), params(closedPort, closedPort).copy(controlAttempts = 3), phone, 25,
            { if ("控制口第" in it) attempts++ },
        )
        val error = assertThrows(IOException::class.java) { session.start() }
        assertTrue(error.message!!.contains("重启仪表"))
        assertEquals(3, attempts)
        assertFalse(error.message!!.isEmpty())
    }

    private fun receive(socket: DatagramSocket): Pair<java.net.SocketAddress, ByteArray> {
        val buffer = ByteArray(70_000)
        val packet = DatagramPacket(buffer, buffer.size)
        socket.receive(packet)
        return packet.socketAddress to buffer.copyOf(packet.length)
    }
}
