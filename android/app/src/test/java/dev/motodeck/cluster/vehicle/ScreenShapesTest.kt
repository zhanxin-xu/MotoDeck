// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.vehicle

import dev.motodeck.cluster.protocol.thinkerride.ThinkerRideFrames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenShapesTest {
    private val thinker = ScreenShapes.THINKER_RIDE

    /** 形状编号到尺寸只有协议层一份；车辆层要一档不漏、一档不多，宽高照抄。 */
    @Test fun thinkerShapesWrapTheProtocolTable() {
        assertEquals(ThinkerRideFrames.SCREEN_SIZES.keys, thinker.shapes.map { it.code }.toSet())
        assertEquals(thinker.shapes.size, thinker.shapes.map { it.code }.distinct().size)
        for (s in thinker.shapes) {
            val size = checkNotNull(ThinkerRideFrames.screenSize(s.code))
            assertEquals(size.width to size.height, s.width to s.height)
            assertTrue(s.name.isNotBlank())
        }
        // 界面顺序：横屏从宽到窄，再到竖屏
        assertEquals(listOf(0, 7, 8, 3, 2, 1, 6, 4), thinker.shapes.map { it.code })
        assertEquals(0, thinker.defaultCode)
        assertEquals(Vehicles.THINKER_RIDE.video.width to Vehicles.THINKER_RIDE.video.height, thinker.selected(null).let { it.width to it.height })
    }

    @Test fun onlyProtocolsWithoutReportedSizeOfferShapes() {
        assertSame(thinker, Vehicles.THINKER_RIDE.screenShapes)
        for (v in Vehicles.all + Vehicles.KOVE_450RR_MAN_ISLAND_1) {
            if (v.protocol !is ProtocolSpec.ThinkerRide) assertNull(v.id, v.screenShapes)
        }
        assertNull(Vehicles.EASYRIDE.screenShapes)
        assertNull(Vehicles.LEQI.screenShapes)
    }

    @Test fun knownModelsFilterByShapeAndBrand() {
        val options = ScreenShapeOptions(
            shapes = thinker.shapes, defaultCode = 0,
            models = listOf(
                KnownModel("凯越", "A", 0, "测试", ShapeConfidence.INFERRED),
                KnownModel("凯越", "B", 8, "测试", ShapeConfidence.OWNER_REPORT),
                KnownModel("高金", "C", 0, "测试", ShapeConfidence.VERIFIED),
            ),
        )
        assertEquals(listOf("A", "C"), options.knownModels(0, null).map { it.model })
        assertEquals(listOf("A"), options.knownModels(0, "凯越").map { it.model })
        assertEquals(listOf("C"), options.knownModels(0, "高金").map { it.model })
        assertEquals(emptyList<KnownModel>(), options.knownModels(8, "高金"))
        assertEquals(emptyList<KnownModel>(), options.knownModels(4, null))
        assertEquals(emptyList<KnownModel>(), options.knownModels(0, "天鹰"))
    }

    /** 品牌入口先只列这个品牌车型用到的形状（加默认和当前选中的）；没有品牌或品牌没资料时列全部。 */
    @Test fun featuredShapesFollowBrand() {
        val options = ScreenShapeOptions(
            shapes = thinker.shapes, defaultCode = 0,
            models = listOf(
                KnownModel("凯越", "A", 8, "测试", ShapeConfidence.INFERRED),
                KnownModel("凯越", "B", 6, "测试", ShapeConfidence.INFERRED),
                KnownModel("高金", "C", 2, "测试", ShapeConfidence.INFERRED),
            ),
        )
        assertEquals(listOf(0, 8, 6), options.featured("凯越", null).map { it.code })
        assertEquals(listOf(0, 8, 1, 6), options.featured("凯越", 1).map { it.code })
        assertEquals(listOf(0, 2), options.featured("高金", 5).map { it.code })
        assertEquals(thinker.shapes, options.featured(null, null))
        assertEquals(thinker.shapes, options.featured("天鹰", 8))
    }

    /** 已知车型的品牌必须是选车型列表里的思骑品牌入口，形状编号必须是可选的一档。 */
    @Test fun knownModelsUseCatalogBrandsAndValidShapes() {
        val brands = VehicleCatalog.byBrand.values.flatten().filter { it.profile === Vehicles.THINKER_RIDE }.mapNotNull { it.catalogBrand }.toSet()
        for (m in thinker.models) {
            assertTrue("${m.title} 的品牌不在选车型列表里", m.brand in brands)
            assertNotNull(m.title, thinker.byCode(m.shape))
            assertTrue(m.source.isNotBlank())
        }
        assertEquals(0, thinker.models.single { it.model == "450 Rally" }.shape)
        assertEquals(6, thinker.models.single { it.model == "800X（海外版）" }.shape)
        assertEquals(8, thinker.models.single { it.model == "525X 22 款" }.shape)
        assertEquals(ShapeConfidence.INFERRED, thinker.models.single { it.model.startsWith("321RR") }.confidence)
        // 没有档位证据的不收：450R（思骑版）、525X 23 款等
        assertTrue(thinker.models.none { it.model.startsWith("450R") || "23 款" in it.model })
    }

    @Test fun genericEntriesRecordNoBrand() {
        val entries = VehicleCatalog.byBrand.values.flatten()
        assertNull(entries.first { it.brand == Vehicles.GENERIC_BRAND && it.profile === Vehicles.THINKER_RIDE }.catalogBrand)
        assertEquals("凯越", entries.first { it.brand == "凯越" && it.profile === Vehicles.THINKER_RIDE }.catalogBrand)
        assertEquals("力帆·派方", entries.first { it.brand == "力帆·派方" }.catalogBrand)
    }

    /** 选了形状：编码尺寸、码率（宽×高×3）和协议参数照旧；没选或不认得时不变；不报尺寸以外的协议不受影响。 */
    @Test fun withScreenShapeKeepsPreviousBehaviour() {
        val v = Vehicles.THINKER_RIDE.withScreenShape(6)
        assertEquals(VideoSpec(600, 1024, 30, 600 * 1024 * 3), v.video)
        assertEquals(6, (v.protocol as ProtocolSpec.ThinkerRide).params.manualScreen)
        assertEquals(Vehicles.THINKER_RIDE, Vehicles.THINKER_RIDE.withScreenShape(null))
        assertEquals(Vehicles.THINKER_RIDE, Vehicles.THINKER_RIDE.withScreenShape(5))
        assertEquals(0, (Vehicles.THINKER_RIDE.withScreenShape(0).protocol as ProtocolSpec.ThinkerRide).params.manualScreen)
        assertEquals(Vehicles.EASYRIDE, Vehicles.EASYRIDE.withScreenShape(6))
        assertEquals(true, (Vehicles.THINKER_RIDE.withKnownActivated(true).protocol as ProtocolSpec.ThinkerRide).params.knownActivated)
        assertEquals(Vehicles.THINKER_RIDE, Vehicles.THINKER_RIDE.withKnownActivated(false))
        assertEquals(Vehicles.EASYRIDE, Vehicles.EASYRIDE.withKnownActivated(true))
    }
}
