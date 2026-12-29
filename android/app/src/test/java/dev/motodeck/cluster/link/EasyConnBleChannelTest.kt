// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.link

import dev.motodeck.cluster.link.EasyConnBleChannel.Companion.INDICATE
import dev.motodeck.cluster.link.EasyConnBleChannel.Companion.NOTIFY
import dev.motodeck.cluster.link.EasyConnBleChannel.Companion.WRITE
import dev.motodeck.cluster.link.EasyConnBleChannel.Companion.WRITE_NO_RESPONSE
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class EasyConnBleChannelTest {
    private fun own(id: String) = UUID.fromString("0000$id-d6d8-c7ec-bdf0-eab1bfc6bcbc")
    private fun short(id: String) = UUID.fromString("0000$id-0000-1000-8000-00805f9b34fb")
    private fun char(service: UUID, uuid: UUID, vararg p: Int) = EasyConnBleChannel.Characteristic(service, uuid, p.fold(0, Int::or))

    @Test fun prefersEncodedThenSplitThenSingle() {
        val b360 = own("b360")
        val v1 = char(b360, own("b362"), NOTIFY, WRITE, WRITE_NO_RESPONSE)
        val write = char(b360, own("b363"), WRITE)
        val v2 = char(b360, own("b364"), NOTIFY)
        val v3 = char(b360, own("b364"), NOTIFY, WRITE)
        val encoded = checkNotNull(EasyConnBleChannel.select(listOf(v1, write, v3)))
        assertTrue(encoded.encoded)
        assertEquals(v3 to v3, encoded.notify to encoded.write)
        val split = checkNotNull(EasyConnBleChannel.select(listOf(v1, write, v2)))
        assertFalse(split.encoded)
        assertEquals(v2 to write, split.notify to split.write)
        val single = checkNotNull(EasyConnBleChannel.select(listOf(v1)))
        assertFalse(single.encoded)
        assertEquals(v1 to v1, single.notify to single.write)
        assertTrue(single.confirmedWrite && single.canWriteWithoutResponse)
    }

    @Test fun acceptsSharedServicesAndTheLoose450rrForm() {
        val shared = char(short("6967"), short("6967"), NOTIFY, WRITE)
        assertEquals(shared, EasyConnBleChannel.select(listOf(shared))?.write)
        // 以前只要在任何服务里找到 b362 就用，放宽规则保住这种仪表
        val loose = char(short("1234"), own("b362"), INDICATE, WRITE_NO_RESPONSE)
        val chosen = checkNotNull(EasyConnBleChannel.select(listOf(loose)))
        assertFalse(chosen.confirmedWrite)
        assertNull(EasyConnBleChannel.select(listOf(char(short("180a"), short("2a29"), NOTIFY, WRITE))))
        assertNull(EasyConnBleChannel.select(emptyList()))
    }

    /** 期望值由亿连骑行 5.4.1 的编码函数在电脑上跑出来。 */
    @Test fun codecMatchesOfficialVectors() {
        val vectors = mapOf(
            "{\"phoneType\":0}" to "uKpE6Yx8mva+0YZGU6Lx", "a" to "LEWW", "ab" to "LMAW", "abc" to "LMpi", "仪表" to "R28bib=9", "" to "",
        )
        for ((clear, encoded) in vectors) {
            assertEquals(encoded, EasyConnBleCodec.encode(clear.toByteArray()).decodeToString())
            assertEquals(clear, EasyConnBleCodec.decode(encoded.toByteArray())?.decodeToString())
        }
        val all = ByteArray(256) { it.toByte() }
        val expected = "XRJVXww0QmfAjE97qR4zqamaPLgZf3QUhoBqhaEPSLTRakAiwGZYwKRclVFFKkO15iJk5lwvZ6fOUd9I/i4N/ZLLpJDJA4Xu7BnH7Z3DHJxwDvplgn5/g5oXt0Cfzv+hLY0GL/anm=P96Mc2VYv8VUL30uD4JeXeuynsuU3x=uNm+OH6O9/=OQGpIA8gsOstxc=KxXK5TpSQr+bjNcMSNqVo3HzBEsqydbYbdqkCkHNEvIHd42/M4jG+e78TMIsrcFuVcfl09ghA2T27bFezbP6aCDtZFxjU1Cyq1PdP8DrRoN7iR8UYRSiciz1FGNI1n1uknhlvBthOyr2IY1eNYwWW"
        assertEquals(expected, EasyConnBleCodec.encode(all).decodeToString())
        assertArrayEquals(all, EasyConnBleCodec.decode(expected.toByteArray()))
        assertNull(EasyConnBleCodec.decode("abc".toByteArray()))
        assertNull(EasyConnBleCodec.decode("!!!!".toByteArray()))
    }
}
