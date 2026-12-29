// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.pxc

import dev.motodeck.cluster.link.ClusterRoute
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
 * 「亿连骑行通用」的假仪表：按 450RR 曼岛一代实车日志里的收发顺序跑握手和拉帧，
 * 检查默认做法发出的报文与亿连骑行 5.3.0 一致，切回 450RR 做法时与 CarWithin 实测一致。
 */
class EasyRideLoopbackTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
    private val phone = PhoneInfo("Xiaomi", "25098PN5AC", "17", 1220, 2656, sdkInt = 37)

    private class Peer(val socket: Socket) {
        val input: InputStream = socket.getInputStream()
        fun send(command: Int, id: Int, json: String?) = socket.getOutputStream().write(PxcFraming.message(command, id, json))
        /** 读下一条（跳过手机的主动心跳和探测），必须是 [command]。 */
        fun expect(command: Int): PxcFraming.Message {
            while (true) {
                val m = PxcFraming.read(input, true)
                if (m.command == command) return m
                if (m.command != 0x70000000 && m.command != 0) throw AssertionError("期望 0x${Integer.toHexString(command)}，收到 0x${Integer.toHexString(m.command)}")
            }
        }
        fun next() = PxcFraming.read(input, true)
    }

    private fun json(m: PxcFraming.Message) = JSONObject(String(m.payload, Charsets.UTF_8))

    private fun mediaConfig(width: Int, height: Int, encoder: Int, extend: Int = 0, echo: ByteArray = ByteArray(0)): ByteArray {
        val head = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).putShort(width.toShort()).putShort(height.toShort())
            .putInt(30).putInt(encoder).array()
        head[29] = extend.toByte()
        return head + echo
    }

    private fun ports(base: Int) = PxcSessionBase.Ports(base + 930, base + 922, base + 921, base + 920)

    private fun session(options: EasyRideOptions, base: Int, frames: Int, fake: (PxcSessionBase.Ports, PxcFraming.Message) -> Unit): String {
        val log = StringBuffer()
        val ports = ports(base)
        val session = EasyRideSession(
            ClusterRoute("lo", loopback, loopback, "test"), options, { PxcIdentity(keys, "phone-1") }, phone,
            { log.append(it).append('\n') }, ports, clockMs = { 0x0102030405060708L },
        )
        val pool = Executors.newSingleThreadExecutor()
        val wake = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(loopback, ports.wake)) }
        val result = pool.submit<Unit> {
            val m = wake.accept().use { s ->
                val m = PxcFraming.read(s.getInputStream(), true)
                s.getOutputStream().write(PxcFraming.message(0x70000011, 0, "{\"status\":true}"))
                m
            }
            fake(ports, m)
        }
        try {
            session.start()
            repeat(frames) { session.sendFrame(byteArrayOf(0, 0, 0, 1, 0x65, it.toByte())) }
            result.get(25, TimeUnit.SECONDS)
        } catch (e: Throwable) {
            throw AssertionError("会话日志：\n$log", e)
        } finally {
            session.close(); wake.close(); pool.shutdownNow()
        }
        return log.toString()
    }

    private fun decryptHuid(reply: JSONObject): String {
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, keys.public) }
        return String(rsa.doFinal(Base64.getDecoder().decode(reply.getString("encryptedHUID"))))
    }

    private fun pull(video: Socket): ByteArray {
        video.getOutputStream().write(PxcFraming.auxiliary(114, 0, null))
        val length = ByteBuffer.wrap(PxcFraming.exact(video.getInputStream(), 4)).order(ByteOrder.LITTLE_ENDIAN).int
        return PxcFraming.exact(video.getInputStream(), length)
    }

    /** 连接层给了唤醒参数时，端口和次数以它为准：默认端口没人听也能连上，连不上时只试给定的次数。 */
    @Test(timeout = 20_000)
    fun wakeUsesWhatTheLinkLayerFound() {
        fun session(port: Int, log: StringBuffer) = EasyRideSession(
            ClusterRoute("lo", loopback, loopback, "test", wake = ClusterRoute.Wake(port, attempts = 2, retryDelayMs = 10)),
            EasyRideOptions(), { PxcIdentity(keys, "phone-1") }, phone, { log.append(it).append('\n') }, ports(46000), readyTimeoutMs = 200,
        )
        ServerSocket().apply { bind(InetSocketAddress(loopback, 0)) }.use { wake ->
            val pool = Executors.newSingleThreadExecutor()
            pool.submit {
                wake.accept().use { s ->
                    PxcFraming.read(s.getInputStream(), true)
                    s.getOutputStream().write(PxcFraming.message(0x70000011, 0, "{\"status\":true}"))
                }
            }
            val log = StringBuffer()
            val s = session(wake.localPort, log)
            // 假仪表只应答唤醒，之后的会话超时是预期的
            assertTrue(runCatching { s.start() }.isFailure)
            s.close(); pool.shutdownNow()
            assertTrue(log.toString(), "${wake.localPort} 唤醒成功" in log)
        }
        val closedPort = ServerSocket(0, 1, loopback).use { it.localPort }
        val log = StringBuffer()
        val s = session(closedPort, log)
        assertTrue(runCatching { s.start() }.isFailure)
        s.close()
        assertTrue(log.toString(), "$closedPort 第 2 次" in log && "第 3 次" !in log)
    }

    @Test(timeout = 40_000)
    fun officialBehaviourFollowsWhatTheInstrumentReports() {
        val log = session(EasyRideOptions(), 41000, frames = 1) { p, wake ->
            assertEquals("net.easyconn.carman.easyride", json(wake).getString("packageName"))
            assertEquals("Android", json(wake).getString("phoneType"))
            val c2p = Peer(Socket(loopback, p.control))
            c2p.send(0x10000, 1, null); c2p.expect(0x10001)
            c2p.send(0x10010, 2, "{\"HUID\":\"CARBIT-TEST\",\"supportFunction\":77,\"flavor\":50,\"channel\":\"349\"}")
            val id = json(c2p.expect(0x10011))
            assertEquals(39, id.getInt("versionCode"))
            assertEquals("V:5.3.0(39)-e9104f58158-ONLINE", id.getString("appVersionFingerPrint"))
            assertEquals("net.easyconn.carman.easyride", id.getString("package"))
            assertEquals("MotoDeck", id.getString("bluetoothName"))
            assertEquals("37", id.getString("phoneOsVersion"))
            assertEquals(77, id.getInt("supportFunction")); assertFalse(id.has("supportFunctionEx"))
            assertEquals("CARBIT-TEST", decryptHuid(id))
            // 授权：C2P 只回 0x103e1，结果等 P2C 就绪后发
            c2p.send(0x103e0, 3, "{\"sn\":\"SN1\",\"client_set\":\"x\"}"); c2p.expect(0x103e1)
            // 时间同步：仪表没报 supportSyncCorrectTime，不带 dateTime
            c2p.send(0x10450, 4, null)
            val time = json(c2p.expect(0x10451))
            assertTrue(time.has("time") && time.has("currentTime") && time.has("currentTimeZone")); assertFalse(time.has("dateTime"))
            // 注册过的请求回 cmd+1，不认识的回「不支持」，奇数命令丢掉
            c2p.send(0x10040, 5, null); assertEquals(0x10041, c2p.next().command)
            c2p.send(0x12340, 6, null); assertEquals(0x80000010.toInt(), c2p.next().command)
            c2p.send(0x10011, 7, null)
            c2p.send(0x70000000, 8, null); assertEquals(0x70000001, c2p.next().command)
            // P2C：前台状态 mode 2，补发授权结果，再发一次 SWITCH_FRONT；空闲后第一下是命令 0 探测
            val p2c = Peer(Socket(loopback, p.control))
            p2c.send(0x20000, 9, null); p2c.expect(0x20001)
            val display = json(p2c.expect(0x20020))
            assertEquals(2, display.getInt("mode")); assertEquals(0, display.getInt("displayRotation"))
            assertEquals(1220, display.getInt("width")); assertEquals(2656, display.getInt("height"))
            val serial = json(p2c.expect(0x201c0))
            assertTrue(serial.getBoolean("isOk")); assertEquals(0, serial.getInt("errCode")); assertEquals("SN1", serial.getString("id"))
            assertEquals("", serial.getString("client_set"))
            assertEquals(0x201d0, p2c.next().command)
            assertEquals(0, p2c.next().command)
            p2c.send(EasyRideReplies.UNSUPPORTED, 0, null)
            // 媒体：版本 5002/1；尺寸就近取 16 的倍数，encoder 照要求，扩展标记非 0 回 9 字节；带了身份回显要能对上
            val media = Socket(loopback, p.media)
            media.getOutputStream().write(PxcFraming.auxiliary(48, 10, null))
            assertArrayEquals(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(5002).putInt(1).array(),
                PxcFraming.readAuxiliary(media.getInputStream()).payload)
            val echo = id.getString("encryptedHUID").toByteArray(Charsets.UTF_8)
            media.getOutputStream().write(PxcFraming.auxiliary(16, 11, mediaConfig(642, 356, 2, extend = 5, echo = echo)))
            val reply = PxcFraming.readAuxiliary(media.getInputStream())
            assertEquals(17, reply.command)
            assertArrayEquals(ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putShort(640).putShort(352).put(5).array(), reply.payload)
            // 扩展配置要了时间戳：帧长度多 8，帧后跟 8 字节时间
            media.getOutputStream().write(PxcFraming.auxiliary(96, 12, "{\"supportFunction\":1}".toByteArray()))
            val extend = PxcFraming.readAuxiliary(media.getInputStream())
            assertEquals(97, extend.command); assertEquals(1, JSONObject(String(extend.payload)).getInt("supportFunction"))
            media.getOutputStream().write(PxcFraming.auxiliary(80, 13, null))
            assertEquals(EasyRideReplies.MEDIA_UN_SUPPORT, PxcFraming.readAuxiliary(media.getInputStream()).command)
            val video = Socket(loopback, p.video)
            media.getOutputStream().write(PxcFraming.auxiliary(112, 14, null))
            assertEquals(113, PxcFraming.readAuxiliary(media.getInputStream()).command)
            assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0) +
                ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(0x0102030405060708L).array(), pull(video))
            // 只在连上时发过一次 SWITCH_FRONT，媒体协商和首帧后不再发
            p2c.send(0x70000000, 15, null); assertEquals(0x70000001, p2c.expect(0x70000001).command)
            listOf(c2p.socket, p2c.socket, media, video).forEach { it.close() }
        }
        assertTrue(log.contains("flavor=50") && log.contains("channel=349"))
        assertEquals(1, Regex("0x201d0").findAll(log).count())
    }

    @Test(timeout = 30_000)
    fun koveBehaviourMatchesTheVerified450rr() {
        session(EasyRideOptions.KOVE, 42000, frames = 1) { p, _ ->
            val c2p = Peer(Socket(loopback, p.control))
            c2p.send(0x10000, 1, null); c2p.expect(0x10001)
            c2p.send(0x10010, 2, "{\"HUID\":\"KY-TEST\",\"supportFunction\":77,\"supportFunctionEx\":9}")
            val id = json(c2p.expect(0x10011))
            assertEquals(77, id.getInt("supportFunction")); assertEquals(0, id.getInt("supportFunctionEx"))
            c2p.send(0x12340, 3, null); assertEquals(0x12341, c2p.next().command)
            val p2c = Peer(Socket(loopback, p.control))
            p2c.send(0x20000, 4, null); p2c.expect(0x20001); p2c.expect(0x20020)
            // 450RR：encoder 固定 3，宽取偶数、高向上取偶数，扩展标记为 0 回 8 字节；媒体协商后发 SWITCH_FRONT
            val media = Socket(loopback, p.media)
            media.getOutputStream().write(PxcFraming.auxiliary(16, 5, mediaConfig(640, 351, 2)))
            assertArrayEquals(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(3).putShort(640).putShort(352).array(),
                PxcFraming.readAuxiliary(media.getInputStream()).payload)
            p2c.expect(0x201d0)
            val video = Socket(loopback, p.video)
            media.getOutputStream().write(PxcFraming.auxiliary(112, 6, null))
            assertEquals(113, PxcFraming.readAuxiliary(media.getInputStream()).command)
            assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0), pull(video))
            // 首帧后再发一次；不发命令 0 探测
            p2c.expect(0x201d0)
            listOf(c2p.socket, p2c.socket, media, video).forEach { it.close() }
        }
    }

    @Test(timeout = 30_000)
    fun flavor3SwitchesFrontAndExtendedCapabilityIsMasked() {
        val options = EasyRideOptions(serial = EasyRideOptions.Serial.OFFLINE, switchFront = EasyRideOptions.SwitchFront.FLAVOR3_ONLY)
        session(options, 43000, frames = 0) { p, _ ->
            val c2p = Peer(Socket(loopback, p.control))
            c2p.send(0x10010, 1, "{\"HUID\":\"H3\",\"flavor\":3,\"supportFunction\":1,\"supportFunctionEx\":4294967295,\"supportSyncCorrectTime\":true,\"channel\":\"21312\"}")
            val id = json(c2p.expect(0x10011))
            assertFalse(id.has("supportFunction")); assertEquals(0xFFBFFFDFL, id.getLong("supportFunctionEx"))
            c2p.send(0x10450, 2, null)
            assertTrue(json(c2p.expect(0x10451)).getString("dateTime").matches(Regex("\\d\\d:\\d\\d:\\d{4} .*")))
            // P2C 先于授权就绪：授权结果直接走 P2C，手机没网的样子
            val p2c = Peer(Socket(loopback, p.control))
            p2c.send(0x20000, 3, null); p2c.expect(0x20001); p2c.expect(0x20020); p2c.expect(0x201d0)
            c2p.send(0x103e0, 4, "{\"sn\":\"S\"}"); c2p.expect(0x103e1)
            val serial = json(p2c.expect(0x201c0))
            assertEquals(-100, serial.getInt("errCode")); assertFalse(serial.has("client_set"))
            // 身份回显对不上：回 VerifyFail，不出画面
            val media = Socket(loopback, p.media)
            media.getOutputStream().write(PxcFraming.auxiliary(16, 5, mediaConfig(800, 480, 2, echo = "AAAA".toByteArray())))
            val reply = PxcFraming.readAuxiliary(media.getInputStream())
            assertEquals(EasyRideReplies.MEDIA_UN_AUTH, reply.command); assertEquals("VerifyFail", String(reply.payload))
            media.getOutputStream().write(PxcFraming.auxiliary(16, 6, mediaConfig(800, 480, 2)))
            assertEquals(17, PxcFraming.readAuxiliary(media.getInputStream()).command)
            val video = Socket(loopback, p.video)
            media.getOutputStream().write(PxcFraming.auxiliary(112, 7, null))
            assertEquals(113, PxcFraming.readAuxiliary(media.getInputStream()).command)
            Thread.sleep(300)
            listOf(c2p.socket, p2c.socket, media, video).forEach { it.close() }
        }
    }
}
