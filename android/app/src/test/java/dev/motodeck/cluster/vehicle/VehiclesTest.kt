// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 名称规则用例部分来自 CarWithin（xmz28，AGPL-3.0）：HondaNwg150Test、BmsMeterProtocolTest（上游 4e2ebf2）。
package dev.motodeck.cluster.vehicle

import dev.motodeck.cluster.protocol.pxc.PxcVariant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VehiclesTest {
    private fun variant(v: VehicleProfile) = (v.protocol as ProtocolSpec.Pxc).variant
    private fun wifi(v: VehicleProfile) = v.link as LinkSpec.ClusterWifi

    /** 移植亿连 Wi‑Fi 族时加了很多带默认值的参数：钉住 450RR 曼岛一代的完整取值，保证它的收发字节没变。 */
    @Test
    fun kove450rrVariantIsUnchanged() {
        assertEquals(
            PxcVariant(
                wakePort = 10930, controlPort = 10922, mediaPort = 10921, videoPort = 10920,
                hostPackage = "net.easyconn.carman.easyride", wakePhoneType = "Android", wakeAttempts = 4, wakeRetryDelayMs = 1200,
                wakeOptionalOnceIdentified = false, identityKeyBits = 1024, identityVersionCode = 100, identityFingerprint = "1.0.0",
                identityBluetoothName = "CarWithin", echoSupportFunction = true, supportFunctionValue = 0, supportFunctionEx = 0,
                supportSyncCorrectTime = null, ackSerialCheck = true, serialClientSet = "", serialResultOverReverseControl = true,
                sendDisplayOnReverseReady = true, announceDisplayMode = false, reverseKeepaliveMs = 2000, controlKeepaliveMs = 0,
                replyExtendedNotifications = true, timeSyncWithDateTime = true, replyBinaryTimeSync = false, ackNotification10200 = false,
                replyUnknownRequests = true, mediaReplyEncoder = 3, mediaReplyLength = PxcVariant.MediaReplyLength.NINE_IF_SET,
                mediaGeometry = PxcVariant.MediaGeometry.EVEN_UP_TO_1080, verifyMediaIdentityEcho = false,
                switchFrontAfterMediaConfig = true, switchFrontAfterFirstFrame = true, firstFramePrefixBytes = 0,
            ),
            variant(Vehicles.KOVE_450RR_MAN_ISLAND_1),
        )
    }

    @Test
    fun everyVehicleHasUniqueIdAndAnAdaptationDoc() {
        assertEquals(Vehicles.all.size, Vehicles.all.map { it.id }.toSet().size)
        // 单元测试的工作目录是 android/app
        val repo = File("../..").canonicalFile
        for (v in Vehicles.all) {
            assertTrue("${v.title} 缺少适配说明 ${v.doc}", File(repo, v.doc).isFile)
            assertEquals("docs/vehicles/${v.id}.md", v.doc)
            assertTrue("${v.title} 没有实车验证，应标「实验」", v.experimental)
            val vd = v.virtualDisplay
            assertTrue("${v.title} 虚拟屏 dpi ${vd.dpi}", vd.dpi in DisplaySpec.MIN_DPI..DisplaySpec.MAX_DPI)
        }
    }

    @Test
    fun easyConnWifiFamilyUsesTwoThousandBitKeysAndCarWithinCanvases() {
        val family = Vehicles.all.filter { it.link is LinkSpec.ClusterWifi }
        assertEquals(22, family.size)
        for (v in family) assertEquals(2048, variant(v).identityKeyBits)
        assertEquals(VideoSpec(1024, 608, 30, 4_000_000), Vehicles.HONDA_NWG150.video)
        assertEquals(VideoSpec(448, 736, 30, 3_500_000), Vehicles.CFMOTO_800MTX.video)
        assertEquals(VideoSpec(800, 480, 30, 3_500_000), Vehicles.BENELLI_552X_2024.video)
    }

    @Test
    fun nwg150MatchesBothTheDeviceNameAndTheHotspotSsid() {
        val link = wifi(Vehicles.HONDA_NWG150)
        assertTrue(link.matchesName("NWG150-C885B9"))
        assertTrue(link.matchesName("DIRECT-go-NWG150-C885B9"))
        assertFalse(link.matchesName("DIRECT-go-SDH-A1B2C3"))
        assertFalse(link.matchesName("DIRECT-LA-123456"))
        assertFalse(link.matchesName(null))
    }

    @Test
    fun otherNameRules() {
        assertTrue(wifi(Vehicles.CFMOTO_800MTX).matchesName("CFMOTO-1234AB"))
        assertTrue(wifi(Vehicles.CFMOTO_800MTX).matchesName("DIRECT-CFMOTO_ABCD"))
        assertFalse(wifi(Vehicles.CFMOTO_800MT).matchesName("DIRECT-go-SDH-1"))
        assertTrue(wifi(Vehicles.HONDA_NS150LA).matchesName("direct-go-sdh-A1B2C3"))
        assertTrue(wifi(Vehicles.HONDA_NS125LA).matchesName("DIRECT-LA-123456"))
        assertTrue(wifi(Vehicles.ZONGSHEN_RT150E).matchesName("ZS_0001"))
        // 没有可靠规则的车型不按名称认，连接页列出全部设备
        assertNull(wifi(Vehicles.BENELLI_TRK).namePattern)
        assertFalse(wifi(Vehicles.BENELLI_TRK).matchesName("DIRECT-xx"))
    }

    @Test
    fun hotspotSupportFollowsCarWithin() {
        val withHotspot = Vehicles.all.filter { (it.link as? LinkSpec.ClusterWifi)?.hotspot != null }.map { it.id }.toSet()
        assertEquals(
            setOf(
                "honda-ns150la", "honda-nwg150", "honda-ns150gx-2025", "honda-ns125la", "zongshen-rt150e",
                "cfmoto-5in", "cfmoto-6-2in", "cfmoto-700mt-adv", "cfmoto-800mt", "cfmoto-675srr", "cfmoto-500sr", "cfmoto-800mt-x",
                "zontes-150d",
            ),
            withHotspot,
        )
        assertEquals("192.168.13.1", wifi(Vehicles.ZONTES_150D).hotspot?.gateway)
    }
}
