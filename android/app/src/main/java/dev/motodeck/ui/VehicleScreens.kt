// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.motodeck.cluster.vehicle.DisplaySpec
import dev.motodeck.cluster.vehicle.VehicleCatalog
import dev.motodeck.cluster.vehicle.VehicleEntry
import dev.motodeck.cluster.vehicle.VehicleProfile
import dev.motodeck.cluster.vehicle.Vehicles
import dev.motodeck.garage.Garage
import dev.motodeck.cluster.vehicle.LinkSpec
import dev.motodeck.cluster.vehicle.ScreenInsets
import dev.motodeck.cluster.vehicle.ProtocolSpec
import dev.motodeck.session.ProjectionService

/** 车型列表副标题：仪表尺寸（有才写）· 连接方式。 */
private fun VehicleProfile.subtitle() = listOfNotNull(screenInch?.let { "${it.toString().removeSuffix(".0")} 寸" }, link.label).joinToString(" · ")

/** B1 选车型（交互设计 4.7）：品牌 → 车型两级，搜索时直接列结果；顶部「接着添加」。 */
@Composable
fun SelectModelScreen(brand: String?, onBack: () -> Unit, onBrand: (String) -> Unit, onPick: (modelId: String, catalogBrand: String?) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val back = { if (query.isNotEmpty()) query = "" else onBack() }
    BackHandler(onBack = back)
    var notListed by remember { mutableStateOf(false) }
    val vehicles by Garage.vehicles.collectAsState()
    // 记下品牌入口：形状选择按它只列这个品牌的已知车型
    val pick = { entry: VehicleEntry -> Garage.rememberPick(entry.profile.id, entry.catalogBrand); onPick(entry.profile.id, entry.catalogBrand) }
    val lastPicked = Garage.lastPickedModel
    val resume = (listOfNotNull(lastPicked) + vehicles.map { it.modelId }).distinct().mapNotNull { Vehicles.byId(it) }

    Column(Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TopBar(brand?.let { "选车型 · $it" } ?: "选车型", back)
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), placeholder = { Text("搜索品牌或车型，如 450RR") }, singleLine = true)
        when {
            query.isNotBlank() -> {
                val hits = VehicleCatalog.search(query)
                if (hits.isEmpty()) Text("没有找到「$query」", color = Moto.TextDim)
                hits.forEach { ModelRow(it, showBrand = true) { pick(it) } }
            }
            brand != null -> {
                Link("‹ 全部品牌", onClick = onBack)
                VehicleCatalog.byBrand[brand].orEmpty().forEach { ModelRow(it, showBrand = false) { pick(it) } }
            }
            else -> {
                if (resume.isNotEmpty()) {
                    Text("接着添加", fontSize = 13.sp, color = Moto.TextDim)
                    resume.forEach { p ->
                        val entry = VehicleEntry(p)
                        ModelRow(entry, showBrand = true) {
                            // 「接着添加」沿用上次的品牌入口；已有车辆的车型按车型本身的品牌
                            val b = if (p.id == lastPicked) Garage.lastPickedBrand else entry.catalogBrand
                            Garage.rememberPick(p.id, b); onPick(p.id, b)
                        }
                    }
                    Text("全部品牌", fontSize = 13.sp, color = Moto.TextDim)
                }
                VehicleCatalog.byBrand.forEach { (b, models) ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Moto.Card).clickable { onBrand(b) }.padding(16.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(b, fontSize = 16.sp)
                            if (b == Vehicles.THINKER_RIDE.brand) {
                                Text(models.joinToString("、") { it.profile.model }, fontSize = 13.sp, color = Moto.TextDim)
                            }
                        }
                        Text("${models.size} 款 ›", Modifier.align(Alignment.CenterVertically), color = Moto.TextDim)
                    }
                }
            }
        }
        Link("我的车不在列表里", color = Moto.TextDim) { notListed = true }
    }
    if (notListed) AlertDialog(
        onDismissRequest = { notListed = false },
        title = { Text("暂不支持") },
        text = { Text("这款车的仪表还没有适配。虚拟屏仍然可以在手机上使用。") },
        confirmButton = { TextButton(onClick = { notListed = false }) { Text("知道了") } },
    )
}

