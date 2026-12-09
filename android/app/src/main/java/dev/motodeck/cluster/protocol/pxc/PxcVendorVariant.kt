// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.pxc

/**
 * PXC 厂商自家 App 分支（CarWithin `TailingConnection` 的非 EasyConn 路径：台铃 TL-DASH、极核）的参数。
 * 每个字段对应上游一个按车型的判断，按"行为"命名；各车取值与理由见 `docs/vehicles/pxc-vendor-family.md`。
 *
 * 和亿连分支（[PxcVariant]）的根本区别：这一支默认对每个请求回 `cmd+1`，没见过的命令直接判失败
 * （除非 [extendedControl]），授权请求 `0x103e0` 只回 `0x103e1`，没有 `0x201c0`。
 */
data class PxcVendorVariant(
    val wakePort: Int = 10930,
    val controlPort: Int = 10922,
    val mediaPort: Int = 10921,
    val videoPort: Int = 10920,
    /** 唤醒包的 `packageName` 和身份回包的 `package`。 */
    val hostPackage: String,
    /** 身份回包的 `versionCode`。 */
    val identityVersionCode: Int,
    /** 仪表在控制帧第 4 字段（id）填值；否则该字段必须为 0，否则判帧格式错（台铃）。唤醒回包同此。 */
    val instrumentTagsFrames: Boolean,
    /** 签 HUID 的 RSA 位数；1024 时 HUID 最长 117 字节，2048 时 245 字节。 */
    val identityKeyBits: Int,
    /** 仪表身份（`0x10010` 的 `HUName`）必须满足的规则。 */
    val huName: HuNameRule,
    /** 身份里必须带 `supportScreenMirroring: true`。 */
    val requireScreenMirroring: Boolean,
    /** 身份回包的 `supportH264IFrame`。 */
    val supportH264IFrame: Boolean,
    /** 身份回包的 `supportFunction`，null 表示不带。 */
    val supportFunction: Int?,
    /** 身份回包的 `supportFunctionEx`，null 表示不带。 */
    val supportFunctionEx: Int?,
    /** 身份回包带 `mirrorRequestReconnect: true`。 */
    val mirrorRequestReconnect: Boolean,
    /**
     * 新一代控制流程（CarWithin `usesNewZeehoMedia()`，上游几项行为总是一起出现，这里也不拆开）：
     * - 回包的 id 照抄请求的 id（否则一律 0）；
     * - 会话就绪还要等反向控制通道（P2C）建好；
     * - P2C 建好后，控制连接空闲时不限时等下一条，读到首字节后剩余部分 5 秒内读完（否则沿用 10 秒读超时）；
     * - 扩展通知 `0x103b0` 照常回 `cmd+1`、`0x103a0/0x10470/0x104a0/0x10020` 不回，没见过的命令只记日志；
     *   否则这些都判失败。
     */
    val extendedControl: Boolean,
    /** 对 `0x103b0/0x103a0/0x10470/0x104a0/0x10020` 一律回 `cmd+1`（带请求 id），优先于 [extendedControl] 的处理。 */
    val ackExtensionNotices: Boolean,
    /** 接受能力类消息 `0x10690/0x10780/0x103e0` 并回 `cmd+1`；否则判失败。 */
    val acceptCapabilityMessages: Boolean,
    /** P2C 通道（`0x20000`）建好后手机发什么。 */
    val reverseGreeting: ReverseGreeting,
    /** 媒体协商回包里的 encoder 字段。 */
    val mediaEncoder: Int,
    /** 媒体协商时接受什么尺寸、按什么尺寸编码。 */
    val mediaSize: MediaSize,
    /** 拉帧通道的请求和帧格式；要和车型的 `VideoSpec.codec` 一致。 */
    val pull: PullFormat,
    /** 正常停止时在 P2C 上发 `0x20590 {"control":0}` 交还控制（出错断开时不发）。 */
    val releaseControlOnClose: Boolean,
) {
    /** 仪表 `HUName` 的规则。用字符串存正则，配置能直接比较相等。 */
    sealed interface HuNameRule {
        fun accepts(peerName: String?, huName: String): Boolean

        /** 必须等于 [name]。 */
        data class Exact(val name: String) : HuNameRule {
            override fun accepts(peerName: String?, huName: String) = huName == name
        }

        /**
         * 所选 Wi‑Fi 直连设备名必须整体匹配 [peerPattern]，且 `HUName` 等于这个设备名或整体匹配 [aliasPattern]。
         * 设备主人的 MAC 和名字连接层已经核对过。
         */
        data class SameAsPeer(val peerPattern: String, val aliasPattern: String?) : HuNameRule {
            override fun accepts(peerName: String?, huName: String): Boolean {
                if (peerName == null || !Regex(peerPattern).matches(peerName)) return false
                return huName == peerName || (aliasPattern != null && Regex(aliasPattern).matches(huName))
            }
        }
    }

    enum class ReverseGreeting {
        /**
         * 每次收到 `0x20000` 都发（id 0）：`0x20490 {"status":0}`、`0x20020` 显示参数 mode 2、`0x20030` mode 1、
         * `0x20050`、`0x205a0 {"isMaskVisible":false}`；之后每 2 秒重发 `0x20030` 保活。不记为反向控制通道。
         */
        DASHBOARD,
        /** 只在第一次 `0x20000` 时：`0x20590 {"control":1}`（id 0），之后每 1 秒心跳 `0x70000000`（id 0）。 */
        MIRROR_CONTROL,
        /**
         * 只在第一次 `0x20000` 时，id 依次 1~6：`0x204c0 {"state":0,"msg":""}`、`0x20020` mode 2、`0x20030` mode 1、
         * `0x20050`、`0x205a0 {"isMaskVisible":false}`、`0x20590 {"control":1}`；之后每 2 秒心跳 `0x70000000`，id 从 7 递增。
         */
        MIRROR_CONTROL_FULL,
    }

    sealed interface MediaSize {
        /** 仪表报的 [width]×[height] 能否接受；[configured] 是车型配置的尺寸。 */
        fun accepts(width: Int, height: Int, configured: Pair<Int, Int>): Boolean

        /** 接受之后按什么尺寸编码（也就是媒体协商回包里的尺寸）。 */
        fun encodeSize(width: Int, height: Int, configured: Pair<Int, Int>): Pair<Int, Int>

        /** 仪表报的尺寸必须在 [accepted] 里（null 表示必须等于车型配置尺寸）；回包和编码一律用车型配置尺寸。 */
        data class Fixed(val accepted: List<Pair<Int, Int>>? = null) : MediaSize {
            override fun accepts(width: Int, height: Int, configured: Pair<Int, Int>) =
                (accepted ?: listOf(configured)).contains(width to height)

            override fun encodeSize(width: Int, height: Int, configured: Pair<Int, Int>) = configured
        }

        /**
         * 照仪表报的尺寸编码（宽高各向下取偶）。尺寸须在 [minWidth]~[maxWidth] × [minHeight]~[maxHeight] 内；
         * [landscapeEven] 时还要求宽 ≥ 高且宽高本身都是偶数。
         */
        data class Adaptive(
            val minWidth: Int,
            val minHeight: Int,
            val maxWidth: Int = 1920,
            val maxHeight: Int = 1080,
            val landscapeEven: Boolean = false,
        ) : MediaSize {
            override fun accepts(width: Int, height: Int, configured: Pair<Int, Int>) =
                width in minWidth..maxWidth && height in minHeight..maxHeight &&
                    (!landscapeEven || (width >= height && width % 2 == 0 && height % 2 == 0))

            override fun encodeSize(width: Int, height: Int, configured: Pair<Int, Int>) = (width and 1.inv()) to (height and 1.inv())
        }
    }

    enum class PullFormat {
        /** 仪表发配套帧 `0x72`（token 不限、无内容）要一帧，手机回 4 字节小端长度 + 整张 JPEG。 */
        JPEG,
        /** 仪表发恰好 8 字节 `72 00 00 00 00 00 00 00` 要一帧；手机第一帧前先发 8 个 0，之后每帧 4 字节小端长度 + Annex-B H.264。 */
        H264,
    }
}
