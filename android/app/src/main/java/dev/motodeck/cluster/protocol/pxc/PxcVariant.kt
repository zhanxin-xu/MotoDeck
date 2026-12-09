// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.pxc

/**
 * PXC 协议族的参数。每个字段对应 CarWithin `TailingConnection` 里一个按车型的判断，按"行为"命名；
 * 各车取值与理由写在 `docs/vehicles/` 的适配说明里。目前只覆盖亿连（CarbitLink）RV 投屏这一支，
 * 台铃 / 极核那一支（`auxiliary()`、`zeehoKeepalive()` 等）尚未移植。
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
    /** 签名 HUID 用的 RSA 位数；1024 时 HUID 最长 117 字节，2048 时 245 字节。 */
    val identityKeyBits: Int = 1024,
    val identityVersionCode: Int,
    val identityFingerprint: String,
    val identityBluetoothName: String,
    /** 身份回包里回显仪表报来的 `supportFunction`；否则填 0。 */
    val echoSupportFunction: Boolean,
    /** 身份回包里的 `supportFunctionEx`，null 表示不带这个字段。 */
    val supportFunctionEx: Int?,
    /** `0x201c0` 授权结果里的 `client_set`。 */
    val serialClientSet: String,
    /** `0x201c0` 走反向控制通道（P2C）；否则在收到 `0x103e0` 的通道上发。 */
    val serialResultOverReverseControl: Boolean,
    /** 反向控制通道就绪（`0x20000`）时发 `0x20020` 显示参数。 */
    val sendDisplayOnReverseReady: Boolean,
    /** 反向控制通道上主动心跳 `0x70000000` 的间隔，0 表示不发。 */
    val reverseKeepaliveMs: Long,
    /** 对 `0x10040/0x10430/0x103b0/0x104a0/0x10630` 回 `cmd+1`；否则不回。 */
    val replyExtendedNotifications: Boolean,
    /** 回应 `0x10450` 时间同步（含 `dateTime`）；否则不回。 */
    val timeSyncWithDateTime: Boolean,
    /** 对未知请求回 `cmd+1`（奇数命令、`0x8…`/`0x6…` 高位、固定排除列表除外）；否则只记日志。 */
    val replyUnknownRequests: Boolean,
    /** 媒体协商（配套帧 `0x10`）回包里的 encoder 字段，null 表示照仪表请求（0 视为 2）。 */
    val mediaReplyEncoder: Int?,
    /** 媒体协商回包第 9 字节非 0 时保留 9 字节；否则一律截成 8 字节。 */
    val keepMediaReplyTrailingByte: Boolean,
    /** 媒体协商回包后、首帧发出后，各在反向控制通道发一次 `0x201d0`（SWITCH_FRONT）。 */
    val switchFrontAfterMediaConfig: Boolean,
    val switchFrontAfterFirstFrame: Boolean,
)
