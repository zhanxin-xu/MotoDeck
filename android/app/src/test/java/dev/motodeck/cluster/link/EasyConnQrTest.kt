// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import javax.crypto.KeyGenerator

class EasyConnQrTest {
    private fun parse(query: String) = EasyConnQr.parse("https://example.invalid/d?$query")

    @Test fun joinsClusterHotspot() {
        val ap = parse("action=512&ssid=Dash%20AP&pwd=a%2Bb%261234&ip=192.168.43.1&name=ignored") as EasyConnQr.Hotspot
        assertEquals(listOf("Dash AP", "a+b&1234", "192.168.43.1"), listOf(ap.ssid, ap.password, ap.ip))
        assertFalse(ap.toString().contains("a+b"))
        assertNull((parse("action=512&ssid=Dash&pwd=12345678&ip=null") as EasyConnQr.Hotspot).ip)
        assertTrue(parse("action=512&pwd=12345678") is EasyConnQr.Rejected)
        assertTrue(parse("action=512&ssid=Dash&pwd=1234") is EasyConnQr.Rejected)
    }

    @Test fun connectsByNameOverWifiDirect() {
        val expected = EasyConnQr.P2p("CAR-01", "AA:BB:CC:DD:EE:FF", "192.168.49.1")
        for (action in listOf("8", "2", "2|8", "10", "wifi", "", "0"))
            assertEquals(action, expected, parse("action=$action&name=CAR-01&mac=aa:bb:cc:dd:ee:ff&ip=192.168.49.1"))
        assertEquals(EasyConnQr.P2p("CAR", null, null), parse("NAME=CAR&mac=00:00:00:00:00:00&ip=999.1.1.1"))
        assertEquals(EasyConnQr.P2p("CAR", null, null), EasyConnQr.parse("https://example.invalid/#/page?action=8&name=CAR"))
    }

    @Test fun explainsWhatItCannotUse() {
        assertTrue((parse("action=wifi&ssid=Dash&pwd=12345678") as EasyConnQr.Rejected).reason.contains("iPhone"))
        assertTrue(parse("action=4&name=CAR") is EasyConnQr.Rejected)
        assertTrue(parse("action=8") is EasyConnQr.Rejected)
        assertTrue(EasyConnQr.parse("hello") is EasyConnQr.Rejected)
        assertTrue(EasyConnQr.parse("https://example.invalid/?" + "a".repeat(3000)) is EasyConnQr.Rejected)
        assertEquals(EasyConnQr.Ble("AA:BB:CC:DD:EE:FF"), parse("action=128&bm=AA:BB:CC:DD:EE:FF"))
    }

    @Test fun bindingKeepsPasswordSealed() {
        val p2p = EasyConnQr.P2p("CAR-01", "AA:BB:CC:DD:EE:FF", null)
        val device = EasyConnBinding.device(p2p)
        assertEquals("p2p:CAR-01" to "CAR-01", device.address to device.name)
        assertEquals(p2p, EasyConnBinding.restore(checkNotNull(device.easyConn?.persisted))?.resolve())

        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val ap = EasyConnQr.Hotspot("Dash", "secret-pass", "10.0.0.1")
        val text = EasyConnBinding.encode(ap) { EasyConnBinding.encrypt(it, key) }
        assertFalse(text.contains("secret") || text.contains("Dash"))
        val back = EasyConnBinding.decode(text) { EasyConnBinding.decrypt(it, key) } as EasyConnQr.Hotspot
        assertEquals(listOf(ap.ssid, ap.password, ap.ip), listOf(back.ssid, back.password, back.ip))
        assertTrue(checkNotNull(EasyConnBinding.restore(text)).isHotspot)
        assertNull(EasyConnBinding.restore("{}"))
        assertNull(EasyConnBinding.restore("not json"))

        // 用户没同意记住：这次能用，但没有可写进车库的内容；同一热点的标识不变，不含热点名
        val once = EasyConnBinding.device("easyride", ap, remember = false)
        assertNull(once.easyConn?.persisted)
        assertEquals(ap, once.easyConn?.resolve())
        assertTrue(once.isHotspot && !once.address.contains("Dash"))
        assertEquals(once.address, EasyConnBinding.device("easyride", EasyConnQr.Hotspot("Dash", "other-pass", null), false).address)
        assertNotEquals(once.address, EasyConnBinding.device("easyride", EasyConnQr.Hotspot("Dash2", "other-pass", null), false).address)
    }

    @Test fun discoveryRecognisesNameAndSubnet() {
        for (name in listOf("EasyConn", "easyconn", "EasyConn (2)")) assertTrue(name, EasyConnDiscovery.matches(name))
        for (name in listOf("EasyConnect", "Printer", null)) assertFalse(EasyConnDiscovery.matches(name))
        fun ip(text: String) = InetAddress.getByName(text) as Inet4Address
        assertTrue(EasyConnDiscovery.sameSubnet(ip("192.168.49.1"), ip("192.168.49.200"), 24))
        assertFalse(EasyConnDiscovery.sameSubnet(ip("192.168.49.1"), ip("192.168.43.1"), 24))
        assertTrue(EasyConnDiscovery.sameSubnet(ip("10.1.0.1"), ip("10.1.255.1"), 16))
        assertFalse(EasyConnDiscovery.sameSubnet(ip("10.1.0.1"), ip("10.1.0.1"), 0))
    }
}
