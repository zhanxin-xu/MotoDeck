// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.pxc

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.vehicle.EasyConnDialects
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * 亿连 Wi‑Fi 族各方言的假仪表：按 CarWithin 对应分支的收发顺序在回环上跑握手和拉帧，
 * 检查方言参数是否让 PxcSession 发出与 CarWithin 相同的报文。没有实车，这是这些车型唯一的验证。
 */
class PxcDialectLoopbackTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val phone = PhoneInfo("Xiaomi", "25098PN5AC", "17", 1220, 2656)

    /** 端口整体平移，避免和本机其他程序冲突。 */
    private fun shifted(v: PxcVariant, base: Int) = v.copy(
        wakePort = base + v.wakePort - 10000, controlPort = base + v.controlPort - 10000,
        mediaPort = base + v.mediaPort - 10000, videoPort = base + v.videoPort - 10000,
    )

    private class Peer(val socket: Socket) {
        val input: InputStream = socket.getInputStream()
        fun send(command: Int, id: Int, json: String?) = socket.getOutputStream().write(PxcFraming.message(command, id, json))
        fun sendBytes(command: Int, id: Int, payload: ByteArray) = socket.getOutputStream().write(PxcFraming.messageBytes(command, id, payload))
        /** 读下一条（跳过手机的主动心跳），必须是 [command]。 */
        fun expect(command: Int): PxcFraming.Message {
            while (true) {
                val m = PxcFraming.read(input, true)
                if (m.command == command) return m
                if (m.command != 0x70000000) throw AssertionError("期望 0x${Integer.toHexString(command)}，收到 0x${Integer.toHexString(m.command)}")
            }
        }
        /** 读下一条，包括心跳。 */
        fun next() = PxcFraming.read(input, true)
    }

    private fun json(m: PxcFraming.Message) = JSONObject(String(m.payload, Charsets.UTF_8))

    private fun mediaConfig(width: Int, height: Int, encoder: Int, tail: ByteArray = ByteArray(0)) =
        ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).putShort(width.toShort()).putShort(height.toShort()).putInt(0).putInt(encoder).array() + tail

    private fun pullFrame(video: Socket, prefix: Int = 0): ByteArray {
        video.getOutputStream().write(PxcFraming.auxiliary(114, 0, null))
        if (prefix > 0) assertArrayEquals(ByteArray(prefix), PxcFraming.exact(video.getInputStream(), prefix))
        val length = ByteBuffer.wrap(PxcFraming.exact(video.getInputStream(), 4)).order(ByteOrder.LITTLE_ENDIAN).int
        return PxcFraming.exact(video.getInputStream(), length)
    }

    /** 跑一次会话：[fake] 扮演仪表（拿到唤醒包后执行），手机端握手成功后发 [frames] 帧。 */
    private fun session(variant: PxcVariant, frames: Int, fake: (wake: PxcFraming.Message) -> Unit) {
        val log = StringBuffer()
        val session = PxcSession(ClusterRoute("lo", loopback, loopback, "test"), variant, { PxcIdentity(keys, "phone-1") }, phone, { log.append(it).append('\n') })
        val pool = Executors.newSingleThreadExecutor()
        val wake = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(loopback, variant.wakePort)) }
        val result = pool.submit<Unit> {
            val m = wake.accept().use { s ->
                val m = PxcFraming.read(s.getInputStream(), true)
                s.getOutputStream().write(PxcFraming.message(0x70000011, 0, "{\"status\":true}"))
                m
            }
            fake(m)
        }
        try {
            session.start()
            repeat(frames) { session.sendFrame(byteArrayOf(0, 0, 0, 1, 0x65, it.toByte())) }
            result.get(20, TimeUnit.SECONDS)
        } catch (e: Throwable) {
            throw AssertionError("会话日志：\n$log", e)
        } finally {
            session.close(); wake.close(); pool.shutdownNow()
        }
    }

    private fun decryptHuid(reply: JSONObject): String {
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, keys.public) }
        return String(rsa.doFinal(Base64.getDecoder().decode(reply.getString("encryptedHUID"))))
    }

    @Test(timeout = 30_000)
    fun genericEasyConn() {
        val v = shifted(EasyConnDialects.GENERIC, 30000)
        session(v, frames = 1) { wake ->
            assertEquals("com.xmz28.carwithin", json(wake).getString("packageName"))
            assertEquals("Android", json(wake).getString("phoneType"))
            val c2p = Peer(Socket(loopback, v.controlPort))
            c2p.send(0x10000, 1, null); c2p.expect(0x10001)
            c2p.send(0x10010, 2, "{\"HUID\":\"HU-GENERIC\",\"supportFunction\":77}")
            val id = json(c2p.expect(0x10011))
            assertEquals(7, id.getInt("versionCode")); assertEquals("carwithin", id.getString("appVersionFingerPrint"))
            assertEquals(0, id.getInt("supportFunction")); assertFalse(id.has("supportFunctionEx")); assertFalse(id.has("supportSyncCorrectTime"))
            assertEquals("HU-GENERIC", decryptHuid(id))
            // 授权：先回 0x103e1，结果 0x201c0 在同一条连接上，client_set = easy_conn
            c2p.send(0x103e0, 3, "{\"sn\":\"SN1\"}"); c2p.expect(0x103e1)
            assertEquals("easy_conn", json(c2p.expect(0x201c0)).getString("client_set"))
            // 不回扩展通知、时间同步和未知请求：发完再发心跳，下一条应是心跳回应
            c2p.send(0x10040, 4, null); c2p.send(0x10450, 5, null); c2p.send(0x10600, 6, null); c2p.send(0x12340, 7, null)
            c2p.send(0x70000000, 8, null); assertEquals(0x70000001, c2p.next().command)
            // P2C：只回 0x20001，不发显示参数，也没有主动心跳
            val p2c = Peer(Socket(loopback, v.controlPort))
            p2c.send(0x20000, 9, null); p2c.expect(0x20001)
            // 媒体：照仪表请求的 encoder，9 字节
            val media = Socket(loopback, v.mediaPort)
            media.getOutputStream().write(PxcFraming.auxiliary(16, 10, mediaConfig(1280, 720, 2).also { it[29] = 5 }))
            assertArrayEquals(ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putShort(1280).putShort(720).put(5).array(),
                PxcFraming.readAuxiliary(media.getInputStream()).payload)
            val video = Socket(loopback, v.videoPort)
            media.getOutputStream().write(PxcFraming.auxiliary(112, 11, null))
            assertEquals(113, PxcFraming.readAuxiliary(media.getInputStream()).command)
            assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0), pullFrame(video))
            // 没有 SWITCH_FRONT：P2C 上下一条应是心跳回应
            p2c.send(0x70000000, 12, null); assertEquals(0x70000001, p2c.next().command)
            listOf(c2p.socket, p2c.socket, media, video).forEach { it.close() }
        }
    }

    @Test(timeout = 30_000)
    fun sundiroHondaLa() {
        val v = shifted(EasyConnDialects.SUNDIRO_HONDA_LA, 31000)
        session(v, frames = 1) { wake ->
            assertEquals("com.sundirohonda.app", json(wake).getString("packageName"))
            val c2p = Peer(Socket(loopback, v.controlPort))
            c2p.send(0x10010, 1, "{\"HUID\":\"HU-LA\",\"supportFunction\":77}")
            val id = json(c2p.expect(0x10011))
            assertEquals(7, id.getInt("versionCode")); assertEquals(0, id.getInt("supportFunction"))
            // 不回 0x103e1，直接 0x201c0，client_set 为空
            c2p.send(0x103e0, 2, "{\"sn\":\"SN2\"}")
            val serial = c2p.next()
            assertEquals(0x201c0, serial.command); assertEquals("", json(serial).getString("client_set"))
            c2p.send(0x10040, 3, null); c2p.expect(0x10041)
            c2p.send(0x10450, 4, null); assertTrue(json(c2p.expect(0x10451)).has("dateTime"))
            c2p.send(0x12340, 5, null); c2p.send(0x70000000, 6, null); assertEquals(0x70000001, c2p.next().command)
            val media = Socket(loopback, v.mediaPort)
            media.getOutputStream().write(PxcFraming.auxiliary(16, 7, mediaConfig(896, 768, 2).also { it[29] = 9 }))
            assertArrayEquals(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(3).putShort(896).putShort(768).array(),
                PxcFraming.readAuxiliary(media.getInputStream()).payload)
            val video = Socket(loopback, v.videoPort)
            media.getOutputStream().write(PxcFraming.auxiliary(112, 8, null)); PxcFraming.readAuxiliary(media.getInputStream())
            pullFrame(video)
            listOf(c2p.socket, media, video).forEach { it.close() }
        }
    }

    @Test(timeout = 30_000)
    fun easyRideTft() {
        val v = shifted(EasyConnDialects.EASYRIDE_TFT.copy(hostPackage = EasyConnDialects.EASYRIDE_PACKAGE), 32000)
        session(v, frames = 1) { wake ->
            assertEquals("net.easyconn.carman.easyride", json(wake).getString("packageName"))
            val c2p = Peer(Socket(loopback, v.controlPort))
            c2p.send(0x10010, 1, "{\"HUID\":\"HU-TFT\",\"supportFunction\":77}")
            val id = json(c2p.expect(0x10011))
            assertEquals(100, id.getInt("versionCode")); assertEquals("1.0.0", id.getString("appVersionFingerPrint")); assertEquals(77, id.getInt("supportFunction"))
            assertFalse(id.has("supportFunctionEx"))
            c2p.send(0x103e0, 2, "{\"sn\":\"SN3\"}"); c2p.expect(0x103e1)
            assertEquals("easy_conn", json(c2p.expect(0x201c0)).getString("client_set"))
            c2p.send(0x12340, 3, null); c2p.expect(0x12341)
            val p2c = Peer(Socket(loopback, v.controlPort))
            p2c.send(0x20000, 4, null); p2c.expect(0x20001)
            val media = Socket(loopback, v.mediaPort)
            media.getOutputStream().write(PxcFraming.auxiliary(16, 5, mediaConfig(800, 480, 2).also { it[29] = 1 }))
            assertEquals(9, PxcFraming.readAuxiliary(media.getInputStream()).payload.size)
            // 媒体回包后发 SWITCH_FRONT；首帧后不再发
            p2c.expect(0x201d0)
            val video = Socket(loopback, v.videoPort)
            media.getOutputStream().write(PxcFraming.auxiliary(112, 6, null)); PxcFraming.readAuxiliary(media.getInputStream())
            pullFrame(video)
            p2c.send(0x70000000, 7, null); assertEquals(0x70000001, p2c.next().command)
            listOf(c2p.socket, p2c.socket, media, video).forEach { it.close() }
        }
    }

    @Test(timeout = 30_000)
    fun cfmotoMtx() {
        val v = shifted(EasyConnDialects.CFMOTO_MTX.copy(controlKeepaliveMs = 200), 33000)
        session(v, frames = 1) { _ ->
            val c2p = Peer(Socket(loopback, v.controlPort))
            c2p.send(0x10000, 1, null); c2p.expect(0x10001)
            c2p.send(0x10010, 2, "{\"HUID\":\"HU-MTX\",\"supportFunction\":77}")
            val id = json(c2p.expect(0x10011))
            assertEquals(128, id.getInt("supportFunction")); assertFalse(id.getBoolean("supportSyncCorrectTime"))
            // 每条控制连接自己的心跳，id 从 1 递增
            fun beat(): Int { while (true) { val m = c2p.next(); if (m.command == 0x70000000) return m.id } }
            val first = beat()
            assertTrue(first >= 1); assertEquals(first + 1, beat())
            val sync = ByteArray(45).also { "2026-12-06 11:30:00.123000000".toByteArray().copyInto(it, 16) }
            c2p.sendBytes(0x10600, 3, sync)
            val syncReply = c2p.expect(0x10601)
            assertArrayEquals(PxcReplies.binaryTimeSync(sync), syncReply.payload)
            val media = Socket(loopback, v.mediaPort)
            media.getOutputStream().write(PxcFraming.auxiliary(16, 4, mediaConfig(448, 736, 2)))
            val reply = ByteBuffer.wrap(PxcFraming.readAuxiliary(media.getInputStream()).payload).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(9, reply.capacity()); assertEquals(2, reply.getInt(0)); assertEquals(448, reply.getShort(4).toInt()); assertEquals(736, reply.getShort(6).toInt())
            val video = Socket(loopback, v.videoPort)
            media.getOutputStream().write(PxcFraming.auxiliary(112, 5, null)); PxcFraming.readAuxiliary(media.getInputStream())
            pullFrame(video)
            listOf(c2p.socket, media, video).forEach { it.close() }
        }
    }

    @Test(timeout = 30_000)
    fun zontes150D() {
        val v = shifted(EasyConnDialects.ZONTES_150D, 34000)
        assertEquals(34710, v.videoPort); assertEquals(34711, v.mediaPort)
        session(v, frames = 2) { wake ->
            assertEquals("iOS", json(wake).getString("phoneType"))
            assertEquals("net.easyconn.carman.easyride", json(wake).getString("packageName"))
            val c2p = Peer(Socket(loopback, v.controlPort))
            c2p.send(0x10010, 1, "{\"HUID\":\"HU-150D\"}")
            val id = json(c2p.expect(0x10011))
            assertEquals(7, id.getInt("versionCode"))
            val signed = Base64.getDecoder().decode(id.getString("encryptedHUID"))
            c2p.send(0x103e0, 2, "{\"sn\":\"SN5\"}"); c2p.expect(0x103e1); c2p.expect(0x201c0)
            c2p.send(0x10200, 3, null); assertTrue(c2p.expect(0x10201).payload.isEmpty())
            c2p.send(0x10040, 4, null); c2p.send(0x70000000, 5, null); assertEquals(0x70000001, c2p.next().command)
            // P2C 就绪：0x20001、0x202d0（id 4）、0x20020（id 8）
            val p2c = Peer(Socket(loopback, v.controlPort))
            p2c.send(0x20000, 6, null); p2c.expect(0x20001)
            assertEquals(4, p2c.expect(0x202d0).id)
            val display = p2c.expect(0x20020)
            assertEquals(8, display.id); assertEquals(2, json(display).getInt("mode"))
            // 媒体协商要回显这次签出的 HUID
            val media = Socket(loopback, v.mediaPort)
            media.getOutputStream().write(PxcFraming.auxiliary(16, 7, mediaConfig(800, 384, 5, Base64.getEncoder().encode(signed) + byteArrayOf(0))))
            assertArrayEquals(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putShort(800).putShort(384).array(),
                PxcFraming.readAuxiliary(media.getInputStream()).payload)
            val video = Socket(loopback, v.videoPort)
            media.getOutputStream().write(PxcFraming.auxiliary(112, 8, null)); PxcFraming.readAuxiliary(media.getInputStream())
            // 首帧前 8 字节 0，第二帧没有
            assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0), pullFrame(video, prefix = 8))
            assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 1), pullFrame(video))
            listOf(c2p.socket, p2c.socket, media, video).forEach { it.close() }
        }
    }
}