@Composable
private fun ModelRow(entry: VehicleEntry, showBrand: Boolean, onClick: () -> Unit) {
    val v = entry.profile
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Moto.Card).clickable(onClick = onClick).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (showBrand) entry.title else v.model, fontSize = 16.sp, modifier = Modifier.weight(1f, fill = false))
                if (v.experimental) Text(if (v.link is LinkSpec.ThinkerRide) "（实验）" else "  实验", fontSize = 11.sp, color = Moto.Yellow)
            }
            Text(v.subtitle(), fontSize = 12.sp, color = Moto.TextDim)
            val hint = entry.referenceModels?.let { "参考车型 · $it" } ?: when {
                v.link is LinkSpec.ThinkerRide -> "适用于使用「思骑出行」App 投屏的仪表"
                v.protocol is ProtocolSpec.EasyRide -> "适用于使用「亿连骑行」App 蓝牙连接的仪表"
                v.protocol is ProtocolSpec.Leqi -> "适用于使用「乐骑机车」App 投屏的仪表"
                else -> null
            }
            if (hint != null) Text(hint, Modifier.padding(top = 4.dp), fontSize = 12.sp, lineHeight = 18.sp, color = Moto.TextDim)
        }
        Text("›", color = Moto.TextDim, fontSize = 18.sp)
    }
}

/** 车辆设置（交互设计 7.1）：名称、车型、绑定的仪表、显示大小（高级）、删除。 */
@Composable
fun VehicleSettingsScreen(id: String, open: (Page) -> Unit, onBack: () -> Unit) {
    val vehicles by Garage.vehicles.collectAsState()
    val v = vehicles.firstOrNull { it.id == id } ?: return Column(Modifier.safeDrawingPadding().padding(16.dp)) {
        BackHandler(onBack = onBack); Text("这台车已删除"); Link("返回", onClick = onBack)
    }
    var name by rememberSaveable(id) { mutableStateOf(v.name) }
    // 返回（顶部或系统返回键）时保存改过的名称
    val leave = { if (name.isNotBlank() && name.trim() != v.name) Garage.update(v.copy(name = name.trim())); onBack() }
    BackHandler(onBack = leave)
    var confirmDelete by remember { mutableStateOf(false) }
    val model = v.model
    val auto = model?.let { DisplaySpec.clusterDpi(it.video.width, it.video.height, it.layoutDpi, v.insets) }
    val shapes = model?.screenShapes
    var pickingShape by rememberSaveable(id) { mutableStateOf(false) }
    val cluster by ProjectionService.cluster.collectAsState()
    val currentId by Garage.currentId.collectAsState()
    val projecting = cluster != null && currentId == v.id
    if (shapes != null && pickingShape) {
        ScreenShapePicker(
            title = "屏幕形状", subtitle = v.name, options = shapes, selected = v.screenShape, brand = v.catalogBrand,
            footnote = if (projecting) "正在投屏，改了以后断开、重新连接仪表时生效。" else "改了以后下次连接仪表时生效。",
            onBack = { pickingShape = false },
            onPick = { Garage.update(v.copy(screenShape = it)); pickingShape = false },
        )
        return
    }

    Column(Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        TopBar("车辆设置", onBack = leave)
        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("名称") }, singleLine = true)
        Item("车型", model?.title ?: "${v.modelId}（已不受支持）")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (model?.link is LinkSpec.ThinkerRide) (if (v.device.isHotspot) "Wi‑Fi 连接" else "蓝牙辅助投屏") else "绑定的仪表", fontSize = 13.sp, color = Moto.TextDim)
                Text(v.deviceName, fontSize = 16.sp)
            }
            OutlinedButton(onClick = { open(Page.Connect(ConnectMode.Rebind(v.id))) }) { Text(if (model?.link is LinkSpec.ThinkerRide) "切换连接方式" else "重新绑定") }
        }
        if (shapes != null) {
            ScreenShapeRow(shapes.selected(v.screenShape), note = if (projecting) "改了以后重新连接仪表时生效" else "改了以后下次连接时生效") { pickingShape = true }
        }
        if (model?.link is LinkSpec.ThinkerRide && v.knownActivated) {
            Text("思骑激活：已记住这台车激活过，连接时不等仪表确认", fontSize = 13.sp, color = Moto.TextDim)
            Link("清除（下次连接重新等仪表确认）") { Garage.update(v.copy(knownActivated = false)) }
        }
        if (model != null && auto != null) {
            Text("显示大小（高级）", fontSize = 13.sp, color = Moto.TextDim)
            val dpi = v.layoutDpi ?: auto
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { Garage.update(v.copy(layoutDpi = (dpi - 8).coerceAtLeast(DisplaySpec.MIN_DPI))) }) { Text("字小一点") }
                Text("  ${dpi}dpi  ", fontSize = 15.sp)
                OutlinedButton(onClick = { Garage.update(v.copy(layoutDpi = (dpi + 8).coerceAtMost(DisplaySpec.MAX_DPI))) }) { Text("字大一点") }
            }
            val landscape = model.video.width >= model.video.height
            // 收过边时，字号和拥挤都按剩下的显示区域算
            val area = v.insets.area(model.video.width, model.video.height)
            val sw = minOf(area.width, area.height) * 160 / dpi
            Text(
                (if (v.layoutDpi == null) "自动（按${if (v.insets == ScreenInsets.NONE) "仪表" else "显示区域"} ${area.width}×${area.height} 算）。" else "已手动设置，自动值是 ${auto}dpi。") +
                    if (landscape && sw < DisplaySpec.CROWDED_SW_DP) "现在的字号下高德横屏界面会拥挤、文字被截断。" else "",
                fontSize = 12.sp, color = Moto.TextDim,
            )
            if (v.layoutDpi != null) Link("恢复自动") { Garage.update(v.copy(layoutDpi = null)) }
            Text("画面按手机的清晰度渲染，再缩放到仪表分辨率；下次连接时生效。", fontSize = 12.sp, color = Moto.TextDim)
        }
        Spacer(Modifier.height(12.dp))
        Link("删除这台车", color = Moto.Red) { confirmDelete = true }
    }
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("删除「${v.name}」？") },
        text = { Text("会忘掉绑定的仪表，以后要重新添加。") },
        confirmButton = { TextButton(onClick = {
            confirmDelete = false
            if (ProjectionService.cluster.value != null && Garage.currentId.value == v.id) work { ProjectionService.detachCluster() }
            Garage.delete(v.id); onBack()
        }) { Text("删除", color = Moto.Red) } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } },
    )
}

