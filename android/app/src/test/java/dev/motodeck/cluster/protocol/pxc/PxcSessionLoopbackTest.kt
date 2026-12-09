// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.pxc

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.vehicle.Vehicles
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher

/**
 * 假仪表：按 CarWithin 适配记录第一节的实车时序，在本机回环上跑完整握手和拉帧，
 * 检查 450RR 曼岛一代这组参数下 PxcSession 发出的每一条关键报文。
 */
class PxcSessionLoopbackTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    // 端口整体平移，避免和本机其他程序冲突；协议逻辑与默认端口相同
    private val variant = (Vehicles.KOVE_450RR_MAN_ISLAND_1.protocol as dev.motodeck.cluster.vehicle.ProtocolSpec.Pxc).variant.copy(
        wakePort = 20930, controlPort = 20922, mediaPort = 20921, videoPort = 20920, reverseKeepaliveMs = 300,
    )
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
    private val phone = PhoneInfo("Xiaomi", "25098PN5AC", "17", 1220, 2656)

    private class Peer(val socket: Socket) {
        val input: InputStream = socket.getInputStream()
        fun send(command: Int, id: Int, json: String?) = socket.getOutputStream().write(PxcFraming.message(command, id, json))
        /** 读到指定命令为止，跳过手机的主动心跳。 */
        fun expect(command: Int): PxcFraming.Message {
            while (true) {
                val m = PxcFraming.read(input, true)
                if (m.command == command) return m
                if (m.command != 0x70000000) throw AssertionError("期望 0x${Integer.toHexString(command)}，收到 0x${Integer.toHexString(m.command)}")
            }
        }
    }

    private fun json(m: PxcFraming.Message) = JSONObject(String(m.payload, Charsets.UTF_8))

    @Test(timeout = 30_000)
    fun fullHandshakeAndFramePull() {
        val log = StringBuffer()
        val session = PxcSession(
            ClusterRoute("lo", loopback, loopback, "test"), variant, { PxcIdentity(keys, "phone-1") }, phone,
            { log.append(it).append('\n') },
        )
        val fake = Executors.newSingleThreadExecutor()
        val wake = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(loopback, variant.wakePort)) }
        val result = fake.submit<Unit> {
            // 1. 唤醒
            wake.accept().use { s ->
                val m = PxcFraming.read(s.getInputStream(), true)
                assertEquals(0x70000010, m.command)
                assertEquals("net.easyconn.carman.easyride", json(m).getString("packageName"))
                assertEquals("Android", json(m).getString("phoneType"))
                s.getOutputStream().write(PxcFraming.message(0x70000011, 0, "{\"status\":true}"))
            }
            // 2. C2P：能力、身份、授权
            val c2p = Peer(Socket(loopback, variant.controlPort))
            c2p.send(0x10000, 1, null); c2p.expect(0x10001)
            c2p.send(0x10010, 2, "{\"HUID\":\"HU-450RR\",\"HUName\":\"KY055D46\",\"supportFunction\":77}")
            val id = c2p.expect(0x10011)
            assertEquals(2, id.id)
            val reply = json(id)
            assertEquals("net.easyconn.carman.easyride", reply.getString("package"))
            assertEquals(100, reply.getInt("versionCode"))
            assertEquals("1.0.0", reply.getString("appVersionFingerPrint"))
            assertEquals(77, reply.getInt("supportFunction"))
            assertEquals(0, reply.getInt("supportFunctionEx"))
            assertEquals("phone-1", reply.getString("phoneUUID"))
            val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, keys.public) }
            assertEquals("HU-450RR", String(rsa.doFinal(Base64.getDecoder().decode(reply.getString("encryptedHUID")))))
            c2p.send(0x103e0, 3, "{\"sn\":\"SN9\"}"); c2p.expect(0x103e1)
            // 3. P2C 就绪：回 0x20001，发显示参数，补发授权结果（client_set 为空）
            val p2c = Peer(Socket(loopback, variant.controlPort))
            p2c.send(0x20000, 4, null); assertEquals(4, p2c.expect(0x20001).id)
            val display = json(p2c.expect(0x20020))
            assertEquals(1220, display.getInt("width")); assertEquals(2656, display.getInt("height")); assertEquals(2, display.getInt("mode"))
            val serial = json(p2c.expect(0x201c0))
            assertEquals("SN9", serial.getString("id")); assertEquals("", serial.getString("client_set")); assertTrue(serial.getBoolean("isOk"))
            // 4. 媒体：640×352、请求 encoder=2，必须回 encoder=3、8 字节；随后 P2C 收到 SWITCH_FRONT
            val media = Socket(loopback, variant.mediaPort)
            val config = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).putShort(640).putShort(352).putInt(0).putInt(2).array()
            media.getOutputStream().write(PxcFraming.auxiliary(16, 5, config))
            val mediaReply = PxcFraming.readAuxiliary(media.getInputStream())
            assertEquals(17, mediaReply.command); assertEquals(5, mediaReply.token)
            assertArrayEquals(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(3).putShort(640).putShort(352).array(), mediaReply.payload)
            p2c.expect(0x201d0)
            // 5. 拉帧通道接入，再请求开流
            val video = Socket(loopback, variant.videoPort)
            media.getOutputStream().write(PxcFraming.auxiliary(112, 6, null))
            assertEquals(113, PxcFraming.readAuxiliary(media.getInputStream()).command)
            // 6. 时间同步与心跳
            c2p.send(0x10450, 7, null); assertTrue(json(c2p.expect(0x10451)).has("dateTime"))
            c2p.send(0x70000000, 8, null); c2p.expect(0x70000001)
            // 7. 拉一帧：3 字节起始码要补成 4 字节，长度小端前缀
            video.getOutputStream().write(PxcFraming.auxiliary(114, 0, null))
            val length = ByteBuffer.wrap(PxcFraming.exact(video.getInputStream(), 4)).order(ByteOrder.LITTLE_ENDIAN).int
            val frame = PxcFraming.exact(video.getInputStream(), length)
            assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 1, 2), frame)
            // 首帧后再发一次 SWITCH_FRONT；P2C 上手机持续主动心跳
            p2c.expect(0x201d0)
            val beat = PxcFraming.read(p2c.input, true)
            assertEquals(0x70000000, beat.command)
            listOf(c2p.socket, p2c.socket, media, video).forEach { it.close() }
        }
        try {
            val size = session.start()
            assertEquals(640, size.width); assertEquals(352, size.height)
            session.sendFrame(byteArrayOf(0, 0, 1, 0x65, 1, 2))
            result.get(20, TimeUnit.SECONDS)
        } catch (e: Throwable) {
            throw AssertionError("会话日志：\n$log", e)
        } finally {
            session.close(); wake.close(); fake.shutdownNow()
        }
    }

    @Test
    fun mediaReplyKeepsNinthByteOnlyWhenNonZero() {
        val payload = ByteArray(32).also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putShort(641).putShort(351).putInt(0).putInt(0)
            it[29] = 7
        }
        val kept = PxcReplies.mediaConfig(payload, 3, PxcVariant.MediaReplyLength.NINE_IF_SET, PxcVariant.MediaGeometry.EVEN_UP_TO_1080)
        assertEquals(9, kept.size)
        val b = ByteBuffer.wrap(kept).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(3, b.getInt(0)); assertEquals(640, b.getShort(4).toInt()); assertEquals(352, b.getShort(6).toInt()); assertEquals(7, kept[8].toInt())
        assertEquals(8, PxcReplies.mediaConfig(payload, 3, PxcVariant.MediaReplyLength.EIGHT, PxcVariant.MediaGeometry.EVEN_UP_TO_1080).size)
        // 不改写 encoder 时保留 9 字节，encoder 0 视为 2
        val untouched = PxcReplies.mediaConfig(payload, null, PxcVariant.MediaReplyLength.NINE, PxcVariant.MediaGeometry.EVEN_UP_TO_1080)
        assertEquals(9, untouched.size); assertEquals(2, ByteBuffer.wrap(untouched).order(ByteOrder.LITTLE_ENDIAN).getInt(0))
    }
}
