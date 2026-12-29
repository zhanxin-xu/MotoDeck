// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 名称规则用例部分来自 CarWithin（xmz28，AGPL-3.0）：HondaNwg150Test、BmsMeterProtocolTest、ZeehoIdentityTest、
// TailingProtocolTest、ProfileTest、PortedInstrumentProfilesTest（上游 4e2ebf2）。
package dev.motodeck.cluster.vehicle

import dev.motodeck.cluster.link.ClusterLinks
import dev.motodeck.cluster.protocol.pxc.PxcVariant
import dev.motodeck.cluster.protocol.pxc.PxcVendorVariant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VehiclesTest {
    @Test
    fun thinkerRideShortcutsUseOneProfileAndPreserveOtherModels() {
        val groups = VehicleCatalog.byBrand
        val shortcuts = groups.values.flatten().filter { it.referenceModels != null }
        val thinker = shortcuts.filter { it.profile === Vehicles.THINKER_RIDE }
        assertEquals(listOf("凯越", "春风", "高金", "力帆·派方", "天鹰", "新世纪").sorted(), thinker.map { it.brand }.sorted())
        assertEquals(listOf("凯越"), shortcuts.filter { it.profile === Vehicles.EASYRIDE }.map { it.brand })
        assertEquals(listOf("台荣"), shortcuts.filter { it.profile === Vehicles.LEQI }.map { it.brand })
        assertEquals(thinker.size + 2, shortcuts.size)
        assertEquals(Vehicles.all.groupBy { it.brand }, groups.mapValues { (_, rows) ->
            rows.filter { it.referenceModels == null }.map { it.profile }
        }.filterValues { it.isNotEmpty() })
        assertTrue(VehicleCatalog.search("800X").any { it.profile === Vehicles.KOVE_800X_HARD })
    }

    @Test
    fun genericDashboardAndBrandShortcutsAppearFirst() {
        val groups = VehicleCatalog.byBrand
        assertEquals("通用仪表", groups.keys.first())
        assertEquals(Vehicles.THINKER_RIDE, groups.values.first().first().profile)
        val otherBrands = (Vehicles.all.map { it.brand } + listOf("高金", "力帆·派方", "天鹰", "新世纪", "台荣"))
            .distinct().filterNot { it == "通用仪表" }
        assertEquals(otherBrands, groups.keys.drop(1))
        // 品牌下的通用入口（思骑、亿连骑行、乐骑）排在该品牌的车型前面
        for (rows in groups.filterKeys { it != "通用仪表" }.values.filter { entries -> entries.any { it.referenceModels != null } }) {
            assertTrue(rows.first().referenceModels != null)
            assertEquals(rows.sortedByDescending { it.referenceModels != null }, rows)
        }
        assertEquals(Vehicles.THINKER_RIDE, groups.getValue("凯越").first().profile)
    }

    @Test
    fun thinkerRideSearchFindsTheMatchingBrandAndKeepsVersionHints() {
        for (name in listOf("思骑", "思骑出行通用")) {
            assertEquals("通用仪表", VehicleCatalog.search(name).single().brand)
        }
        for (name in listOf("凯越 525x", "321RR", "450Rally", "510F", "510X", "凯越 思骑")) {
            val row = VehicleCatalog.search(name).single()
            assertEquals("凯越", row.brand)
            val hint = row.referenceModels.orEmpty()
            assertTrue("22 / 23 款" in hint && "意大利版" in hint && "海外版" in hint)
        }
        assertEquals("高金", VehicleCatalog.search("索尔1000").single().brand)
        assertEquals("力帆·派方", VehicleCatalog.search("派方引力").single().brand)
        assertEquals("天鹰", VehicleCatalog.search("tt150").single().brand)
        assertEquals("新世纪", VehicleCatalog.search("火牙 400").single().brand)
        assertTrue("原厂配置待确认" in VehicleCatalog.search("250NK").single().referenceModels.orEmpty())
    }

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
        // 只有在 docs/validation 里有实车验证记录的车型才能去掉「实验」；加进来时同时在适配说明里链接那份记录
        val verified = mapOf(
            "kove-450rr-man-island-2" to "docs/validation/kove-450rr-man-island-2-owner.md",
        )
        for (v in Vehicles.all) {
            assertTrue("${v.title} 缺少适配说明 ${v.doc}", File(repo, v.doc).isFile)
            assertEquals("docs/vehicles/${v.id}.md", v.doc)
            val record = verified[v.id]
            if (record == null) {
                assertTrue("${v.title} 没有实车验证，应标「实验」", v.experimental)
            } else {
                assertFalse("${v.title} 已有实车验证记录，不应再标「实验」", v.experimental)
                assertTrue("缺少验证记录 $record", File(repo, record).isFile)
                assertTrue("${v.doc} 应链接验证记录", File(repo, v.doc).readText().contains(record.substringAfterLast('/')))
            }
            val vd = v.virtualDisplay
            val clusterDpi = DisplaySpec.clusterDpi(v.video.width, v.video.height, v.layoutDpi)
            assertTrue("${v.title} 仪表等效 dpi $clusterDpi", clusterDpi in DisplaySpec.MIN_DPI..DisplaySpec.MAX_DPI)
            assertEquals("${v.title} 虚拟屏 dpi 应等于手机 dpi", DisplaySpec.hostDpi, vd.dpi)
            // 横屏仪表的最短边不能小到高德横屏界面拥挤（440dp 起文字被截断，2026-12-10 实测）
            if (vd.width > vd.height) assertTrue("${v.title} 最短边 ${vd.smallestWidthDp}dp", vd.smallestWidthDp >= DisplaySpec.CROWDED_SW_DP)
        }
    }

    @Test
    fun easyConnWifiFamilyUsesTwoThousandBitKeysAndCarWithinCanvases() {
        val family = Vehicles.all.filter { it.link is LinkSpec.ClusterWifi && it.protocol is ProtocolSpec.Pxc }
        assertEquals(21, family.size)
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
                "shouqu-4-3in", "shouqu-5in", "shouqu-5in-jpeg", "shouqu-6-2in",
                "kove-625x", "morini-x-cape-1200",
                "kove-800x-hard",
            ),
            withHotspot,
        )
        assertEquals("192.168.13.1", wifi(Vehicles.ZONTES_150D).hotspot?.gateway)
    }

    // ---------------- 台铃 / 极核 ----------------

    private fun vendor(v: VehicleProfile) = (v.protocol as ProtocolSpec.PxcVendor).variant
    private val vendorFamily get() = Vehicles.all.filter { it.protocol is ProtocolSpec.PxcVendor }

    @Test
    fun vendorFamilyCodecMatchesPullFormat() {
        assertEquals(9, vendorFamily.size)
        for (v in vendorFamily) {
            val expected = if (vendor(v).pull == PxcVendorVariant.PullFormat.JPEG) VideoSpec.Codec.JPEG else VideoSpec.Codec.H264
            assertEquals(v.title, expected, v.video.codec)
            assertEquals(v.title, VideoSpec.H264Profile.BASELINE, v.video.h264Profile)
            assertTrue(v.title, v.link is LinkSpec.ClusterWifi && (v.link as LinkSpec.ClusterWifi).hotspot == null)
        }
        assertEquals(VideoSpec(480, 272, 20, 1_500_000, codec = VideoSpec.Codec.JPEG, jpegQuality = 80), Vehicles.TAILING_43.video)
        // AE6 与 AE4i Pro+ 共用参数，钱江赛 450 / 骁 650 与 SE+ 共用参数（CarWithin PortedInstrumentProfilesTest）
        assertEquals(Vehicles.ZEEHO_AE4I_PRO_PLUS.video, Vehicles.ZEEHO_AE6.video)
        assertEquals(vendor(Vehicles.ZEEHO_AE4I_PRO_PLUS), vendor(Vehicles.ZEEHO_AE6))
        assertEquals(PxcVendorDialects.ZEEHO_SE_PLUS, vendor(Vehicles.QJ_SAI450))
        assertEquals(Vehicles.ZEEHO_SE_PLUS.video, Vehicles.QJ_SAI450.video)
        // 只有新一代用 2048 位密钥
        assertEquals(1024, vendor(Vehicles.TAILING_43).identityKeyBits)
        assertEquals(1024, vendor(Vehicles.ZEEHO_62).identityKeyBits)
        for (v in listOf(Vehicles.ZEEHO_AE5I_PRO, Vehicles.ZEEHO_AE4I_PRO_PLUS, Vehicles.ZEEHO_AE3, Vehicles.ZEEHO_SE_PLUS, Vehicles.ZEEHO_AE2_PRO))
            assertEquals(v.title, 2048, vendor(v).identityKeyBits)
    }

    @Test
    fun vendorNameRules() {
        val tailing = wifi(Vehicles.TAILING_43)
        assertTrue(tailing.matchesName("TL-DASH-0A1B2C"))
        assertFalse(tailing.matchesName("TL-DASH-"))
        assertFalse(tailing.matchesName("TL-DASH-0A1B2C3"))
        assertFalse(tailing.matchesName("tl-dash-0a1b2c"))
        val zeeho = wifi(Vehicles.ZEEHO_62)
        assertTrue(zeeho.matchesName("ZEEHO-abc123"))
        assertFalse(zeeho.matchesName("ZEEHO-ABC12"))
        assertFalse(zeeho.matchesName("DIRECT-9c4hABCD"))
        for (v in vendorFamily.filter { it.brand != "台铃" }) assertEquals(v.title, zeeho, v.link)
    }

    /** CarWithin ZeehoIdentityTest：仪表身份名只认所选直连名本身或 CFDL 家族。 */
    @Test
    fun zeehoHuNameRule() {
        val rule = vendor(Vehicles.ZEEHO_62).huName
        assertTrue(rule.accepts("ZEEHO-ABC123", "ZEEHO-ABC123"))
        assertTrue(rule.accepts("ZEEHO-ABC123", "CFDL29-F200"))
        assertTrue(rule.accepts("ZEEHO-ABC123", "CFDL29-F171"))
        assertFalse(rule.accepts("ZEEHO-ABC123", "ZEEHO-ABC124"))
        assertFalse(rule.accepts("ZEEHO-ABC123", "CFDL-UNKNOWN"))
        assertFalse(rule.accepts("ZEEHO-ABC123", "TL-DASH-V2"))
        assertFalse(rule.accepts("ZEEHO-ABC123", ""))
        assertFalse(rule.accepts("TL-DASH-ABC123", "CFDL29-F200"))
        assertFalse(rule.accepts(null, "CFDL29-F200"))
        val tailing = vendor(Vehicles.TAILING_43).huName
        assertTrue(tailing.accepts("TL-DASH-0A1B2C", "TL-DASH-V2"))
        assertFalse(tailing.accepts("TL-DASH-0A1B2C", "TL-DASH-0A1B2C"))
    }

    /** CarWithin ProfileTest / StreamProfile.acceptsMediaSize。 */
    @Test
    fun vendorMediaSizes() {
        fun accepts(v: VehicleProfile, w: Int, h: Int) = vendor(v).mediaSize.accepts(w, h, v.video.width to v.video.height)
        assertTrue(accepts(Vehicles.ZEEHO_AE4I_PRO_PLUS, 2048, 968))
        assertFalse(accepts(Vehicles.ZEEHO_AE4I_PRO_PLUS, 1024, 600))
        assertTrue(accepts(Vehicles.ZEEHO_AE5I_PRO, 1024, 600))
        assertFalse(accepts(Vehicles.ZEEHO_AE5I_PRO, 1024, 488))
        assertTrue(accepts(Vehicles.ZEEHO_62, 1024, 488))
        assertTrue(accepts(Vehicles.ZEEHO_62, 1024, 480))
        assertFalse(accepts(Vehicles.ZEEHO_62, 1024, 600))
        assertEquals(1024 to 480, vendor(Vehicles.ZEEHO_62).mediaSize.encodeSize(1024, 488, 1024 to 480))
        assertTrue(accepts(Vehicles.ZEEHO_AE3, 1600, 770))
        assertFalse(accepts(Vehicles.ZEEHO_AE3, 1024, 480))
        assertTrue(accepts(Vehicles.TAILING_43, 480, 272))
        assertFalse(accepts(Vehicles.TAILING_43, 480, 270))
        // SE+：64~1920 × 64~1080，横屏、宽高都为偶数
        assertTrue(accepts(Vehicles.ZEEHO_SE_PLUS, 854, 480))
        assertFalse(accepts(Vehicles.ZEEHO_SE_PLUS, 480, 800))
        assertFalse(accepts(Vehicles.ZEEHO_SE_PLUS, 801, 480))
        assertFalse(accepts(Vehicles.ZEEHO_SE_PLUS, 1920, 1082))
        // AE2：240~1920 × 240~1080，奇数向下取偶
        assertTrue(accepts(Vehicles.ZEEHO_AE2_PRO, 1023, 601))
        assertFalse(accepts(Vehicles.ZEEHO_AE2_PRO, 200, 600))
        assertEquals(1022 to 600, vendor(Vehicles.ZEEHO_AE2_PRO).mediaSize.encodeSize(1023, 601, 1024 to 480))
    }
    @Test fun thinkerRideHasOneUniversalProfile() {
        val v = Vehicles.THINKER_RIDE
        assertEquals(listOf(v), Vehicles.all.filter { it.protocol is ProtocolSpec.ThinkerRide })
        assertEquals("思骑出行通用", v.model)
        assertTrue(v.experimental)
        assertTrue(ClusterLinks.permissions(v.link).isEmpty())
        assertEquals(ProtocolSpec.ThinkerRide(), v.protocol)
        assertEquals(VideoSpec(1280, 640, 30, 1280 * 640 * 3), v.video)
        assertEquals(0, v.reconnect.maxAttempts)
    }

    @Test fun thinkerRideLegacyBindingsRetainConnectionAndDimensions() {
        for (id in listOf("kove-450r-thinkerride", "kove-450-rally", "kove-525x-2022", "kove-800x-thinkerride")) {
            val hotspot = id == "kove-525x-2022"
            val saved = dev.motodeck.garage.SavedVehicle(
                "id", "旧车", Vehicles.currentId(id), if (hotspot) "hotspot:$id" else "ble", "仪表",
                screenShape = Vehicles.legacyShape(id),
            )
            val profile = checkNotNull(saved.profile)
            assertEquals(Vehicles.THINKER_RIDE.id, profile.id)
            assertEquals(hotspot, (profile.link as LinkSpec.ThinkerRide).wifiOnly)
            val output = if (id == "kove-800x-thinkerride") 600 to 1024 else 1280 to 640
            assertEquals(output, profile.video.width to profile.video.height)
        }
    }

    /** 九号三款（CarWithin InstrumentOutput / StreamProfile / DeviceCatalog，ProfileTest 的名称用例）。 */
    @Test
    fun ninebotFamilyMatchesCarWithin() {
        val family = Vehicles.all.filter { it.protocol is ProtocolSpec.Ninebot }
        assertEquals(listOf(Vehicles.NINEBOT_43, Vehicles.NINEBOT_5, Vehicles.NINEBOT_7), family)
        assertEquals(VideoSpec(480, 272, 10, 1_500_000, codec = VideoSpec.Codec.JPEG, jpegQuality = 80), Vehicles.NINEBOT_43.video)
        assertEquals(VideoSpec(848, 480, 30, 2_000_000), Vehicles.NINEBOT_5.video)
        assertEquals(VideoSpec(1024, 600, 25, 2_000_000), Vehicles.NINEBOT_7.video)
        fun mode(v: VehicleProfile) = (v.protocol as ProtocolSpec.Ninebot).params.mode
        assertEquals(dev.motodeck.cluster.protocol.ninebot.NinebotParams.Mode.JPEG_RTP, mode(Vehicles.NINEBOT_43))
        assertEquals(dev.motodeck.cluster.protocol.ninebot.NinebotParams.Mode.H264_RTP, mode(Vehicles.NINEBOT_5))
        assertEquals(dev.motodeck.cluster.protocol.ninebot.NinebotParams.Mode.H264_KCP, mode(Vehicles.NINEBOT_7))
        for (v in family) assertNull(v.title, wifi(v).hotspot)

        val n43 = wifi(Vehicles.NINEBOT_43)
        assertTrue(n43.matchesName("DIRECT-9c4hTest"))
        assertTrue(n43.matchesName("DIRECT-9c4hOther"))
        assertFalse(n43.matchesName("DIRECT-9c4h"))
        assertFalse(n43.matchesName("DIRECT-YD001"))
        assertFalse("9c4h 区分大小写", n43.matchesName("DIRECT-9C4HTest"))
        assertFalse("整体匹配", n43.matchesName("DIRECT-9c4hTest-other"))

        val n5 = wifi(Vehicles.NINEBOT_5)
        assertTrue(n5.matchesName("DIRECT-9c4hTest"))
        assertTrue(n5.matchesName("c7Abc123"))
        assertTrue(n5.matchesName("direct-C7abc"))
        assertTrue(n5.matchesName("DIRECT-082gAbCd1234"))
        assertFalse(n5.matchesName("DIRECT-082gAbc"))
        assertFalse(n5.matchesName("DIRECT-YD001"))

        val n7 = wifi(Vehicles.NINEBOT_7)
        assertTrue(n7.matchesName("DIRECT-Ab12Cd34"))
        assertFalse(n7.matchesName("DIRECT-Ab12Cd345"))
        assertFalse(n7.matchesName("Xdirect-Ab12Cd34"))
        // 7 寸规则太宽，不自动连
        assertFalse(n7.autoConnect)
        assertTrue(n43.autoConnect && n5.autoConnect)
    }
    /** 首驱四款（CarWithin InstrumentOutput / StreamProfile / DeviceCatalog.shouquCandidate）。 */
    @Test
    fun shouquFamilyMatchesCarWithin() {
        val family = Vehicles.all.filter { it.protocol is ProtocolSpec.Shouqu }
        assertEquals(listOf(Vehicles.SHOUQU_43, Vehicles.SHOUQU_5, Vehicles.SHOUQU_5_JPEG, Vehicles.SHOUQU_62), family)
        val jpeg = VideoSpec.Codec.JPEG
        assertEquals(VideoSpec(480, 208, 5, 1_500_000, codec = jpeg, jpegQuality = 65, jpegMaxBytes = 40 * 1024), Vehicles.SHOUQU_43.video)
        assertEquals(VideoSpec(800, 432, 20, 320_000), Vehicles.SHOUQU_5.video)
        assertEquals(VideoSpec(800, 480, 5, 1_500_000, codec = jpeg, jpegQuality = 65, jpegMaxBytes = 40 * 1024), Vehicles.SHOUQU_5_JPEG.video)
        assertEquals(VideoSpec(1024, 512, 20, 2_000_000), Vehicles.SHOUQU_62.video)
        fun params(v: VehicleProfile) = (v.protocol as ProtocolSpec.Shouqu).params
        assertEquals(listOf("JPEG_PULL", "H264_PULL", "JPEG_PULL", "H264_PUSH"), family.map { params(it).mode.name })
        assertEquals(listOf(208..208, 432..432, 400..480, 480..576), family.map { params(it).heights })
        assertEquals("只有 4.3 寸核对回显身份", listOf(true, false, false, false), family.map { params(it).verifyViewIdentity })
        for (v in family) {
            assertEquals(v.title, 1, v.reconnect.maxAttempts)
            assertNull(v.title, wifi(v).hotspot?.gateway)
            assertTrue(v.title, wifi(v).matchesName("WJMT_1234"))
            assertTrue(v.title, wifi(v).matchesName("direct-wjmt_ab"))
            assertFalse(v.title, wifi(v).matchesName("WJMT_"))
            assertFalse(v.title, wifi(v).matchesName("XWJMT_1"))
        }
        // 只有 5 寸 H.264 还认 SQ_ 加十六进制
        assertTrue(wifi(Vehicles.SHOUQU_5).matchesName("SQ_A1B2"))
        assertTrue(wifi(Vehicles.SHOUQU_5).matchesName("DIRECT-sq_a1b2c3"))
        assertFalse(wifi(Vehicles.SHOUQU_5).matchesName("SQ_A1G2"))
        assertFalse(wifi(Vehicles.SHOUQU_5).matchesName("SQ_A1B"))
        assertFalse(wifi(Vehicles.SHOUQU_43).matchesName("SQ_A1B2"))
    }

    /** Yunmo 两款（CarWithin InstrumentOutput `KOVE_625X` / `MORINI_XCAPE_1200`，`StreamProfile.yunmo()`、`apGateway`、`matches()`）。 */
    @Test
    fun yunmoFamilyMatchesCarWithin() {
        val family = Vehicles.all.filter { it.protocol is ProtocolSpec.Yunmo }
        assertEquals(listOf(Vehicles.KOVE_625X, Vehicles.MORINI_X_CAPE_1200), family)
        assertEquals(VideoSpec(640, 480, 10, 1_500_000, codec = VideoSpec.Codec.JPEG, jpegQuality = 80), Vehicles.KOVE_625X.video)
        assertEquals(VideoSpec(1024, 464, 10, 1_500_000, codec = VideoSpec.Codec.JPEG, jpegQuality = 80), Vehicles.MORINI_X_CAPE_1200.video)
        for (v in family) {
            assertEquals(v.title, ProtocolSpec.Yunmo(dev.motodeck.cluster.protocol.yunmo.YunmoParams()), v.protocol)
            assertEquals(v.title, 8200, (v.protocol as ProtocolSpec.Yunmo).params.port)
            // 任意名字的直连设备都可能是（CarWithin 只要求名字非空）：不按名字认、不自动连，列出全部由用户选
            assertNull(v.title, wifi(v).namePattern)
            assertFalse(v.title, wifi(v).matchesName("DIRECT-anything"))
            assertEquals(v.title, "192.168.4.1", wifi(v).hotspot?.gateway)
            assertEquals(v.title, "在仪表上打开互联页面", v.link.prepareHint)
            assertTrue(v.title, v.experimental)
        }
        assertEquals("凯越 625X", Vehicles.KOVE_625X.title)
        assertEquals("摩托莫里尼 X-Cape 1200", Vehicles.MORINI_X_CAPE_1200.title)
        // 625X 是 Yunmo，不能和凯越其他车型（亿连 / ThinkerRide）混
        for (other in Vehicles.all.filter { it.brand == "凯越" && it !== Vehicles.KOVE_625X }) {
            assertFalse(other.title, other.protocol is ProtocolSpec.Yunmo)
        }
    }

    /** 凯越 TCP 两款（CarWithin InstrumentOutput `KOVE_450RR_MAN_ISLAND_2` / `KOVE_800X_HARD`，`StreamProfile`、`apGateway`、`Kove450RRConnection(koveHard)`）。 */
    @Test
    fun koveTcpFamilyMatchesCarWithin() {
        val family = Vehicles.all.filter { it.protocol is ProtocolSpec.KoveTcp }
        assertEquals(listOf(Vehicles.KOVE_450RR_MAN_ISLAND_2, Vehicles.KOVE_800X_HARD), family)
        // CarWithin 对凯越 TCP 用 Main 档（MirrorSession：kove != null → AVCProfileMain）
        assertEquals(VideoSpec(640, 352, 30, 2_000_000, h264Profile = VideoSpec.H264Profile.MAIN), Vehicles.KOVE_450RR_MAN_ISLAND_2.video)
        assertEquals(VideoSpec(592, 800, 30, 2_500_000, h264Profile = VideoSpec.H264Profile.MAIN), Vehicles.KOVE_800X_HARD.video)
        fun params(v: VehicleProfile) = (v.protocol as ProtocolSpec.KoveTcp).params
        val rr = params(Vehicles.KOVE_450RR_MAN_ISLAND_2)
        val hard = params(Vehicles.KOVE_800X_HARD)
        for (p in listOf(rr, hard)) {
            assertEquals(11113, p.controlPort)
            assertEquals(11111, p.videoPort)
        }
        // 曼岛二代：CarWithin 非 koveHard 分支
        assertEquals(dev.motodeck.cluster.protocol.kovetcp.KoveTcpParams(), rr)
        assertFalse(rr.activate)
        assertEquals(8_000L, rr.negotiateTimeoutMs)
        assertEquals(dev.motodeck.cluster.protocol.kovetcp.KoveTcpParams.OkCheck.EXACT, rr.okCheck)
        assertEquals(Vehicles.KOVE_450RR_MAN_ISLAND_2.video.fps, rr.okFps)
        assertEquals(2000, rr.okTail)
        assertEquals(dev.motodeck.cluster.protocol.kovetcp.KoveTcpParams.Packing.PER_NAL, rr.packing)
        assertEquals(2_000L, rr.sizeReportMs)
        assertNull(rr.sizeReportFrames)
        // 800X 硬汉：koveHard 分支
        assertTrue(hard.activate)
        assertEquals(20_000L, hard.negotiateTimeoutMs)
        assertEquals(dev.motodeck.cluster.protocol.kovetcp.KoveTcpParams.OkCheck.NONZERO_SIZE, hard.okCheck)
        assertEquals(dev.motodeck.cluster.protocol.kovetcp.KoveTcpParams.Packing.WHOLE_ACCESS_UNIT, hard.packing)
        assertNull(hard.sizeReportMs)
        assertEquals(30, hard.sizeReportFrames)
        assertEquals(1, Vehicles.KOVE_800X_HARD.reconnect.maxAttempts)
        assertEquals(LinkSpec.KoveBle, Vehicles.KOVE_450RR_MAN_ISLAND_2.link)
        assertNull(wifi(Vehicles.KOVE_800X_HARD).namePattern)
        assertEquals("192.168.13.1", wifi(Vehicles.KOVE_800X_HARD).hotspot?.gateway)
        assertFalse(Vehicles.KOVE_450RR_MAN_ISLAND_2.experimental)
        assertTrue(Vehicles.KOVE_800X_HARD.experimental)
        // 不能和同名的其他凯越车型混
        assertEquals("凯越 450RR 曼岛二代", Vehicles.KOVE_450RR_MAN_ISLAND_2.title)
        assertEquals("凯越 800X 硬汉", Vehicles.KOVE_800X_HARD.title)
        assertTrue(Vehicles.KOVE_450RR_MAN_ISLAND_1.protocol is ProtocolSpec.Pxc)
        assertTrue(Vehicles.THINKER_RIDE.protocol is ProtocolSpec.ThinkerRide)
        assertEquals(Vehicles.all.size, Vehicles.all.map { it.title }.toSet().size)
    }

    /**
     * 亿连骑行的蓝牙配网仪表并入「亿连骑行通用」：450RR 曼岛一代（实车 docs/validation/easyride-450rr.md）、
     * 450R 24 款（CarWithin PR #298，仪表蓝牙名 KY3589E4）。旧绑定迁移后仍是同一条蓝牙连接。
     */
    @Test
    fun easyRideAbsorbsKoveBleModelsAndKeepsBindings() {
        assertTrue(Vehicles.all.none { it.link is LinkSpec.EasyConnBle && it.protocol !is ProtocolSpec.EasyRide })
        for (id in listOf("kove-450rr-man-island-1", "kove-450r-2024")) {
            assertNull(Vehicles.byId(id))
            val saved = dev.motodeck.garage.SavedVehicle("id", "我的 450RR", Vehicles.currentId(id), "AA:BB:CC:DD:EE:FF", "KY055D46")
            val profile = checkNotNull(saved.profile)
            assertEquals(Vehicles.EASYRIDE.id, profile.id)
            assertEquals("AA:BB:CC:DD:EE:FF", saved.deviceAddress)
            val link = profile.link as LinkSpec.EasyConnBle
            assertTrue(listOf("KY055D46", "KY3589E4").all { name -> link.namePrefixes.any { name.startsWith(it) } })
            assertEquals(Vehicles.KOVE_450RR_MAN_ISLAND_1.video, profile.video)
        }
        // 450RR 做法的配置留作诊断页退路和对照基准，不再出现在车型列表
        assertFalse(Vehicles.KOVE_450RR_MAN_ISLAND_1 in Vehicles.all)
        assertTrue(Vehicles.EASYRIDE.experimental)
        // 亿连骑行先扫码；诊断页的 450RR 做法只用蓝牙
        assertTrue((Vehicles.EASYRIDE.link as LinkSpec.EasyConnBle).qrFirst)
        assertFalse((Vehicles.KOVE_450RR_MAN_ISLAND_1.link as LinkSpec.EasyConnBle).qrFirst)
    }

    @Test
    fun kove450rrSearchKeepsGenerationsApart() {
        val man1 = VehicleCatalog.search("450RR 曼岛一代").single()
        assertEquals("凯越", man1.brand)
        assertEquals(Vehicles.EASYRIDE, man1.profile)
        assertTrue("亿连仪表" in man1.referenceModels.orEmpty())
        assertEquals(Vehicles.EASYRIDE, VehicleCatalog.search("450R 24 款").single().profile)
        assertEquals(Vehicles.EASYRIDE, VehicleCatalog.search("450RR 高性能版").single().profile)
        assertNull(Vehicles.byId(Vehicles.KOVE_450RR_HP_ID))
        val all450rr = VehicleCatalog.search("450RR").map { it.profile }
        assertEquals(setOf(Vehicles.EASYRIDE, Vehicles.KOVE_450RR_MAN_ISLAND_2), all450rr.toSet())
        assertEquals(all450rr.size, all450rr.toSet().size)
        assertEquals(Vehicles.KOVE_450RR_MAN_ISLAND_2, VehicleCatalog.search("曼岛二代").single().profile)
    }
    /** 乐骑机车通用：照乐骑机车 2.0.7 的取值（docs/vehicles/leqi.md），实验状态，只有通用入口。 */
    @Test
    fun leqiUniversalFollowsTheLeqiApp() {
        val leqi = Vehicles.LEQI
        assertTrue(leqi in Vehicles.all)
        assertEquals("通用仪表 乐骑机车通用", leqi.title)
        assertTrue(leqi.experimental)
        assertEquals(LinkSpec.LeqiBle, leqi.link)
        assertEquals(ProtocolSpec.Leqi(), leqi.protocol)
        assertEquals(
            VideoSpec(
                640, 352, 30, 4_000_000, h264Profile = VideoSpec.H264Profile.SYSTEM_DEFAULT,
                keyFrameRequestMs = 0, iFrameIntervalSec = 5, constantBitrate = true,
            ),
            leqi.video,
        )
        // 画面断了全部释放、200ms 后从头连接，不设上限
        assertEquals(RetrySpec(listOf(200), Int.MAX_VALUE, relink = true), leqi.reconnect)
        val params = (leqi.protocol as ProtocolSpec.Leqi).params
        assertEquals(11113, params.controlPort)
        assertEquals(11111, params.videoPort)
        assertEquals(11111, params.udpLocalPort)
        assertEquals(1_000L, params.startResendMs)
        assertEquals(2_000L, params.sizeReportMs)
        assertEquals(7, params.controlAttempts)
        assertEquals(leqi, VehicleCatalog.search("乐骑").single().profile)
        // 台荣荣250 2025 款走同一份配置
        for (query in listOf("台荣", "荣250", "台荣荣250", "荣250 Max", "台荣荣250 Pro")) {
            assertEquals(query, listOf(leqi), VehicleCatalog.search(query).map { it.profile })
        }
        // 只有乐骑走这套连接；其他车型的编码参数保持原样（关键帧间隔 1 秒、不指定码率模式、定时要关键帧、指定档次）
        assertEquals(listOf(leqi), Vehicles.all.filter { it.link is LinkSpec.LeqiBle || it.protocol is ProtocolSpec.Leqi })
        for (v in Vehicles.all.filter { it !== leqi }) {
            assertEquals(v.title, 1, v.video.iFrameIntervalSec)
            assertFalse(v.title, v.video.constantBitrate)
            assertTrue(v.title, v.video.keyFrameRequestMs > 0)
            assertFalse(v.title, v.reconnect.relink)
            assertTrue(v.title, v.video.h264Profile != VideoSpec.H264Profile.SYSTEM_DEFAULT)
        }
    }
}
