// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.vehicle

import dev.motodeck.cluster.protocol.pxc.PxcVariant
import dev.motodeck.cluster.protocol.pxc.PxcVendorVariant
import dev.motodeck.cluster.protocol.shouqu.ShouquParams
import dev.motodeck.cluster.protocol.ninebot.NinebotParams
import dev.motodeck.cluster.protocol.thinkerride.ThinkerRideParams
import dev.motodeck.cluster.protocol.yunmo.YunmoParams
import dev.motodeck.cluster.protocol.kovetcp.KoveTcpParams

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
    /** 仪表尺寸（英寸），车型列表副标题用；不确定时留空，不猜。 */
    val screenInch: Float? = null,
    /** 仪表能否触摸或用按键操作虚拟屏（交互设计 7.4）。 */
    val clusterInput: Boolean = false,
    /** 画面推送断了、连接还在时自动重新握手的退避（交互设计 7.3、E14a）。 */
    val reconnect: RetrySpec = RetrySpec(),
) {
    val title get() = "$brand $model"

    /** 还没实车验证的车型在列表里标「实验」。 */
    val experimental get() = status != Status.VERIFIED

    /** 虚拟屏 = 仪表分辨率，不缩放（白皮书 6.2）。 */
    val virtualDisplay: DisplaySpec get() = DisplaySpec.forCluster(video.width, video.height, layoutDpi)

    enum class Status(val label: String) {
        PORTED_UNTESTED("已移植，待实车测试"),
        VERIFIED("实车验证通过"),
    }
}

/**
 * 重新握手的退避：第 n 次重试前等 backoffMs[n]（超出取最后一个），最多 [maxAttempts] 次。
 * 握手成功后画面连续推了 10 秒以上再断，次数才清零（`ClusterSession.STABLE_STREAM_MS`）。
 */
data class RetrySpec(val backoffMs: List<Long> = listOf(1000, 2000, 4000, 8000), val maxAttempts: Int = 5) {
    fun delayFor(attempt: Int): Long = backoffMs[minOf(attempt, backoffMs.size - 1)]
}

data class VideoSpec(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    val h264Profile: H264Profile = H264Profile.BASELINE,
    /** 每隔多久主动要一个关键帧，便于仪表中途接入或丢帧后恢复（只对 H.264 有意义）。 */
    val keyFrameRequestMs: Long = 500,
    /** 仪表收什么格式的画面；协议实现按这个格式收发，不自己判断。 */
    val codec: Codec = Codec.H264,
    /** JPEG 质量（30~95），只在 [codec] 为 JPEG 时用。 */
    val jpegQuality: Int = 80,
    /**
     * JPEG 一帧的上限（字节）；超过时依次降到质量 50 / 35 / 20 重压，还超过就丢掉这一帧（CarWithin 首驱的做法）。
     * null 表示不限。
     */
    val jpegMaxBytes: Int? = null,
) {
    enum class H264Profile { BASELINE, MAIN }

    enum class Codec {
        /** Annex-B H.264，每帧 4 字节起始码；关键帧前带 SPS/PPS。 */
        H264,
        /** 每帧一张完整的 JPEG（FFD8 … FFD9），没有帧间依赖。 */
        JPEG,
    }
}

data class DisplaySpec(val width: Int, val height: Int, val dpi: Int) {
    /** 按 dp 算的最短边；≥ [LANDSCAPE_MAP_DP] 时高德用平板横屏布局（见 [forCluster]）。 */
    val smallestWidthDp: Int get() = minOf(width, height) * 160 / dpi

