// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.pxc

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import dev.motodeck.cluster.vehicle.PxcVendorDialects
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher

/**
 * 台铃 / 极核分支的假仪表：按 CarWithin `TailingConnection` 非 EasyConn 路径的收发顺序在回环上跑握手和拉帧，
 * 检查各方言让 [PxcVendorSession] 发出与 CarWithin 相同的报文（id、顺序、尺寸、帧格式）。没有实车，这是这些车型唯一的验证。
 */
class PxcVendorLoopbackTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val keys1024 = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
    private val keys2048 = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val phone = PhoneInfo("Xiaomi", "25098PN5AC", "17", 1220, 2656, sdkInt = 37, rotation = 0)

    private fun shifted(v: PxcVendorVariant, base: Int) = v.copy(
        wakePort = base + 930, controlPort = base + 922, mediaPort = base + 921, videoPort = base + 920,
    )

    private class Peer(val socket: Socket) {
        val input: InputStream = socket.getInputStream()
        fun send(command: Int, id: Int, json: String? = null) = socket.getOutputStream().write(PxcFraming.message(command, id, json))
        fun next(): PxcFraming.Message = PxcFraming.read(input, true)
        /** 读下一条（跳过手机的主动心跳 0x70000000），必须是 [command]。 */
        fun expect(command: Int, id: Int? = null): PxcFraming.Message {
            while (true) {
                val m = next()
                if (m.command == 0x70000000 && command != 0x70000000) continue
                if (m.command != command) throw AssertionError("期望 0x${Integer.toHexString(command)}，收到 0x${Integer.toHexString(m.command)}")
                if (id != null) assertEquals("0x${Integer.toHexString(command)} 的 id", id, m.id)
                return m
            }
        }
    }

    private fun json(m: PxcFraming.Message) = JSONObject(String(m.payload, Charsets.UTF_8))

    private fun mediaConfig(width: Int, height: Int, signedHuid: String) =
        ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).putShort(width.toShort()).putShort(height.toShort()).array() +
            signedHuid.toByteArray(Charsets.US_ASCII)

    private class Run(val session: PxcVendorSession, val log: StringBuffer)

    /**
     * 跑一次会话：[fake] 扮演仪表（拿到唤醒包后执行，返回时会话应已就绪），手机端握手成功后把 [frames] 依次交给 [onReady]。
     */
    private fun session(
        variant: PxcVendorVariant,
        configured: ClusterProtocol.VideoSize,
        peerName: String?,
        expectSize: ClusterProtocol.VideoSize?,
        fake: (wake: PxcFraming.Message) -> Unit,
        onReady: (PxcVendorSession) -> Unit = {},
    ): Run {
        val log = StringBuffer()
        val keys = if (variant.identityKeyBits >= 2048) keys2048 else keys1024
        val session = PxcVendorSession(
            ClusterRoute("lo", loopback, loopback, "test", peerName = peerName), variant, configured,
            { bits -> assertEquals(variant.identityKeyBits, bits); PxcIdentity(keys, "phone-1") }, phone,
            { log.append(it).append('\n') }, readyTimeoutMs = 8000,
        )
        val pool = Executors.newSingleThreadExecutor()
        val wake = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(loopback, variant.wakePort)) }
        val result = pool.submit<Unit> {
            val m = wake.accept().use { s ->
                val m = PxcFraming.read(s.getInputStream(), variant.instrumentTagsFrames)
                s.getOutputStream().write(PxcFraming.message(0x70000011, 0, "{\"status\":true}"))
                m
            }
            fake(m)
        }
        try {
            val size = session.start()
            if (expectSize != null) assertEquals(expectSize, size)
            onReady(session)
            result.get(20, TimeUnit.SECONDS)
        } catch (e: Throwable) {
            session.close()
            throw AssertionError("会话日志：\n$log", e)
        } finally {
            wake.close(); pool.shutdownNow()
        }
        return Run(session, log)
    }

    /** [block] 里的会话必须因 IOException 失败（不是就绪超时），且原因含 [reason]。 */
    private fun expectFailure(reason: String, block: () -> Unit) {
        try {
            block()
        } catch (e: AssertionError) {
            val cause = e.cause
            if (cause !is IOException || cause is SocketTimeoutException) throw e
            assertTrue("失败原因应含「$reason」，实际：${cause.message}", cause.message.orEmpty().contains(reason))
            return
        }
        fail("会话不应就绪（期望：$reason）")
    }

    private fun identity(c2p: Peer, id: Int, json: String): JSONObject {
        c2p.send(0x10010, id, json)
        return json(c2p.expect(0x10011))
    }

    @Test(timeout = 40_000)
    fun tailingDashJpeg() {
        val v = shifted(PxcVendorDialects.TAILING_DASH, 41000)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())
        lateinit var video: Socket
        val run = session(v, ClusterProtocol.VideoSize(480, 272), "TL-DASH-0A1B2C", ClusterProtocol.VideoSize(480, 272), { wake ->
            assertEquals("com.xmz28.carwithin", json(wake).getString("packageName"))
            assertEquals("Android", json(wake).getString("phoneType"))
            val c2p = Peer(Socket(loopback, v.controlPort))
            c2p.send(0x10000, 0); assertEquals(0, c2p.expect(0x10001).id)
            val id = identity(c2p, 0, "{\"HUName\":\"TL-DASH-V2\",\"HUID\":\"HU-TL\"}")
            assertEquals("37", id.getString("phoneOsVersion"))
            assertEquals("com.xmz28.carwithin", id.getString("package"))
            assertEquals(7, id.getInt("versionCode"))
            assertEquals(128, id.getInt("supportFunction"))
            assertFalse(id.getBoolean("supportH264IFrame"))
            assertFalse(id.has("supportFunctionEx")); assertFalse(id.has("mirrorRequestReconnect")); assertFalse(id.has("appVersionFingerPrint"))
            assertEquals("", id.getString("bluetoothName"))
            val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, keys1024.public) }
            assertEquals("HU-TL", String(rsa.doFinal(Base64.getDecoder().decode(id.getString("encryptedHUID")))))
            // 时间同步不带 dateTime；回包 id 一律 0
            c2p.send(0x10450, 0); val time = json(c2p.expect(0x10451, 0)); assertTrue(time.has("currentTimeZone")); assertFalse(time.has("dateTime"))
            // P2C：回 0x20001，然后五条显示参数（id 0）
            val p2c = Peer(Socket(loopback, v.controlPort))
            p2c.send(0x20000, 0); p2c.expect(0x20001, 0)
            assertEquals(0, json(p2c.expect(0x20490, 0)).getInt("status"))
            assertEquals(2, json(p2c.expect(0x20020, 0)).getInt("mode"))
            val mode1 = json(p2c.expect(0x20030, 0)); assertEquals(1, mode1.getInt("mode")); assertEquals(1220, mode1.getInt("width"))
            p2c.expect(0x20050, 0)
            assertFalse(json(p2c.expect(0x205a0, 0)).getBoolean("isMaskVisible"))
            // 之后每 2 秒重发 0x20030
            assertEquals(1, json(p2c.expect(0x20030, 0)).getInt("mode"))
            // 媒体：尺寸必须等于配置；回包 8 字节，encoder 1
            val media = Socket(loopback, v.mediaPort)
            media.getOutputStream().write(PxcFraming.auxiliary(16, 5, mediaConfig(480, 272, id.getString("encryptedHUID"))))
            val reply = PxcFraming.readAuxiliary(media.getInputStream())
            assertEquals(17, reply.command); assertEquals(5, reply.token)
            assertArrayEquals(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(1).putShort(480).putShort(272).array(), reply.payload)
            media.getOutputStream().write(PxcFraming.auxiliary(48, 6, null))
            assertArrayEquals(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(5002).putInt(1).array(), PxcFraming.readAuxiliary(media.getInputStream()).payload)
            media.getOutputStream().write(PxcFraming.auxiliary(96, 7, null))
            assertEquals("{\"supportFunction\":0}", String(PxcFraming.readAuxiliary(media.getInputStream()).payload))
            media.getOutputStream().write(PxcFraming.auxiliary(200, 8, null))
            assertEquals(32514, PxcFraming.readAuxiliary(media.getInputStream()).command)
            video = Socket(loopback, v.videoPort)
            media.getOutputStream().write(PxcFraming.auxiliary(112, 9, null))
            assertEquals(113, PxcFraming.readAuxiliary(media.getInputStream()).command)
        }, onReady = { s ->
            // 台铃拉帧：配套帧 0x72（token 任意），回 4 字节长度 + JPEG，没有前缀
            Thread {
                video.getOutputStream().write(PxcFraming.auxiliary(114, 3, null))
            }.start()
            s.sendFrame(jpeg)
            assertEquals(jpeg.size, ByteBuffer.wrap(PxcFraming.exact(video.getInputStream(), 4)).order(ByteOrder.LITTLE_ENDIAN).int)
            assertArrayEquals(jpeg, PxcFraming.exact(video.getInputStream(), jpeg.size))
            try { s.sendFrame(byteArrayOf(1, 2, 3, 4, 5)); fail("不完整的 JPEG 应被拒绝") } catch (_: IOException) {}
        })
        run.session.close()
    }

    @Test(timeout = 30_000)
    fun tailingRejectsUnknownCommandsAndForeignHuName() {
        for ((index, huName) in listOf("TL-DASH-V3", "TL-DASH-V2").withIndex()) {
            val v = shifted(PxcVendorDialects.TAILING_DASH, 42000 + index * 100)
            expectFailure(if (huName == "TL-DASH-V2") "未支持的仪表扩展通知" else "仪表身份或投屏能力") {
                session(v, ClusterProtocol.VideoSize(480, 272), "TL-DASH-0A1B2C", null, { _ ->
                    val c2p = Peer(Socket(loopback, v.controlPort))
                    c2p.send(0x10000, 0); c2p.expect(0x10001)
                    c2p.send(0x10010, 0, "{\"HUName\":\"$huName\",\"HUID\":\"HU\"}")
                    if (huName == "TL-DASH-V2") { c2p.expect(0x10011); c2p.send(0x103b0, 0) }
                    // 会话应因身份不符或未知通知而断开
                    assertEquals(-1, c2p.input.read())
                })
            }
        }
    }

    @Test(timeout = 30_000)
    fun zeehoLegacy62() {
        val v = shifted(PxcVendorDialects.ZEEHO_LEGACY, 43000)
        lateinit var video: Socket
        lateinit var p2c: Peer
        val run = session(v, ClusterProtocol.VideoSize(1024, 480), "ZEEHO-ABC123", ClusterProtocol.VideoSize(1024, 480), { _ ->
            val c2p = Peer(Socket(loopback, v.controlPort))
            c2p.send(0x10000, 9); assertEquals(0, c2p.expect(0x10001).id)
            val id = identity(c2p, 3, "{\"HUName\":\"CFDL29-F200\",\"HUID\":\"HU-Z\",\"supportScreenMirroring\":true}")
            assertEquals(1073741952, id.getInt("supportFunctionEx")); assertFalse(id.has("supportFunction"))
            assertTrue(id.getBoolean("supportH264IFrame")); assertFalse(id.has("mirrorRequestReconnect"))
            // 能力消息回 cmd+1（id 0），0x103e0 没有 0x201c0
            c2p.send(0x103e0, 4); c2p.expect(0x103e1, 0)
            c2p.send(0x10690, 5); c2p.expect(0x10691, 0)
            p2c = Peer(Socket(loopback, v.controlPort))
            p2c.send(0x20000, 1); p2c.expect(0x20001, 0)
            assertEquals(1, json(p2c.expect(0x20590, 0)).getInt("control"))
            // 每秒心跳，id 0
            assertEquals(0, p2c.expect(0x70000000).id)
            val media = Socket(loopback, v.mediaPort)
            // 仪表报 1024×488 也接受，但一律按 1024×480
            media.getOutputStream().write(PxcFraming.auxiliary(16, 1, mediaConfig(1024, 488, id.getString("encryptedHUID"))))
            assertArrayEquals(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putShort(1024).putShort(480).array(),
                PxcFraming.readAuxiliary(media.getInputStream()).payload)
            video = Socket(loopback, v.videoPort)
            media.getOutputStream().write(PxcFraming.auxiliary(112, 2, null))
            assertEquals(113, PxcFraming.readAuxiliary(media.getInputStream()).command)
        }, onReady = { s ->
            // 极核拉帧：恰好 8 字节 0x72；第一帧前 8 个 0，之后不再有
            repeat(2) { i ->
                video.getOutputStream().write(byteArrayOf(114, 0, 0, 0, 0, 0, 0, 0))
                s.sendFrame(byteArrayOf(0, 0, 0, 1, 0x65, i.toByte()))
                if (i == 0) assertArrayEquals(ByteArray(8), PxcFraming.exact(video.getInputStream(), 8))
                assertEquals(6, ByteBuffer.wrap(PxcFraming.exact(video.getInputStream(), 4)).order(ByteOrder.LITTLE_ENDIAN).int)
                assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, i.toByte()), PxcFraming.exact(video.getInputStream(), 6))
            }
            // token 不为 0 的请求不认
            video.getOutputStream().write(byteArrayOf(114, 0, 0, 0, 1, 0, 0, 0))
            try { s.sendFrame(byteArrayOf(0, 0, 0, 1, 0x65, 9)); fail("token 非 0 应判格式不符") } catch (_: IOException) {}
        })
        run.session.close()
    }

    @Test(timeout = 30_000)
    fun zeehoLegacyReleasesControlOnOrderlyStop() {
        val v = shifted(PxcVendorDialects.ZEEHO_LEGACY, 44000)
        lateinit var p2c: Peer
        val run = session(v, ClusterProtocol.VideoSize(1024, 480), "ZEEHO-ABC123", null, { _ ->
            val c2p = Peer(Socket(loopback, v.controlPort))
            val id = identity(c2p, 1, "{\"HUName\":\"ZEEHO-ABC123\",\"HUID\":\"HU-Z\",\"supportScreenMirroring\":true}")
            p2c = Peer(Socket(loopback, v.controlPort))
            p2c.send(0x20000, 1); p2c.expect(0x20001); p2c.expect(0x20590)
            val media = Socket(loopback, v.mediaPort)
            media.getOutputStream().write(PxcFraming.auxiliary(16, 1, mediaConfig(1024, 480, id.getString("encryptedHUID"))))
            PxcFraming.readAuxiliary(media.getInputStream())
            Socket(loopback, v.videoPort)
            media.getOutputStream().write(PxcFraming.auxiliary(112, 2, null)); PxcFraming.readAuxiliary(media.getInputStream())
        })
        run.session.close()
        assertEquals(0, json(p2c.expect(0x20590, 0)).getInt("control"))
    }

    @Test(timeout = 30_000)
    fun zeehoRejectsMismatchedIdentity() {
        val cases = listOf(
            "ZEEHO-ABC123" to "{\"HUName\":\"ZEEHO-ABC124\",\"HUID\":\"H\",\"supportScreenMirroring\":true}",
            "ZEEHO-ABC123" to "{\"HUName\":\"ZEEHO-ABC123\",\"HUID\":\"H\",\"supportScreenMirroring\":false}",
            "TL-DASH-ABC123" to "{\"HUName\":\"CFDL29-F200\",\"HUID\":\"H\",\"supportScreenMirroring\":true}",
        )
        for ((index, case) in cases.withIndex()) {
            val v = shifted(PxcVendorDialects.ZEEHO_LEGACY, 45000 + index * 100)
            expectFailure("仪表身份或投屏能力") {
                session(v, ClusterProtocol.VideoSize(1024, 480), case.first, null, { _ ->
                    val c2p = Peer(Socket(loopback, v.controlPort))
                    c2p.send(0x10010, 1, case.second)
                    assertEquals(-1, c2p.input.read())
                })
            }
        }
    }

    @Test(timeout = 30_000)
    fun zeehoLegacyTreatsExtensionNoticeAsFatal() {
        val v = shifted(PxcVendorDialects.ZEEHO_LEGACY, 46000)
        expectFailure("未支持的仪表扩展通知") {
            session(v, ClusterProtocol.VideoSize(1024, 480), "ZEEHO-ABC123", null, { _ ->
                val c2p = Peer(Socket(loopback, v.controlPort))
                c2p.send(0x103a0, 1)
                assertEquals(-1, c2p.input.read())
            })
        }
    }

    /** 新一代固定尺寸（AE4i Pro+ / AE6 / AE5i / AE3）：回包 id 照抄、P2C 六条招呼、心跳 id 从 7 起。 */
    @Test(timeout = 30_000)
    fun zeehoFixedNewGeneration() {
        val v = shifted(PxcVendorDialects.ZEEHO_FIXED, 47000)
        lateinit var video: Socket
        val run = session(v, ClusterProtocol.VideoSize(2048, 968), "ZEEHO-ABC123", ClusterProtocol.VideoSize(2048, 968), { _ ->
            val c2p = Peer(Socket(loopback, v.controlPort))
            c2p.send(0x10000, 11); c2p.expect(0x10001, 11)
            val id = identity(c2p, 12, "{\"HUName\":\"ZEEHO-ABC123\",\"HUID\":\"HU-AE4I\",\"supportScreenMirroring\":true}")
            assertEquals(128, id.getInt("supportFunction")); assertTrue(id.getBoolean("mirrorRequestReconnect")); assertFalse(id.has("supportFunctionEx"))
            // 0x103b0 照常回（id 照抄），0x103a0 不回，未知命令只记日志
            c2p.send(0x103b0, 13); c2p.expect(0x103b1, 13)
            c2p.send(0x103a0, 14); c2p.send(0x12340, 15)
            c2p.send(0x10040, 16); c2p.expect(0x10041, 16)
            val p2c = Peer(Socket(loopback, v.controlPort))
            p2c.send(0x20000, 21); p2c.expect(0x20001, 21)
            p2c.expect(0x204c0, 1); p2c.expect(0x20020, 2); p2c.expect(0x20030, 3); p2c.expect(0x20050, 4); p2c.expect(0x205a0, 5)
            assertEquals(1, json(p2c.expect(0x20590, 6)).getInt("control"))
            assertEquals(7, p2c.expect(0x70000000).id)
            assertEquals(8, p2c.expect(0x70000000).id)
            // 第二次 0x20000 不再打招呼
            p2c.send(0x20000, 22); p2c.expect(0x20001, 22)
            p2c.send(0x10040, 23)
            val next = p2c.expect(0x10041, 23)
            assertEquals(0x10041, next.command)
            val media = Socket(loopback, v.mediaPort)
            // 尺寸不等于配置：判失败前先测正确的
            media.getOutputStream().write(PxcFraming.auxiliary(16, 1, mediaConfig(2048, 968, id.getString("encryptedHUID"))))
            assertArrayEquals(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putShort(2048).putShort(968).array(),
                PxcFraming.readAuxiliary(media.getInputStream()).payload)
            video = Socket(loopback, v.videoPort)
            media.getOutputStream().write(PxcFraming.auxiliary(112, 2, null)); assertEquals(113, PxcFraming.readAuxiliary(media.getInputStream()).command)
            // 开流后同尺寸重新协商合法
            media.getOutputStream().write(PxcFraming.auxiliary(16, 3, mediaConfig(2048, 968, id.getString("encryptedHUID"))))
            assertEquals(17, PxcFraming.readAuxiliary(media.getInputStream()).command)
        }, onReady = { s ->
            video.getOutputStream().write(byteArrayOf(114, 0, 0, 0, 0, 0, 0, 0))
            s.sendFrame(byteArrayOf(0, 0, 1, 0x65, 7))
            assertArrayEquals(ByteArray(8), PxcFraming.exact(video.getInputStream(), 8))
            // 极核不补 4 字节起始码，原样发
            assertEquals(5, ByteBuffer.wrap(PxcFraming.exact(video.getInputStream(), 4)).order(ByteOrder.LITTLE_ENDIAN).int)
        })
        run.session.close()
    }

    @Test(timeout = 30_000)
    fun zeehoFixedRejectsOtherSizesAndBadEcho() {
        for ((index, case) in listOf("size", "echo").withIndex()) {
            val v = shifted(PxcVendorDialects.ZEEHO_FIXED, 48000 + index * 100)
            expectFailure(if (case == "size") "仪表媒体参数与配置不符" else "媒体身份回显不匹配") {
                session(v, ClusterProtocol.VideoSize(1024, 600), "ZEEHO-ABC123", null, { _ ->
                    val c2p = Peer(Socket(loopback, v.controlPort))
                    val id = identity(c2p, 1, "{\"HUName\":\"ZEEHO-ABC123\",\"HUID\":\"HU\",\"supportScreenMirroring\":true}")
                    val media = Socket(loopback, v.mediaPort)
                    val payload = if (case == "size") mediaConfig(1024, 488, id.getString("encryptedHUID"))
                    else mediaConfig(1024, 600, Base64.getEncoder().encodeToString(ByteArray(256)))
                    media.getOutputStream().write(PxcFraming.auxiliary(16, 1, payload))
                    assertEquals(-1, media.getInputStream().read())
                })
            }
        }
    }

    @Test(timeout = 30_000)
    fun zeehoSePlusAdaptsAndAcksNotices() {
        val v = shifted(PxcVendorDialects.ZEEHO_SE_PLUS, 49000)
        val run = session(v, ClusterProtocol.VideoSize(800, 480), "ZEEHO-ABC123", ClusterProtocol.VideoSize(854, 480), { _ ->
            val c2p = Peer(Socket(loopback, v.controlPort))
            val id = identity(c2p, 1, "{\"HUName\":\"ZEEHO-ABC123\",\"HUID\":\"HU-SE\",\"supportScreenMirroring\":true}")
            for ((i, cmd) in listOf(0x103b0, 0x103a0, 0x10470, 0x104a0, 0x10020).withIndex()) {
                c2p.send(cmd, 30 + i); c2p.expect(cmd + 1, 30 + i)
            }
            val p2c = Peer(Socket(loopback, v.controlPort))
            p2c.send(0x20000, 1); p2c.expect(0x20001, 1); p2c.expect(0x204c0, 1)
            val media = Socket(loopback, v.mediaPort)
            media.getOutputStream().write(PxcFraming.auxiliary(16, 1, mediaConfig(854, 480, id.getString("encryptedHUID"))))
            assertArrayEquals(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putShort(854).putShort(480).array(),
                PxcFraming.readAuxiliary(media.getInputStream()).payload)
            Socket(loopback, v.videoPort)
            media.getOutputStream().write(PxcFraming.auxiliary(112, 2, null)); PxcFraming.readAuxiliary(media.getInputStream())
        })
        run.session.close()
    }

    @Test(timeout = 30_000)
    fun zeehoAe2RoundsOddSizesDown() {
        val v = shifted(PxcVendorDialects.ZEEHO_AE2, 50000)
        val run = session(v, ClusterProtocol.VideoSize(1024, 480), "ZEEHO-ABC123", ClusterProtocol.VideoSize(1022, 600), { _ ->
            val c2p = Peer(Socket(loopback, v.controlPort))
            val id = identity(c2p, 1, "{\"HUName\":\"ZEEHO-ABC123\",\"HUID\":\"HU-AE2\",\"supportScreenMirroring\":true}")
            Peer(Socket(loopback, v.controlPort)).apply { send(0x20000, 1); expect(0x20001) }
            val media = Socket(loopback, v.mediaPort)
            media.getOutputStream().write(PxcFraming.auxiliary(16, 1, mediaConfig(1023, 601, id.getString("encryptedHUID"))))
            assertArrayEquals(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(2).putShort(1022).putShort(600).array(),
                PxcFraming.readAuxiliary(media.getInputStream()).payload)
            Socket(loopback, v.videoPort)
            media.getOutputStream().write(PxcFraming.auxiliary(112, 2, null)); PxcFraming.readAuxiliary(media.getInputStream())
        })
        run.session.close()
    }
}
