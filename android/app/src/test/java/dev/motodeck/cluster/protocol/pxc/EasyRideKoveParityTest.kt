// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.pxc

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import dev.motodeck.cluster.vehicle.ProtocolSpec
import dev.motodeck.cluster.vehicle.Vehicles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 「亿连骑行通用」切到 450RR 做法（[EasyRideOptions.KOVE]）时，发给仪表的每一条报文都要与
 * 450RR 曼岛一代车型配置的 [PxcSession]（实车验证过）逐字节相同。实车上默认做法不出画面时，
 * 才能确定切回 450RR 做法就是已验证的那套。
 */
class EasyRideKoveParityTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
    private val phone = PhoneInfo("Xiaomi", "25098PN5AC", "17", 1220, 2656, sdkInt = 37)

    private fun hex(b: ByteArray) = b.joinToString("") { String.format("%02x", it.toInt() and 0xff) }
    private fun line(channel: String, m: PxcFraming.Message) = "$channel 0x${Integer.toHexString(m.command)} #${m.id} ${String(m.payload, Charsets.UTF_8)}"

    private fun mediaConfig(width: Int, height: Int, encoder: Int): ByteArray =
        ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).putShort(width.toShort()).putShort(height.toShort())
            .putInt(30).putInt(encoder).array()

    /** 假仪表脚本：返回手机发来的全部报文（P2C 的定时心跳除外）。 */
    private fun script(base: Int, make: (PxcSessionBase.Ports) -> ClusterProtocol): List<String> {
        val ports = PxcSessionBase.Ports(base + 930, base + 922, base + 921, base + 920)
        val seen = ArrayList<String>()
        val session = make(ports)
        val pool = Executors.newSingleThreadExecutor()
        val wake = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(loopback, ports.wake)) }
        val fake = pool.submit<Unit> {
            wake.accept().use { s ->
                seen += line("wake", PxcFraming.read(s.getInputStream(), true))
                s.getOutputStream().write(PxcFraming.message(0x70000011, 0, "{\"status\":true}"))
            }
            val c2p = Socket(loopback, ports.control)
            fun c2pSend(command: Int, id: Int, json: String?) = c2p.getOutputStream().write(PxcFraming.message(command, id, json))
            /** 发一个会被回的心跳当分隔，收到它之前的回包都记下。 */
            fun c2pDrain(marker: Int) {
                c2pSend(0x70000000, marker, null)
                while (true) {
                    val m = PxcFraming.read(c2p.getInputStream(), true)
                    seen += line("c2p", m)
                    if (m.command == 0x70000001 && m.id == marker) return
                }
            }
            c2pSend(0x10000, 1, null)
            c2pSend(0x10010, 2, "{\"HUID\":\"KY-PARITY\",\"supportFunction\":77,\"supportFunctionEx\":9,\"flavor\":3}")
            c2pSend(0x103e0, 3, "{\"sn\":\"SN-1\",\"client_set\":\"x\"}")
            listOf(0x10040, 0x10430, 0x103b0, 0x104a0, 0x10630, 0x10600, 0x10200, 0x102b0, 0x10690, 0x10610, 0x10500,
                0x40010, 0x30020, 0x30030, 0x30040, 0x12340, 0x60000010, 0x10011, 0x80000010.toInt(),
            ).forEachIndexed { i, cmd -> c2pSend(cmd, 10 + i, if (cmd == 0x10600) "\u0001\u0002" else null) }
            c2pDrain(99)

            val p2c = Socket(loopback, ports.control)
            p2c.getOutputStream().write(PxcFraming.message(0x20000, 1, null))
            fun p2cNext(): PxcFraming.Message {
                while (true) {
                    val m = PxcFraming.read(p2c.getInputStream(), true)
                    if (m.command != 0x70000000) return m.also { seen += line("p2c", it) }
                }
            }
            repeat(3) { p2cNext() }   // 0x20001、0x20020、补发的 0x201c0

            val media = Socket(loopback, ports.media)
            fun mediaSend(command: Int, token: Int, payload: ByteArray?) = media.getOutputStream().write(PxcFraming.auxiliary(command, token, payload))
            fun mediaRead() = PxcFraming.readAuxiliary(media.getInputStream()).also { seen += "media ${it.command} ${it.token} ${hex(it.payload)}" }
            mediaSend(48, 1, null); mediaRead()
            mediaSend(16, 2, mediaConfig(640, 351, 2)); mediaRead()
            p2cNext()   // 媒体协商后的 0x201d0
            mediaSend(96, 3, "{\"supportFunction\":1,\"viewAreaConfig\":{}}".toByteArray()); mediaRead()
            mediaSend(80, 4, null)      // 媒体通道不认识的命令
            mediaSend(64, 5, null); mediaRead()
            val video = Socket(loopback, ports.video)
            mediaSend(112, 6, null); mediaRead()
            video.getOutputStream().write(PxcFraming.auxiliary(114, 0, null))
            val length = ByteBuffer.wrap(PxcFraming.exact(video.getInputStream(), 4)).order(ByteOrder.LITTLE_ENDIAN).int
            seen += "video $length ${hex(PxcFraming.exact(video.getInputStream(), length))}"
            p2cNext()   // 首帧后的 0x201d0
            listOf(c2p, p2c, media, video).forEach { it.close() }
        }
        try {
            session.start()
            session.sendFrame(byteArrayOf(0, 0, 0, 1, 0x65, 0x11))
            fake.get(25, TimeUnit.SECONDS)
        } finally {
            session.close(); wake.close(); pool.shutdownNow()
        }
        return seen
    }

    @Test(timeout = 60_000)
    fun koveOptionsSendTheSameBytesAsThe450rrProfile() {
        val variant = (Vehicles.KOVE_450RR_MAN_ISLAND_1.protocol as ProtocolSpec.Pxc).variant
        val route = ClusterRoute("lo", loopback, loopback, "test")
        val verified = script(44000) { p ->
            PxcSession(route, variant.copy(wakePort = p.wake, controlPort = p.control, mediaPort = p.media, videoPort = p.video),
                { PxcIdentity(keys, "phone-1") }, phone, {})
        }
        val kove = script(45000) { p -> EasyRideSession(route, EasyRideOptions.KOVE, { PxcIdentity(keys, "phone-1") }, phone, {}, p) }
        assertTrue(verified.size > 20)
        assertEquals(verified.joinToString("\n"), kove.joinToString("\n"))
    }
}
