// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import dev.motodeck.cluster.vehicle.LinkSpec
import dev.motodeck.cluster.vehicle.ScreenInsets
import dev.motodeck.cluster.vehicle.Vehicles
import dev.motodeck.garage.SavedVehicle
import org.junit.Assert.assertEquals
import org.junit.Test

class ThinkerConnectProfileTest {
    private val model = checkNotNull(Vehicles.byId("thinkerride"))
    private val link = (model.link as LinkSpec.ThinkerRide).copy(wifiOnly = true)

    /** 从连接页重新连接或重新绑定时，这次投屏也要带上这台车的显示区域和显示大小。 */
    @Test
    fun reconnectingKeepsDisplaySettings() {
        val insets = ScreenInsets(top = 15, bottom = 14)
        val saved = SavedVehicle(
            id = "1", name = "测试", modelId = model.id, deviceAddress = "00:11:22:33:44:55", deviceName = "仪表",
            layoutDpi = 150, screenShape = 8, insets = insets,
        )
        val p = thinkerConnectProfile(model.id, saved, shape = 8, link = link)
        assertEquals(insets, p.insets)
        assertEquals(insets, p.virtualDisplay.insets)
        assertEquals(150, p.layoutDpi)
        assertEquals("连接页选的连接方式要保留", link, p.link)
        // 和不经过连接页、直接连当前车辆时的虚拟屏一样
        assertEquals(saved.profile?.virtualDisplay, p.virtualDisplay)
        // 在连接页换了形状：区域照样保留，尺寸按新形状算
        val other = thinkerConnectProfile(model.id, saved, shape = 6, link = link)
        assertEquals(insets, other.insets)
        assertEquals(600 to 1024, other.virtualDisplay.outWidth to other.virtualDisplay.outHeight)
    }

    /** 添加新车没有保存过设置，用车型默认值。 */
    @Test
    fun addingUsesModelDefaults() {
        val p = thinkerConnectProfile(model.id, null, shape = 8, link = link)
        assertEquals(ScreenInsets.NONE, p.insets)
        assertEquals(model.layoutDpi, p.layoutDpi)
    }
}
