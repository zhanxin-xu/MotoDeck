// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.pxc

/**
 * PXC 协议族的参数。每个字段对应 CarWithin `TailingConnection` 里一个按车型的判断，按"行为"命名；
 * 各车取值与理由写在 `docs/vehicles/` 的适配说明里（亿连 Wi‑Fi 族的共同部分见 `docs/vehicles/easyconn-family.md`）。
 * 只管亿连（CarbitLink）RV 投屏这一支；台铃 / 极核那一支（`auxiliary()`、`zeehoKeepalive()` 等）控制流程相反，
 * 参数见 [PxcVendorVariant]、实现见 [PxcVendorSession]。
 *
 * 带默认值的字段是移植亿连 Wi‑Fi 族时新增的，默认值等于 450RR 曼岛一代原有行为，保证它的配置和收发字节不变。
 */
data class PxcVariant(
    val wakePort: Int = 10930,
    val controlPort: Int = 10922,
    val mediaPort: Int = 10921,
    val videoPort: Int = 10920,
    /** 唤醒包和身份回包里的 `packageName` / `package`：仪表据此判断是哪个官方 App。 */
    val hostPackage: String,
    val wakePhoneType: String = "Android",
    val wakeAttempts: Int = 4,
    val wakeRetryDelayMs: Long = 1200,
    /** 唤醒失败时，如果仪表已经自己连上来并报了身份，就不再唤醒、直接继续（CarWithin `hondaWake()`）。 */
    val wakeOptionalOnceIdentified: Boolean = false,
    /** 签名 HUID 用的 RSA 位数；1024 时 HUID 最长 117 字节，2048 时 245 字节。 */
    val identityKeyBits: Int = 1024,
    val identityVersionCode: Int,
    val identityFingerprint: String,
    val identityBluetoothName: String,
    /** 身份回包里回显仪表报来的 `supportFunction`；否则填 [supportFunctionValue]。 */
    val echoSupportFunction: Boolean,
    /** 不回显时身份回包里的 `supportFunction`。 */
    val supportFunctionValue: Int = 0,
    /** 身份回包里的 `supportFunctionEx`，null 表示不带这个字段。 */
    val supportFunctionEx: Int?,
    /** 身份回包里的 `supportSyncCorrectTime`，null 表示不带这个字段。 */
    val supportSyncCorrectTime: Boolean? = null,
    /** 收到 `0x103e0` 授权请求时先回 `0x103e1`；否则只发 `0x201c0` 结果。 */
    val ackSerialCheck: Boolean = true,
    /** `0x201c0` 授权结果里的 `client_set`。 */
    val serialClientSet: String,
    /** `0x201c0` 走反向控制通道（P2C）；否则在收到 `0x103e0` 的通道上发。 */
    val serialResultOverReverseControl: Boolean,
    /** 反向控制通道就绪（`0x20000`）时发 `0x20020` 显示参数。 */
    val sendDisplayOnReverseReady: Boolean,
    /** 发显示参数前先发 `0x202d0`（id 4），显示参数用 id 8；否则显示参数用 id 0。 */
    val announceDisplayMode: Boolean = false,
    /** 反向控制通道上主动心跳 `0x70000000`（id 0）的间隔，0 表示不发。 */
    val reverseKeepaliveMs: Long,
    /**
     * 每条控制连接在收到第一条 `0x10000` 或 `0x20000` 后各自主动发心跳 `0x70000000`，id 从 1 递增；0 表示不发。
     * 与 [reverseKeepaliveMs] 不同：这个不分 C2P / P2C，每条连接一份。
     */
    val controlKeepaliveMs: Long = 0,
    /** 对 `0x10040/0x10430/0x103b0/0x104a0/0x10630` 回 `cmd+1`；否则不回。 */
    val replyExtendedNotifications: Boolean,
    /** 回应 `0x10450` 时间同步（含 `dateTime`）；否则不回。 */
    val timeSyncWithDateTime: Boolean,
    /** 回应 `0x10600` 二进制时间同步（45 字节，见 [PxcReplies.binaryTimeSync]）；否则不回。 */
    val replyBinaryTimeSync: Boolean = false,
    /** 对 `0x10200` 回不带内容的 `0x10201`；否则不回。 */
    val ackNotification10200: Boolean = false,
    /** 对未知请求回 `cmd+1`（奇数命令、`0x8…`/`0x6…` 高位、固定排除列表除外）；否则只记日志。 */
    val replyUnknownRequests: Boolean,
    /** 媒体协商（配套帧 `0x10`）回包里的 encoder 字段，null 表示照仪表请求（0 视为 2）。 */
    val mediaReplyEncoder: Int?,
    /** 媒体协商回包长度。 */
    val mediaReplyLength: MediaReplyLength,
    /** 媒体协商时接受的尺寸范围和对齐方式。 */
    val mediaGeometry: MediaGeometry = MediaGeometry.EVEN_UP_TO_1080,
    /** 媒体协商请求第 32 字节起是手机签过的 HUID（Base64），必须与本次身份交换签出的一致。 */
    val verifyMediaIdentityEcho: Boolean = false,
    /** 媒体协商回包后、首帧发出后，各在反向控制通道发一次 `0x201d0`（SWITCH_FRONT）。 */
    val switchFrontAfterMediaConfig: Boolean,
    val switchFrontAfterFirstFrame: Boolean,
    /** 第一帧之前先在拉帧通道写这么多个 0 字节。 */
    val firstFramePrefixBytes: Int = 0,
) {
    enum class MediaReplyLength {
        /** 一律 9 字节（第 9 字节 = 请求第 30 字节）。 */
        NINE,
        /** 第 9 字节非 0 时 9 字节，否则 8 字节。 */
        NINE_IF_SET,
        /** 一律 8 字节。 */
        EIGHT,
    }

    enum class MediaGeometry {
        /** 宽 240~1920、高 240~1080；宽向下取偶、高向上取偶。 */
        EVEN_UP_TO_1080,
        /** 宽高各 240~1920 且总像素不超过 1920×1080（允许竖屏高清）；宽高都向下对齐到 16。 */
        ALIGN16_PIXEL_LIMIT,
    }
}
