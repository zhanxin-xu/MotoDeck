// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ProfileTest.java 的 `koveFramesCarryEachNalInItsOwnEnvelope`、
// `koveRejectsAnEmptyNal`，BmsMeterProtocolTest.kt 的 `hardVideoPacket` 用例（上游 4e2ebf2），
// 以及 iOS 的 Tools/Kove450RRSmoke.swift（`fixtures()`、`lengthBoundaries()` 中 Android 版同样适用的用例）
// 和 docs/凯越450RR曼岛II-协议分析与实现.md 里的 OK 字节。字节夹具逐项保留。
package dev.motodeck.cluster.protocol.kovetcp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class KoveTcpFramesTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun hex(s: String) = s.split(" ").filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    private fun le32(b: ByteArray, at: Int) = ByteBuffer.wrap(b, at, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    /** iOS 夹具的 `nal(size, start)`：起始码 + 0x65 + (size-1) 个 0x55。 */
    private fun nal(size: Int, start: ByteArray) = start + bytes(0x65) + ByteArray(size - 1) { 0x55 }
    private val three = bytes(0, 0, 1)
    private val four = bytes(0, 0, 0, 1)

    @Test fun eachNalGetsItsOwnEnvelope() {
        // CarWithin ProfileTest.koveFramesCarryEachNalInItsOwnEnvelope
        val encoded = KoveTcpFrames.perNal(bytes(0, 0, 0, 1, 0x67, 17, 0, 0, 1, 0x65, 34), 0x01020304)
        val expected = bytes(
            0xaa, 0xbb, 0xcc, 0, 0, 0, 0, 0, 10, 0, 0, 0, 4, 3, 2, 1, 0, 0, 0, 1, 0x67, 17,
            0xaa, 0xbb, 0xcc, 0, 0, 0, 0, 0, 10, 0, 0, 0, 4, 3, 2, 1, 0, 0, 0, 1, 0x65, 34,
        )
        assertArrayEquals(expected, encoded)
    }

    @Test fun emptyNalRejected() {
        // CarWithin ProfileTest.koveRejectsAnEmptyNal
        assertThrows(IOException::class.java) { KoveTcpFrames.perNal(bytes(0, 0, 0, 1, 0, 0, 1, 0x65, 1), 0) }
    }

    @Test fun capturedPerNalFixture() {
        // iOS Kove450RRSmoke.fixtures()：SPS / PPS / IDR 共用时间戳，报头保留字段为 0
        val sample = hex("00 00 00 01 27 4D 00 1E AB 40 50 16 C8 00 00 01 28 EE 3C 80 00 00 00 01 65 88")
        val expected = hex(
            "AA BB CC 00 00 00 00 00 11 00 00 00 78 56 34 12 00 00 00 01 27 4D 00 1E AB 40 50 16 C8 " +
                "AA BB CC 00 00 00 00 00 0C 00 00 00 78 56 34 12 00 00 00 01 28 EE 3C 80 " +
                "AA BB CC 00 00 00 00 00 0A 00 00 00 78 56 34 12 00 00 00 01 65 88",
        )
        assertArrayEquals(expected, KoveTcpFrames.perNal(sample, 0x12345678))
        for ((stamp, fill) in listOf(0L to 0, 0xFFFFFFFFL to 0xFF)) {
            val wire = KoveTcpFrames.perNal(sample, stamp)
            assertArrayEquals(ByteArray(4) { fill.toByte() }, wire.copyOfRange(12, 16))
        }
    }

    @Test fun mixedStartCodesAreNormalized() {
        val wire = KoveTcpFrames.perNal(nal(2, three) + nal(3, four), 42)
        assertEquals(45, wire.size)
        assertEquals(42L, le32(wire, 12))
        assertEquals(42L, le32(wire, 34))
        assertArrayEquals(four, wire.copyOfRange(16, 20))
    }

    @Test fun payloadLimits() {
        val limit = KoveTcpFrames.MAX_PAYLOAD
        for (start in listOf(three, four)) {
            val wire = KoveTcpFrames.perNal(nal(limit - 8, start), 0xFFFFFFFFL)
            assertEquals(limit + 12, wire.size)
            assertEquals(limit.toLong(), le32(wire, 8))
            assertArrayEquals(four, wire.copyOfRange(16, 20))
            assertThrows(IOException::class.java) { KoveTcpFrames.perNal(nal(limit - 7, start), 0) }
        }
        val small = nal(2, three)
        var max = ByteArray(0)
        repeat(KoveTcpFrames.MAX_NALS) { max += small }
        KoveTcpFrames.perNal(max, 0)
        assertThrows(IOException::class.java) { KoveTcpFrames.perNal(max + small, 0) }
    }

    @Test fun malformedAnnexBRejected() {
        for (bad in listOf(
            ByteArray(0), hex("00 00"), hex("00 00 01"), hex("00 00 00 01"),
            hex("00 00 01 65"), hex("00 00 01 77 88"), hex("00 00 01 00"), hex("00 00 01 98"), hex("00 00 01 18"),
            hex("00 00 01 00 00 00 01 65 88"), hex("12 00 00 01 65 88"), hex("00 00 01 65 88 00 00 01"),
            hex("00 00 00 02 65 88"), hex("00 00 01 FF"), ByteArray(2 * 1024 * 1024),
        )) {
            assertThrows(KoveTcpFrames.hex(bad, 12), IOException::class.java) { KoveTcpFrames.perNal(bad, 0) }
        }
    }

    @Test fun wholeAccessUnitFixtureAndLimits() {
        // CarWithin BmsMeterProtocolTest：整帧封装，长度含 4 字节时间戳
        val annexB = hex("00 00 00 01 67 01 00 00 00 01 65 02")
        assertArrayEquals(hex("AA BB CC 00 00 00 00 00 10 00 00 00 01 00 00 00") + annexB, KoveTcpFrames.wholeAccessUnit(annexB, 1))
        assertThrows(IOException::class.java) { KoveTcpFrames.wholeAccessUnit(hex("12 00 00 01 65"), 0) }
        assertThrows(IOException::class.java) { KoveTcpFrames.wholeAccessUnit(ByteArray(0), 0) }
        val max = four + ByteArray(KoveTcpFrames.MAX_ACCESS_UNIT - 4) { 0x55 }
        assertEquals(KoveTcpFrames.MAX_ACCESS_UNIT + 16, KoveTcpFrames.wholeAccessUnit(max, 0).size)
        assertThrows(IOException::class.java) { KoveTcpFrames.wholeAccessUnit(max + bytes(0x55), 0) }
    }

    @Test fun startAndPeriodicDimensions() {
        // iOS Kove450RRSmoke：启动报（短边, 长边），周期报（长边, 短边）
        assertArrayEquals(hex("AA BB CC 04 00 00 00 00 04 00 00 00 60 01 80 02"), KoveTcpFrames.dimensions(KoveTcpFrames.CMD_START, 352, 640))
        assertArrayEquals(hex("AA BB CC 06 00 00 00 00 04 00 00 00 80 02 60 01"), KoveTcpFrames.dimensions(KoveTcpFrames.CMD_SIZE, 640, 352))
    }

    @Test fun capturedOkReport() {
        // 曼岛二代原厂仪表的完整 OK：4F 4B 80 02 60 01 80 02 60 01 1E D0 07
        val ok = hex("4F 4B 80 02 60 01 80 02 60 01 1E D0 07")
        assertEquals(KoveTcpFrames.Capability(640, 352, 640, 352, 30, 2000), KoveTcpFrames.Capability.parse(ok.copyOfRange(2, 13)))
    }

    @Test fun eyActivateFrame() {
        val frame = KoveTcpFrames.ey(KoveTcpFrames.ACTIVATE)
        val json = "{\"fun\":\"activate\",\"type\":\"1\"}".toByteArray()
        assertArrayEquals(bytes(0x45, 0x59, 0, 0, 0, json.size, 0, 0, 0, 0) + json, frame)
        assertEquals(29, json.size)
    }
}
