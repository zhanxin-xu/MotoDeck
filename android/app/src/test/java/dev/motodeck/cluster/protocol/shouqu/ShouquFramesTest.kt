// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分字节夹具来自 CarWithin（xmz28，AGPL-3.0）：Tools/ShouquProtocolSmoke.swift（上游 4e2ebf2）。
package dev.motodeck.cluster.protocol.shouqu

import dev.motodeck.cluster.protocol.pxc.PhoneInfo
import dev.motodeck.cluster.protocol.pxc.PxcFraming
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.security.KeyPairGenerator
import java.util.Base64
import javax.crypto.Cipher

class ShouquFramesTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /**
     * iOS 抓包是带缩进的 JSON（81 字节，报头 `10 00 00 70 51 00 00 00 41 00 00 70`）；
     * CarWithin Android 版用紧凑 JSON，70 字节。MotoDeck 跟 Android 版，报头规则相同。
     */
    @Test fun helloHeaderFollowsTheCaptureRule() {
        val hello = ShouquFrames.hello()
        assertEquals(70, hello.size)
        assertArrayEquals(bytes(0x10, 0, 0, 0x70, 0x46, 0, 0, 0, 0x56, 0, 0, 0x70, 0, 0, 0, 0), hello.copyOf(16))
        assertArrayEquals(bytes(0x10, 0, 0, 0x70, 0x51, 0, 0, 0, 0x41, 0, 0, 0x70, 0, 0, 0, 0),
            ShouquFrames.control(false, 0x70000010, 0, "x".repeat(65)).copyOf(16))
        val body = JSONObject(String(hello, 16, 54, Charsets.UTF_8))
        assertEquals("com.skymotor.wujie", body.getString("packageName"))
        assertEquals("iOS", body.getString("phoneType"))
    }

    @Test fun viewHandshakeEchoesTheFirstFourBytes() {
        val view = ShouquFrames.viewHandshake(bytes(0xe0, 1, 0xd0, 0))
        val expected = bytes(1, 0, 0, 0, 0xe0, 1, 0xd0, 0, 1, 0, 0, 0)
        assertArrayEquals(expected, view)
        assertArrayEquals(bytes(0x11, 0, 0x0c, 0, 0, 0, 0, 0) + expected, PxcFraming.auxiliary(0x11, 0, view))
        // 不是分辨率也原样回显
        assertArrayEquals(bytes(1, 0, 0, 0, 9, 8, 7, 6, 1, 0, 0, 0), ShouquFrames.viewHandshake(bytes(9, 8, 7, 6)))
        assertThrows(IOException::class.java) { ShouquFrames.viewHandshake(bytes(0xe0, 1, 0x10)) }
    }

    @Test fun imageResponseIsLengthPrefixedOrFourZeros() {
        assertArrayEquals(ByteArray(4), ShouquFrames.imageResponse(null))
        val jpeg = bytes(255, 216, 255, 217)
        assertArrayEquals(bytes(4, 0, 0, 0) + jpeg, ShouquFrames.imageResponse(jpeg))
    }

    @Test fun sqAckKeepsTheFixedTagAndIncomingSequence() {
        assertArrayEquals(
            bytes(0xe1, 0x03, 0x01, 0, 16, 0, 0, 0, 0xe0, 0x03, 0x01, 0, 77, 0, 0, 0),
            ShouquFrames.control(true, 0x103e1, 77, null),
        )
        // 本机信息：固定 tag 0x10516，id 固定 0
        val info = ShouquFrames.control(true, 0x10011, 77, "{}")
        assertArrayEquals(bytes(0x11, 0, 1, 0, 18, 0, 0, 0, 0x16, 0x05, 1, 0, 0, 0, 0, 0), info.copyOf(16))
        // 非 SQ：tag = command ^ size，id 原样
        val normal = ShouquFrames.control(false, 0x10011, 77, "{}")
        assertArrayEquals(bytes(0x11, 0, 1, 0, 18, 0, 0, 0, 0x03, 0, 1, 0, 77, 0, 0, 0), normal.copyOf(16))
        // 不在表里的命令 SQ 下也用 command ^ size
        assertArrayEquals(ShouquFrames.control(false, 0x20111, 5, null), ShouquFrames.control(true, 0x20111, 5, null))
    }

    @Test fun sqControlAcceptsAnyTagOthersDoNot() {
        val frame = ShouquFrames.control(false, 0x10000, 3, null)
        frame[8] = 0x55
        assertEquals(0x10000, ShouquFrames.readControl(ByteArrayInputStream(frame), sq = true).command)
        assertThrows(IOException::class.java) { ShouquFrames.readControl(ByteArrayInputStream(frame), sq = false) }
        val tooLong = ShouquFrames.control(false, 0x10000, 3, "x".repeat(9000))
        assertThrows(IOException::class.java) { ShouquFrames.readControl(ByteArrayInputStream(tooLong), sq = true) }
    }

    @Test fun pushMediaReplyNormalisesAndBoundsTheSize() {
        val reply = ShouquFrames.pushMediaReply(bytes(0x00, 0x04, 0x20, 0x02), 1024, 480..576)
        assertArrayEquals(bytes(2, 0, 0, 0, 0x00, 0x04, 0x20, 0x02, 0), reply)
        assertEquals(544, ShouquFrames.replyHeight(reply))
        // 高向上取偶：543 → 544
        assertEquals(544, ShouquFrames.replyHeight(ShouquFrames.pushMediaReply(bytes(0x00, 0x04, 0x1f, 0x02), 1024, 480..576)))
        // 带编码器字段和第 29 字节
        val long = ByteArray(30).also { it[1] = 4; it[3] = 2; it[8] = 7; it[29] = 9 }
        assertArrayEquals(bytes(7, 0, 0, 0, 0, 4, 0, 2, 9), ShouquFrames.pushMediaReply(long, 1024, 480..576))
        assertThrows(IOException::class.java) { ShouquFrames.pushMediaReply(bytes(0x00, 0x04, 0x58, 0x02), 1024, 480..576) }
        assertThrows(IOException::class.java) { ShouquFrames.pushMediaReply(bytes(0x20, 0x03, 0x00, 0x02), 1024, 480..576) }
        assertThrows(IOException::class.java) { ShouquFrames.pushMediaReply(bytes(0, 4), 1024, 480..576) }
    }

    @Test fun timeReplyIsChinaStandardTime() {
        val reply = JSONObject(ShouquFrames.timeReply(0))
        assertEquals("01.01.1970 08:00:00:000", reply.getString("dateTime"))
        assertEquals(28_800_000L, reply.getLong("currentTime"))
        assertEquals("Asia/Shanghai", reply.getString("currentTimeZone"))
    }

    @Test fun phoneInfoProvesTheHuidAndTheEchoVerifies() {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val phone = PhoneInfo("Brand", "Model", "16", 1080, 2400)
        val info = ShouquFrames.phoneInfo("fixture-shouqu-identity", keys, "phone-1", phone, 5)
        assertEquals("com.skymotor.wujie", info.getString("package"))
        assertEquals("phone-1", info.getString("phoneUUID"))
        assertEquals(204, info.getInt("versionCode"))
        assertEquals("Model", info.getString("bluetoothName"))
        val proof = Base64.getDecoder().decode(info.getString("encryptedHUID"))
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, keys.public) }
        assertEquals("fixture-shouqu-identity", String(rsa.doFinal(proof), Charsets.UTF_8))

        // 仪表在 10711 握手第 32~375 字节回显这段 Base64
        val payload = ByteArray(32) + info.getString("encryptedHUID").toByteArray(Charsets.US_ASCII)
        assertEquals(376, payload.size)
        assertEquals("fixture-shouqu-identity", ShouquFrames.echoedIdentity(payload, keys))
        assertThrows(IOException::class.java) { ShouquFrames.echoedIdentity(payload.copyOf(300), keys) }
    }
}
