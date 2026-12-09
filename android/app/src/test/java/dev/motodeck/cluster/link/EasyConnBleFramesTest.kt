// SPDX-License-Identifier: AGPL-3.0-only
// 抓包数据来自 CarWithin（xmz28，AGPL-3.0）EasyConnBleProtocolTest.kt 的实车记录。
package dev.motodeck.cluster.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class EasyConnBleFramesTest {
    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "")
        return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    @Test
    fun encodesExactCapturedHandshakeAndBuildNetAndApFrames() {
        assertArrayEquals(hex("245004700A"), EasyConnBleFrames.buildNetRequestFrame())
        assertArrayEquals(
            hex("2430447B2270686F6E6554797065223A302C2270686F6E654944223A2236323237653236382D353031372D343230622D613966612D363164613035626666356163227D7D0A"),
            EasyConnBleFrames.handshakeFrame("6227e268-5017-420b-a9fa-61da05bff5ac"),
        )
        assertArrayEquals(
            hex("24524B7B2261757468223A2257504132222C226D6163223A22222C22707764223A226D31656F786C693435367071222C2273736964223A2245617379636F6E6E5F41502D39343434227D3B0A"),
            EasyConnBleFrames.apInfoFrame("Easyconn_AP-9444", "m1eoxli456pq"),
        )
    }

    @Test
    fun reassemblesChunksAndParsesCapturedResponses() {
        val assembler = EasyConnBleFrames.FrameAssembler()
        val statusMinus1 = hex("2450157B0A0922737461747573223A092D310A7D550A")
        val status2 = hex("2450147B0A0922737461747573223A09320A7D7A0A")
        val carNet = hex("24536C7B0A0922636E74223A09312C0A092264617461223A095B7B0A090909226E616D65223A0922776C616E30222C0A090909226970223A09223139322E3136382E34392E3635222C0A090909226D61736B223A09223235352E3235352E3235352E30220A09097D5D0A7D7E0A")
        val stream = byteArrayOf(0x00, 0xFF.toByte()) + statusMinus1 + status2 + carNet
        val decoded = mutableListOf<EasyConnBleFrames.Frame>()
        for (chunk in EasyConnBleFrames.chunks(stream, 10)) decoded.addAll(assembler.append(chunk))
        assertEquals(3, decoded.size)
        assertEquals(-1, EasyConnBleFrames.parseBuildNetStatus(decoded[0].payload))
        assertEquals(2, EasyConnBleFrames.parseBuildNetStatus(decoded[1].payload))
        assertEquals(EasyConnBleFrames.CMD_CAR_NET_INFO, decoded[2].cmd)
        assertEquals("192.168.49.65", EasyConnBleFrames.parseCarIpv4(decoded[2].payload))
    }
}
