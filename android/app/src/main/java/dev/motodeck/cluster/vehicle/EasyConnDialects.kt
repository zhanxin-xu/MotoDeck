// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 参数来自 CarWithin（xmz28，AGPL-3.0）上游 4e2ebf2 + #271~#280 的 TailingConnection 亿连路径与 StreamProfile。
package dev.motodeck.cluster.vehicle

import dev.motodeck.cluster.protocol.pxc.PxcVariant
import dev.motodeck.cluster.protocol.pxc.PxcVariant.MediaGeometry
import dev.motodeck.cluster.protocol.pxc.PxcVariant.MediaReplyLength

/**
 * 亿连 Wi‑Fi 族（仪表自己开 Wi‑Fi 的亿连车型）的 PXC 方言，纯配置。
 * CarWithin 用 `Transport` 枚举加 `hondaWake()`、`hondaTft()` 等判断区分它们；这里把每种方言的判断结果
 * 展开成一份完整的 [PxcVariant]，车型只引用方言、按需改个别字段。每个字段的来源见 `docs/vehicles/easyconn-family.md`。
 */
object EasyConnDialects {
    /**
     * CarWithin 自己的包名：通用亿连车型的仪表不校验包名，CarWithin 发的是它自己的，首次实车前保持一致。
     * 台铃 / 极核分支（[PxcVendorDialects]）同样发这个。
     */
    const val CARWITHIN_PACKAGE = "com.xmz28.carwithin"
    /** CarWithin 4e2ebf2 的 `BuildConfig.VERSION_CODE`。 */
    const val CARWITHIN_VERSION_CODE = 7
    const val EASYRIDE_PACKAGE = "net.easyconn.carman.easyride"
    const val SUNDIRO_HONDA_PACKAGE = "com.sundirohonda.app"

    /** 通用亿连（CarWithin `EASYCONN_TCP`）：春风、贝纳利、无极、升仕 368/703、钱江、凯越 450RR 高性能版等。 */
    val GENERIC = PxcVariant(
        hostPackage = CARWITHIN_PACKAGE,
        identityKeyBits = 2048,
        identityVersionCode = CARWITHIN_VERSION_CODE,
        identityFingerprint = "carwithin",
        identityBluetoothName = "CarWithin",
        echoSupportFunction = false,
        supportFunctionEx = null,
        serialClientSet = "easy_conn",
        serialResultOverReverseControl = false,
        sendDisplayOnReverseReady = false,
        reverseKeepaliveMs = 0,
        replyExtendedNotifications = false,
        timeSyncWithDateTime = false,
        replyUnknownRequests = false,
        mediaReplyEncoder = null,
        mediaReplyLength = MediaReplyLength.NINE,
        switchFrontAfterMediaConfig = false,
        switchFrontAfterFirstFrame = false,
    )

    /** 新大洲本田唤醒方言（CarWithin `NS150LA_TCP`，`hondaWake()`）：NS150LA、NWG150。 */
    val SUNDIRO_HONDA_LA = GENERIC.copy(
        hostPackage = SUNDIRO_HONDA_PACKAGE,
        wakeOptionalOnceIdentified = true,
        serialClientSet = "",
        ackSerialCheck = false,
        replyExtendedNotifications = true,
        timeSyncWithDateTime = true,
        mediaReplyEncoder = 3,
        mediaReplyLength = MediaReplyLength.EIGHT,
    )

    /** 新大洲本田唤醒方言的 GX 版（CarWithin `NS150GX_TCP`）：与 LA 版相比回 `0x103e1`、回未知请求、媒体回包照仪表请求。 */
    val SUNDIRO_HONDA_GX = SUNDIRO_HONDA_LA.copy(
        ackSerialCheck = true,
        replyUnknownRequests = true,
        mediaReplyEncoder = null,
        mediaReplyLength = MediaReplyLength.NINE,
    )

    /**
     * 亿连骑行 TFT 方言（CarWithin `hondaTft()`：`NS125LA_TCP`、`RT150E_TCP`）：身份模仿亿连骑行，
     * 媒体回包后发 SWITCH_FRONT。包名按车型不同，由车型配置填 [PxcVariant.hostPackage]。
     */
    val EASYRIDE_TFT = GENERIC.copy(
        identityVersionCode = 100,
        identityFingerprint = "1.0.0",
        echoSupportFunction = true,
        replyExtendedNotifications = true,
        timeSyncWithDateTime = true,
        replyUnknownRequests = true,
        mediaReplyEncoder = 3,
        mediaReplyLength = MediaReplyLength.NINE_IF_SET,
        switchFrontAfterMediaConfig = true,
    )

    /** 春风 800MT-X 方言（CarWithin `CFMOTO_800MTX_TCP`）：控制连接各自心跳、二进制时间同步、竖屏高清尺寸按 16 对齐。 */
    val CFMOTO_MTX = GENERIC.copy(
        supportFunctionValue = 128,
        supportSyncCorrectTime = false,
        controlKeepaliveMs = 2000,
        replyExtendedNotifications = true,
        timeSyncWithDateTime = true,
        replyBinaryTimeSync = true,
        replyUnknownRequests = true,
        mediaGeometry = MediaGeometry.ALIGN16_PIXEL_LIMIT,
    )

    /** 升仕 150D 方言（CarWithin `ZONTES_150D_TCP`）：iOS 唤醒、另一组媒体端口、媒体协商回显签名、首帧前 8 字节 0。 */
    val ZONTES_150D = GENERIC.copy(
        mediaPort = 10711,
        videoPort = 10710,
        hostPackage = EASYRIDE_PACKAGE,
        wakePhoneType = "iOS",
        sendDisplayOnReverseReady = true,
        announceDisplayMode = true,
        ackNotification10200 = true,
        timeSyncWithDateTime = true,
        mediaReplyEncoder = 2,
        mediaReplyLength = MediaReplyLength.EIGHT,
        verifyMediaIdentityEcho = true,
        firstFramePrefixBytes = 8,
    )
}
