// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.vehicle

import dev.motodeck.cluster.protocol.pxc.PxcVariant

/**
 * 一款车的全部适配信息，纯数据（白皮书 13.5 原则 1）。协议、连接、编码各层只读这里的参数。
 * 每份配置在 `docs/vehicles/` 有一份适配说明，写明取值理由与来源。
 */
data class VehicleProfile(
    val id: String,
    val brand: String,
    val model: String,
    /** 仪表画面的预期规格；实际编码尺寸以仪表在握手里协商的为准。 */
    val video: VideoSpec,
    /**
     * 手动指定虚拟屏 dpi；null 表示按 [DisplaySpec.forCluster] 自动计算。
     * 只在自动值不合适时填（例如仪表很小、自动 dpi 太低字太小），并在适配说明里写明原因。
     */
    val layoutDpi: Int? = null,
    val link: LinkSpec,
    val protocol: ProtocolSpec,
    val status: Status,
    /** 适配说明，相对仓库根目录。 */
    val doc: String,
) {
    val title get() = "$brand $model"

    /** 虚拟屏 = 仪表分辨率，不缩放（白皮书 6.2）。 */
    val virtualDisplay: DisplaySpec get() = DisplaySpec.forCluster(video.width, video.height, layoutDpi)

    enum class Status(val label: String) {
        PORTED_UNTESTED("已移植，待实车测试"),
        VERIFIED("实车验证通过"),
    }
}

data class VideoSpec(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    val h264Profile: H264Profile = H264Profile.BASELINE,
    /** 每隔多久主动要一个关键帧，便于仪表中途接入或丢帧后恢复。 */
    val keyFrameRequestMs: Long = 500,
) {
    enum class H264Profile { BASELINE, MAIN }
}

data class DisplaySpec(val width: Int, val height: Int, val dpi: Int) {
    /** 按 dp 算的最短边；≥ 600 时系统把它当大屏，地图类应用用平板横屏布局。 */
    val smallestWidthDp: Int get() = minOf(width, height) * 160 / dpi

    companion object {
        const val LARGE_SCREEN_DP = 600
        const val PHONE_DP = 360
        const val MIN_DPI = 60
        const val MAX_DPI = 480

        /**
         * 虚拟屏规则（所有车型统一）：尺寸 = 仪表分辨率；dpi 自动算——
         * 横屏仪表取让最短边刚好 ≥ 600dp 的最大 dpi（大屏、字尽量大）；
         * 竖屏仪表按手机布局，最短边约 360dp。[override] 非空时直接用它。
         */
        fun forCluster(width: Int, height: Int, override: Int? = null): DisplaySpec {
            val dpi = override ?: if (width >= height) {
                minOf(width, height) * 160 / LARGE_SCREEN_DP
            } else {
                width * 160 / PHONE_DP
            }
            return DisplaySpec(width, height, dpi.coerceIn(MIN_DPI, MAX_DPI))
        }
    }
}

/** 怎么找到仪表并建立网络。 */
sealed interface LinkSpec {
    /**
     * 亿连 / CarbitLink 蓝牙配网：手机按蓝牙名或亿连服务 UUID 找到仪表，经 GATT 握手后
     * 手机建 5GHz Wi-Fi 直连组，把热点名和密码发给仪表，仪表连入后回报自己的 IP。
     */
    data class EasyConnBle(
        /** 这款车仪表的蓝牙广播名前缀。 */
        val namePrefixes: List<String>,
        /** 亿连方案通用的名称关键字。 */
        val nameKeywords: List<String> = listOf("CARBIT", "EASYCONN"),
    ) : LinkSpec
}

/** 用哪个协议族、带什么参数。 */
sealed interface ProtocolSpec {
    data class Pxc(val variant: PxcVariant) : ProtocolSpec
}
