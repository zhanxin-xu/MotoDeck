// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.garage

import dev.motodeck.cluster.vehicle.LinkSpec
import dev.motodeck.cluster.vehicle.ProtocolSpec
import dev.motodeck.cluster.vehicle.ScreenInsets
import dev.motodeck.cluster.vehicle.Vehicles
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 车辆保存格式必须向后兼容：旧版本存的车读得出来，设置不丢。 */
class SavedVehicleJsonTest {
    private fun legacy(extra: String) = JSONObject(
        """{"id":"v1","name":"我的车","modelId":"thinkerride","deviceAddress":"hotspot:thinkerride","deviceName":"仪表热点","lastConnected":5$extra}""",
    )

    @Test fun readsPreviewTwelveFormat() {
        val v = SavedVehicleJson.read(legacy(""","layoutDpi":200,"thinkerShape":8,"thinkerActivated":true,"thinkerFlags":3"""))
        assertEquals(8, v.screenShape)
        assertTrue(v.knownActivated)
        assertEquals(3, v.thinkerFlags)
        assertEquals(200, v.layoutDpi)
        assertNull(v.catalogBrand)
        val profile = checkNotNull(v.profile)
        assertEquals(800 to 480, profile.video.width to profile.video.height)
        assertTrue((profile.link as LinkSpec.ThinkerRide).wifiOnly)
        assertTrue((profile.protocol as ProtocolSpec.ThinkerRide).params.knownActivated)
    }

    @Test fun readsOldestFormatAndMigratesModels() {
        val o = JSONObject("""{"id":"v1","name":"800X","modelId":"kove-800x-thinkerride","deviceAddress":"AA:BB","deviceName":"KY"}""")
        val v = SavedVehicleJson.read(o)
        assertEquals(Vehicles.THINKER_RIDE.id, v.modelId)
        assertEquals(6, v.screenShape)
        assertFalse(v.knownActivated)
        assertNull(v.layoutDpi)
        // 没选过形状的旧思骑车：保持 null（车型默认），不写成 0
        assertNull(SavedVehicleJson.read(legacy("")).screenShape)
        assertNull(SavedVehicleJson.read(legacy(""","catalogBrand":""""")).catalogBrand)
    }

    @Test fun newKeysWinAndRoundTrip() {
        val v = SavedVehicleJson.read(legacy(""","screenShape":7,"thinkerShape":8,"catalogBrand":"凯越","knownActivated":true"""))
        assertEquals(7, v.screenShape)
        assertEquals("凯越", v.catalogBrand)
        val written = SavedVehicleJson.write(v)
        assertEquals(v, SavedVehicleJson.read(written))
        // 过渡期也写旧键，装回旧版本不丢形状和激活记录
        assertEquals(7, written.getInt("thinkerShape"))
        assertTrue(written.getBoolean("thinkerActivated"))
        val plain = SavedVehicleJson.write(SavedVehicle("v2", "车", "easyride", "AA:BB", "KY"))
        assertFalse(plain.has("screenShape") || plain.has("catalogBrand") || plain.has("knownActivated") || plain.has("thinkerShape"))
    }

    @Test fun bindingKeepsOnlySealedNetworkAndUpdatesDevice() {
        val v = SavedVehicle("v1", "车", "thinkerride", "hotspot:thinkerride", "仪表热点", screenShape = 6, catalogBrand = "凯越")
        val rebound = v.boundTo(dev.motodeck.cluster.link.ClusterDevice("AA:BB", "TR123", thinkerFlags = 2))
        assertEquals("AA:BB" to "TR123", rebound.deviceAddress to rebound.deviceName)
        assertEquals(2, rebound.thinkerFlags)
        assertNull(rebound.thinkerNetwork)
        assertEquals(6 to "凯越", rebound.screenShape to rebound.catalogBrand)
        assertFalse((checkNotNull(rebound.profile).link as LinkSpec.ThinkerRide).wifiOnly)
    }

    @Test fun easyConnBindingRoundTripsAndOldVehiclesHaveNone() {
        val old = SavedVehicle("v1", "车", "easyride", "AA:BB", "KY")
        assertFalse(SavedVehicleJson.write(old).has("easyConn"))
        assertNull(SavedVehicleJson.read(SavedVehicleJson.write(old)).easyConn)
        val stored = """{"type":"p2p","name":"CAR-01"}"""
        val v = old.boundTo(dev.motodeck.cluster.link.ClusterDevice("p2p:CAR-01", "CAR-01", easyConn = dev.motodeck.cluster.link.EasyConnBinding.restore(stored)))
        val back = SavedVehicleJson.read(SavedVehicleJson.write(v))
        assertEquals(v, back)
        assertEquals(stored, back.device.easyConn?.persisted)
        // 改绑蓝牙仪表后不留扫码信息
        assertNull(v.boundTo(dev.motodeck.cluster.link.ClusterDevice("AA:BB", "KY")).easyConn)
        // 认不出的内容当作没有，车辆照样读得出来
        assertNull(SavedVehicleJson.read(SavedVehicleJson.write(old).put("easyConn", "???")).easyConn)
    }

    /** 450RR 高性能版并入亿连骑行通用：原来绑的 Wi‑Fi 直连设备改成扫码直连，不会被当成蓝牙地址。 */
    @Test fun kove450rrHpMovesToEasyRideKeepingWifiDirect() {
        val o = JSONObject("""{"id":"v1","name":"我的车","modelId":"kove-450rr-hp","deviceAddress":"02:11:22:33:44:55","deviceName":"CAR-01","layoutDpi":120}""")
        val v = SavedVehicleJson.read(o)
        assertEquals(Vehicles.EASYRIDE.id, v.modelId)
        assertEquals("p2p:CAR-01" to 120, v.deviceAddress to v.layoutDpi)
        assertEquals(dev.motodeck.cluster.link.EasyConnQr.P2p("CAR-01", "02:11:22:33:44:55", null), v.device.easyConn?.resolve())
        assertEquals(v, SavedVehicleJson.read(SavedVehicleJson.write(v)))
    }

    @Test fun insetsDefaultToFullScreenAndFollowTheVehicle() {
        val old = SavedVehicleJson.read(legacy(""","screenShape":8"""))
        assertEquals(ScreenInsets.NONE, old.insets)
        assertFalse(SavedVehicleJson.write(old).has("insets"))
        val v = old.copy(insets = ScreenInsets(top = 15, bottom = 14))
        assertEquals(v, SavedVehicleJson.read(SavedVehicleJson.write(v)))
        assertEquals(v.insets, checkNotNull(v.profile).virtualDisplay.insets)
        // 重新绑定、换屏幕形状都保留
        assertEquals(v.insets, v.boundTo(dev.motodeck.cluster.link.ClusterDevice("AA:BB", "TR123")).copy(screenShape = 6).insets)
        // 缺的边按 0，超出范围的收回到上限
        assertEquals(ScreenInsets(top = ScreenInsets.MAX), SavedVehicleJson.read(legacy(""","insets":{"top":95,"left":-3}""")).insets)
    }
}
