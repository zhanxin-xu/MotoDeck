// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：Tools/MotorcycleProtocolSmoke.swift 的 Yunmo 用例（上游 4e2ebf2，
// CarWithin Android 版没有 Yunmo 测试）。CarWithin 的 Yunmo 实现移植自 MOTO-HUB（16b14b8，
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors，AGPL-3.0）。
// 字节夹具逐项保留；0x41 例外按 Android 版（不分车型）断言。
package dev.motodeck.cluster.protocol.yunmo

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException

class YunmoFramesTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun stream(b: ByteArray) = DataInputStream(ByteArrayInputStream(b))

    @Test fun queryFixtureAndDecode() {
        val query = YunmoFrames.simple(0xb0, 1, 0, 1)
        assertArrayEquals(bytes(254, 254, 254, 254, 176, 0, 3, 3, 1, 0, 1, 184), query)
        val frame = YunmoFrames.read(stream(query))
        assertEquals(0xb0, frame.command)
        assertArrayEquals(bytes(1, 0, 1), frame.payload)
    }

    @Test fun noiseAndExtraMagicBytesAreSkipped() {
        val query = YunmoFrames.simple(0xb0, 1, 0, 1)
        val frame = YunmoFrames.read(stream(bytes(0x12, 0x34, 0xfe, 0xfe) + query))
        assertEquals(0xb0, frame.command)
        assertArrayEquals(bytes(1, 0, 1), frame.payload)
    }

    @Test fun corruptChecksumRejected() {
        val corrupt = YunmoFrames.simple(0xb0, 1, 0, 1)
        corrupt[corrupt.size - 1] = (corrupt[corrupt.size - 1].toInt() xor 1).toByte()
        assertThrows(IOException::class.java) { YunmoFrames.read(stream(corrupt)) }
    }

    @Test fun looseChecksumOnlyForTheObservedFrame() {
        fun frame(command: Int, length: Int, trailer: Int) = YunmoFrames.simple(command, *IntArray(length)).also { it[it.size - 1] = trailer.toByte() }
        // 625X 实车的 0x41 / 513 字节 / 尾 0 放过（CarWithin Android 版不分车型）
        assertEquals(0x41, YunmoFrames.read(stream(frame(0x41, 513, 0))).command)
        // 其余组合照样校验
        for ((command, length, trailer) in listOf(Triple(0xa0, 513, 0), Triple(0x41, 512, 0), Triple(0x41, 513, 1))) {
            assertThrows(IOException::class.java) { YunmoFrames.read(stream(frame(command, length, trailer))) }
        }
    }

    @Test fun badLengthRejected() {
        val big = YunmoFrames.header(0x41, YunmoFrames.MAX_PAYLOAD + 1, 8)
        assertThrows(IOException::class.java) { YunmoFrames.read(stream(big + ByteArray(YunmoFrames.MAX_PAYLOAD + 2))) }
        val q = YunmoFrames.simple(0xb0, 1, 0, 1)
        q[7] = (q[7] + 1).toByte()
        assertThrows(IOException::class.java) { YunmoFrames.read(stream(q)) }
    }

    @Test fun jpegEnvelope() {
        val wire = YunmoFrames.jpeg(bytes(255, 216, 255, 217), 0x12345678)
        assertEquals(72, wire.size)
        assertEquals(0x1d, wire[4].toInt())
        assertEquals(0, wire[15].toInt())
        assertEquals(0, wire[5].toInt())
        assertEquals(2, wire[6].toInt())
        assertEquals(4, wire[8].toInt())
        assertArrayEquals(bytes(0x78, 0x56, 0x34, 0x12), wire.copyOfRange(16, 20))
        assertEquals(175, wire[12].toInt() and 255)
        assertEquals(3, wire[13].toInt())
        // JPEG 紧跟 40 字节头，后补 0 到 32 字节
        assertArrayEquals(bytes(255, 216, 255, 217), wire.copyOfRange(40, 44))
        assertArrayEquals(ByteArray(28), wire.copyOfRange(44, 72))
    }

    @Test fun jpegLengthBounds() {
        assertThrows(IOException::class.java) { YunmoFrames.jpeg(ByteArray(0), 0) }
        assertThrows(IOException::class.java) { YunmoFrames.jpeg(ByteArray((65535 - 1) * 32 + 1), 0) }
        assertEquals(65535, YunmoFrames.jpeg(ByteArray((65535 - 1) * 32), 0).let { ((it[5].toInt() and 255) shl 8) or (it[6].toInt() and 255) })
    }

    @Test fun dimensionsAndAck() {
        assertEquals(640 to 480, YunmoFrames.dimensions(bytes(0, 0, 0, 0, 2, 128, 1, 224)))
        // 最低位去掉
        assertEquals(1024 to 464, YunmoFrames.dimensions(bytes(0, 0, 0, 0, 4, 1, 1, 209)))
        assertNull(YunmoFrames.dimensions(bytes(0, 0, 0, 0, 255, 255, 255, 255)))
        assertNull(YunmoFrames.dimensions(bytes(0, 0, 0, 0, 2, 128, 1)))
        assertEquals(0x12345678L, YunmoFrames.ack(bytes(0, 0x78, 0x56, 0x34, 0x12)))
        assertNull(YunmoFrames.ack(bytes(6)))
        assertNull(YunmoFrames.ack(bytes(0, 1, 2, 3)))
    }
}
