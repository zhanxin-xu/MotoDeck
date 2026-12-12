// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ThinkerRideProtocolTest.java（上游 4e2ebf2），
// 字节夹具与回环顺序逐项保留；CarWithin 的 ThinkerRide 实现移植自 MOTO-HUB（16b14b8，
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors，AGPL-3.0）。
// 改动：端口错开、蓝牙配对与 TCP 投屏解耦；新增「关键帧之前的帧丢掉」和「只认第一个回连地址」两项。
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
        assertThrows(IOException::class.java) { ThinkerRideFrames.readControl(input(byteArrayOf(99, 2, 0, 0, 0, 0))) }
        assertThrows(IOException::class.java) { ThinkerRideFrames.readControl(input(ThinkerRideFrames.controlJson("{broken"))) }
    }

    @Test fun activationIsCheckedOnlyForTucResponses() {
        assertFalse(readJson("{\"msg_id\":27,\"func\":\"TUC\",\"act\":\"SEND\",\"tuc\":\"TEST-DEVICE-0001\",\"tucs\":1}"))
        assertFalse(readJson("{\"func\":\"TUC\",\"act\":\"GET\"}"))
        assertFalse(readJson("{\"func\":\"INSIDENAVI\",\"tucs\":0}"))
        assertFalse(readJson("[]"))
        val error = assertThrows(IOException::class.java) { readJson("{\"msg_id\":27,\"func\":\"TUC\",\"act\":\"SEND\",\"tuc\":\"TEST-DEVICE-0001\",\"tucs\":0}") }
        assertTrue(error.message!!.contains("尚未激活"))
        assertThrows(IOException::class.java) { readJson("{\"msg_id\":27,\"func\":\"TUC\",\"act\":\"SEND\",\"tuc\":\"TEST-DEVICE-0001\",\"tucs\":false}") }
    }

    @Test fun onlyValidTucSendActivatesTheCurrentSession() {
        var active = false
        fun receive(message: String) = ThinkerRideFrames.readControl(input(ThinkerRideFrames.controlJson(message)), onActivated = { active = true })
        receive("""{"func":"TUC","tucs":1}""")
        receive("""{"msg_id":27,"func":"TUC","act":"STATUS","tucs":1}""")
        assertFalse(active)
        assertThrows(ThinkerRideFrames.Inactive::class.java) {
            receive("""{"msg_id":27,"func":"TUC","act":"SEND","tucs":1,"tuc":"short"}""")
        }
        receive("""{"msg_id":27,"func":"TUC","act":"SEND","tucs":1,"tuc":"TEST-DEVICE-0001"}""")
        assertTrue(active)
    }

    @Test fun bleWaitsForVersionBeforeSyncAndNeverChangesRecorderSettings() {
        val ble = ThinkerBleHandshake(ThinkerPairing.PAIR_INFO)
        val accepted = org.json.JSONObject("""{"act":"send_pairresult","result":2}""")
        assertFalse(ble.ready(false, accepted))
        assertTrue(ble.ready(true))
        assertTrue(ThinkerBleHandshake(0).ready(false))
        assertTrue(ThinkerBleHandshake(ThinkerPairing.NO_BOND or ThinkerPairing.PAIR_INFO).ready(false, accepted))
        assertTrue(ble.onVersion(accepted, "").isEmpty())
        val reply = org.json.JSONObject("""{"msg_id":10,"item":6,"version":"VE=TEST"}""")
        val messages = ble.onVersion(reply, "2026-01-01 00:00:00")
        assertEquals(listOf(11, 24, 26, 27, 54, 27, 27), messages.map { org.json.JSONObject(it).getInt("msg_id") })
        assertEquals(listOf(2, 1), messages.takeLast(2).map { org.json.JSONObject(it).getInt("query") })
        assertTrue(ble.onVersion(reply, "").isEmpty())
    }

    @Test fun controlVersionDebounceAndFirstAddress() {
        val state = ThinkerControlState(0)
        assertFalse(state.regular(99_999_999L))
        assertTrue(state.regular(100_000_000L))
        assertFalse(state.regular(100_000_001L))
        assertTrue(state.addressReceived())
        assertFalse(state.addressReceived())
        state.version("VE=TEST")
        assertFalse(state.regular(500_000_000L))
    }

    @Test fun idrPaddingAndLengthBoundaries() {
        assertTrue(ThinkerRideFrames.blankIdr(ByteArray(299) { 1 }))
        val data = ByteArray(300) { 1 }
        data.fill(0, 220)
        assertFalse(ThinkerRideFrames.blankIdr(data))
        data[219] = 0
        assertTrue(ThinkerRideFrames.blankIdr(data))
    }

    @Test fun introductionAndVideoHeaders() {
        val intro = ThinkerRideFrames.wifiIntroduction()
        assertEquals(278, intro.size)
        assertArrayEquals(byteArrayOf(1, 1, 0, 0, 0, 0, 1, 23, 0, 0, 0, 4, 0, 0, 0, 2, 1, 12, 0, 0, 1, 0), intro.copyOf(22))
        assertArrayEquals(ByteArray(256), intro.copyOfRange(22, 278))
        assertArrayEquals(byteArrayOf(1, 14, 0, 0, 0, 0), ThinkerRideFrames.productQuery())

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

    @Test fun loopbackStreamsAnnexBWithoutBluetoothAndSendsMirrorHeartbeats() {
        val params = params(52_000)
        val listening = CountDownLatch(1)
        // 连仪表 Wi‑Fi 时事先不知道仪表地址
        val session = ThinkerRideSession(route(null), params, size, {}, { listening.countDown() })
        val started = start(session, listening)
        connect(params.controlPort).use { control ->
            connect(params.mirrorPort).use { mirror ->
                connect(params.videoPort).use { video ->
                    val controlInput = DataInputStream(control.getInputStream())
                    assertEquals("{\"msg_id\":27,\"func\":\"TUC\",\"act\":\"GET\"}", readJsonPacket(controlInput))
                    assertArrayEquals(ThinkerRideFrames.wifiIntroduction(), read(controlInput, 278))
                    val controlOutput = control.getOutputStream()
                    readInitialPoll(controlInput)
                    controlOutput.write(ThinkerRideFrames.KEEPALIVE)
                    controlOutput.write(firmware("VE=TEST_MO=PANEL_TUC=1"))
                    assertArrayEquals(ThinkerRideFrames.productQuery(), read(controlInput, 6))
                    assertArrayEquals(byteArrayOf(1, 17, 0, 0, 0, 0), read(controlInput, 6))
                    assertEquals("{\"msg_id\":27,\"func\":\"INSIDENAVI\",\"query\":2}", readJsonPacket(controlInput))
                    assertEquals("{\"msg_id\":27,\"func\":\"INSIDENAVI\",\"query\":1}", readJsonPacket(controlInput))
                    controlOutput.write(ThinkerRideFrames.controlJson("{\"msg_id\":27,\"func\":\"TUC\",\"act\":\"SEND\",\"tuc\":\"TEST-DEVICE-0001\",\"tucs\":1}"))
                    controlOutput.write(addressReply())
                    assertArrayEquals(ThinkerRideFrames.productQuery(), read(controlInput, 6))

                    val videoInput = DataInputStream(video.getInputStream())
                    assertArrayEquals(ThinkerRideFrames.videoHeader(1280, 640), read(videoInput, 69))
                    assertArrayEquals(ThinkerRideFrames.KEEPALIVE, read(DataInputStream(mirror.getInputStream()), 6))
                    assertEquals(size, started.get(3, TimeUnit.SECONDS))

                    // 关键帧之前的帧丢掉；编码器出的关键帧前面带 SPS/PPS
                    session.sendFrame(byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte()))
                    val frame = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0, 0, 0, 1, 0x65, 0x88.toByte())
                    session.sendFrame(frame)
                    assertArrayEquals(frame, read(videoInput, frame.size))
                    // 之后的非关键帧照常推送
                    val delta = byteArrayOf(0, 0, 0, 1, 0x41, 0x9B.toByte())
                    session.sendFrame(delta)
                    assertArrayEquals(delta, read(videoInput, delta.size))

                    session.close()
                    assertThrows(IOException::class.java) { session.sendFrame(frame) }
                    assertEquals(-1, controlInput.read())
                }
            }
        }
    }

    /** 复现车友的控制 → 视频 → 镜像顺序，镜像通道晚到时仍可推帧。 */
    @Test fun wifiOnlyStreamsBeforeMirrorWithoutBle() {
        val params = params(52_600)
        val listening = CountDownLatch(1)
        val session = ThinkerRideSession(route(null), params, size, {}, { listening.countDown() })
        val started = FutureTask { session.start() }
        Thread(started, "thinkerride-wifi-test").start()
        try {
            assertTrue(listening.await(3, TimeUnit.SECONDS))
            connect(params.controlPort).use { control ->
                val input = DataInputStream(control.getInputStream())
                assertTrue(readJsonPacket(input).contains("TUC"))
                assertArrayEquals(ThinkerRideFrames.wifiIntroduction(), read(input, 278))
                readInitialPoll(input)
                control.getOutputStream().write(firmware("VE=TEST_MO=PANEL"))
                assertArrayEquals(ThinkerRideFrames.productQuery(), read(input, 6))
                assertArrayEquals(ThinkerRideFrames.addressQuery(), read(input, 6))
                repeat(2) { readJsonPacket(input) }
                connect(params.videoPort).use { video ->
                    val media = DataInputStream(video.getInputStream())
                    assertArrayEquals(ThinkerRideFrames.videoHeader(1280, 640), read(media, 69))
                    assertEquals(size, started.get(3, TimeUnit.SECONDS))
                    connect(params.mirrorPort).use {
                        val frame = byteArrayOf(0, 0, 0, 1, 0x65, 0x42)
                        session.sendFrame(frame)
                        assertArrayEquals(frame, read(media, frame.size))
                    }
                }
            }
        } finally {
            session.close()
            session.awaitReleased()
        }
    }

    @Test fun controlSeparatesProductFromScreenAndHandlesFirmware() {
        var product = -1
        var version = false
        var shape = -1
        val stream = input(byteArrayOf(1, 15, 0, 0, 0, 4, 0, 0, 0, 6) +
            firmware("VE=TEST_MO=PANEL") + ThinkerRideFrames.controlJson("""{"screenShape":8}"""))
        ThinkerRideFrames.readControl(stream, { shape = it }, { product = it })
        assertEquals(6, product)
        assertEquals(-1, shape)
        ThinkerRideFrames.readControl(stream, onVersion = { version = it == "VE=TEST_MO=PANEL" })
        assertTrue(version)
        ThinkerRideFrames.readControl(stream, { shape = it })
        assertEquals(8, shape)
        assertEquals(ClusterProtocol.VideoSize(800, 480), ThinkerRideFrames.screenSize(shape))
        assertEquals(null, ThinkerRideFrames.screenSize(999))
    }

    private fun firmware(value: String) = byteArrayOf(1, 1, 0, 0, 1, 0) + value.toByteArray().copyOf(256)

    @Test fun compatibilityHandshakeMatchesFirstWifiBuildAndRunsOnlyOnce() {
        val state = ThinkerControlState(0)
        val prefix = byteArrayOf(1, 1, 0, 0, 0, 0, 1, 23, 0, 0, 0, 4, 0, 0, 0, 2, 1, 18, 0, 0, 1, 0)
        val suffix = byteArrayOf(1, 14, 0, 0, 0, 0, 1, 17, 0, 0, 0, 0)
        val expected = prefix + "CarWithin".toByteArray().copyOf(256) + suffix
        assertEquals(290, expected.size)
        state.product(3, 0)
        state.product(3, 1_500_000_000L)
        assertFalse(state.tryCompatibility(1_999_999_999L) { error("不能提前发送") })
        assertTrue(state.tryCompatibility(2_000_000_000L) {
            assertFalse(state.ready)
            assertArrayEquals(expected + ThinkerRideFrames.navigationQuery(2) + ThinkerRideFrames.navigationQuery(1), it)
        })
        assertTrue(state.ready)
        assertFalse(state.activated)
        assertFalse(state.tryCompatibility(8_000_000_000L) { error("不能重复发送") })
        assertTrue(state.tick().isEmpty())
        assertFalse(state.regular(9_000_000_000L))
    }

    @Test fun onlyProductThreeWithoutVersionOrActivationCanUseCompatibility() {
        fun skip(state: ThinkerControlState) {
            assertFalse(state.tryCompatibility(10_000_000_000L) { error("不应切换") })
        }
        skip(ThinkerControlState())
        skip(ThinkerControlState().apply { product(3, 0); product(6, 1) })
        skip(ThinkerControlState().apply { product(3, 0); activated = true })
        skip(ThinkerControlState().apply { product(3, 0); version("VE=OLD") })
        val tagged = ThinkerControlState().apply { product(3, 0); version("VE=TEST_TUC=1") }
        skip(tagged)
        assertFalse(tagged.ready)
        val short = ThinkerControlState().apply { product(3, 0) }
        val payload = "VE=SHORT_TUC=1".toByteArray().copyOf(128)
        ThinkerRideFrames.readControl(input(byteArrayOf(1, 1, 0, 0, 0, -128) + payload), onVersion = { short.version(it) })
        skip(short)
        assertFalse(short.ready)
    }

    @Test fun compatibilityWriteFailureAndActivationRefusalDoNotAllowStreaming() {
        val state = ThinkerControlState().apply { product(3, 0) }
        assertThrows(IOException::class.java) { state.tryCompatibility(3_000_000_000L) { throw IOException("写入失败") } }
        assertFalse(state.ready)
        assertThrows(ThinkerRideFrames.Inactive::class.java) { readJson("""{"func":"TUC","tucs":0}""") }
        assertThrows(ThinkerRideFrames.Inactive::class.java) { readJson("""{"func":"TUC","tucs":false}""") }
    }

    @Test fun delayedActivationMarkerOverridesEarlierUntaggedReply() {
        val state = ThinkerControlState().apply { product(3, 0) }
        assertTrue(state.tryCompatibility(3_000_000_000L) {})
        assertTrue(state.version("VE=PARTIAL").isEmpty())
        assertArrayEquals(ThinkerRideFrames.activationQuery(), state.version("VE=FULL_TUC=1").single())
        assertTrue(state.version("VE=PARTIAL").isEmpty())
        assertFalse(state.ready)
    }

    @Test fun lateTaggedVersionRequiresActivationWithoutRepeatingNavigation() {
        val state = ThinkerControlState().apply { product(3, 0) }
        assertTrue(state.tryCompatibility(3_000_000_000L) {})
        assertArrayEquals(ThinkerRideFrames.activationQuery(), state.version("VE=LATE_TUC=1").single())
        assertFalse(state.ready)
        assertArrayEquals(ThinkerRideFrames.activationQuery(), state.tick().single())
        assertFalse(state.tryCompatibility(6_000_000_000L) { error("等待激活时不能切换") })
        state.activated = true
        assertTrue(state.ready)
    }

    /**
     * 22 款 525X 回归场景，见 docs/validation/kove-525x-2022-thinkerride.md。
     * 按日志模拟只上报形态 3 的仪表，收到首版握手和导航查询后才接视频。实车原始报文未知。
     */
    @Test fun productOnlyDashboardStartsVideoAfterCompatibilityHandshake() {
        val params = params(37_600)
        val listening = CountDownLatch(1)
        val session = ThinkerRideSession(route(null), params, size, {}, { listening.countDown() })
        val started = start(session, listening)
        try {
            connect(params.controlPort).use { control ->
                val input = DataInputStream(control.getInputStream())
                assertEquals(ThinkerRideFrames.ACTIVATION, readJsonPacket(input))
                assertArrayEquals(ThinkerRideFrames.wifiIntroduction(), read(input, 278))
                readInitialPoll(input)
                val output = control.getOutputStream()
                output.write(byteArrayOf(1, 15, 0, 0, 0, 4, 0, 0, 0, 3))
                // 自动补查期间可能有多条 6 字节版本或地址查询，直到握手里的设备类型命令。
                val expected = ThinkerRideFrames.compatibilityHandshake()
                var previous = ByteArray(0)
                var current = read(input, 6)
                var remaining = 12
                while (current.contentEquals(ThinkerRideFrames.versionQuery()) || current.contentEquals(ThinkerRideFrames.addressQuery())) {
                    assertTrue(remaining-- > 0)
                    previous = current
                    current = read(input, 6)
                }
                assertArrayEquals(expected, previous + current + read(input, 278))
                for (query in listOf(2, 1)) assertEquals(ThinkerRideFrames.navigationMessage(query), readJsonPacket(input))
                assertFalse(started.isDone)
                output.write(ThinkerRideFrames.KEEPALIVE)
                assertArrayEquals(ThinkerRideFrames.KEEPALIVE, read(input, 6))
                connect(params.videoPort).use { video ->
                    val media = DataInputStream(video.getInputStream())
                    assertEquals(size, started.get(3, TimeUnit.SECONDS))
                    assertArrayEquals(ThinkerRideFrames.videoHeader(1280, 640), read(media, 69))
                    val frame = byteArrayOf(0, 0, 0, 1, 0x65, 0x42)
                    session.sendFrame(frame)
                    assertArrayEquals(frame, read(media, frame.size))
                    output.write(firmware("VE=LATE_TUC=1"))
                    assertEquals(ThinkerRideFrames.ACTIVATION, readJsonPacket(input))
                    session.sendFrame(frame)
                    output.write(ThinkerRideFrames.controlJson("""{"msg_id":27,"func":"TUC","act":"SEND","tucs":0}"""))
                    assertEquals(-1, media.read())
                }
            }
        } finally { session.close() }
    }

    @Test fun productAndVideoDoNotNeedFirmwareInEitherOrder() {
        for (early in listOf(false, true)) {
            val params = params(if (early) 37_800 else 37_900)
            val listening = CountDownLatch(1)
            val events = java.util.concurrent.CopyOnWriteArrayList<String>()
            val session = ThinkerRideSession(route(null), params, size, { events.add(it) }, { listening.countDown() }, debug = true)
            val started = start(session, listening)
            try {
                connect(params.controlPort).use { control ->
                    val input = DataInputStream(control.getInputStream())
                    readJsonPacket(input)
                    read(input, 278)
                    readInitialPoll(input)
                    val output = control.getOutputStream()
                    // 新录屏未给出原始字节。用非 3 的形态验证不靠 525X 补发逻辑也可以推流。
                    val product = byteArrayOf(1, 15, 0, 0, 0, 4, 0, 0, 0, if (early) 3 else 2)
                    if (!early) output.write(product)
                    connect(params.videoPort).use { video ->
                        val media = DataInputStream(video.getInputStream())
                        if (early) {
                            video.soTimeout = 150
                            assertThrows(java.net.SocketTimeoutException::class.java) { media.read() }
                            output.write(product)
                        }
                        video.soTimeout = 1500
                        assertArrayEquals(ThinkerRideFrames.videoHeader(1280, 640), read(media, 69))
                        assertEquals(size, started.get(2, TimeUnit.SECONDS))
                        val frame = byteArrayOf(0, 0, 0, 1, 0x65, 0x42)
                        session.sendFrame(frame)
                        assertArrayEquals(frame, read(media, frame.size))
                        assertTrue(events.any { "控制收包 0x010f" in it })
                        assertTrue(events.any { "控制发包 0x0101/0 0x0117/4 0x010c/256" in it })
                        assertFalse(events.any { "已发首版" in it })
                        output.write(firmware("VE=PRIVATE_TUC=1"))
                        var count = 0
                        while (events.none { "等待激活确认" in it } && count++ < 100) Thread.sleep(10)
                        assertTrue(events.any { "等待激活确认" in it })
                        assertFalse(events.any { "PRIVATE" in it })
                        session.sendFrame(frame)
                        video.soTimeout = 200
                        assertThrows(java.net.SocketTimeoutException::class.java) { media.read() }
                    }
                }
            } finally { session.close() }
        }
    }

    @Test fun reportOnlyCopiesTheLatestThinkerSessionWithoutRawErrors() {
        val log = listOf(
            "ThinkerRide：开始连接 旧记录", "ThinkerRide：端口 17818 已接入",
            "ThinkerRide：开始连接 思骑 R2", "启动 PRIVATE", "ThinkerRide：会话结束：PRIVATE",
            "ThinkerRide：+12 ms 控制发包 0x0101/0", "ThinkerRide：仪表产品形态 3",
        ).joinToString("\n") { "12:34:56.789 $it" }
        val report = thinkerReport(log)
        assertEquals(3, report.lines().size)
        assertTrue("思骑 R2" in report && "控制发包" in report && "仪表产品形态 3" in report)
        assertFalse("PRIVATE" in report || "旧记录" in report || "17818" in report)
    }

    @Test fun bitrateDependsOnPhysicalMemoryAndActualSize() {
        val pixels = 600 * 1024
        for ((gib, multiplier) in listOf(4 to 1, 6 to 2, 8 to 2, 12 to 3)) {
            assertEquals(pixels * multiplier, ThinkerRideFrames.bitrate(600, 1024, gib.toLong() shl 30))
        }
    }

    @Test fun taggedVersionRetriesTucAndOnlyQueriesMetadataOnce() {
        // 由系统选出三个不同的空闲回环端口，避开其他进程占用的临时端口。
        val params = ServerSocket(0, 1, local).use { control ->
            ServerSocket(0, 1, local).use { mirror ->
                ServerSocket(0, 1, local).use { video ->
                    ThinkerRideParams(control.localPort, mirror.localPort, video.localPort)
                }
            }
        }
        val listening = CountDownLatch(1)
        val session = ThinkerRideSession(route(null), params, size, {}, { listening.countDown() })
        val started = FutureTask { session.start() }
        Thread(started, "thinkerride-tuc-test").start()
        try {
            if (!listening.await(3, TimeUnit.SECONDS)) {
                started.get(1, TimeUnit.SECONDS)
                error("仪表监听未启动")
            }
            connect(params.videoPort).use { video ->
                connect(params.controlPort).use { control ->
                    val input = DataInputStream(control.getInputStream())
                    val output = control.getOutputStream()
                    val query = readJsonPacket(input)
                    read(input, 278)
                    readInitialPoll(input)
                    output.write(firmware("") + ThinkerRideFrames.KEEPALIVE)
                    val packet = firmware("VE=1_MO=PANEL_TUC=1")
                    output.write(packet + packet)
                    assertArrayEquals(ThinkerRideFrames.productQuery() + ThinkerRideFrames.addressQuery(), read(input, 12))
                    repeat(2) { readJsonPacket(input) }
                    output.write(addressReply())
                    assertArrayEquals(ThinkerRideFrames.productQuery(), read(input, 6))
                    assertArrayEquals(ThinkerRideFrames.KEEPALIVE, read(input, 6))
                    assertEquals(query, readJsonPacket(input))
                    assertFalse(started.isDone)
                    output.write(ThinkerRideFrames.controlJson("""{"msg_id":27,"func":"TUC","act":"SEND","tuc":"TEST-DEVICE-0001","tucs":1}"""))
                    assertEquals(size, started.get(3, TimeUnit.SECONDS))
                    assertArrayEquals(ThinkerRideFrames.videoHeader(1280, 640), read(DataInputStream(video.getInputStream()), 69))
                }
            }
        } finally { session.close() }
    }

    @Test fun earlyVideoUsesScreenHintOrManualChoice() {
        for (manual in listOf(null, 0)) {
            val params = params(if (manual == null) 52_800 else 52_900).copy(manualScreen = manual)
            val listening = CountDownLatch(1)
            val session = ThinkerRideSession(route(null), params, size, {}, { listening.countDown() })
            val started = FutureTask { session.start() }
            Thread(started, "thinkerride-screen-test").start()
            try {
                assertTrue(listening.await(3, TimeUnit.SECONDS))
                connect(params.videoPort).use { video ->
                    connect(params.controlPort).use { control ->
                        val input = DataInputStream(control.getInputStream())
                        readJsonPacket(input)
                        read(input, 278)
                        control.getOutputStream().write(ThinkerRideFrames.controlJson("""{"msg_id":27,"func":"TUC","act":"SEND","tuc":"TEST-DEVICE-0001","tucs":1,"screenShape":6}"""))
                        val expected = if (manual == null) ClusterProtocol.VideoSize(600, 1024) else size
                        assertEquals(expected, started.get(3, TimeUnit.SECONDS))
                        assertArrayEquals(ThinkerRideFrames.videoHeader(expected.width, expected.height),
                            read(DataInputStream(video.getInputStream()), 69))
                    }
                }
            } finally { session.close() }
        }
    }

    @Test fun qrAcceptsOnlyExpectedHotspotFields() {
        val host = "http://update.support.thinkerride.com/"
        val sample = "?TEST_AP&test-only&ap=1"
        val info = checkNotNull(ThinkerHotspot.parse(host + sample))
        assertTrue(info.ap)
        assertEquals("TEST_AP", info.ssid)
        assertEquals("test-only", info.password)
        assertFalse(info.toString().contains(info.password))
        assertEquals(null, ThinkerHotspot.parse("https://invalid.example/" + sample))
        assertEquals(null, ThinkerHotspot.parse(host + sample + "&other=1"))
        assertEquals(null, ThinkerHotspot.parse(host + "?&test-only&ap=1"))
    }

    @Test fun bleAdvertisementAndPairingBranches() {
        val ad = byteArrayOf(2, 1, 6, 3, 0x16, 0, 3, 0)
        assertEquals(3, ThinkerPairing.flags(ad, false))
        assertEquals(7, ThinkerPairing.flags(ad, true))
        assertEquals(0, ThinkerPairing.flags(ad.copyOf(6), false))
        fun accepts(raw: String) = ThinkerPairing.accepted(org.json.JSONObject(raw))
        assertTrue(accepts("""{"act":"send_pairinfo","info":1}"""))
        assertTrue(accepts("""{"act":"send_pairresult","result":2}"""))
        assertTrue(accepts("""{"act":"send_pairresult","result":1}"""))
        assertFalse(accepts("""{"act":"send_pairresult","result":0}"""))
        assertFalse(accepts("""{"act":"other","result":1}"""))
    }

    @Test fun wifiOnlyTimeoutNamesMissingChannels() {
        val params = params(52_700).copy(readyTimeoutMs = 250)
        val session = ThinkerRideSession(route(null), params, size, {})
        val error = assertThrows(java.net.SocketTimeoutException::class.java) { session.start() }
        assertTrue(error.message!!.contains("控制握手、视频"))
        assertFalse(error.message!!.contains("蓝牙"))
    }

    @Test fun inactiveDashboardClosesSessionBeforeStreaming() {
        val params = params(52_100)
        val listening = CountDownLatch(1)
        val session = ThinkerRideSession(route(local), params, size, {}, { listening.countDown() })
        val started = start(session, listening)
        connect(params.controlPort).use { control ->
            val input = DataInputStream(control.getInputStream())
            readJsonPacket(input)
            read(input, 278)
            readInitialPoll(input)
            control.getOutputStream().write(ThinkerRideFrames.controlJson("{\"msg_id\":27,\"func\":\"TUC\",\"act\":\"SEND\",\"tuc\":\"TEST-DEVICE-0001\",\"tucs\":0}"))
            val error = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
            assertTrue(error.cause!!.message!!.contains("尚未激活"))
            assertEquals(-1, input.read())
        }
    }

    @Test fun wifiOnlyRejectsInactiveDashboardEvenWithVideoWaiting() {
        val params = params(51_800)
        val listening = CountDownLatch(1)
        val session = ThinkerRideSession(route(null), params, size, {}, { listening.countDown() })
        val started = FutureTask { session.start() }
        Thread(started, "thinkerride-activation-test").start()
        try {
            assertTrue(listening.await(3, TimeUnit.SECONDS))
            connect(params.videoPort).use { video ->
                connect(params.controlPort).use { control ->
                    val input = DataInputStream(control.getInputStream())
                    readJsonPacket(input)
                    read(input, 278)
                    control.getOutputStream().write(ThinkerRideFrames.controlJson("""{"msg_id":27,"func":"TUC","act":"SEND","tuc":"TEST-DEVICE-0001","tucs":0}"""))
                    val error = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
                    assertTrue(error.cause!!.message!!.contains("未激活"))
                    assertEquals(-1, video.getInputStream().read())
                }
            }
        } finally { session.close() }
    }

    @Test fun controlTimerPollsOnlyMissingFieldsAndNeverConfusesEventIdsWithWireCommands() {
        val state = ThinkerControlState()
        assertEquals(2, state.tick().size)
        assertEquals(4, state.version("VE=TEST_TUC=1").size)
        assertTrue(state.version("VE=TEST_TUC=1").isEmpty())
        val poll = state.tick()
        assertArrayEquals(byteArrayOf(1, 17, 0, 0, 0, 0), poll.first())
        assertArrayEquals(ThinkerRideFrames.activationQuery(), poll.last())
        var product = -1
        val stream = input(byteArrayOf(1, 9, 0, 0, 0, 4, 0, 0, 0, 3) +
            byteArrayOf(6, 7, 0, 0, 0, 0) + addressReply() + byteArrayOf(2, 15, 0, 0, 0, 4, 0, 0, 0, 7))
        repeat(3) {
            ThinkerRideFrames.readControl(stream, onProduct = { product = it }, onAddress = { state.addressReceived() })
        }
        assertEquals(-1, product)
        ThinkerRideFrames.readControl(stream, onProduct = { product = it })
        assertEquals(7, product)
        state.activated = true
        assertArrayEquals(ThinkerRideFrames.KEEPALIVE, state.tick().single())
    }

    @Test fun manualQrAndEncryptedNetworkRoundTrip() {
        val legacy = checkNotNull(ThinkerHotspot.parse("TEST_PANEL&test+pass"))
        assertFalse(legacy.ap)
        assertFalse(checkNotNull(ThinkerHotspot.parse("TEST_PANEL&test+pass&ap=0")).ap)
        val ap = checkNotNull(ThinkerHotspot.parse("TEST_PANEL&test+pass&ap=1"))
        val once = ThinkerNetwork.fromScan(ap, false)
        assertEquals(null, once.sealed)
        assertEquals(ap, once.resolve())
        assertFalse(once.toString().contains(ap.password))
        val key = javax.crypto.KeyGenerator.getInstance("AES").generateKey()
        val encrypted = ThinkerNetwork.encrypt(ap, key)
        assertFalse(encrypted.contains(ap.password))
        val saved = checkNotNull(ThinkerNetwork.decrypt(encrypted, key))
        assertEquals(ap.ssid, saved.ssid)
        assertEquals(ap.password, saved.password)
        val wrongKey = javax.crypto.KeyGenerator.getInstance("AES").generateKey()
        assertThrows(java.security.GeneralSecurityException::class.java) { ThinkerNetwork.decrypt(encrypted, wrongKey) }
    }

    @Test fun videoReconnectRetainsControlAndRequiresNewIdr() {
        val params = params(37_200)
        val listening = CountDownLatch(1)
        val session = ThinkerRideSession(route(null), params, size, {}, { listening.countDown() })
        val started = start(session, listening)
        try {
            connect(params.controlPort).use { control ->
                val input = DataInputStream(control.getInputStream())
                readJsonPacket(input)
                read(input, 278)
                readInitialPoll(input)
                control.getOutputStream().write(firmware("VE=TEST") + addressReply())
                read(input, 12)
                repeat(2) { readJsonPacket(input) }
                assertArrayEquals(ThinkerRideFrames.productQuery(), read(input, 6))
                repeat(2) {
                    connect(params.videoPort).use { socket ->
                        val media = DataInputStream(socket.getInputStream())
                        assertArrayEquals(ThinkerRideFrames.videoHeader(1280, 640), read(media, 69))
                        assertEquals(size, started.get(2, TimeUnit.SECONDS))
                        session.sendFrame(byteArrayOf(0, 0, 0, 1, 0x41))
                        val idr = byteArrayOf(0, 0, 0, 1, 0x65)
                        session.sendFrame(idr)
                        assertArrayEquals(idr, read(media, idr.size))
                        if (it == 0) {
                            assertArrayEquals(ThinkerRideFrames.KEEPALIVE, read(input, 6))
                            socket.soTimeout = 250
                            assertThrows(java.net.SocketTimeoutException::class.java) { media.read() }
                        }
                    }
                }
            }
        } finally { session.close() }
    }

    @Test fun dashboardExitIsAcknowledgedAndStopsTheSession() {
        val params = params(37_400)
        val listening = CountDownLatch(1)
        val session = ThinkerRideSession(route(null), params, size, {}, { listening.countDown() })
        val started = start(session, listening)
        try {
            connect(params.controlPort).use { control ->
                val input = DataInputStream(control.getInputStream())
                readJsonPacket(input)
                read(input, 278)
                readInitialPoll(input)
                control.getOutputStream().write(byteArrayOf(6, 7, 0, 0, 0, 0))
                assertArrayEquals(byteArrayOf(3, 13, 0, 0, 0, 0), read(input, 6))
                val failure = assertThrows(ExecutionException::class.java) { started.get(2, TimeUnit.SECONDS) }
                assertTrue(failure.cause!!.message!!.contains("退出导航"))
            }
        } finally { session.close() }
    }

    @Test fun acceptsOnlyTheExpectedPeer() {
        val params = params(52_300).copy(readyTimeoutMs = 1500)
        val listening = CountDownLatch(1)
        // 仪表地址已知且不是回环：回环上来的连接要被拒
        val session = ThinkerRideSession(route(InetAddress.getByName("10.255.255.1") as Inet4Address), params, size, {}, { listening.countDown() })
        val started = start(session, listening)
        connect(params.controlPort).use { stranger ->
            assertEquals(-1, stranger.getInputStream().read())
        }
        assertThrows(ExecutionException::class.java) { started.get(5, TimeUnit.SECONDS) }
    }

    @Test fun cancelEndsTheHandshakeWaitPromptly() {
        val params = params(52_500)
        val listening = CountDownLatch(1)
        val session = ThinkerRideSession(route(null), params, size, {}, { listening.countDown() })
        val started = start(session, listening)
        val began = System.nanoTime()
        session.cancel()
        assertThrows(ExecutionException::class.java) { started.get(2, TimeUnit.SECONDS) }
        assertTrue("取消后应立刻结束等待", System.nanoTime() - began < TimeUnit.SECONDS.toNanos(2))
    }

    @Test fun shutdownWhileWaitingReleasesAllListeners() {
        val params = params(52_400)
        val listening = CountDownLatch(1)
        val session = ThinkerRideSession(route(local), params, size, {}, { listening.countDown() })
        val started = start(session, listening)
        session.close()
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

    @Test fun defaultsMatchServiceAndPortNumbers() {
        val p = ThinkerRideParams()
        assertEquals(17818, p.controlPort)
        assertEquals(15457, p.mirrorPort)
        assertEquals(15456, p.videoPort)
        assertEquals(90_000L, p.readyTimeoutMs)
        assertEquals("0000e0ff-3c17-d293-8e48-14fe2e4da212", ThinkerRideBle.SERVICE.toString())
    }

    private fun addressReply() = byteArrayOf(2, 18, 0, 0, 0, 32) + "TEST".toByteArray().copyOf(32)

    private fun readInitialPoll(input: DataInputStream) {
        assertArrayEquals(byteArrayOf(1, 1, 0, 0, 0, 0, 1, 17, 0, 0, 0, 0), read(input, 12))
    }

    private fun params(base: Int) = ThinkerRideParams(controlPort = base + 18, mirrorPort = base + 57, videoPort = base + 56)

    private fun route(remote: Inet4Address?) = ClusterRoute("lo0", local, remote, "测试")

    private fun start(session: ThinkerRideSession, listening: CountDownLatch): FutureTask<ClusterProtocol.VideoSize> {
        val task = FutureTask { session.start() }
        Thread(task, "thinkerride-test").start()
        if (!listening.await(3, TimeUnit.SECONDS)) {
            task.get(1, TimeUnit.SECONDS)
            error("仪表监听未启动")
        }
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
