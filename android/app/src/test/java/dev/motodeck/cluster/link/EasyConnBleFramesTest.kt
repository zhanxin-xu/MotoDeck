// SPDX-License-Identifier: AGPL-3.0-only
// 抓包数据来自 CarWithin（xmz28，AGPL-3.0）EasyConnBleProtocolTest.kt 的实车记录。
package dev.motodeck.cluster.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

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
        assertEquals(-1, EasyConnBleFrames.parseBuildNet(decoded[0].payload)?.status)
        assertEquals(EasyConnBleFrames.BuildNet(2), EasyConnBleFrames.parseBuildNet(decoded[1].payload))
        assertEquals(EasyConnBleFrames.CMD_CAR_NET_INFO, decoded[2].cmd)
        assertEquals("192.168.49.65", EasyConnBleFrames.parseCarIpv4(decoded[2].payload))
    }

    private fun hello(cmd: Int, payload: ByteArray) = EasyConnBleFrames.parseHello(EasyConnBleFrames.Frame(cmd, payload))

    /** 以下帧是按亿连骑行 5.4.1 的字段布局构造的，不是实车抓包。 */
    @Test
    fun readsHandshakeResponses() {
        val body = ByteBuffer.allocate(74).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 21318).putInt(68, 2 or 8).put(72, 1).array()
        val modern = checkNotNull(hello(0x59, body))
        assertEquals(21318, modern.channel)
        assertTrue(modern.canBuildNet && modern.wantsPhoneIp && modern.needsVerify)
        assertNull(hello(0x59, ByteArray(20)))
        val old = checkNotNull(hello(0x30, """{"supportFunction":2,"blesdk":0}""".toByteArray()))
        assertTrue(old.canBuildNet)
        assertFalse(old.wantsPhoneIp || old.needsVerify)
        // 手机自己的握手被原样弹回来，不能当成仪表的回应
        assertNull(hello(0x30, """{"phoneType":0,"phoneID":"x"}""".toByteArray()))
        // 老仪表的 0x30 回应：字段不全或读不懂也算回应，否则会一直等到超时
        assertEquals(EasyConnBleFrames.Hello(null), hello(0x30, """{"uuid":"u","pwd":"p"}""".toByteArray()))
        assertEquals(EasyConnBleFrames.Hello(null), hello(0x30, ByteArray(118) { 1 }))
        val fields = EasyConnBleFrames.helloFields(EasyConnBleFrames.Frame(0x30, """{"uuid":"id-1","pwd":"secret","supportFunction":2}""".toByteArray()))
        assertEquals("pwd/supportFunction/uuid", fields)
        assertFalse(checkNotNull(hello(0x58, ByteArray(100))).canBuildNet)
    }

    @Test
    fun readsNetworkInstructions() {
        fun net(text: String) = EasyConnBleFrames.parseBuildNet(text.toByteArray())
        assertEquals(2437, net("""{"status":2,"phoneApFrequency":2437}""")?.phoneApFrequency)
        val join = checkNotNull(net("""{"status":1,"carNetDeviceInfo":{"mode":8,"name":"CAR","mac":"AA:BB:CC:DD:EE:FF"}}""")?.cluster)
        assertTrue(join.isP2p)
        assertEquals("CAR", join.name)
        assertNull(net("{}")); assertNull(net("oops"))
        fun ip(text: String) = EasyConnBleFrames.parseCarIpv4(text.toByteArray())
        assertEquals("10.0.0.2", ip("""{"cnt":2,"data":[{"name":"p2p0","ip":"10.0.0.2"},{"name":"wlan0","ip":"10.0.0.3"}]}"""))
        assertEquals("10.0.0.3", ip("""{"data":[{"name":"p2p0","ip":""},{"name":"eth0","ip":"10.0.0.4"},{"name":"wlan0","ip":"10.0.0.3"}]}"""))
        assertNull(ip("""{"cnt":2,"data":[{"name":"wlan0","ip":"10.0.0.3"}]}"""))
        assertNull(ip("""{"data":[{"name":"wlan0","ip":"0.0.0.0"}]}"""))
    }

    @Test
    fun buildsTimeLicenceAndEncodedFrames() {
        assertArrayEquals(hex("24010C 0807060504030201 21 0A"), EasyConnBleFrames.syncTimeFrame(0x0102030405060000L, 0x0708))
        assertArrayEquals(hex("24600500410A"), EasyConnBleFrames.verifyResultFrame())
        val ap = EasyConnBleFrames.apInfoFrame("S", "12345678", ip = "192.168.49.1")
        val sent = EasyConnBleFrames.mapPayload(ap, EasyConnBleCodec::encode)
        val back = EasyConnBleFrames.FrameAssembler().append(sent).single()
        assertEquals(EasyConnBleFrames.CMD_SEND_AP_INFO, back.cmd)
        assertEquals(
            """{"auth":"WPA2","ip":"192.168.49.1","mac":"","pwd":"12345678","ssid":"S"}""",
            EasyConnBleCodec.decode(back.payload)?.decodeToString(),
        )
        // 没有内容的帧编码前后一样
        assertArrayEquals(EasyConnBleFrames.buildNetRequestFrame(), EasyConnBleFrames.mapPayload(EasyConnBleFrames.buildNetRequestFrame(), EasyConnBleCodec::encode))
    }
}
