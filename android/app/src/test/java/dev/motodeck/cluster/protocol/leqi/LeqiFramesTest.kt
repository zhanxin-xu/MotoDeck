// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.leqi

import dev.motodeck.cluster.link.LeqiBleLink
import dev.motodeck.cluster.protocol.kovetcp.KoveTcpFrames
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** 乐骑机车 2.0.7 的报文取值（docs/vehicles/leqi.md）。 */
class LeqiFramesTest {
    private fun hex(s: String) = s.split(" ").filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    @Test fun startDimensionsCapTheLongSideAt2560() {
        assertEquals(1080 to 2400, LeqiFrames.startDimensions(1080, 2400))
        // 竖屏高超过 2560：宽按比例缩小、取偶数
        assertEquals(1150 to 2560, LeqiFrames.startDimensions(1200, 2670))
        // 横屏宽超过 2560：高按比例缩小、取偶数
        assertEquals(1706 to 2560, LeqiFrames.startDimensions(3000, 2000))
        assertEquals(2560 to 2560, LeqiFrames.startDimensions(2560, 2560))
        // 开始投屏：AA BB CC 04、4 字节 0、长度 4（小端）、短边、长边（小端 16 位）
        assertArrayEquals(hex("AA BB CC 04 00 00 00 00 04 00 00 00 7E 04 00 0A"), LeqiFrames.start(1200, 2670))
    }

    @Test fun sizeReportIsPhoneHeightThenWidthUncapped() {
        assertArrayEquals(hex("AA BB CC 06 00 00 00 00 04 00 00 00 6E 0A B0 04"), LeqiFrames.size(1200, 2670))
    }

    @Test fun backlogLetsThroughOnlyPacketsCarryingAnIdr() {
        // 视频报文：时间戳之后第一个起始码的 NAL 类型是 5 才放行
        assertTrue(LeqiFrames.carriesIdr(LeqiFrames.video(hex("00 00 00 01 65 88 84"), 40)))
        assertFalse(LeqiFrames.carriesIdr(LeqiFrames.video(hex("00 00 00 01 41 9A 02"), 40)))
        // SPS、PPS 单独的报文、开始投屏和尺寸报文都不算
        assertFalse(LeqiFrames.carriesIdr(LeqiFrames.video(hex("00 00 00 01 67 42 C0 1E"), 0)))
        assertFalse(LeqiFrames.carriesIdr(LeqiFrames.start(1080, 2400)))
        assertFalse(LeqiFrames.carriesIdr(LeqiFrames.size(1080, 2400)))
        assertTrue(LeqiFrames.carriesIdr(LeqiFrames.video(hex("00 00 00 01 65"), 0)))
        // 起始码在报文末尾：乐骑机车在这里会出错
        assertThrows(IOException::class.java) { LeqiFrames.carriesIdr(LeqiFrames.video(hex("00 00 00 01"), 0)) }
    }

    @Test fun videoPacketCarriesMillisecondsAndAnnexB() {
        val nal = hex("00 00 00 01 65 88")
        assertArrayEquals(hex("AA BB CC 00 00 00 00 00 0A 00 00 00 28 00 00 00 00 00 00 01 65 88"), LeqiFrames.video(nal, 40))
    }

    @Test fun okReportRoundsOddSizesUp() {
        val ok = hex("4F 4B D5 01 FF 03 FF 03 D5 01 1E D0 07")
        assertTrue(LeqiFrames.isOk(ok))
        assertTrue(LeqiFrames.isOk(ok, 12))
        assertFalse(LeqiFrames.isOk(hex("AA BB CC 0F 00 00 00 00 00 00 00 00 00")))
        assertEquals(KoveTcpFrames.Capability(470, 1024, 1024, 470, 30, 2000), LeqiFrames.capability(ok))
        // 尺寸按无符号 16 位读；帧率是有符号的 1 个字节
        assertEquals(
            KoveTcpFrames.Capability(40000, 2, 2, 2, -1, 65535),
            LeqiFrames.capability(hex("4F 4B 40 9C 02 00 02 00 02 00 FF FF FF")),
        )
    }

    @Test fun transportFollowsTheClusterCharacteristics() {
        assertEquals(LeqiFrames.Transport(control = true, tcpVideo = true), LeqiFrames.Transport.of(setOf("aaa9", "aaaa")))
        assertEquals(LeqiFrames.Transport(control = false, tcpVideo = true), LeqiFrames.Transport.of(setOf("aaaa")))
        assertEquals(LeqiFrames.Transport(control = true, tcpVideo = false), LeqiFrames.Transport.of(setOf("aaa9")))
        assertEquals(LeqiFrames.Transport(control = false, tcpVideo = false), LeqiFrames.Transport.of(emptySet()))
    }

    @Test fun bluetoothNamesAndGroupMatchTheLeqiApp() {
        for (name in listOf("QJMT_1234", "itey88", "EY123", "KTEY-1", "DTY01", "EYB2", "BXEY_A", "ITE_ABCDEF")) {
            assertTrue(name, LeqiBleLink.matchesName(name))
        }
        for (name in listOf("KY055D46", "CARBIT", "Mi Band")) assertFalse(name, LeqiBleLink.matchesName(name))
        // 组名：厂商名原样，后缀是当前毫秒数除以 10000 的余数
        assertEquals("DIRECT-Xiaomi-0042", LeqiBleLink.groupName("Xiaomi", 1_765_000_000_042))
        assertEquals("DIRECT-Xiaomi-9999", LeqiBleLink.groupName("Xiaomi", 19_999))
        // aaa1：0.0.0.0、1、2、没有点的不算；算数的取开头的数字和点
        assertEquals(null, LeqiBleLink.ipText("0.0.0.0"))
        assertEquals(null, LeqiBleLink.ipText("1"))
        assertEquals(null, LeqiBleLink.ipText("2"))
        assertEquals(null, LeqiBleLink.ipText("-4"))
        assertEquals("10.0.0.20", LeqiBleLink.ipText("10.0.0.20"))
        assertEquals("10.0.0.7", LeqiBleLink.ipText("10.0.0.7\r\n"))
    }
}
