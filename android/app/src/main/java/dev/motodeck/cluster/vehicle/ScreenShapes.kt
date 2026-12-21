// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.vehicle

import dev.motodeck.cluster.protocol.thinkerride.ThinkerRideFrames

/**
 * 屏幕形状：仪表在协商时不报尺寸的协议（目前只有思骑），由用户在连接前选。
 * [code] 是协议里的形状编号，宽高取自协议层的编号表，这里只加名称和显示顺序。
 * 宽高是手机声明的编码尺寸，仪表自己缩放，不一定等于面板分辨率。
 * 以后「投屏画面留边避开仪表固定 UI」需要默认留边时，可以加在这里或 [KnownModel] 上（仪表自绘的条因车型而异）。
 */
data class ScreenShape(val code: Int, val width: Int, val height: Int, val name: String) {
    val size get() = "$width×$height"
}

/** 已知车型的形状数据可信到什么程度，界面上写在车型后面。 */
enum class ShapeConfidence(val label: String) {
    /** 用 MotoDeck 实车投屏确认过。 */
    VERIFIED("MotoDeck 实测"),
    /** 其他开源投屏项目按这个尺寸在实车上出过画面。 */
    PROJECT_TESTED("开源项目实测"),
    /** 车主描述或照片估算。 */
    OWNER_REPORT("车主反馈"),
    /** 没有实测，由同款仪表等间接资料推断。 */
    INFERRED("推断"),
}

/** 用某个形状的已知车型。[brand] 必须和选车型列表（[VehicleCatalog]）里的品牌逐字相同，按品牌入口过滤时才对得上。 */
data class KnownModel(
    val brand: String,
    val model: String,
    val shape: Int,
    /** 数据从哪来，写进适配说明，界面不显示。 */
    val source: String,
    val confidence: ShapeConfidence,
) {
    val title get() = "$brand $model"
}

/** 一个协议族的可选形状和已知车型（车辆配置，见 [VehicleProfile.screenShapes]）。 */
data class ScreenShapeOptions(
    /** 按显示顺序：横屏从宽到窄，再到竖屏。 */
    val shapes: List<ScreenShape>,
    /** 没选过时用的形状，等于车型配置的默认画面尺寸。 */
    val defaultCode: Int,
    val models: List<KnownModel>,
) {
    fun byCode(code: Int?): ScreenShape? = shapes.firstOrNull { it.code == code }

    /** 当前生效的形状：选过且认得就用它，否则是默认形状。 */
    fun selected(code: Int?): ScreenShape = byCode(code) ?: checkNotNull(byCode(defaultCode))

    /**
     * 某形状下的已知车型。[brand] 非空（从品牌入口建的车）时只列这个品牌的；
     * 为空（从通用入口建的车、旧车辆）时列全部。
     */
    fun knownModels(code: Int, brand: String?): List<KnownModel> =
        models.filter { it.shape == code && (brand == null || it.brand == brand) }

    /**
     * 先展示的形状：[brand] 有已知车型时只列这个品牌车型用到的形状，再加上默认形状和当前选中的（[selected]），
     * 其余收进「显示全部」；没有品牌或这个品牌没有资料时列全部。顺序同 [shapes]。
     */
    fun featured(brand: String?, selected: Int?): List<ScreenShape> {
        if (brand == null || models.none { it.brand == brand }) return shapes
        val codes = models.filter { it.brand == brand }.map { it.shape }.toSet() + defaultCode + selected(selected).code
        return shapes.filter { it.code in codes }
    }
}

object ScreenShapes {
    /** 思骑：仪表只报产品形态编号，屏幕尺寸在思骑服务器上（docs/vehicles/thinkerride-family.md「画面尺寸」）。 */
    val THINKER_RIDE = ScreenShapeOptions(
        shapes = listOf(
            0 to "横长 2∶1",
            7 to "横屏 约 17∶10",
            8 to "横屏 5∶3",
            3 to "横屏 5∶4",
            2 to "方形 / 圆屏 1∶1",
            1 to "竖屏 3∶5",
            6 to "竖屏 约 10∶17",
            4 to "竖长 1∶2",
        ).map { (code, name) ->
            val size = checkNotNull(ThinkerRideFrames.screenSize(code)) { "思骑没有形状 $code" }
            ScreenShape(code, size.width, size.height, name)
        },
        defaultCode = 0,
        // 来源与可信度见 docs/vehicles/thinkerride.md「屏幕形状」；只收能落到具体档位的车型，加车型只改这里
        models = listOf(
            KnownModel(
                "凯越", "450 Rally", 0,
                "goranche/kove-dash（2022 款、固件 SV=3.0.4）按 1280×640 实车出画，MOTO-HUB 同；西班牙进口商 2026 规格表：5 寸 TFT、可选 ThinkerRide",
                ShapeConfidence.PROJECT_TESTED,
            ),
            KnownModel(
                "凯越", "800X（海外版）", 6,
                "MapaX/KoveMirror、nakturk/kovemirror、Hatles/dashlink-kove 按 600×1024 实车出画；官方参数 7 寸竖屏。思骑给 800X 的形状编号未证实",
                ShapeConfidence.PROJECT_TESTED,
            ),
            KnownModel("凯越", "525X 22 款", 8, "车主反馈（issue #11，docs/validation/kove-525x-2022-thinkerride.md）", ShapeConfidence.OWNER_REPORT),
            KnownModel("凯越", "321RR 刀锋版 / 321RR‑S", 8, "哈罗摩托实拍称刀锋版与 525X 用相同的互联 TFT，没有实测", ShapeConfidence.INFERRED),
        ),
    )
}