    companion object {
        /** 系统意义上的大屏（Android 16 起横屏铺满兼容开关的生效范围）。 */
        const val LARGE_SCREEN_DP = 600
        /**
         * 高德用横屏布局所需的最短边。实测（2026-12-09，小米 17 Pro / Android 17，开着兼容开关）：
         * 新启动的高德在最短边 ≤ 678dp 时竖屏加黑边，≥ 686dp 时横屏铺满；只在进程启动时判断一次，之后调尺寸不变。
         * 取 720 留余量。600 不够：系统并没有在 600dp 的虚拟屏上忽略高德的竖屏要求。
         */
        const val LANDSCAPE_MAP_DP = 720
        /**
         * 打破 1.22 竖条 letterbox 死锁的瞬时脉冲目标 dp（白皮书 6.2）：
         * 720dp 屏被按 1.22 裁成竖条后只剩 590dp（< 686dp），高德不会主动解除竖屏；
         * 临时压低 dpi 让最短边 ≥ 880dp（880 / 1.22 = 721dp > 686dp），高德立即解锁横屏铺满，
         * 随后调回原 dpi 仍保持横屏、字号不缩水。
         */
        const val LETTERBOX_BREAKOUT_DP = 880
        /** 瞬时破局脉冲允许的最低 dpi（首驱 4.3 寸 480×208 达到 880dp 需要 37dpi），与守护进程一致。 */
        const val PULSE_MIN_DPI = 32
        const val PHONE_DP = 360
        /**
         * 下限只防误填。原为 60：首驱 4.3 寸 480×208 按规则要 46dpi，被抬到 60 后最短边只剩 554dp，
         * 高德竖屏加白边（2026-12-09 实测）。守护进程的检查与此一致。
         */
        const val MIN_DPI = 40
        const val MAX_DPI = 480

        /**
         * 虚拟屏规则（所有车型统一）：尺寸 = 仪表分辨率；dpi 自动算——
         * 横屏仪表取让最短边刚好 ≥ [LANDSCAPE_MAP_DP] 的最大 dpi（高德能横屏，字在此前提下尽量大）；
         * 竖屏仪表按手机布局，最短边约 360dp。[override] 非空时直接用它。
         */
        fun forCluster(width: Int, height: Int, override: Int? = null): DisplaySpec {
            val dpi = override ?: if (width >= height) {
                minOf(width, height) * 160 / LANDSCAPE_MAP_DP
            } else {
                width * 160 / PHONE_DP
            }
            return DisplaySpec(width, height, dpi.coerceIn(MIN_DPI, MAX_DPI))
        }

        /** 计算用于打破横屏虚拟屏竖条 letterbox 的临时 dpi；竖屏或当前 dpi 已足够低时返回 null。 */
        fun breakoutDpi(width: Int, height: Int, currentDpi: Int): Int? {
            if (width < height) return null
            val target = (minOf(width, height) * 160 / LETTERBOX_BREAKOUT_DP).coerceIn(PULSE_MIN_DPI, MAX_DPI)
            return target.takeIf { it < currentDpi }
        }
    }
}

/** 怎么找到仪表并建立网络。 */
sealed interface LinkSpec {
    /** 车型列表副标题里的连接方式。 */
    val label: String
    /** 连接前、断开后告诉用户在仪表上做什么（交互设计 7.3、E14b）。 */
    val prepareHint: String
    /**
     * 亿连 / CarbitLink 蓝牙配网：手机按蓝牙名或亿连服务 UUID 找到仪表，经 GATT 握手后
     * 手机建 5GHz Wi-Fi 直连组，把热点名和密码发给仪表，仪表连入后回报自己的 IP。
     */
    data class EasyConnBle(
        /** 这款车仪表的蓝牙广播名前缀。 */
        val namePrefixes: List<String>,
        /** 亿连方案通用的名称关键字。 */
        val nameKeywords: List<String> = listOf("CARBIT", "EASYCONN"),
        override val prepareHint: String = "在仪表上打开「连接设置 → WIFI连接」页面",
    ) : LinkSpec {
        override val label get() = "蓝牙 + Wi‑Fi 直连"
    }

