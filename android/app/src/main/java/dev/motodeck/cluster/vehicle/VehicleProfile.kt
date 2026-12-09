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
    /** 给这台仪表建的虚拟屏：与仪表同宽高比，dpi 决定 App 的布局。 */
    val virtualDisplay: DisplaySpec,
    val link: LinkSpec,
    val protocol: ProtocolSpec,
    val status: Status,
    /** 适配说明，相对仓库根目录。 */
    val doc: String,
) {
    val title get() = "$brand $model"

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

data class DisplaySpec(val width: Int, val height: Int, val dpi: Int)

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
