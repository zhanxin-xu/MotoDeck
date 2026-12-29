// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.vehicle

import dev.motodeck.cluster.protocol.pxc.EasyRideOptions
import dev.motodeck.cluster.protocol.pxc.PxcVariant
import dev.motodeck.cluster.protocol.pxc.PxcVendorVariant
import dev.motodeck.cluster.protocol.shouqu.ShouquParams
import dev.motodeck.cluster.protocol.ninebot.NinebotParams
import dev.motodeck.cluster.protocol.thinkerride.ThinkerRideParams
import dev.motodeck.cluster.protocol.yunmo.YunmoParams
import dev.motodeck.cluster.protocol.kovetcp.KoveTcpParams
import dev.motodeck.cluster.protocol.leqi.LeqiParams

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
     * 手动指定仪表等效 dpi（见 [DisplaySpec.clusterDpi]，决定字号）；null 表示自动计算。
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
    /** 「显示区域」：用户在预览上调的，随车辆保存（[dev.motodeck.garage.SavedVehicle.insets]）；车型本身不带。 */
    val insets: ScreenInsets = ScreenInsets.NONE,
) {
    val title get() = "$brand $model"

    /** 仪表不报尺寸、要用户选的屏幕形状；协商时会报尺寸的协议为 null（界面据此决定显不显示形状选择）。 */
    val screenShapes: ScreenShapeOptions? get() = when (protocol) {
        is ProtocolSpec.ThinkerRide -> ScreenShapes.THINKER_RIDE
        else -> null
    }

    /** 用户选定的形状优先于车型默认尺寸；没选过（null）、不认得或协议不需要选时保持原样。 */
    fun withScreenShape(code: Int?): VehicleProfile {
        val shape = screenShapes?.byCode(code) ?: return this
        val chosen = when (protocol) {
            is ProtocolSpec.ThinkerRide -> protocol.copy(params = protocol.params.copy(manualScreen = shape.code))
            else -> protocol
        }
        return copy(video = video.copy(width = shape.width, height = shape.height, bitrate = shape.width * shape.height * 3), protocol = chosen)
    }

    /** 这台车在本机记过「仪表确认过激活」时，连接不等版本和激活结果（目前只有思骑需要，见 ThinkerRideSession）。 */
    fun withKnownActivated(known: Boolean): VehicleProfile {
        if (!known) return this
        return when (protocol) {
            is ProtocolSpec.ThinkerRide -> copy(protocol = protocol.copy(params = protocol.params.copy(knownActivated = true)))
            else -> this
        }
    }

    /** 还没实车验证的车型在列表里标「实验」。 */
    val experimental get() = status != Status.VERIFIED

    /** 虚拟屏 = 仪表分辨率，不缩放（白皮书 6.2）。 */
    val virtualDisplay: DisplaySpec get() = DisplaySpec.forCluster(video.width, video.height, layoutDpi, insets = insets)

    enum class Status(val label: String) {
        PORTED_UNTESTED("已移植，待实车测试"),
        VERIFIED("实车验证通过"),
    }
}

/**
 * 重新握手的退避：第 n 次重试前等 backoffMs[n]（超出取最后一个），最多 [maxAttempts] 次。
 * 握手成功后画面连续推了 10 秒以上再断，次数才清零（`ClusterSession.STABLE_STREAM_MS`）。
 */
