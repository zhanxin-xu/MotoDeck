// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 车辆参数来自 CarWithin（xmz28，AGPL-3.0）上游 4e2ebf2 + #271~#280 的 StreamProfile、
// InstrumentModel 与 TailingConnection，取值理由见各车的适配说明。
package dev.motodeck.cluster.vehicle

import dev.motodeck.cluster.protocol.pxc.PxcVariant

/** 车型清单。新增车型 = 在这里加一份配置 + 在 docs/vehicles/ 写一份适配说明。 */
object Vehicles {
    /** 见 docs/vehicles/kove-450rr-man-island-1.md */
    val KOVE_450RR_MAN_ISLAND_1 = VehicleProfile(
        id = "kove-450rr-man-island-1",
        brand = "凯越",
        model = "450RR 曼岛一代",
        video = VideoSpec(width = 640, height = 352, fps = 30, bitrate = 4_194_304),
        link = LinkSpec.EasyConnBle(namePrefixes = listOf("KY")),
        protocol = ProtocolSpec.Pxc(
            PxcVariant(
                hostPackage = "net.easyconn.carman.easyride",
                identityKeyBits = 1024,
                identityVersionCode = 100,
                identityFingerprint = "1.0.0",
                // 首次实车前与 CarWithin 实测字节保持一致，出图后再单独测改成 MotoDeck
                identityBluetoothName = "CarWithin",
                echoSupportFunction = true,
                supportFunctionEx = 0,
                serialClientSet = "",
                serialResultOverReverseControl = true,
                sendDisplayOnReverseReady = true,
                reverseKeepaliveMs = 2000,
                replyExtendedNotifications = true,
                timeSyncWithDateTime = true,
                replyUnknownRequests = true,
                mediaReplyEncoder = 3,
                mediaReplyLength = PxcVariant.MediaReplyLength.NINE_IF_SET,
                switchFrontAfterMediaConfig = true,
                switchFrontAfterFirstFrame = true,
            ),
        ),
        status = VehicleProfile.Status.PORTED_UNTESTED,
        doc = "docs/vehicles/kove-450rr-man-island-1.md",
    )

    // ---------------- 亿连 Wi‑Fi 族（仪表自己开 Wi‑Fi，见 docs/vehicles/easyconn-family.md） ----------------
    // 都是从 CarWithin 移植、未在 MotoDeck 上实车测试的「实验」车型；每款车的取值理由见各自的适配说明。

    private val HONDA_SDH = LinkSpec.ClusterWifi(Regex("(?i)^DIRECT-go-SDH-"), LinkSpec.ClusterWifi.Hotspot(ssidHint = "DIRECT-go-SDH-xxxxxx"))
    private val CFMOTO = LinkSpec.ClusterWifi(Regex("(?i)^(?:DIRECT-)?CFMOTO[-_][A-Za-z0-9-]+$"), LinkSpec.ClusterWifi.Hotspot(ssidHint = "CFMOTO-xxxx"))
    /** 设备名没有可靠规则的车型：扫描时列出附近全部设备，由用户选。 */
    private val ANY_NAME = LinkSpec.ClusterWifi(namePattern = null)

    private fun easyConnWifi(
        id: String, brand: String, model: String, width: Int, height: Int, fps: Int, bitrate: Int,
        link: LinkSpec.ClusterWifi, variant: PxcVariant, screenInch: Float? = null,
    ) = VehicleProfile(
        id = id, brand = brand, model = model,
        video = VideoSpec(width = width, height = height, fps = fps, bitrate = bitrate),
        link = link, protocol = ProtocolSpec.Pxc(variant),
        status = VehicleProfile.Status.PORTED_UNTESTED,
        doc = "docs/vehicles/$id.md",
        screenInch = screenInch,
    )

    val HONDA_NS150LA = easyConnWifi("honda-ns150la", "本田", "NS150LA（新大洲本田）", 896, 768, 30, 4_000_000, HONDA_SDH, EasyConnDialects.SUNDIRO_HONDA_LA)
    val HONDA_NWG150 = easyConnWifi(
        "honda-nwg150", "本田", "NWG150", 1024, 608, 30, 4_000_000,
        LinkSpec.ClusterWifi(Regex("(?i)^(?:DIRECT-go-)?NWG150-[A-Za-z0-9]{6}$"), LinkSpec.ClusterWifi.Hotspot(ssidHint = "DIRECT-go-NWG150-xxxxxx")),
        EasyConnDialects.SUNDIRO_HONDA_LA, screenInch = 7f,
    )
    val HONDA_NS150GX = easyConnWifi("honda-ns150gx-2025", "本田", "NS150GX（25 款）", 1600, 700, 30, 4_000_000, HONDA_SDH, EasyConnDialects.SUNDIRO_HONDA_GX)
    val HONDA_NS125LA = easyConnWifi(
        "honda-ns125la", "本田", "NS125LA（TFT 仪表）", 800, 480, 24, 4_194_304,
        LinkSpec.ClusterWifi(Regex("(?i)^DIRECT-LA-"), LinkSpec.ClusterWifi.Hotspot(ssidHint = "DIRECT-LA-xxxxxx")),
        EasyConnDialects.EASYRIDE_TFT.copy(hostPackage = EasyConnDialects.SUNDIRO_HONDA_PACKAGE), screenInch = 5f,
    )
    val ZONGSHEN_RT150E = easyConnWifi(
        "zongshen-rt150e", "赛科龙", "RT150E", 480, 720, 24, 4_194_304,
        LinkSpec.ClusterWifi(Regex("(?i)^ZS_"), LinkSpec.ClusterWifi.Hotspot(ssidHint = "ZS_xxxx")),
        EasyConnDialects.EASYRIDE_TFT.copy(hostPackage = EasyConnDialects.EASYRIDE_PACKAGE), screenInch = 5f,
    )

