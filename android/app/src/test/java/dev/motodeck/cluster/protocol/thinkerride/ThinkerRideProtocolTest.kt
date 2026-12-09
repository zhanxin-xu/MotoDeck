// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ThinkerRideProtocolTest.java（上游 4e2ebf2），
// 字节夹具与回环顺序逐项保留；CarWithin 的 ThinkerRide 实现移植自 MOTO-HUB（16b14b8，
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors，AGPL-3.0）。
// 改动：端口错开、蓝牙用假实现；新增「关键帧之前的帧丢掉」和「只认第一个回连地址」两项。
package dev.motodeck.cluster.protocol.thinkerride

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.Inet4Address
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class ThinkerRideProtocolTest {
    private val local = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val size = ClusterProtocol.VideoSize(1280, 640)

    @Test fun controlPacketsUseBigEndianUtf8LengthAndTail() {
        val json = "{\"name\":\"仪表\"}"
        val packet = ThinkerRideFrames.controlJson(json)
        val body = json.toByteArray(Charsets.UTF_8)
        assertArrayEquals(byteArrayOf(0xEE.toByte(), 0xFD.toByte(), 0, 0, 0, body.size.toByte()), packet.copyOf(6))
        assertArrayEquals(body, packet.copyOfRange(6, packet.size - 1))
        assertEquals(0xFF, packet.last().toInt() and 0xFF)
        assertFalse(ThinkerRideFrames.readControl(input(packet)))

        val stream = input(byteArrayOf(1, 17, 0, 0, 0, 2, 17, 34) + ThinkerRideFrames.KEEPALIVE)
        assertFalse(ThinkerRideFrames.readControl(stream))
        assertTrue(ThinkerRideFrames.readControl(stream))
        assertEquals(-1, stream.read())
    }

    @Test fun rejectsInvalidControlLengthMarkersAndTruncation() {
        for (length in intArrayOf(-1, 65537)) {
            val stream = input(ByteBuffer.allocate(6).putShort(0xEEFD.toShort()).putInt(length).array())
            assertThrows(IOException::class.java) { ThinkerRideFrames.readControl(stream) }
        }
        val packet = ThinkerRideFrames.controlJson("{}")
        assertThrows(EOFException::class.java) { ThinkerRideFrames.readControl(input(packet.copyOf(packet.size - 1))) }
        packet[packet.size - 1] = 0
        assertThrows(IOException::class.java) { ThinkerRideFrames.readControl(input(packet)) }
        assertThrows(IOException::class.java) { ThinkerRideFrames.readControl(input(byteArrayOf(2, 2, 0, 0, 0, 0))) }
        assertThrows(IOException::class.java) { ThinkerRideFrames.readControl(input(ThinkerRideFrames.controlJson("{broken"))) }
    }

    @Test fun activationIsCheckedOnlyForTucResponses() {
        assertFalse(readJson("{\"func\":\"TUC\",\"tucs\":1}"))
        assertFalse(readJson("{\"func\":\"TUC\",\"act\":\"GET\"}"))
        assertFalse(readJson("{\"func\":\"INSIDENAVI\",\"tucs\":0}"))
        assertFalse(readJson("[]"))
        val error = assertThrows(IOException::class.java) { readJson("{\"func\":\"TUC\",\"tucs\":0}") }
        assertTrue(error.message!!.contains("尚未激活"))
        assertThrows(IOException::class.java) { readJson("{\"func\":\"TUC\",\"tucs\":false}") }
    }

    @Test fun handshakeAndVideoHeadersMatchCarWithinFixtures() {
        val handshake = ThinkerRideFrames.handshake("CarWithin")
        assertEquals(290, handshake.size)
        assertArrayEquals(byteArrayOf(1, 1, 0, 0, 0, 0, 1, 23, 0, 0, 0, 4, 0, 0, 0, 2, 1, 18, 0, 0, 1, 0), handshake.copyOf(22))
        assertArrayEquals("CarWithin".toByteArray(), handshake.copyOfRange(22, 31))
        assertArrayEquals(ByteArray(247), handshake.copyOfRange(31, 278))
        assertArrayEquals(byteArrayOf(1, 14, 0, 0, 0, 0, 1, 17, 0, 0, 0, 0), handshake.copyOfRange(278, 290))

        val header = ThinkerRideFrames.videoHeader(1280, 640)
        assertEquals(69, header.size)
        assertEquals(0, header[0].toInt())
        assertArrayEquals("android".toByteArray(), header.copyOfRange(1, 8))
        assertArrayEquals(ByteArray(57), header.copyOfRange(8, 65))
        assertArrayEquals(byteArrayOf(5, 0, 2, 128.toByte()), header.copyOfRange(65, 69))
        assertArrayEquals(byteArrayOf(2, 88, 4, 0), ThinkerRideFrames.videoHeader(600, 1024).copyOfRange(65, 69))
    }

    @Test fun rawBleChunksPreserveUtf8AndReassembleEscapedAndConcatenatedObjects() {
        val stream = ThinkerRideFrames.JsonStream()
        assertTrue(stream.append("\u0000{\"act\":\"send_pair".toByteArray()).isEmpty())
        val messages = stream.append("result\",\"result\":1}{\"nested\":{\"text\":\"}\\\"\"}}".toByteArray())
        assertEquals(2, messages.size)
        assertEquals("send_pairresult", messages[0].getString("act"))
        assertEquals(1, messages[0].getInt("result"))
        assertEquals("}\"", messages[1].getJSONObject("nested").getString("text"))

        val json = "{\"name\":\"仪表仪表仪表仪表\"}".toByteArray()
        assertArrayEquals(json, ThinkerRideFrames.rawChunks(json, 100)[0])
        val chunks = ThinkerRideFrames.rawChunks(json, 20)
        assertEquals(2, chunks.size)
        assertEquals(20, chunks[0].size) // 切开了一个多字节字符
        assertTrue(stream.append(chunks[0]).isEmpty())
        assertEquals("仪表仪表仪表仪表", stream.append(chunks[1])[0].getString("name"))
    }

    @Test fun bleAssemblerRecoversFromMalformedAndOversizedNotifications() {
        val stream = ThinkerRideFrames.JsonStream()
        assertTrue(stream.append("{invalid}".toByteArray()).isEmpty())
        val oversized = ByteArray(8193) { 'x'.code.toByte() }
        oversized[0] = '{'.code.toByte()
        assertTrue(stream.append(oversized).isEmpty())
        assertEquals(13, stream.append("{\"msg_id\":13}".toByteArray())[0].getInt("msg_id"))
    }

    @Test fun loopbackWaitsForPairingThenStreamsAnnexBAndHeartbeats() {
        val params = params(52_000)
        val ble = TestBle(params)
        // 连仪表 Wi‑Fi 时事先不知道仪表地址
        val session = ThinkerRideSession(route(null), params, size, ble, {})
        val started = start(session, ble)
        connect(params.controlPort).use { control ->
            connect(params.mirrorPort).use { mirror ->
                connect(params.videoPort).use { video ->
                    val controlInput = DataInputStream(control.getInputStream())
                    assertEquals("{\"act\":\"GET\",\"func\":\"TUC\",\"msg_id\":27}", readJsonPacket(controlInput))
                    val controlOutput = control.getOutputStream()
                    controlOutput.write(ThinkerRideFrames.KEEPALIVE)
                    assertArrayEquals(byteArrayOf(2, 1, 0, 0, 0, 0), read(controlInput, 6))
                    assertArrayEquals(ThinkerRideFrames.handshake("CarWithin"), read(controlInput, 290))
                    assertEquals("{\"func\":\"INSIDENAVI\",\"msg_id\":27,\"query\":2}", readJsonPacket(controlInput))
                    assertEquals("{\"func\":\"INSIDENAVI\",\"msg_id\":27,\"query\":1}", readJsonPacket(controlInput))
                    controlOutput.write(ThinkerRideFrames.controlJson("{\"func\":\"TUC\",\"tucs\":1}"))
                    controlOutput.write(ThinkerRideFrames.KEEPALIVE)
                    assertArrayEquals(ThinkerRideFrames.KEEPALIVE, read(controlInput, 6))

                    val videoInput = DataInputStream(video.getInputStream())
                    assertArrayEquals(ThinkerRideFrames.videoHeader(1280, 640), read(videoInput, 69))
                    assertArrayEquals(ThinkerRideFrames.KEEPALIVE, read(DataInputStream(mirror.getInputStream()), 6))
                    assertFalse("蓝牙确认前不能算就绪", started.isDone)
                    ble.ready!!.invoke()
                    assertEquals(size, started.get(3, TimeUnit.SECONDS))

                    // 关键帧之前的帧丢掉；编码器出的关键帧前面带 SPS/PPS
                    session.sendFrame(byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte()))
                    val frame = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0, 0, 0, 1, 0x65, 0x88.toByte())
                    session.sendFrame(frame)
                    // 视频心跳和视频帧共用一条 socket，谁先到都可以
                    var head = read(videoInput, 6)
                    if (head.contentEquals(ThinkerRideFrames.KEEPALIVE)) head = read(videoInput, 6)
                    val next = head + read(videoInput, frame.size - 6)
                    assertArrayEquals(frame, next)
                    // 之后的非关键帧照常推送
                    val delta = byteArrayOf(0, 0, 0, 1, 0x41, 0x9B.toByte())
                    session.sendFrame(delta)
                    var tail = read(videoInput, 6)
                    if (tail.contentEquals(ThinkerRideFrames.KEEPALIVE)) tail = read(videoInput, 6)
                    assertArrayEquals(delta, tail)

                    session.close()
                    assertTrue(ble.closed.await(1, TimeUnit.SECONDS))
                    assertThrows(IOException::class.java) { session.sendFrame(frame) }
                    assertEquals(-1, controlInput.read())
                }
            }
        }
    }

    @Test fun inactiveDashboardClosesSessionBeforeStreaming() {
        val params = params(52_100)
        val ble = TestBle(params)
        val session = ThinkerRideSession(route(local), params, size, ble, {})
        val started = start(session, ble)
        ble.ready!!.invoke()
        connect(params.controlPort).use { control ->
            val input = DataInputStream(control.getInputStream())
            readJsonPacket(input)
            control.getOutputStream().write(ThinkerRideFrames.controlJson("{\"func\":\"TUC\",\"tucs\":0}"))
            val error = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
            assertTrue(error.cause!!.message!!.contains("尚未激活"))
            assertTrue(ble.closed.await(1, TimeUnit.SECONDS))
            assertEquals(-1, input.read())
        }
    }

    @Test fun bleFailureEndsTheHandshake() {
        val params = params(52_200)
        val ble = TestBle(params)
        val session = ThinkerRideSession(route(null), params, size, ble, {})
        val started = start(session, ble)
        ble.failed!!.invoke("仪表蓝牙配对未确认，请在仪表上确认并重试")
        val error = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
        assertTrue(error.cause!!.message!!.contains("配对未确认"))
    }

    @Test fun acceptsOnlyTheExpectedPeer() {
        val params = params(52_300).copy(readyTimeoutMs = 1500)
        val ble = TestBle(params)
        // 仪表地址已知且不是回环：回环上来的连接要被拒
        val session = ThinkerRideSession(route(InetAddress.getByName("10.255.255.1") as Inet4Address), params, size, ble, {})
        val started = start(session, ble)
        connect(params.controlPort).use { stranger ->
            assertEquals(-1, stranger.getInputStream().read())
        }
        assertThrows(ExecutionException::class.java) { started.get(5, TimeUnit.SECONDS) }
    }

    @Test fun cancelEndsThePairingWaitPromptly() {
        val params = params(52_500)
        val ble = TestBle(params)
        val session = ThinkerRideSession(route(null), params, size, ble, {})
        val started = start(session, ble)
        val began = System.nanoTime()
        session.cancel()
        assertThrows(ExecutionException::class.java) { started.get(2, TimeUnit.SECONDS) }
        assertTrue("取消后应立刻结束等待", System.nanoTime() - began < TimeUnit.SECONDS.toNanos(2))
        assertTrue(ble.closed.await(1, TimeUnit.SECONDS))
    }

    @Test fun shutdownWhileWaitingReleasesAllListeners() {
        val params = params(52_400)
        val ble = TestBle(params)
        val session = ThinkerRideSession(route(local), params, size, ble, {})
        val started = start(session, ble)
        session.close()
        assertTrue(ble.closed.await(1, TimeUnit.SECONDS))
        val error = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
        assertTrue(error.cause is IOException)
        // Linux 上另一线程阻塞在 accept() 时，Java 会推迟到该线程醒来才真正释放端口（几毫秒），
        // 所以允许短暂重试；要求的是监听最终都被释放（CI 上曾因立刻绑定失败）
        for (port in intArrayOf(params.controlPort, params.mirrorPort, params.videoPort)) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var lastError: IOException? = null
            while (true) {
                try {
                    ServerSocket().use { bound ->
                        bound.reuseAddress = true
                        bound.bind(InetSocketAddress(local, port))
                    }
                    break
                } catch (e: IOException) {
                    lastError = e
                    if (System.nanoTime() > deadline) throw AssertionError("端口 $port 关闭 2 秒后仍未释放", lastError)
                    Thread.sleep(20)
                }
            }
        }
    }

    @Test fun defaultsMatchCarWithin() {
        val p = ThinkerRideParams()
        assertEquals(17818, p.controlPort)
        assertEquals(15457, p.mirrorPort)
        assertEquals(15456, p.videoPort)
        assertEquals("CarWithin", p.handshakeName)
        assertEquals(90_000L, p.readyTimeoutMs)
        assertEquals("0000e0ff-3c17-d293-8e48-14fe2e4da212", ThinkerRideBle.SERVICE.toString())
    }

    /** 假蓝牙：开始时核对三个端口确实已经在监听（再绑同一地址端口必须失败）。 */
    private inner class TestBle(private val ports: ThinkerRideParams) : ThinkerRideSession.Signal {
        val listening = CountDownLatch(1)
        val closed = CountDownLatch(1)
        @Volatile var portsWereListening = false
        @Volatile var ready: (() -> Unit)? = null
        @Volatile var failed: ((String) -> Unit)? = null

        override fun start(ready: () -> Unit, failed: (String) -> Unit) {
            this.ready = ready
            this.failed = failed
            portsWereListening = intArrayOf(ports.controlPort, ports.mirrorPort, ports.videoPort).all { port ->
                ServerSocket().use { probe ->
                    try { probe.bind(InetSocketAddress(local, port)); false } catch (_: BindException) { true }
                }
            }
            listening.countDown()
        }

        override fun close() { closed.countDown() }
        override fun awaitClosed() {}
    }

    private fun params(base: Int) = ThinkerRideParams(controlPort = base + 18, mirrorPort = base + 57, videoPort = base + 56)

    private fun route(remote: Inet4Address?) = ClusterRoute("lo0", local, remote, "测试")

    private fun start(session: ThinkerRideSession, ble: TestBle): FutureTask<ClusterProtocol.VideoSize> {
        val task = FutureTask { session.start() }
        Thread(task, "thinkerride-test").start()
        assertTrue("蓝牙没有开始", ble.listening.await(3, TimeUnit.SECONDS))
        assertTrue("三个端口必须在蓝牙开始前监听好", ble.portsWereListening)
        return task
    }

    private fun connect(port: Int): Socket = Socket().apply {
        try {
            connect(InetSocketAddress(local, port), 3000)
            soTimeout = 4000
        } catch (e: IOException) {
            close(); throw e
        }
    }

    private fun input(bytes: ByteArray) = DataInputStream(ByteArrayInputStream(bytes))

    private fun readJson(json: String) = ThinkerRideFrames.readControl(input(ThinkerRideFrames.controlJson(json)))

    private fun readJsonPacket(input: DataInputStream): String {
        assertEquals(0xEEFD, input.readUnsignedShort())
        val json = String(read(input, input.readInt()), Charsets.UTF_8)
        assertEquals(0xFF, input.readUnsignedByte())
        return json
    }

    private fun read(input: DataInputStream, length: Int) = ByteArray(length).also { input.readFully(it) }
}