data class RetrySpec(
    val backoffMs: List<Long> = listOf(1000, 2000, 4000, 8000),
    val maxAttempts: Int = 5,
    /**
     * true：画面断了（视频口断开、握手前蓝牙断开）就全部释放，等 [backoffMs] 第一项后从头连接（蓝牙配网 + 握手），
     * 不设次数上限，[ClusterProtocol.Fatal] 才结束。乐骑机车就是这样做的；false：保留连接，只重新握手 [maxAttempts] 次。
     */
    val relink: Boolean = false,
) {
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
    /** 编码器的关键帧间隔（秒，`KEY_I_FRAME_INTERVAL`）；只对非 ADAPTIVE 的 H.264 有意义。 */
    val iFrameIntervalSec: Int = 1,
    /** 是否要求编码器用恒定码率（CBR）；false 时不指定，由编码器决定。只对非 ADAPTIVE 的 H.264 有意义。 */
    val constantBitrate: Boolean = false,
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
    enum class H264Profile {
        BASELINE, MAIN, ADAPTIVE,
        /**
         * 系统默认的 AVC 编码器（`createEncoderByType`），只设码率、帧率、关键帧间隔和 [VideoSpec.constantBitrate]，
         * 不指定档次和级别；SPS、PPS 在输出格式确定时各交一次，之后编码器每段输出原样交出（乐骑机车的做法）。
         */
        SYSTEM_DEFAULT,
    }

    enum class Codec {
        /** Annex-B H.264，每帧 4 字节起始码；关键帧前带 SPS/PPS。 */
        H264,
        /** 每帧一张完整的 JPEG（FFD8 … FFD9），没有帧间依赖。 */
        JPEG,
    }
}

/**
 * 虚拟屏规格。[width]×[height]/[dpi] 是应用看到的屏幕（逻辑尺寸）；[outWidth]×[outHeight] 是送给仪表和预览的画面尺寸，
 * 两者不同时由 GPU 把整屏缩放过去（见 session.GlScaler）。[insets] 不为 0 时只画在输出画面中间的那块区域，四周是黑的。
 */