@Composable
private fun Item(label: String, value: String) = Column {
    Text(label, fontSize = 13.sp, color = Moto.TextDim)
    Text(value, fontSize = 16.sp)
}

/** 我的车辆（底部弹出，交互设计 7.2）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GarageSheet(onDismiss: () -> Unit, open: (Page) -> Unit) {
    val vehicles by Garage.vehicles.collectAsState()
    val currentId by Garage.currentId.collectAsState()
    var confirmSwitch by remember { mutableStateOf<String?>(null) }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Moto.Card) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("我的车辆", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            vehicles.sortedByDescending { it.lastConnected }.forEach { v ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .clickable {
                        if (v.id == currentId) {
                            open(Page.VehicleSettings(v.id))
                            return@clickable
                        }
                        if (ProjectionService.cluster.value != null) confirmSwitch = v.id else { Garage.select(v.id); onDismiss() }
                    }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (v.id == currentId) "✓" else "", Modifier.size(24.dp), color = Moto.Accent)
                    Column(Modifier.weight(1f)) {
                        Text(v.name, fontSize = 16.sp)
                        Text(v.model?.title ?: v.modelId, fontSize = 12.sp, color = Moto.TextDim)
                    }
                    Box(Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).clickable { open(Page.VehicleSettings(v.id)) },
                        contentAlignment = Alignment.CenterEnd) { Text("›", fontSize = 20.sp, color = Moto.TextDim) }
                }
            }
            Link("＋ 添加车辆") { open(Page.SelectModel()) }
            Spacer(Modifier.height(16.dp))
        }
    }
    confirmSwitch?.let { id ->
        AlertDialog(
            onDismissRequest = { confirmSwitch = null },
            title = { Text("切换车辆") },
            text = { Text("会先断开当前仪表。") },
            confirmButton = { TextButton(onClick = {
                confirmSwitch = null
                work { ProjectionService.detachCluster(); ProjectionService.clearLastEnd() }
                Garage.select(id); onDismiss()
            }) { Text("断开并切换") } },
            dismissButton = { TextButton(onClick = { confirmSwitch = null }) { Text("取消") } },
        )
    }
}
