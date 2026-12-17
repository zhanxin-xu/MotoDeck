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

    @Test fun ignoresUnknownFramesBadTailAndBadJsonButRejectsBadLength() {
        for (length in intArrayOf(-1, 65537)) {
            val stream = input(ByteBuffer.allocate(6).putShort(0xEEFD.toShort()).putInt(length).array())
            assertThrows(IOException::class.java) { ThinkerRideFrames.readControl(stream) }
        }
        val packet = ThinkerRideFrames.controlJson("{}")
        assertThrows(EOFException::class.java) { ThinkerRideFrames.readControl(input(packet.copyOf(packet.size - 1))) }
        // 和思骑一样只丢弃：坏尾标、未知类型、坏 JSON 之后还能继续读下一包
        val badTail = ThinkerRideFrames.controlJson("""{"msg_id":27,"func":"TUC","act":"SEND","tucs":1,"tuc":"TEST-DEVICE-0001"}""")
        badTail[badTail.size - 1] = 0
        var activation: Boolean? = null
        val stream = input(badTail + byteArrayOf(99, 2, 0, 0, 0, 1, 7) + ThinkerRideFrames.controlJson("{broken") + ThinkerRideFrames.KEEPALIVE)
        repeat(3) { assertFalse(ThinkerRideFrames.readControl(stream, onActivation = { activation = it })) }
        assertTrue(ThinkerRideFrames.readControl(stream))
        assertEquals(null, activation)
    }

    @Test fun activationIsCheckedOnlyForTucSend() {
        val results = mutableListOf<Boolean>()
        fun receive(json: String) = ThinkerRideFrames.readControl(input(ThinkerRideFrames.controlJson(json)), onActivation = { results += it })
        receive("""{"func":"TUC","act":"GET"}""")
        receive("""{"func":"TUC","tucs":0}""")
        receive("""{"msg_id":27,"func":"TUC","act":"STATUS","tucs":1}""")
        receive("[]")
        assertTrue(results.isEmpty())
        receive("""{"msg_id":27,"func":"TUC","act":"SEND","tucs":1,"tuc":"TEST-DEVICE-0001"}""")
        receive("""{"msg_id":27,"func":"TUC","act":"SEND","tucs":0,"tuc":"TEST-DEVICE-0001"}""")
        receive("""{"msg_id":27,"func":"TUC","act":"SEND","tucs":1,"tuc":"short"}""")
        receive("""{"msg_id":27,"func":"TUC","act":"SEND","tucs":1,"tuc":"F"}""")
        assertEquals(listOf(true, false, false, false), results)
    }

    @Test fun bleWaitsForVersionBeforeSyncAndNeverChangesRecorderSettings() {
        val ble = ThinkerBleHandshake(ThinkerPairing.PAIR_INFO)
        val accepted = org.json.JSONObject("""{"act":"send_pairresult","result":2}""")
        assertFalse(ble.ready(false, accepted))
        assertTrue(ble.ready(true))
        assertTrue(ThinkerBleHandshake(0).ready(false))
        // 免绑定服务只是手机不主动配对，就绪前仍要系统已配对
        val noBond = ThinkerBleHandshake(ThinkerPairing.NO_BOND or ThinkerPairing.PAIR_INFO)
        assertFalse(noBond.ready(false, accepted))
        assertTrue(noBond.ready(true, accepted))
        assertTrue(ThinkerBleHandshake(null).ready(false, accepted))
        assertTrue(ble.onVersion(accepted, "").isEmpty())
        val reply = org.json.JSONObject("""{"msg_id":10,"item":6,"version":"VE=TEST"}""")
        val messages = ble.onVersion(reply, "2026-01-01 00:00:00").map { org.json.JSONObject(it) }
        assertEquals(listOf(11, 24, 26, 27, 27, 54, 27, 27), messages.map { it.getInt("msg_id") })
        assertEquals(ThinkerRideFrames.CONNECT_NAME, messages[1].getString("unique_info"))
        assertEquals(listOf("ADAS", "SCPT", "INSIDENAVI", "INSIDENAVI"), messages.filter { it.getInt("msg_id") == 27 }.map { it.getString("func") })
        assertEquals(listOf(2, 1), messages.takeLast(2).map { it.getInt("query") })
        assertTrue(ble.onVersion(reply, "").isEmpty())
        assertEquals(3, ThinkerBleHandshake.resendFrom(org.json.JSONObject("""{"msg_id":10,"item":7,"cur_package_index":3}""")))
        // 缺字段时和思骑一样按 0（清空缓存）
        assertEquals(0, ThinkerBleHandshake.resendFrom(org.json.JSONObject("""{"msg_id":10,"item":7}""")))
        assertEquals(null, ThinkerBleHandshake.resendFrom(reply))
        assertEquals(5, ThinkerBleHandshake.lossAt(org.json.JSONObject("""{"msg_id":10,"item":9,"packet_loss_index":5}""")))
        val time = org.json.JSONObject(ThinkerBleHandshake.timeReply(org.json.JSONObject("""{"msg_id":10,"item":4,"tag":7}"""), "2026-01-01 00:00:00")!!)
        assertEquals(11, time.getInt("msg_id"))
        assertEquals(7, time.getInt("tag"))
        assertEquals(null, ThinkerBleHandshake.timeReply(reply, ""))
    }

    @Test fun bleActivationAndPairInfoFollowTheOfficialApp() {
        val ble = ThinkerBleHandshake(ThinkerPairing.PAIR_INFO)
        assertTrue(ble.needsPairInfo)
        ble.observe(org.json.JSONObject("""{"msg_id":27,"func":"PAIR","act":"send_pairresult","result":1}"""))
        assertFalse(ble.pairInfoReceived)
        ble.observe(org.json.JSONObject("""{"msg_id":27,"func":"PAIR","act":"send_pairinfo","info":0}"""))
        assertTrue(ble.pairInfoReceived)
        assertFalse(ble.needsActivation)
        ble.onVersion(org.json.JSONObject("""{"msg_id":10,"item":6,"version":"VE=TEST_TUC=1"}"""), "")
        assertTrue(ble.needsActivation)
        // 未激活也算有结果，不再查
        ble.observe(org.json.JSONObject("""{"msg_id":27,"func":"TUC","act":"SEND","tucs":0}"""))
        assertFalse(ble.needsActivation)
        val untagged = ThinkerBleHandshake(0)
        untagged.onVersion(org.json.JSONObject("""{"msg_id":10,"item":6,"version":"VE=TEST"}"""), "")
        assertFalse(untagged.needsActivation)
    }

    @Test fun blePacketQueueResendsAndSkipsLostMessagesLikeTheOfficialApp() {
        val queue = ThinkerBlePacketQueue()
        val long = "{\"name\":\"" + "x".repeat(150) + "\"}"
        queue.add("{\"msg_id\":13}")   // 包 0
        queue.add(long)                // 包 1、2
        queue.add("{\"msg_id\":54}")   // 包 3
        fun send(): Int { val p = queue.peek()!!; queue.advance(); return ((p[1].toInt() and 0xFF) shl 8) or (p[2].toInt() and 0xFF) }
        assertEquals(listOf(0, 1, 2, 3), List(4) { send() })
        assertFalse(queue.pending)
        // item 7：从包序 1 起重发
        queue.resend(1)
        assertEquals(listOf(1, 2, 3), List(3) { send() })
        // item 9：第 1 包丢了，跳过它所在的整条消息，从下一条（原包 3）起以包序 0 重发
        assertTrue(queue.dropLost(1))
        assertEquals(0, queue.next)
        val again = queue.peek()!!
        assertEquals(0, again[1].toInt() or again[2].toInt())
        assertEquals(listOf(0), List(1) { send() })
        assertFalse(queue.pending)
        // 丢的是最后一条消息、或超出缓存：不处理
        assertFalse(queue.dropLost(0))
        assertFalse(queue.dropLost(9))
        // 要求的包序比已缓存的大：用空包补齐
        queue.resend(3)
        assertEquals(3, queue.next)
        queue.add("{\"msg_id\":26}")
        assertEquals(listOf(3), List(1) { send() })
        // 0：清空缓存，新消息从 0 开始
        queue.resend(0)
        queue.add("{\"msg_id\":26}")
        assertEquals(listOf(0), List(1) { send() })
    }

    @Test fun controlVersionDebounceAndFirstAddress() {
        val state = ThinkerControlState(0)
        assertFalse(state.regular(99_999_999L))
        assertTrue(state.regular(100_000_000L))
        assertFalse(state.regular(100_000_001L))
        // 先到地址：只补查版本，不查产品形态
        assertArrayEquals(ThinkerRideFrames.versionQuery(), state.address().single())
        state.version("VE=TEST")
        assertFalse(state.regular(500_000_000L))
        assertTrue(state.address().isEmpty())
        // 先到版本：第一次地址时查产品形态，之后不再查
        val later = ThinkerControlState(0).apply { version("VE=TEST") }
        assertArrayEquals(ThinkerRideFrames.productQuery(), later.address().single())
        assertTrue(later.address().isEmpty())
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
        assertArrayEquals(ThinkerRideFrames.CONNECT_NAME.toByteArray().copyOf(256), intro.copyOfRange(22, 278))
        assertArrayEquals(byteArrayOf(1, 14, 0, 0, 0, 0), ThinkerRideFrames.productQuery())

        val header = ThinkerRideFrames.videoHeader(1280, 640)
        assertEquals(69, header.size)
        assertEquals(0, header[0].toInt())
        assertArrayEquals("android".toByteArray(), header.copyOfRange(1, 8))
        assertArrayEquals(ByteArray(57), header.copyOfRange(8, 65))
        assertArrayEquals(byteArrayOf(5, 0, 2, 128.toByte()), header.copyOfRange(65, 69))
        assertArrayEquals(byteArrayOf(2, 88, 4, 0), ThinkerRideFrames.videoHeader(600, 1024).copyOfRange(65, 69))
    }

    @Test fun blePacketsCarryChecksumSequenceAndMarkers() {
        // "{}" 的字节和 0xF8 → 校验字节 0x8F 0x88，之后一个 0
        val empty = ThinkerRideFrames.blePackets("{}").single()
        assertEquals(ThinkerRideFrames.BLE_PACKET, empty.size)
        val head = byteArrayOf(0xFE.toByte(), 0, 0, 0x7B, 0x7D, 0x8F.toByte(), 0x88.toByte(), 0, 0xFF.toByte())
        assertArrayEquals(head, empty.copyOf(9))
        assertArrayEquals(ByteArray(104 - 9), empty.copyOfRange(9, 104))
        val stamped = ThinkerRideFrames.stampSequence(empty, 0x0102)
        assertArrayEquals(byteArrayOf(0xFE.toByte(), 1, 2), stamped.copyOf(3))
        assertEquals(0, empty[1].toInt())

        // 正文 = JSON + 3 字节，按 100 字节切成多包，最后一包 FF 紧跟正文
        val json = "{\"name\":\"" + "仪".repeat(80) + "\"}"
        val payload = ThinkerRideFrames.blePayload(json)
        assertEquals(json.toByteArray().size + 3, payload.size)
        val packets = ThinkerRideFrames.blePackets(json)
        assertEquals((payload.size + 99) / 100, packets.size)
        val joined = packets.dropLast(1).flatMap { it.copyOfRange(3, 103).toList() } +
            packets.last().copyOfRange(3, 3 + payload.size % 100).toList()
        assertArrayEquals(payload, joined.toByteArray())
        assertEquals(0xFF, packets.first()[103].toInt() and 0xFF)
        assertEquals(0xFF, packets.last()[3 + payload.size % 100].toInt() and 0xFF)
    }

    @Test fun bleNotificationsReassembleConcatenatedObjectsLikeTheOfficialApp() {
        val stream = ThinkerRideFrames.JsonStream()
        assertTrue(stream.append("\u0000{\"act\": \"send_pair".toByteArray()).isEmpty())
        val messages = stream.append("result\",\n\"result\":1}{\"msg_id\":13}".toByteArray())
        assertEquals(2, messages.size)
        assertEquals("send_pairresult", messages[0].getString("act"))
        assertEquals(1, messages[0].getInt("result"))
        assertEquals(13, messages[1].getInt("msg_id"))
        // 分片丢失或混入杂字节：到下一个 } 就恢复
        assertTrue(stream.append("{\"msg_id\":10,\"it".toByteArray()).isEmpty())
        assertTrue(stream.append("{\"msg_id\":10,\"item\":6".toByteArray()).isEmpty())
        assertTrue(stream.append(",\"version\":\"VE=TEST\"}".toByteArray()).isEmpty())
        assertEquals(7, stream.append("\u0001{\"msg_id\":10,\"item\":7}".toByteArray()).singleOrNull()?.getInt("item"))
        // 通知可能切开多字节字符
        val json = "{\"name\":\"仪表仪表仪表仪表\"}".toByteArray()
        assertTrue(stream.append(json.copyOf(20)).isEmpty())
        assertEquals("仪表仪表仪表仪表", stream.append(json.copyOfRange(20, json.size))[0].getString("name"))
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

    @Test fun versionIsCommandTwoWithAtLeast256Bytes() {
        var product = -1
        val versions = mutableListOf<String>()
        val stream = input(byteArrayOf(1, 15, 0, 0, 0, 4, 0, 0, 0, 6) +
            (byteArrayOf(1, 1, 0, 0, 1, 0) + "VE=NOT_VERSION".toByteArray().copyOf(256)) +
            (byteArrayOf(1, 2, 0, 0, 0, -128) + "VE=SHORT".toByteArray().copyOf(128)) +
            firmware("VE=TEST_MO=PANEL"))
        repeat(4) { ThinkerRideFrames.readControl(stream, onProduct = { product = it }, onVersion = { versions += it }) }
        assertEquals(6, product)
        assertEquals(listOf("VE=TEST_MO=PANEL"), versions)
    }

    @Test fun videoIsAllowedOnlyByActivationOrUntaggedVersion() {
        val state = ThinkerControlState()
        assertFalse(state.ready)
        state.version("VE=TEST_TUC=1")
        assertFalse(state.ready)
        assertTrue(state.awaitingActivation)
        state.activation = true
        assertTrue(state.ready)
        val untagged = ThinkerControlState().apply { version("VE=OLD") }
        assertTrue(untagged.ready)
        // 激活结果优先于版本
        untagged.activation = false
        assertFalse(untagged.ready)
        assertTrue(untagged.refused)
        val early = ThinkerControlState().apply { activation = true }
        assertTrue(early.ready)
    }

    /**
     * 22 款 525X 回归场景，见 docs/validation/kove-525x-2022-thinkerride.md：仪表先报形态 3，
     * 版本用命令 2 回复（R2 之前把命令 1 当版本，所以一直认不出）。认出版本后才发视频头。实车原始报文未知。
     */
    @Test fun productThreeDashboardStartsVideoOnceVersionArrives() {
        val params = params(37_600)
        val listening = CountDownLatch(1)
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        val session = ThinkerRideSession(route(null), params, size, { events.add(it) }, { listening.countDown() })
        val started = start(session, listening)
        try {
            connect(params.controlPort).use { control ->
                val input = DataInputStream(control.getInputStream())
                assertEquals(ThinkerRideFrames.ACTIVATION, readJsonPacket(input))
                assertArrayEquals(ThinkerRideFrames.wifiIntroduction(), read(input, 278))
                readInitialPoll(input)
                val output = control.getOutputStream()
                output.write(byteArrayOf(1, 15, 0, 0, 0, 4, 0, 0, 0, 3))
                connect(params.videoPort).use { video ->
                    val media = DataInputStream(video.getInputStream())
                    video.soTimeout = 300
                    assertThrows(java.net.SocketTimeoutException::class.java) { media.read() }
                    assertFalse(started.isDone)
                    output.write(firmware("VE=TEST_MO=PANEL"))
                    video.soTimeout = 3000
                    assertArrayEquals(ThinkerRideFrames.videoHeader(1280, 640), read(media, 69))
                    assertEquals(size, started.get(3, TimeUnit.SECONDS))
                    val frame = byteArrayOf(0, 0, 0, 1, 0x65, 0x42)
                    session.sendFrame(frame)
                    assertArrayEquals(frame, read(media, frame.size))
                    // 之后报未激活：不断开，但不再推帧
                    output.write(ThinkerRideFrames.controlJson("""{"msg_id":27,"func":"TUC","act":"SEND","tucs":0,"tuc":"TEST-DEVICE-0001"}"""))
                    var count = 0
                    while (events.none { "未激活" in it } && count++ < 100) Thread.sleep(10)
                    assertTrue(events.any { "未激活" in it })
                    session.sendFrame(frame)
                    assertTrue(control.isConnected && !control.isInputShutdown)
                    video.soTimeout = 300
                    assertThrows(java.net.SocketTimeoutException::class.java) { media.read() }
                }
            }
        } finally { session.close() }
    }

    @Test fun productAloneNeverStartsVideoInEitherOrder() {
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
                    val product = byteArrayOf(1, 15, 0, 0, 0, 4, 0, 0, 0, if (early) 3 else 2)
                    if (!early) output.write(product)
                    connect(params.videoPort).use { video ->
                        val media = DataInputStream(video.getInputStream())
                        if (early) output.write(product)
                        video.soTimeout = 400
                        assertThrows(java.net.SocketTimeoutException::class.java) { media.read() }
                        assertFalse(started.isDone)
                        assertTrue(events.any { "控制收包 0x010f" in it })
                        assertTrue(listOf("0x0101/0", "0x0117/4", "0x010c/256").all { cmd -> events.any { "控制发包 $cmd" in it } })
                        output.write(firmware("VE=PRIVATE_TUC=1"))
                        var count = 0
                        while (events.none { "等待激活确认" in it } && count++ < 100) Thread.sleep(10)
                        assertTrue(events.any { "等待激活确认" in it })
                        assertFalse(events.any { "PRIVATE" in it })
                        assertThrows(java.net.SocketTimeoutException::class.java) { media.read() }
                        output.write(ThinkerRideFrames.controlJson("""{"msg_id":27,"func":"TUC","act":"SEND","tuc":"TEST-DEVICE-0001","tucs":1}"""))
                        video.soTimeout = 3000
                        assertArrayEquals(ThinkerRideFrames.videoHeader(1280, 640), read(media, 69))
                        assertEquals(size, started.get(2, TimeUnit.SECONDS))
                    }
                }
            } finally { session.close() }
        }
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

    /** 屏幕形态来自思骑服务器的设备资料，控制 JSON 里的 screenShape 不改输出尺寸。 */
    @Test fun controlScreenShapeDoesNotChangeOutputSize() {
        val params = params(52_800)
        val listening = CountDownLatch(1)
        val session = ThinkerRideSession(route(null), params, size, {}, { listening.countDown() })
        val started = start(session, listening)
        try {
            connect(params.videoPort).use { video ->
                connect(params.controlPort).use { control ->
                    val input = DataInputStream(control.getInputStream())
                    readJsonPacket(input)
                    read(input, 278)
                    control.getOutputStream().write(ThinkerRideFrames.controlJson("""{"msg_id":27,"func":"TUC","act":"SEND","tuc":"TEST-DEVICE-0001","tucs":1,"screenShape":6}"""))
                    assertEquals(size, started.get(3, TimeUnit.SECONDS))
                    assertArrayEquals(ThinkerRideFrames.videoHeader(1280, 640), read(DataInputStream(video.getInputStream()), 69))
                }
            }
        } finally { session.close() }
    }

    @Test fun qrTakesFieldsAfterLastQuestionMarkLikeTheOfficialApp() {
        val sample = "?TEST_AP&test-only&ap=1"
        val info = checkNotNull(ThinkerHotspot.parse("http://update.support.thinkerride.com/$sample"))
        assertTrue(info.ap)
        assertEquals("TEST_AP", info.ssid)
        assertEquals("test-only", info.password)
        assertFalse(info.toString().contains(info.password))
        // 不检查域名；第三段只看等号后的数字；多余字段忽略
        assertTrue(checkNotNull(ThinkerHotspot.parse("https://other.example/x?y$sample")).ap)
        assertTrue(checkNotNull(ThinkerHotspot.parse("TEST_AP&test-only&mode=1&other")).ap)
        assertFalse(checkNotNull(ThinkerHotspot.parse("TEST_AP&test-only&ap=2")).ap)
        assertFalse(checkNotNull(ThinkerHotspot.parse("TEST_AP&test-only&ap")).ap)
        assertEquals(null, ThinkerHotspot.parse("http://update.support.thinkerride.com/?&test-only&ap=1"))
        assertEquals(null, ThinkerHotspot.parse("http://update.support.thinkerride.com/?TEST_AP"))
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

    @Test fun inactiveDashboardKeepsControlOpenButNeverStreams() {
        val params = params(52_100).copy(readyTimeoutMs = 1_500)
        val listening = CountDownLatch(1)
        val session = ThinkerRideSession(route(local), params, size, {}, { listening.countDown() })
        val started = start(session, listening)
        try {
            connect(params.videoPort).use { video ->
                connect(params.controlPort).use { control ->
                    val input = DataInputStream(control.getInputStream())
                    readJsonPacket(input)
                    read(input, 278)
                    readInitialPoll(input)
                    val output = control.getOutputStream()
                    output.write(ThinkerRideFrames.controlJson("""{"msg_id":27,"func":"TUC","act":"SEND","tuc":"TEST-DEVICE-0001","tucs":0}"""))
                    // 激活结果优先：之后的版本不带激活标记也不放行
                    output.write(firmware("VE=TEST_MO=PANEL"))
                    video.soTimeout = 500
                    assertThrows(java.net.SocketTimeoutException::class.java) { video.getInputStream().read() }
                    output.write(ThinkerRideFrames.KEEPALIVE)
                    val error = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
                    assertTrue(error.cause!!.message!!.contains("尚未激活"))
                }
            }
        } finally { session.close() }
    }

    @Test fun knownActivatedDashboardStreamsWithoutVersionOrActivation() {
        val params = params(52_200).copy(knownActivated = true, askActivationAfterMs = 300)
        val listening = CountDownLatch(1)
        val asks = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val activated = CountDownLatch(1)
        val session = ThinkerRideSession(route(null), params, size, {}, { listening.countDown() },
            askActivation = { asks += it }, activated = { activated.countDown() })
        val started = start(session, listening)
        try {
            connect(params.controlPort).use { control ->
                readJsonPacket(DataInputStream(control.getInputStream()))
                // 仪表一句不回，视频照样放行（思骑对已绑定已激活的仪表也是这样）
                connect(params.videoPort).use { video ->
                    assertArrayEquals(ThinkerRideFrames.videoHeader(1280, 640), read(DataInputStream(video.getInputStream()), 69))
                    assertEquals(size, started.get(2, TimeUnit.SECONDS))
                    assertTrue(activated.await(1, TimeUnit.SECONDS))
                    Thread.sleep(500)
                    assertFalse("放行后不再询问", asks.contains(true))
                }
            }
        } finally { session.close() }
    }

    @Test fun silentDashboardAsksThenStreamsOnceUserConfirms() {
        val params = params(52_300).copy(askActivationAfterMs = 300)
        val listening = CountDownLatch(1)
        val asked = CountDownLatch(1)
        val asks = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val session = ThinkerRideSession(route(null), params, size, {}, { listening.countDown() },
            askActivation = { asks += it; if (it) asked.countDown() })
        val started = start(session, listening)
        try {
            connect(params.controlPort).use { control ->
                readJsonPacket(DataInputStream(control.getInputStream()))
                connect(params.videoPort).use { video ->
                    val media = DataInputStream(video.getInputStream())
                    assertTrue("仪表不回话时要询问用户", asked.await(3, TimeUnit.SECONDS))
                    video.soTimeout = 200
                    assertThrows(java.net.SocketTimeoutException::class.java) { media.read() }
                    session.trustActivation()
                    video.soTimeout = 3000
                    assertArrayEquals(ThinkerRideFrames.videoHeader(1280, 640), read(media, 69))
                    assertEquals(size, started.get(2, TimeUnit.SECONDS))
                    assertEquals(false, asks.last())
                }
            }
        } finally { session.close() }
    }

    @Test fun explicitRefusalIsNeitherAskedNorOverriddenByKnownActivation() {
        val params = params(52_400).copy(knownActivated = true, askActivationAfterMs = 300, readyTimeoutMs = 1_500)
        val listening = CountDownLatch(1)
        val asks = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        val session = ThinkerRideSession(route(null), params, size, { events += it }, { listening.countDown() }, askActivation = { asks += it })
        val started = start(session, listening)
        try {
            connect(params.controlPort).use { control ->
                readJsonPacket(DataInputStream(control.getInputStream()))
                // 已放行的仪表随后明确回未激活：停止放行，不询问
                control.getOutputStream().write(ThinkerRideFrames.controlJson("""{"msg_id":27,"func":"TUC","act":"SEND","tuc":"TEST-DEVICE-0001","tucs":0}"""))
                var count = 0
                while (events.none { "未激活" in it } && count++ < 200) Thread.sleep(10)
                assertTrue(events.any { "未激活" in it })
                connect(params.videoPort).use { video ->
                    video.soTimeout = 600
                    assertThrows(java.net.SocketTimeoutException::class.java) { video.getInputStream().read() }
                    assertFalse(asks.contains(true))
                    val error = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
                    assertTrue(error.cause!!.message!!.contains("尚未激活"))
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
            ThinkerRideFrames.readControl(stream, onProduct = { product = it }, onAddress = { state.address() })
        }
        assertEquals(-1, product)
        ThinkerRideFrames.readControl(stream, onProduct = { product = it })
        assertEquals(7, product)
        state.activation = true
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

    @Test fun controlLossClosesVideoAndEachConnectionGetsHeaderConfigThenIdr() {
        val params = params(38_200)
        val listening = CountDownLatch(1)
        val session = ThinkerRideSession(route(null), params, size, {}, { listening.countDown() })
        val started = start(session, listening)
        val config = byteArrayOf(0, 0, 0, 1, 0x67, 1, 0, 0, 0, 1, 0x68, 2)
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 3)
        try {
            repeat(2) { round ->
                connect(params.controlPort).use { control ->
                    val input = DataInputStream(control.getInputStream())
                    readJsonPacket(input)
                    read(input, 278)
                    if (round == 0) readInitialPoll(input)
                    control.getOutputStream().write(firmware("VE=TEST") + addressReply())
                    connect(params.videoPort).use { socket ->
                        val media = DataInputStream(socket.getInputStream())
                        assertArrayEquals(ThinkerRideFrames.videoHeader(1280, 640), read(media, 69))
                        assertEquals(size, started.get(2, TimeUnit.SECONDS))
                        // 会话写完头才置「要关键帧」，测试读到头时可能还差一点，等它置上（CI 上偶发）
                        assertTrue("写完视频头要马上要关键帧", awaitKeyFrameWanted(session))
                        assertFalse(session.keyFrameWanted())
                        // 配置包先缓存，第一个 IDR 前单独写一次；之后的 IDR 不再带
                        session.sendFrame(config)
                        session.sendFrame(idr)
                        assertArrayEquals(config + idr, read(media, config.size + idr.size))
                        session.sendFrame(idr)
                        assertArrayEquals(idr, read(media, idr.size))
                        control.close()
                        // 控制断开：视频连接被手机关掉，仪表要重连
                        socket.soTimeout = 3000
                        while (media.read() >= 0) Unit
                    }
                }
            }
        } finally { session.close() }
    }

    @Test fun dashboardExitIsAcknowledgedAndKeepsTheSession() {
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
                val output = control.getOutputStream()
                output.write(byteArrayOf(6, 7, 0, 0, 0, 0))
                assertArrayEquals(byteArrayOf(3, 13, 0, 0, 0, 0), read(input, 6))
                Thread.sleep(200)
                assertFalse(started.isDone)
                output.write(firmware("VE=TEST_MO=PANEL"))
                connect(params.videoPort).use { video ->
                    assertArrayEquals(ThinkerRideFrames.videoHeader(1280, 640), read(DataInputStream(video.getInputStream()), 69))
                    assertEquals(size, started.get(3, TimeUnit.SECONDS))
                }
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

    /** 版本回复：命令 2，正文 256 字节（版本、固件各 128 字节）。 */
    private fun firmware(value: String) = byteArrayOf(1, 2, 0, 0, 1, 0) + value.toByteArray().copyOf(256)

    private fun addressReply() = byteArrayOf(2, 18, 0, 0, 0, 32) + "TEST".toByteArray().copyOf(32)

    private fun readInitialPoll(input: DataInputStream) {
        assertArrayEquals(byteArrayOf(1, 1, 0, 0, 0, 0, 1, 17, 0, 0, 0, 0), read(input, 12))
    }

    private fun awaitKeyFrameWanted(session: ThinkerRideSession, timeoutMs: Long = 2_000): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (session.keyFrameWanted()) return true
            Thread.sleep(5)
        }
        return false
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
