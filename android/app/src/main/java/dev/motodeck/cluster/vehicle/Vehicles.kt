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
        // 按仪表原生分辨率建屏，不缩放；80dpi 让 sw = 704dp 属大屏，高德配合兼容开关为平板横屏布局
        virtualDisplay = DisplaySpec(width = 640, height = 352, dpi = 80),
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
                keepMediaReplyTrailingByte = true,
                switchFrontAfterMediaConfig = true,
                switchFrontAfterFirstFrame = true,
            ),
        ),
        status = VehicleProfile.Status.PORTED_UNTESTED,
        doc = "docs/vehicles/kove-450rr-man-island-1.md",
    )

    val all: List<VehicleProfile> = listOf(KOVE_450RR_MAN_ISLAND_1)

    fun byId(id: String?): VehicleProfile? = all.firstOrNull { it.id == id }
}
