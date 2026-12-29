// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 车辆参数来自 CarWithin（xmz28，AGPL-3.0）上游 4e2ebf2 + #271~#280（450R 24 款另据 #298）的 StreamProfile、
// InstrumentModel、TailingConnection 与 DeviceCatalog，取值理由见各车的适配说明。
package dev.motodeck.cluster.vehicle

import dev.motodeck.cluster.protocol.ninebot.NinebotParams
import dev.motodeck.cluster.protocol.shouqu.ShouquParams
import dev.motodeck.cluster.protocol.pxc.PxcVariant
import dev.motodeck.cluster.protocol.pxc.PxcVendorVariant
import dev.motodeck.cluster.protocol.yunmo.YunmoParams
import dev.motodeck.cluster.protocol.kovetcp.KoveTcpParams

/** 车型清单。新增车型 = 在这里加一份配置 + 在 docs/vehicles/ 写一份适配说明。 */
object Vehicles {
    /** 不属于某个车辆品牌的通用配置（按仪表用的 App 分），在选车型列表里排第一。 */
    const val GENERIC_BRAND = "通用仪表"

    /**
     * 450RR 曼岛一代按 CarWithin 实测写死的亿连做法（450RR 做法）。见 docs/vehicles/kove-450rr-man-island-1.md
     *
     * 2026-12-13 起车型列表里不再单列：曼岛一代和 450R 24 款（亿连仪表）并入 [EASYRIDE]（凯越下的快捷入口），
     * 旧绑定由 [currentId] 迁移。这份配置保留，作为诊断页手动入口的退路和对照测试的基准
     * （`EasyRideOptions.KOVE` 与它逐字节相同）。
     */
    val KOVE_450RR_MAN_ISLAND_1 = VehicleProfile(
        id = "kove-450rr-man-island-1",
        brand = "凯越",
        model = "450RR 曼岛一代（亿连仪表）",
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
        // 2026-12-09 实车测试通过，见 docs/validation/m2-real-bike-450rr.md
        status = VehicleProfile.Status.VERIFIED,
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

    // ---------------- PXC 厂商自家 App 族（台铃 / 极核，见 docs/vehicles/pxc-vendor-family.md） ----------------
    // 手机加入仪表的 Wi‑Fi 直连组；都是从 CarWithin 移植、未在 MotoDeck 上实车测试的「实验」车型。

    private const val VENDOR_HINT = "让仪表进入投屏模式"
    private val TAILING = LinkSpec.ClusterWifi(Regex("^${PxcVendorDialects.TAILING_PEER}$"), prepareHint = VENDOR_HINT)
    private val ZEEHO = LinkSpec.ClusterWifi(Regex("^${PxcVendorDialects.ZEEHO_PEER}$"), prepareHint = VENDOR_HINT)

    private fun pxcVendor(
        id: String, brand: String, model: String, video: VideoSpec,
        link: LinkSpec.ClusterWifi, variant: PxcVendorVariant, screenInch: Float? = null,
    ) = VehicleProfile(
        id = id, brand = brand, model = model, video = video,
        link = link, protocol = ProtocolSpec.PxcVendor(variant),
        status = VehicleProfile.Status.PORTED_UNTESTED,
        doc = "docs/vehicles/$id.md",
        screenInch = screenInch,
    )

    val TAILING_43 = pxcVendor(
        "tailing-4-3in", "台铃", "4.3 寸仪表车型",
        VideoSpec(480, 272, 20, 1_500_000, codec = VideoSpec.Codec.JPEG, jpegQuality = 80),
        TAILING, PxcVendorDialects.TAILING_DASH, screenInch = 4.3f,
    )
    val ZEEHO_62 = pxcVendor("zeeho-6-2in", "极核", "6.2 寸仪表车型", VideoSpec(1024, 480, 25, 2_500_000), ZEEHO, PxcVendorDialects.ZEEHO_LEGACY, screenInch = 6.2f)
    val ZEEHO_AE5I_PRO = pxcVendor("zeeho-ae5i-pro", "极核", "AE5i Pro", VideoSpec(1024, 600, 25, 3_750_000), ZEEHO, PxcVendorDialects.ZEEHO_FIXED, screenInch = 6.2f)
    val ZEEHO_SE_PLUS = pxcVendor("zeeho-se-plus", "极核", "SE+", VideoSpec(800, 480, 25, 2_500_000), ZEEHO, PxcVendorDialects.ZEEHO_SE_PLUS)
    val ZEEHO_AE2_PRO = pxcVendor("zeeho-ae2-pro", "极核", "AE2 Pro", VideoSpec(1024, 480, 25, 2_500_000), ZEEHO, PxcVendorDialects.ZEEHO_AE2, screenInch = 5f)
    val ZEEHO_AE4I_PRO_PLUS = pxcVendor("zeeho-ae4i-pro-plus", "极核", "AE4i Pro+", VideoSpec(2048, 968, 25, 8_000_000), ZEEHO, PxcVendorDialects.ZEEHO_FIXED, screenInch = 6.2f)
    val ZEEHO_AE3 = pxcVendor("zeeho-ae3", "极核", "AE3 / AE3i", VideoSpec(1600, 770, 25, 6_000_000), ZEEHO, PxcVendorDialects.ZEEHO_FIXED, screenInch = 5f)
    val ZEEHO_AE6 = pxcVendor("zeeho-ae6", "极核", "AE6 系列", VideoSpec(2048, 968, 25, 8_000_000), ZEEHO, PxcVendorDialects.ZEEHO_FIXED, screenInch = 6.2f)
    val QJ_SAI450 = pxcVendor("qj-sai450-xiao650", "钱江", "赛 450 / 骁 650", VideoSpec(800, 480, 25, 2_500_000), ZEEHO, PxcVendorDialects.ZEEHO_SE_PLUS)

    /** 思骑出行通用配置，尺寸按仪表信息或手动选择，默认横屏。 */
    val THINKER_RIDE = VehicleProfile(
        id = "thinkerride", brand = GENERIC_BRAND, model = "思骑出行通用",
        video = VideoSpec(1280, 640, 30, 1280 * 640 * 3),
        link = LinkSpec.ThinkerRide(wifiOnly = true), protocol = ProtocolSpec.ThinkerRide(),
        status = VehicleProfile.Status.PORTED_UNTESTED,
        doc = "docs/vehicles/thinkerride.md",
        reconnect = RetrySpec(maxAttempts = 0),
    )

    /**
     * 亿连骑行通用：用亿连骑行（net.easyconn.carman.easyride）投屏的仪表，协议行为按亿连骑行 5.3.0，
     * 不按车型写死方言。第一阶段只走蓝牙配网 + 手机建 Wi‑Fi 直连组（和 450RR 曼岛一代同一条连接）。
     * 画面尺寸以媒体协商为准，这里的 640×352 只是协商前的初值。见 docs/vehicles/easyride.md
     */
    val EASYRIDE = VehicleProfile(
        id = "easyride", brand = GENERIC_BRAND, model = "亿连骑行通用",
        video = VideoSpec(width = 640, height = 352, fps = 30, bitrate = 4_194_304),
        // 和亿连骑行一样先扫码、蓝牙是第二个入口。亿连骑行列出附近所有有名字的蓝牙设备；
        // 这里先认亿连服务 UUID 和常见名字，找不到时用「显示全部」
        link = LinkSpec.EasyConnBle(
            namePrefixes = listOf("KY"), qrFirst = true,
            prepareHint = "在仪表上打开显示二维码的手机投屏页面（有的叫「WIFI连接」）",
        ),
        protocol = ProtocolSpec.EasyRide(),
        status = VehicleProfile.Status.PORTED_UNTESTED,
        doc = "docs/vehicles/easyride.md",
    )

    /**
     * 乐骑机车通用（乐骑机车 2.0.7 的尔雅投屏模块，和凯越 TCP 同一套报文，docs/vehicles/leqi.md）：
     * 按蓝牙名找仪表、蓝牙配网，按仪表的蓝牙特征选 TCP 或 UDP，按仪表 OK 里的横屏尺寸和帧率编码。
     * 编码照乐骑机车：系统默认编码器、4Mbps 恒定码率、关键帧间隔 5 秒、不指定档次，只在开始时要一次关键帧。
     * 640×352 只是握手前虚拟屏的初始尺寸。
     */
    val LEQI = VehicleProfile(
        id = "leqi", brand = GENERIC_BRAND, model = "乐骑机车通用",
        video = VideoSpec(
            width = 640, height = 352, fps = 30, bitrate = 4_000_000,
            h264Profile = VideoSpec.H264Profile.SYSTEM_DEFAULT,
            keyFrameRequestMs = 0, iFrameIntervalSec = 5, constantBitrate = true,
        ),
        link = LinkSpec.LeqiBle,
        protocol = ProtocolSpec.Leqi(),
        // 乐骑机车：画面断了就全部释放，200ms 后从头连接，不设次数上限
        reconnect = RetrySpec(backoffMs = listOf(200), maxAttempts = Int.MAX_VALUE, relink = true),
        status = VehicleProfile.Status.PORTED_UNTESTED,
        doc = "docs/vehicles/leqi.md",
    )

    /** 已并入 [EASYRIDE] 的 450RR 高性能版。 */
    const val KOVE_450RR_HP_ID = "kove-450rr-hp"

    /** 旧车型只在读保存记录时迁移，车型列表不再重复显示。 */
    fun currentId(id: String): String = when (id) {
        "kove-450r-thinkerride", "kove-450-rally", "kove-525x-2022", "kove-800x-thinkerride" -> THINKER_RIDE.id
        // 亿连骑行的仪表（蓝牙配网），绑定的蓝牙地址照旧可用
        "kove-450rr-man-island-1", "kove-450r-2024" -> EASYRIDE.id
        // 原来按 Wi‑Fi 直连绑定，绑定信息在 SavedVehicleJson 里改写成扫码直连的格式
        KOVE_450RR_HP_ID -> EASYRIDE.id
        else -> id
    }

    fun legacyShape(id: String): Int? = if (id == "kove-800x-thinkerride") 6 else null

    /**
     * 九号（CarWithin 4e2ebf2 `NINEBOT_JPEG` / `NINEBOT_FIVE` / `NINEBOT_SEVEN`）：手机加入仪表的 Wi‑Fi 直连组，往仪表推 UDP。
     * 仪表要先进入投屏模式（CarWithin 用九号出行的投屏导航或车辆蓝牙唤醒；MotoDeck 没有移植车辆蓝牙，见 docs/vehicles/ninebot-family.md）。
     * 直连名规则来自 CarWithin `DeviceCatalog`，整体匹配；`9c4h` 区分大小写，`c7` / `082g` 不区分。
     */
    private const val NINEBOT_HINT = "让仪表进入投屏模式（可在九号出行 App 里开启投屏导航，之后把它留在后台）"
    private const val NINEBOT_43_PEER = "DIRECT-9c4h[A-Za-z0-9]{4,16}"

    private fun ninebot(
        id: String, model: String, video: VideoSpec, link: LinkSpec.ClusterWifi, mode: NinebotParams.Mode, screenInch: Float,
        reconnect: RetrySpec = RetrySpec(),
    ) = VehicleProfile(
        id = id, brand = "九号", model = model, video = video, link = link,
        protocol = ProtocolSpec.Ninebot(NinebotParams(mode)),
        status = VehicleProfile.Status.PORTED_UNTESTED,
        doc = "docs/vehicles/$id.md", screenInch = screenInch, reconnect = reconnect,
    )

    val NINEBOT_43 = ninebot(
        "ninebot-4-3in", "4.3 寸仪表车型",
        VideoSpec(480, 272, 10, 1_500_000, codec = VideoSpec.Codec.JPEG, jpegQuality = 80),
        LinkSpec.ClusterWifi(Regex("^$NINEBOT_43_PEER$"), prepareHint = NINEBOT_HINT),
        NinebotParams.Mode.JPEG_RTP, 4.3f,
        // 每次握手最多等 30 秒仪表回应；默认 5 次重试要等三分多钟才报失败，只重试 1 次
        reconnect = RetrySpec(maxAttempts = 1),
    )
    val NINEBOT_5 = ninebot(
        // CarWithin 预设 20fps，但实际用设置里的帧率（默认 60）压到 30 以内，即 30fps
        "ninebot-5in", "5 寸仪表车型", VideoSpec(848, 480, 30, 2_000_000),
        LinkSpec.ClusterWifi(
            Regex("^(?:$NINEBOT_43_PEER|(?i:(?:DIRECT-)?c7[A-Za-z0-9]+|DIRECT-082g[A-Za-z0-9]{8}))$"),
            prepareHint = NINEBOT_HINT,
        ),
        NinebotParams.Mode.H264_RTP, 5f,
    )
    val NINEBOT_7 = ninebot(
        "ninebot-7in", "7 寸仪表车型", VideoSpec(1024, 600, 25, 2_000_000),
        // 规则很宽（任何 DIRECT- 加 8 位字母数字），不自动连，由用户核对后自己点
        LinkSpec.ClusterWifi(Regex("^DIRECT-[A-Za-z0-9]{8}$"), prepareHint = NINEBOT_HINT, autoConnect = false),
        NinebotParams.Mode.H264_KCP, 7f,
    )

    /**
     * 首驱（CarWithin 4e2ebf2 `SHOUQU_43` / `SHOUQU_FIVE` / `SHOUQU_FIVE_JPEG` / `SHOUQU_62`，全部「实验」）：
     * 手机连仪表热点或加入仪表的 Wi‑Fi 直连（CarWithin `usesNamedAp`，名称 `WJMT_…`，5 寸 H.264 还认 `SQ_` 加十六进制），
     * 向仪表 10930 发投屏请求，仪表再回连手机。四款只差画面方式和允许的尺寸，见 docs/vehicles/shouqu-family.md。
     * 5 寸 H.264 和 5 寸 JPEG 是同一块仪表的两个实验档，CarWithin 两个都保留，这里也都列出。
     */
    private const val SHOUQU_HINT = "在仪表上打开手机投屏页面"
    private const val SHOUQU_PEER = "(?:DIRECT-)?WJMT_.+"
    private val SHOUQU_LINK = LinkSpec.ClusterWifi(
        Regex("(?i)^$SHOUQU_PEER$"), LinkSpec.ClusterWifi.Hotspot(ssidHint = "WJMT_xxxx"), prepareHint = SHOUQU_HINT,
    )

    private fun shouqu(id: String, model: String, video: VideoSpec, link: LinkSpec.ClusterWifi, params: ShouquParams, screenInch: Float) =
        VehicleProfile(
            id = id, brand = "首驱", model = model, video = video, link = link,
            protocol = ProtocolSpec.Shouqu(params),
            status = VehicleProfile.Status.PORTED_UNTESTED,
            doc = "docs/vehicles/$id.md", screenInch = screenInch,
            // 一次握手最长要等约 40 秒（投屏请求 4 次 + 回连 20 秒）；默认 5 次重试要好几分钟才报失败，只重试 1 次
            reconnect = RetrySpec(maxAttempts = 1),
        )

    /** CarWithin `shouqu43()` / `shouqu5Jpeg()`：JPEG 质量 65，一帧不超过 40KB。 */
    private fun shouquJpeg(width: Int, height: Int) =
        VideoSpec(width, height, 5, 1_500_000, codec = VideoSpec.Codec.JPEG, jpegQuality = 65, jpegMaxBytes = 40 * 1024)

    val SHOUQU_43 = shouqu(
        "shouqu-4-3in", "4.3 寸仪表车型", shouquJpeg(480, 208), SHOUQU_LINK,
        ShouquParams(ShouquParams.Mode.JPEG_PULL, heights = 208..208, verifyViewIdentity = true), 4.3f,
    )
    val SHOUQU_5 = shouqu(
        // CarWithin `shouquSq(800,432)`：宽 800 时码率只有 320kbps
        "shouqu-5in", "5 寸仪表车型（H.264）", VideoSpec(800, 432, 20, 320_000),
        SHOUQU_LINK.copy(
            namePattern = Regex("(?i)^(?:$SHOUQU_PEER|(?:DIRECT-)?SQ_[0-9A-F]{4,16})$"),
            hotspot = LinkSpec.ClusterWifi.Hotspot(ssidHint = "WJMT_xxxx 或 SQ_xxxx"),
        ),
        ShouquParams(ShouquParams.Mode.H264_PULL, heights = 432..432), 5f,
    )
    val SHOUQU_5_JPEG = shouqu(
        // 仪表上报的高在 400~480 之间都接受，以上报为准
        "shouqu-5in-jpeg", "5 寸仪表车型（JPEG）", shouquJpeg(800, 480), SHOUQU_LINK,
        ShouquParams(ShouquParams.Mode.JPEG_PULL, heights = 400..480), 5f,
    )
    val SHOUQU_62 = shouqu(
        // 仪表报 1024×512 或 1024×544 都见过；CarWithin 接受 480~576，以上报为准
        "shouqu-6-2in", "6.2 寸仪表车型", VideoSpec(1024, 512, 20, 2_000_000), SHOUQU_LINK,
        ShouquParams(ShouquParams.Mode.H264_PUSH, heights = 480..576), 6.2f,
    )

    /**
     * Yunmo（CarWithin 4e2ebf2 `KOVE_625X` / `MORINI_XCAPE_1200`，`StreamProfile.yunmo()`，移植自 MOTO-HUB）：
     * 手机连仪表 TCP 8200 推 JPEG（10fps、质量 80），仪表逐张确认（见 docs/vehicles/yunmo-family.md）。
     * 连接方式照 CarWithin：任意名字的 Wi‑Fi 直连设备（`matches()` 只要求名字非空，所以列出全部由用户选），或网关 192.168.4.1 的仪表热点。
     */
    private fun yunmo(id: String, brand: String, model: String, width: Int, height: Int) = VehicleProfile(
        id = id, brand = brand, model = model,
        video = VideoSpec(width, height, 10, 1_500_000, codec = VideoSpec.Codec.JPEG, jpegQuality = 80),
        link = LinkSpec.ClusterWifi(
            namePattern = null,
            hotspot = LinkSpec.ClusterWifi.Hotspot(gateway = "192.168.4.1"),
            prepareHint = "在仪表上打开互联页面",
        ),
        protocol = ProtocolSpec.Yunmo(YunmoParams()),
        status = VehicleProfile.Status.PORTED_UNTESTED,
        doc = "docs/vehicles/$id.md",
    )

    val KOVE_625X = yunmo("kove-625x", "凯越", "625X", 640, 480)
    val MORINI_X_CAPE_1200 = yunmo("morini-x-cape-1200", "摩托莫里尼", "X-Cape 1200", 1024, 464)

    /**
     * 凯越 TCP（CarWithin 4e2ebf2 `KOVE_450RR_MAN_ISLAND_2` / `KOVE_800X_HARD`，`Kove450RRConnection`，见 docs/vehicles/kove-tcp-family.md）：
     * 手机连仪表控制口 11113、视频口 11111，等仪表回 OK 后推 H.264（CarWithin 对这两款用 Main 档）。
     * 连接方式照 CarWithin：任意名字的 Wi‑Fi 直连设备（由用户选），或网关 192.168.13.1 的仪表热点。
     */
    private fun koveTcp(
        id: String, model: String, video: VideoSpec, params: KoveTcpParams, prepareHint: String,
        reconnect: RetrySpec = RetrySpec(),
    ) = VehicleProfile(
        id = id, brand = "凯越", model = model, video = video,
        link = LinkSpec.ClusterWifi(
            namePattern = null,
            hotspot = LinkSpec.ClusterWifi.Hotspot(gateway = "192.168.13.1"),
            prepareHint = prepareHint,
        ),
        protocol = ProtocolSpec.KoveTcp(params),
        status = VehicleProfile.Status.PORTED_UNTESTED,
        doc = "docs/vehicles/$id.md",
        reconnect = reconnect,
    )

    // 注意：这是曼岛二代（凯越 TCP），不是曼岛一代（亿连蓝牙，并入 [EASYRIDE]）
    val KOVE_450RR_MAN_ISLAND_2 = koveTcp(
        "kove-450rr-man-island-2", "450RR 曼岛二代",
        VideoSpec(640, 352, 30, 2_000_000, h264Profile = VideoSpec.H264Profile.MAIN),
        KoveTcpParams(),
        prepareHint = LinkSpec.KoveBle.prepareHint,
    ).copy(link = LinkSpec.KoveBle, status = VehicleProfile.Status.VERIFIED)
    // 注意：这是 800X 硬汉（凯越 TCP），不是 800X（思骑仪表，[THINKER_RIDE]）
    val KOVE_800X_HARD = koveTcp(
        "kove-800x-hard", "800X 硬汉",
        VideoSpec(592, 800, 30, 2_500_000, h264Profile = VideoSpec.H264Profile.MAIN),
        KoveTcpParams(
            activate = true,
            negotiateTimeoutMs = 20_000,
            okCheck = KoveTcpParams.OkCheck.NONZERO_SIZE,
            packing = KoveTcpParams.Packing.WHOLE_ACCESS_UNIT,
            sizeReportMs = null,
            sizeReportFrames = 30,
            negotiateHint = "请在仪表上按 ESC 键进入投屏页（最多等 20 秒）",
        ),
        prepareHint = "连接后在仪表上按 ESC 键进入投屏页",
        // 每次握手最多等 20 秒骑手按键；默认 5 次重试要等很久才报失败，只重试 1 次
        reconnect = RetrySpec(maxAttempts = 1),
    )

    val all: List<VehicleProfile> = listOf(
        HONDA_NS150LA, HONDA_NWG150, HONDA_NS150GX, HONDA_NS125LA, ZONGSHEN_RT150E,
        CFMOTO_5, CFMOTO_62, CFMOTO_700MT, CFMOTO_800MT, CFMOTO_675SRR, CFMOTO_500SR, CFMOTO_800MTX,
        BENELLI_TRK, BENELLI_552X_2024, VOGE_DS800X, VOGE_SR150C,
        ZONTES_368E, ZONTES_368G, ZONTES_703RR, ZONTES_150D, QJ_SRT550,
        KOVE_625X, KOVE_450RR_MAN_ISLAND_2, KOVE_800X_HARD,
        TAILING_43,
        ZEEHO_62, ZEEHO_AE5I_PRO, ZEEHO_SE_PLUS, ZEEHO_AE2_PRO, ZEEHO_AE4I_PRO_PLUS, ZEEHO_AE3, ZEEHO_AE6,
        QJ_SAI450,
        THINKER_RIDE, EASYRIDE, LEQI,
        NINEBOT_43, NINEBOT_5, NINEBOT_7,
        SHOUQU_43, SHOUQU_5, SHOUQU_5_JPEG, SHOUQU_62,
        MORINI_X_CAPE_1200,
    )

    fun byId(id: String?): VehicleProfile? = all.firstOrNull { it.id == id }
}