    val CFMOTO_5 = easyConnWifi("cfmoto-5in", "春风", "5 寸仪表车型", 800, 386, 25, 2_500_000, CFMOTO, EasyConnDialects.GENERIC, screenInch = 5f)
    val CFMOTO_62 = easyConnWifi("cfmoto-6-2in", "春风", "6.2 寸仪表车型", 1024, 516, 30, 4_500_000, CFMOTO, EasyConnDialects.GENERIC, screenInch = 6.2f)
    val CFMOTO_700MT = easyConnWifi("cfmoto-700mt-adv", "春风", "700MT-ADV", 1280, 720, 30, 3_500_000, CFMOTO, EasyConnDialects.GENERIC)
    val CFMOTO_800MT = easyConnWifi("cfmoto-800mt", "春风", "800MT", 1280, 720, 30, 3_500_000, CFMOTO, EasyConnDialects.GENERIC)
    val CFMOTO_675SRR = easyConnWifi("cfmoto-675srr", "春风", "675SRR", 1280, 720, 30, 3_500_000, CFMOTO, EasyConnDialects.GENERIC)
    val CFMOTO_500SR = easyConnWifi("cfmoto-500sr", "春风", "500SR", 800, 386, 25, 2_500_000, CFMOTO, EasyConnDialects.GENERIC)
    val CFMOTO_800MTX = easyConnWifi("cfmoto-800mt-x", "春风", "800MT-X", 448, 736, 30, 3_500_000, CFMOTO, EasyConnDialects.CFMOTO_MTX)

    val BENELLI_TRK = easyConnWifi("benelli-trk", "贝纳利", "TRK 502 / 702 / 702X", 1280, 720, 30, 3_500_000, ANY_NAME, EasyConnDialects.GENERIC)
    val BENELLI_552X_2024 = easyConnWifi("benelli-552x-2024", "贝纳利", "552X（24 款）", 800, 480, 30, 3_500_000, ANY_NAME, EasyConnDialects.GENERIC)
    val VOGE_DS800X = easyConnWifi("voge-ds800x", "无极", "DS800X", 1280, 720, 30, 3_500_000, ANY_NAME, EasyConnDialects.GENERIC)
    val VOGE_SR150C = easyConnWifi("voge-sr150c", "无极", "SR150C", 480, 800, 30, 3_500_000, ANY_NAME, EasyConnDialects.GENERIC)
    val ZONTES_368E = easyConnWifi("zontes-368e", "升仕", "368E", 1280, 720, 30, 3_500_000, ANY_NAME, EasyConnDialects.GENERIC)
    val ZONTES_368G = easyConnWifi("zontes-368g", "升仕", "368G", 1280, 720, 30, 3_500_000, ANY_NAME, EasyConnDialects.GENERIC)
    val ZONTES_703RR = easyConnWifi("zontes-703rr", "升仕", "703RR", 1280, 720, 30, 3_500_000, ANY_NAME, EasyConnDialects.GENERIC)
    val ZONTES_150D = easyConnWifi(
        "zontes-150d", "升仕", "150D", 800, 384, 30, 3_500_000,
        LinkSpec.ClusterWifi(namePattern = null, hotspot = LinkSpec.ClusterWifi.Hotspot(gateway = "192.168.13.1")),
        EasyConnDialects.ZONTES_150D,
    )
    val QJ_SRT550 = easyConnWifi("qj-srt550", "钱江", "SRT550", 1280, 720, 30, 3_500_000, ANY_NAME, EasyConnDialects.GENERIC)
    val KOVE_450RR_HP = easyConnWifi("kove-450rr-hp", "凯越", "450RR 高性能版", 800, 480, 30, 3_500_000, ANY_NAME, EasyConnDialects.GENERIC)

    val all: List<VehicleProfile> = listOf(
        KOVE_450RR_MAN_ISLAND_1,
        HONDA_NS150LA, HONDA_NWG150, HONDA_NS150GX, HONDA_NS125LA, ZONGSHEN_RT150E,
        CFMOTO_5, CFMOTO_62, CFMOTO_700MT, CFMOTO_800MT, CFMOTO_675SRR, CFMOTO_500SR, CFMOTO_800MTX,
        BENELLI_TRK, BENELLI_552X_2024, VOGE_DS800X, VOGE_SR150C,
        ZONTES_368E, ZONTES_368G, ZONTES_703RR, ZONTES_150D, QJ_SRT550, KOVE_450RR_HP,
    )

    fun byId(id: String?): VehicleProfile? = all.firstOrNull { it.id == id }
}