    /**
     * 仪表自己开 Wi‑Fi（亿连 Wi‑Fi 族，CarWithin 的 P2P / AP 方式），手机去连它：
     * 默认是加入仪表的 Wi‑Fi 直连组（扫描 → 选仪表 → 系统弹窗确认）；[hotspot] 非空时也可以先在系统 Wi‑Fi 里连上仪表热点再连接。
     */
    data class ClusterWifi(
        /** 仪表 Wi‑Fi 直连设备名的规则（大小写按规则本身）；null 表示没有可靠规则，扫描时列出附近全部设备让用户选。 */
        val namePattern: Regex?,
        val hotspot: Hotspot? = null,
        /**
         * 附近只有一块符合规则的设备时是否直接连（体验约定 2）。规则太宽、可能认错别人设备的车型设成 false，
         * 让用户自己点，免得向陌生设备发 Wi‑Fi 直连邀请。
         */
        val autoConnect: Boolean = true,
        override val prepareHint: String = "在仪表上打开手机投屏（亿连）页面",
    ) : LinkSpec {
        override val label get() = if (hotspot != null) "Wi‑Fi 直连 / 热点" else "Wi‑Fi 直连"

        fun matchesName(name: String?): Boolean = name != null && namePattern?.containsMatchIn(name) == true

        data class Hotspot(
            /** 仪表热点的网关地址；null 表示不固定，只要求手机当前只连着一个 Wi‑Fi。 */
            val gateway: String? = null,
            /** 仪表热点名长什么样，只用于连接页提示（MotoDeck 不读 SSID）。 */
            val ssidHint: String? = null,
        )
    }

    /**
     * ThinkerRide（CarWithin 移植自 MOTO-HUB）：用户先在系统 Wi‑Fi 里连上仪表所在的 Wi‑Fi（仪表热点，名称不固定），
     * 连接页扫描并记住的是**仪表蓝牙**（按 ThinkerRide 服务 UUID 找）。网络就是手机当前的 Wi‑Fi，
     * 不要求默认路由、事先不知道仪表地址；蓝牙配对在协议握手里做（必须先在手机上监听好端口）。
     */
    data class ThinkerRide(
        override val prepareHint: String = "先在系统 Wi‑Fi 里连上仪表的热点，再在仪表上打开手机互联页面",
    ) : LinkSpec {
        override val label get() = "蓝牙 + 仪表热点"
    }
}

/** 用哪个协议族、带什么参数。 */
sealed interface ProtocolSpec {
    /** PXC 亿连（RV 投屏）分支。 */
    data class Pxc(val variant: PxcVariant) : ProtocolSpec

    /** PXC 厂商自家 App 分支（台铃 / 极核）。 */
    data class PxcVendor(val variant: PxcVendorVariant) : ProtocolSpec

    /** ThinkerRide（凯越 450R / 450 Rally / 800X 的仪表方案）：手机监听、仪表回连，手机推送 H.264。 */
    data class ThinkerRide(val params: ThinkerRideParams = ThinkerRideParams()) : ProtocolSpec

    /** 九号（4.3 / 5 / 7 寸）：手机加入仪表的 Wi‑Fi 直连组后往仪表推 UDP。 */
    data class Ninebot(val params: NinebotParams) : ProtocolSpec

    /** 首驱（JPEG 拉帧 / SQ H.264 拉帧 / H.264 推流），见 docs/vehicles/shouqu-family.md。 */
    data class Shouqu(val params: ShouquParams) : ProtocolSpec

    /** Yunmo（凯越 625X / 摩托莫里尼 X-Cape 1200，CarWithin 移植自 MOTO-HUB）：手机连仪表 TCP 8200，推 JPEG，仪表逐张确认。 */
    data class Yunmo(val params: YunmoParams = YunmoParams()) : ProtocolSpec

    /** 凯越 TCP（450RR 曼岛二代 / 800X 硬汉）：手机连仪表控制口 11113、视频口 11111，等 OK 后推 H.264 Main。 */
    data class KoveTcp(val params: KoveTcpParams = KoveTcpParams()) : ProtocolSpec
}
