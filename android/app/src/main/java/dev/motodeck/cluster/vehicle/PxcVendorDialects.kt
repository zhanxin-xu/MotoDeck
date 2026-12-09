// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 参数来自 CarWithin（xmz28，AGPL-3.0）上游 4e2ebf2 + #271~#280 的 TailingConnection 非 EasyConn 路径、
// StreamProfile（isZeeho / adaptiveZeeho / usesNewZeehoMedia / acceptsMediaSize）与 DeviceCatalog。
package dev.motodeck.cluster.vehicle

import dev.motodeck.cluster.protocol.pxc.PxcVendorVariant
import dev.motodeck.cluster.protocol.pxc.PxcVendorVariant.HuNameRule
import dev.motodeck.cluster.protocol.pxc.PxcVendorVariant.MediaSize
import dev.motodeck.cluster.protocol.pxc.PxcVendorVariant.PullFormat
import dev.motodeck.cluster.protocol.pxc.PxcVendorVariant.ReverseGreeting

/**
 * PXC 厂商自家 App 分支（台铃 / 极核）的方言，纯配置。CarWithin 用 `Transport`（`TAILING_TCP`、`ZEEHO_TCP`、
 * `ZEEHO_SE_PLUS_TCP`、`ZEEHO_AE2_TCP`）加按宽高判断的 `usesNewZeehoMedia()` 区分；这里展开成 5 份完整参数，
 * "新一代"不再靠宽高推断而是显式写在方言里。每个字段的来源见 `docs/vehicles/pxc-vendor-family.md`。
 */
object PxcVendorDialects {
    /** 台铃仪表 Wi‑Fi 直连名（CarWithin `DeviceCatalog.tailingCandidate`）。 */
    const val TAILING_PEER = "TL-DASH-[A-Fa-f0-9]{6}"
    /** 极核仪表 Wi‑Fi 直连名（`DeviceCatalog.zeehoCandidate`）。 */
    const val ZEEHO_PEER = "ZEEHO-[A-Fa-f0-9]{6}"
    /** 极核仪表身份里可能报的另一种名字（`DeviceCatalog.matchesZeehoHuName`，实测 CFDL29-F200、CFDL29-F171）。 */
    const val ZEEHO_HU_ALIAS = "CFDL[0-9]{2}-[A-Fa-f0-9]{4}"

    /** 台铃 4.3 寸 TL-DASH-V2（CarWithin `TAILING_TCP`）：JPEG 逐帧拉取。 */
    val TAILING_DASH = PxcVendorVariant(
        hostPackage = EasyConnDialects.CARWITHIN_PACKAGE,
        identityVersionCode = EasyConnDialects.CARWITHIN_VERSION_CODE,
        instrumentTagsFrames = false,
        identityKeyBits = 1024,
        huName = HuNameRule.Exact("TL-DASH-V2"),
        requireScreenMirroring = false,
        supportH264IFrame = false,
        supportFunction = 128,
        supportFunctionEx = null,
        mirrorRequestReconnect = false,
        extendedControl = false,
        ackExtensionNotices = false,
        acceptCapabilityMessages = false,
        reverseGreeting = ReverseGreeting.DASHBOARD,
        mediaEncoder = 1,
        mediaSize = MediaSize.Fixed(),
        pull = PullFormat.JPEG,
        // 上游 finishMedia() 只在有反向控制通道时发，台铃从不记反向控制通道
        releaseControlOnClose = false,
    )

    /** 极核 6.2 寸老一代（`ZEEHO_TCP` 且 1024×480）：仪表报 1024×480 或 1024×488，一律按 1024×480 编码。 */
    val ZEEHO_LEGACY = PxcVendorVariant(
        hostPackage = EasyConnDialects.CARWITHIN_PACKAGE,
        identityVersionCode = EasyConnDialects.CARWITHIN_VERSION_CODE,
        instrumentTagsFrames = true,
        identityKeyBits = 1024,
        huName = HuNameRule.SameAsPeer(ZEEHO_PEER, ZEEHO_HU_ALIAS),
        requireScreenMirroring = true,
        supportH264IFrame = true,
        supportFunction = null,
        supportFunctionEx = 1073741952,
        mirrorRequestReconnect = false,
        extendedControl = false,
        ackExtensionNotices = false,
        acceptCapabilityMessages = true,
        reverseGreeting = ReverseGreeting.MIRROR_CONTROL,
        mediaEncoder = 2,
        mediaSize = MediaSize.Fixed(listOf(1024 to 480, 1024 to 488)),
        pull = PullFormat.H264,
        releaseControlOnClose = true,
    )

    /** 极核新一代、固定尺寸（`ZEEHO_TCP` 且 1024×600 / 2048×968 / 1600×770）：AE5i Pro、AE4i Pro+、AE6、AE3。仪表报的尺寸必须等于配置。 */
    val ZEEHO_FIXED = ZEEHO_LEGACY.copy(
        identityKeyBits = 2048,
        supportFunction = 128,
        supportFunctionEx = null,
        mirrorRequestReconnect = true,
        extendedControl = true,
        reverseGreeting = ReverseGreeting.MIRROR_CONTROL_FULL,
        mediaSize = MediaSize.Fixed(),
    )

    /** 极核 SE+ 5/5.5 寸（`ZEEHO_SE_PLUS_TCP`，钱江赛 450 / 骁 650 同）：照仪表报的尺寸编码，扩展通知一律回 `cmd+1`。 */
    val ZEEHO_SE_PLUS = ZEEHO_FIXED.copy(
        ackExtensionNotices = true,
        mediaSize = MediaSize.Adaptive(minWidth = 64, minHeight = 64, landscapeEven = true),
    )

    /** 极核 AE2 Pro 5 寸（`ZEEHO_AE2_TCP`）：照仪表报的尺寸编码（240~1920 × 240~1080）。 */
    val ZEEHO_AE2 = ZEEHO_FIXED.copy(
        mediaSize = MediaSize.Adaptive(minWidth = 240, minHeight = 240),
    )
}
