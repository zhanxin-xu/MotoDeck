// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分用例来自 CarWithin（xmz28，AGPL-3.0）：BmsMeterProtocolTest.cfmoto800MtxProfileCaptureAndTimeSync、
// shouquPushAndKoveUseDistinctMediaFraming 的亿连部分、PortedInstrumentProfilesTest 的升仕 150D 部分（上游 4e2ebf2）。
// 期望字节原样保留。
package dev.motodeck.cluster.protocol.pxc

import dev.motodeck.cluster.protocol.pxc.PxcVariant.MediaGeometry
import dev.motodeck.cluster.protocol.pxc.PxcVariant.MediaReplyLength
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.TimeZone

class PxcRepliesTest {
    private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun generic(payload: ByteArray) = PxcReplies.mediaConfig(payload, null, MediaReplyLength.NINE, MediaGeometry.EVEN_UP_TO_1080)
    private fun mtx(payload: ByteArray) = PxcReplies.mediaConfig(payload, null, MediaReplyLength.NINE, MediaGeometry.ALIGN16_PIXEL_LIMIT)

    @Test
    fun genericReplyAlignsToEvenAndKeepsRequestedEncoder() {
        val pxc = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
        pxc.putShort(1025).putShort(515).putInt(24).putInt(0).put(29, 1)
        assertArrayEquals(hex("020000000004040201"), generic(pxc.array()))
    }

    @Test
    fun mtxGeometryAlignsTo16AndAllowsPortraitHd() {
        val pxc800 = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
        pxc800.putShort(800).putShort(951).putInt(8, 2).put(29, 1.toByte())
        assertArrayEquals(hex("020000002003B00301"), mtx(pxc800.array()))

        val hdPortrait = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putShort(720).putShort(1280).putInt(30).putInt(2).array()
        val parsed = ByteBuffer.wrap(mtx(hdPortrait)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(720, parsed.getShort(4).toInt() and 0xFFFF)
        assertEquals(1280, parsed.getShort(6).toInt() and 0xFFFF)
        // 通用规则下高度超过 1080 不接受
        assertThrows { generic(hdPortrait) }
        // 800MT-X 规则下总像素也不能超过 1920×1080
        assertThrows { mtx(ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putShort(1200).putShort(1920).putInt(30).putInt(2).array()) }
    }

    @Test
    fun replyLengthModes() {
        val payload = ByteArray(32).also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putShort(800).putShort(480); it[29] = 0 }
        assertEquals(9, PxcReplies.mediaConfig(payload, 3, MediaReplyLength.NINE, MediaGeometry.EVEN_UP_TO_1080).size)
        assertEquals(8, PxcReplies.mediaConfig(payload, 3, MediaReplyLength.NINE_IF_SET, MediaGeometry.EVEN_UP_TO_1080).size)
        assertEquals(8, PxcReplies.mediaConfig(payload, 3, MediaReplyLength.EIGHT, MediaGeometry.EVEN_UP_TO_1080).size)
    }

    @Test
    fun identityEchoMustMatchThisSessionsSignature() {
        val signed = byteArrayOf(1, 2, 3)
        val body = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).putShort(800).putShort(384).putInt(30).putInt(5).array() +
            Base64.getEncoder().encode(signed) + byteArrayOf(0)
        PxcReplies.checkIdentityEcho(body, signed)
        // 升仕 150D 的媒体回包：8 字节、encoder 2
        val reply = ByteBuffer.wrap(PxcReplies.mediaConfig(body, 2, MediaReplyLength.EIGHT, MediaGeometry.EVEN_UP_TO_1080)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(8, reply.capacity()); assertEquals(2, reply.int); assertEquals(800, reply.short.toInt()); assertEquals(384, reply.short.toInt())
        assertThrows { PxcReplies.checkIdentityEcho(ByteArray(32) + Base64.getEncoder().encode(signed), byteArrayOf(1, 2, 4)) }
        assertThrows { PxcReplies.checkIdentityEcho(body, null) }
    }

    @Test
    fun binaryTimeSyncEchoesValidClockAndFillsUnsetOnes() {
        val valid = ByteArray(45)
        valid[0] = -2; valid[8] = 1
        "2026-12-06 11:30:00.123000000".toByteArray().copyInto(valid, 16)
        assertArrayEquals(valid, PxcReplies.binaryTimeSync(valid))

        val epoch = ByteArray(45)
        "1970-01-01 00:00:05.000000000".toByteArray().copyInto(epoch, 16)
        val utc = TimeZone.getTimeZone("UTC")
        val reply = PxcReplies.binaryTimeSync(epoch, nowMs = 1_765_000_000_000L, zone = utc)
        assertEquals(45, reply.size)
        val stamp = String(reply, 16, 29, Charsets.UTF_8)
        assertFalse(stamp.startsWith("1970"))
        assertEquals("2025-12-06 05:46:40.000000000", stamp)

        val empty = PxcReplies.binaryTimeSync(ByteArray(0))
        assertEquals(45, empty.size)
        assertEquals(-2, ByteBuffer.wrap(empty).order(ByteOrder.LITTLE_ENDIAN).getInt(0))
        assertTrue(String(empty, 16, 29, Charsets.UTF_8).contains(":"))
    }

    private fun assertThrows(block: () -> Unit) {
        try { block() } catch (_: IOException) { return }
        throw AssertionError("应抛出 IOException")
    }
}
