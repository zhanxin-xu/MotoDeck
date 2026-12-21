// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.motodeck.cluster.vehicle.KnownModel
import dev.motodeck.cluster.vehicle.ScreenShape
import dev.motodeck.cluster.vehicle.ScreenShapeOptions
import dev.motodeck.cluster.vehicle.ShapeConfidence

/**
 * 选屏幕形状（仪表不报尺寸时，连接前和车辆设置里共用）：每档一张卡片，比例示意 + 尺寸 + 已知车型。
 * [brand] 非空时只列这个品牌的已知车型，为空时列全部并带品牌名。[selected] 为 null 表示没选过，勾选默认形状（就是不选时用的）。
 */
@Composable
internal fun ScreenShapePicker(
    title: String,
    subtitle: String,
    options: ScreenShapeOptions,
    selected: Int?,
    brand: String?,
    footnote: String,
    onBack: () -> Unit,
    onPick: (Int) -> Unit,
) {
    BackHandler(onBack = onBack)
    val current = options.selected(selected).code
    Column(
        Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TopBar(title, onBack)
        Text(subtitle, fontSize = 18.sp, fontWeight = FontWeight.Medium)
        Text("这类仪表不会告诉手机屏幕尺寸，请选和仪表屏幕一样的形状。不确定就先用默认，画面变形或方向不对时再换。", fontSize = 14.sp, color = Moto.TextDim)
        if (brand != null && options.models.none { it.brand == brand }) {
            Text("还没有「$brand」车型的形状资料，可以先用默认。", fontSize = 13.sp, color = Moto.TextDim)
        }
        // 品牌入口先只列这个品牌车型用到的形状，其余点开再看
        val featured = options.featured(brand, selected)
        var showAll by rememberSaveable { mutableStateOf(false) }
        for (shape in if (showAll) options.shapes else featured) {
            val chosen = shape.code == current
            val default = shape.code == options.defaultCode
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Moto.Card)
                    .border(1.5.dp, if (chosen) Moto.Accent else Color.Transparent, RoundedCornerShape(14.dp))
                    .clickable { onPick(shape.code) }.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ShapeGlyph(shape, highlight = chosen)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(shape.size, fontSize = 16.sp, color = Moto.Text)
                        Text("  ${shape.name}" + if (default) " · 默认" else "", fontSize = 13.sp, color = Moto.TextDim)
                    }
                    val models = options.knownModels(shape.code, brand)
                    if (models.isNotEmpty()) {
                        Text(models.label(showBrand = brand == null), fontSize = 12.sp, lineHeight = 17.sp, color = Moto.TextDim)
                    }
                }
                Box(Modifier.width(28.dp), contentAlignment = Alignment.CenterEnd) {
                    if (chosen) Text("✓", fontSize = 18.sp, color = Moto.Accent)
                }
            }
        }
        if (!showAll && featured.size < options.shapes.size) {
            Link("我的车不在上面？显示全部 ${options.shapes.size} 种尺寸") { showAll = true }
        }
        Text(confidenceNote(options) + footnote, fontSize = 12.sp, lineHeight = 18.sp, color = Moto.TextDim)
        Spacer(Modifier.height(8.dp))
    }
}

/** 页面底部解释车型后面的可信度标注；只说列表里实际出现的几种。 */
private fun confidenceNote(options: ScreenShapeOptions): String {
    val used = options.models.map { it.confidence }.toSet()
    if (used.isEmpty()) return ""
    val parts = listOfNotNull(
        "「${ShapeConfidence.PROJECT_TESTED.label}」指其他开源投屏项目在实车上按这个尺寸出过画面".takeIf { ShapeConfidence.PROJECT_TESTED in used },
        "「${ShapeConfidence.OWNER_REPORT.label}」来自车主描述".takeIf { ShapeConfidence.OWNER_REPORT in used },
        "「${ShapeConfidence.INFERRED.label}」没有实测".takeIf { ShapeConfidence.INFERRED in used },
    )
    val unverified = if (ShapeConfidence.VERIFIED !in used) "，都还没用 MotoDeck 实车确认" else ""
    return parts.joinToString("；") + unverified + "。"
}

/** 「450 Rally、800X（海外版） · 开源项目实测」：同一可信度的车型放一起，可信度写在后面。 */
private fun List<KnownModel>.label(showBrand: Boolean) = groupBy { it.confidence }.entries.joinToString("；") { (confidence, models) ->
    models.joinToString("、") { if (showBrand) it.title else it.model } + " · ${confidence.label}"
}

/** 屏幕比例示意：在 [box] 见方的格子里按宽高比画一个圆角框。 */
@Composable
internal fun ShapeGlyph(shape: ScreenShape, highlight: Boolean = false, box: Dp = 44.dp) {
    val inner = box - 4.dp
    val long = maxOf(shape.width, shape.height).toFloat()
    val color = if (highlight) Moto.Accent else Moto.TextDim
    Box(Modifier.size(box), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(inner * (shape.width / long), inner * (shape.height / long))
                .clip(RoundedCornerShape(3.dp))
                .background(if (highlight) Moto.Accent.copy(alpha = 0.18f) else Moto.CardHigh)
                .border(1.5.dp, color, RoundedCornerShape(3.dp)),
        )
    }
}

/** 车辆设置、连接方式页里的「屏幕形状」一行：示意 + 尺寸和名称 + 修改。 */
@Composable
internal fun ScreenShapeRow(shape: ScreenShape, note: String?, onChange: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Moto.Card).clickable(onClick = onChange)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ShapeGlyph(shape, box = 36.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("屏幕形状", fontSize = 13.sp, color = Moto.TextDim)
            Text("${shape.size} · ${shape.name}", fontSize = 16.sp)
            note?.let { Text(it, fontSize = 12.sp, color = Moto.TextDim) }
        }
        Text("修改 ›", color = Moto.Accent, fontSize = 14.sp)
    }
}