data class DisplaySpec(
    val width: Int,
    val height: Int,
    val dpi: Int,
    val outWidth: Int = width,
    val outHeight: Int = height,
    val insets: ScreenInsets = ScreenInsets.NONE,
) {
    /** 按 dp 算的最短边。 */
    val smallestWidthDp: Int get() = minOf(width, height) * 160 / dpi

    /** 横屏破局脉冲用的临时尺寸：dpi 不变，宽高对调；竖屏屏幕不需要，返回 null（白皮书 6.2）。 */
    fun breakoutPulseSize(): Pair<Int, Int>? = if (width > height) height to width else null

    /**
     * 从 [fromWidth]×[fromHeight] 改到本尺寸时实际交给系统的宽高，横屏时可能差一两个像素（比例不变，画面看不出）。
     *
     * 为什么：小米 17 Pro（Android 17）改虚拟屏尺寸时会用旧画面做切换动画；宽和高同向变化（一起变大，或都没变大）时，
     * 这张旧画面被画到手机主屏上闪约 0.2 秒。2026-12-22 用随机尺寸改 45 次，八种变化方向全部符合这条规律，
     * 高只差 1 像素也算（docs/validation/safe-area.md）。所以让高和宽反向变：变宽时不增高，不变宽时至少高 1 像素。
     * 差得多（超过 [MAX_NUDGE]）就按原尺寸改，宁可闪一下也不改变字号。竖屏没有测过，不处理。其他手机上没有影响。
     */
    fun resizeSizeFrom(fromWidth: Int, fromHeight: Int): Pair<Int, Int> {
        val asIs = width to height
        if (width <= height || fromWidth <= fromHeight || asIs == fromWidth to fromHeight) return asIs
        val wider = width > fromWidth
        if (wider != height > fromHeight) return asIs
        val h = if (wider) fromHeight else fromHeight + 1
        val w = Math.round(width.toDouble() * h / height).toInt()
        val ok = w <= MAX_SIDE && Math.abs(h - height) <= height * MAX_NUDGE && (w > fromWidth) != (h > fromHeight)
        return if (ok) w to h else asIs
    }

    companion object {
        /** 系统意义上的大屏：Android 16 起横屏铺满兼容开关只在最短边 ≥ 600dp 的屏上生效。 */
        const val LARGE_SCREEN_DP = 600
        /**
         * 横屏仪表的目标最短边。实测（2026-12-10，小米 17 Pro / Android 17）：
         * 526dp 时高德、百度横屏布局正常，字号与 CarWithin 跳转高德的观感接近；440dp 起高德横屏界面拥挤、文字被截断。
         * 低于 600dp 时高德冷启动或从手机切过来会先竖屏，由破局脉冲解开。
         */
        const val TARGET_SW_DP = 526
        /** 最短边低于它时高德横屏界面会拥挤（字号设置页提示用）。 */
        const val CROWDED_SW_DP = 440
        /** 竖屏仪表按手机布局，最短边约 360dp。 */
        const val PHONE_DP = 360
        /** 逻辑尺寸长边上限：GPU 纹理与守护进程都能接受的范围；超出时按比例缩小（最短边随之变小、字变大）。 */
        const val MAX_SIDE = 4096
        /** [resizeSizeFrom] 最多把尺寸改动多少（占原尺寸的比例）。 */
        private const val MAX_NUDGE = 0.02
        /** 「仪表等效 dpi」（车辆设置里的显示大小）的范围，只防误填。 */
        const val MIN_DPI = 40
        const val MAX_DPI = 480

        /**
         * 手机主屏当前的 dpi。虚拟屏固定用它：应用在手机与仪表之间移动、或仪表换比例时 dpi 都不变，
         * 高德就不会因为 dpi 变化重置页面（运行中改 dpi 会打乱布局、结束正在进行的导航，2026-12-10 实测）。
         * 由 Application 在启动和配置变化时更新。
         */
        @Volatile var hostDpi: Int = 480

        /**
         * 仪表等效 dpi：仪表分辨率下要多大 dpi 才有同样的最短边。车辆设置里「显示大小」调的就是它；
         * [override] 非空时直接用它。横屏按 [TARGET_SW_DP]，竖屏按 [PHONE_DP]。
         * 收过边（[insets]）时按剩下的区域算；横屏还是竖屏仍看整屏 [width]×[height]。
         */
        fun clusterDpi(width: Int, height: Int, override: Int? = null, insets: ScreenInsets = ScreenInsets.NONE): Int {
            val area = insets.area(width, height)
            return (override ?: if (width >= height) minOf(area.width, area.height) * 160 / TARGET_SW_DP else area.width * 160 / PHONE_DP)
                .coerceIn(MIN_DPI, MAX_DPI)
        }

        /**
         * 虚拟屏规则（所有车型统一）：dpi = 手机主屏 dpi（[host]），比例 = 仪表比例，
         * 最短边 dp 由 [clusterDpi] 决定；画面渲染完缩放到仪表分辨率送出。
         * 收过边（[insets]）时，比例和最短边都按剩下的区域算，输出尺寸仍是整屏。
         */
        fun forCluster(
            width: Int, height: Int, override: Int? = null, host: Int = hostDpi, insets: ScreenInsets = ScreenInsets.NONE,
        ): DisplaySpec {
            val area = insets.area(width, height)
            val shortSide = minOf(area.width, area.height)
            val swDp = shortSide * 160.0 / clusterDpi(width, height, override, insets)
            var shortPx = Math.round(swDp * host / 160).toInt()
            var longPx = Math.round(shortPx.toDouble() * maxOf(area.width, area.height) / shortSide).toInt()
            if (longPx > MAX_SIDE) {
                shortPx = (shortPx.toLong() * MAX_SIDE / longPx).toInt()
                longPx = MAX_SIDE
            }
            return if (area.width >= area.height) DisplaySpec(longPx, shortPx, host, width, height, insets)
            else DisplaySpec(shortPx, longPx, host, width, height, insets)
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
     * [qrFirst] 时先扫仪表上的二维码（按码里写的加入仪表热点或 Wi‑Fi 直连），蓝牙配网是第二个入口。
     */
    data class EasyConnBle(
        /** 这款车仪表的蓝牙广播名前缀。 */
        val namePrefixes: List<String>,
        /** 亿连方案通用的名称关键字。 */
        val nameKeywords: List<String> = listOf("CARBIT", "EASYCONN"),
        override val prepareHint: String = "在仪表上打开「连接设置 → WIFI连接」页面",
        val qrFirst: Boolean = false,
    ) : LinkSpec {
        override val label get() = if (qrFirst) "扫码或蓝牙 + Wi‑Fi" else "蓝牙 + Wi‑Fi 直连"
    }

    /** 凯越尔雅 GATT 配网，手机建立本地 Wi-Fi 并从仪表读取 TCP 目标地址。 */
    data object KoveBle : LinkSpec {
        override val label = "蓝牙配网 + Wi‑Fi"
        override val prepareHint = "退出凯越官方 App，在仪表上打开「连接设置 → WIFI连接」"
    }

    /**
     * 乐骑机车 App 的尔雅 GATT 配网（docs/vehicles/leqi.md）：按蓝牙名找仪表，读仪表要的连接方式，
     * 手机建 5GHz Wi‑Fi 直连组或本地热点，把热点名和密码写给仪表，再从仪表读它的 IP。
     */
    data object LeqiBle : LinkSpec {
        override val label = "蓝牙配网 + Wi‑Fi"
        override val prepareHint = "退出乐骑机车 App，打开仪表的手机互联页面"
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

    /** Wi‑Fi 负责视频，蓝牙单独配对。只有指定网络请求需要附近 Wi‑Fi 权限。 */
    data class ThinkerRide(
        val wifiOnly: Boolean = false,
        val requestWifi: Boolean = false,
    ) : LinkSpec {
        override val prepareHint get() = if (wifiOnly) "打开仪表互联页，扫码或手动连仪表热点"
            else "打开仪表互联页，选择仪表蓝牙。可先扫码指定热点，也可在配对时手动连热点"
        override val label get() = if (wifiOnly) "Wi‑Fi 连接 / 蓝牙辅助" else "蓝牙辅助 / Wi‑Fi 连接"
    }
}

/** 用哪个协议族、带什么参数。 */
sealed interface ProtocolSpec {
    /** PXC 亿连（RV 投屏）分支。 */
    data class Pxc(val variant: PxcVariant) : ProtocolSpec

    /** PXC 亿连骑行通用：回包按仪表上报的字段走，和亿连骑行 5.3.0 一致（docs/vehicles/easyride.md）。 */
    data class EasyRide(val options: EasyRideOptions = EasyRideOptions()) : ProtocolSpec

    /** PXC 厂商自家 App 分支（台铃 / 极核）。 */
    data class PxcVendor(val variant: PxcVendorVariant) : ProtocolSpec

    /** ThinkerRide：手机监听、仪表回连，手机推送 H.264。 */
    data class ThinkerRide(val params: ThinkerRideParams = ThinkerRideParams()) : ProtocolSpec

    /** 九号（4.3 / 5 / 7 寸）：手机加入仪表的 Wi‑Fi 直连组后往仪表推 UDP。 */
    data class Ninebot(val params: NinebotParams) : ProtocolSpec

    /** 首驱（JPEG 拉帧 / SQ H.264 拉帧 / H.264 推流），见 docs/vehicles/shouqu-family.md。 */
    data class Shouqu(val params: ShouquParams) : ProtocolSpec

    /** Yunmo（凯越 625X / 摩托莫里尼 X-Cape 1200，CarWithin 移植自 MOTO-HUB）：手机连仪表 TCP 8200，推 JPEG，仪表逐张确认。 */
    data class Yunmo(val params: YunmoParams = YunmoParams()) : ProtocolSpec

    /** 凯越 TCP（450RR 曼岛二代 / 800X 硬汉）：手机连仪表控制口 11113、视频口 11111，等 OK 后推 H.264 Main。 */
    data class KoveTcp(val params: KoveTcpParams = KoveTcpParams()) : ProtocolSpec

    /** 乐骑机车通用（尔雅方案，和凯越 TCP 同一套报文）：按仪表蓝牙特征选 TCP / UDP，等 OK 后按仪表上报的尺寸和帧率推 H.264。 */
    data class Leqi(val params: LeqiParams = LeqiParams()) : ProtocolSpec
}
