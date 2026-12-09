// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.content.pm.ApplicationInfo
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.WindowInsets
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowCompat
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.motodeck.dock.QuickApps
import dev.motodeck.session.ProjectionService

private data class Candidate(val pkg: String, val label: String, val recommended: Boolean)

/** 添加快捷应用（交互设计第 6 节）：顶部推荐地图、音乐类，下面是全部已安装应用，可搜索、多选。 */
@Composable
fun AddAppsScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    val existing by QuickApps.apps.collectAsState()
    val all = remember {
        val pm = ctx.packageManager
        QuickApps.launchable(ctx).mapNotNull { pkg ->
            val info = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return@mapNotNull null
            val cat = info.category
            Candidate(pkg, info.loadLabel(pm).toString(), cat == ApplicationInfo.CATEGORY_MAPS || cat == ApplicationInfo.CATEGORY_AUDIO)
        }.sortedBy { it.label }
    }
    var query by remember { mutableStateOf("") }
    val picked = remember { mutableStateListOf<String>() }
    val room = QuickApps.MAX - existing.size
    val shown = all.filter { c -> existing.none { it.pkg == c.pkg } }
        .filter { query.isBlank() || it.label.contains(query, true) || it.pkg.contains(query, true) }
    val recommended = if (query.isBlank()) shown.filter { it.recommended } else emptyList()
    val others = shown.filterNot { it in recommended }

    Column(Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp)) {
        TopBar("添加快捷应用", onBack)
        if (room <= 0) {
            Text("快捷应用已满 ${QuickApps.MAX} 个，先移除一个", color = Moto.Yellow, modifier = Modifier.padding(vertical = 8.dp))
            return@Column
        }
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(bottom = 8.dp), placeholder = { Text("搜索应用") }, singleLine = true)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (recommended.isNotEmpty()) {
                item { Section("推荐") }
                items(recommended, key = { "r" + it.pkg }) { AppRow(it, picked, room) }
                item { Section("全部应用") }
            }
            items(others, key = { it.pkg }) { AppRow(it, picked, room) }
        }
        Button(
            onClick = { QuickApps.add(ctx, picked.toList()); onBack() }, enabled = picked.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().height(56.dp).padding(vertical = 4.dp), shape = RoundedCornerShape(14.dp),
        ) { Text(if (picked.isEmpty()) "选择要添加的应用" else "添加 ${picked.size} 个", fontSize = 16.sp) }
    }
}

@Composable
private fun Section(title: String) = Text(title, Modifier.padding(top = 12.dp, bottom = 4.dp), fontSize = 13.sp, color = Moto.TextDim)

@Composable
private fun AppRow(c: Candidate, picked: MutableList<String>, room: Int) {
    val ctx = LocalContext.current
    val checked = c.pkg in picked
    val canPick = checked || picked.size < room
    val toggle = { if (checked) picked.remove(c.pkg) else if (canPick) picked.add(c.pkg) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { toggle() }.padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp)) { AppIcons.get(ctx, c.pkg)?.let { Image(it, null, Modifier.fillMaxSize()) } }
        Spacer(Modifier.size(12.dp))
        Text(c.label, Modifier.weight(1f), fontSize = 15.sp)
        // Checkbox 自带 48dp 点击区域，勾选框比行右边缘缩进 12dp；往右挪 12dp 让它贴齐右边缘
        Checkbox(checked = checked, onCheckedChange = { toggle() }, enabled = canPick, modifier = Modifier.offset(x = 12.dp))
    }
}

/** 全屏虚拟屏（交互设计 5.4）：横过来铺满手机，顶部浮层只有「退出全屏」和「返回」。 */
@Composable
fun FullscreenScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    val display by ProjectionService.current.collectAsState()
    val activity = ctx as? android.app.Activity
    androidx.compose.runtime.DisposableEffect(Unit) {
        val old = activity?.requestedOrientation
        activity?.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        // 全屏时隐藏状态栏和导航栏（从边缘滑动临时呼出），不挡画面和按钮
        val bars = activity?.window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            bars?.show(WindowInsetsCompat.Type.systemBars())
            if (old != null) activity.requestedOrientation = old
        }
    }
    // 左边一列放按钮（避开挖孔），右边剩下的地方按比例放画面：按钮在画面外面，不挡应用
    Row(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
        val d = display
        Column(
            Modifier.fillMaxHeight().windowInsetsPadding(WindowInsets.displayCutout).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OverlayButton(OverlayIcon.COLLAPSE, onClick = onBack)
            if (d != null) OverlayButton(OverlayIcon.BACK, onClick = { d.back() })
        }
        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
            if (d == null) Text("没有虚拟屏", color = Moto.TextDim)
            else VdPreview(d, Modifier.aspectRatio(d.width.toFloat() / d.height, matchHeightConstraintsFirst = true))
        }
    }
}

