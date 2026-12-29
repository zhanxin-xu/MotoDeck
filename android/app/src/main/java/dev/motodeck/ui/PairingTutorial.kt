// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 图文配对教程，内容与仓库里的 docs/guide/pairing.md 一致，打包在 App 里，不联网也能看。
 * 截图直接取 docs/images/pairing/（build.gradle.kts 把它加进 assets），换截图只改那一处。
 */
@Composable
fun PairingTutorial(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    Column(
        Modifier.fillMaxSize().background(Moto.Bg).safeDrawingPadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TopBar("图文配对教程", onBack)
        Para("MotoDeck 靠手机自带的「无线调试」在后台拉起投屏服务，第一次使用时要和它配对一次，大约 1 分钟。覆盖安装不用重配；超过 7 天没启动过，系统可能会让配对失效，再配一次就好。")
        Para("截图来自小米 HyperOS。其他品牌的菜单位置和名字可能略有不同，按相近的名字找就行。", dim = true)

        Heading("开始前")
        Bullet("连上 Wi‑Fi：系统只在连着 Wi‑Fi 时才允许打开无线调试。")
        Bullet("已打开开发者选项：第 1 步「运行检查」会带你打开。")
        Bullet("允许 MotoDeck 通知：配对码要在 MotoDeck 的通知里输入。")

        Heading("1. 点「开始配对」")
        Shot("pair-1-start.png")
        Para("MotoDeck 会打开系统的开发者选项，同时在后台寻找系统的配对弹窗。")

        Heading("2. 点「无线调试」这几个字")
        Shot("pair-2-dev-options.png")
        Para("在开发者选项里往下找到「无线调试」，点这几个字进入它的页面。有的手机在这一行右边也有开关，只拨那个开关不够，一定要点进去。")

        Heading("3. 打开开关，点「使用配对码配对设备」")
        Shot("pair-3-wireless-debugging.png")
        Bullet("打开页面最上面的「无线调试」开关。第一次打开时系统会问是否允许在当前网络上无线调试，选「允许」。")
        Bullet("点「使用配对码配对设备」。小米叫「输入配对码配对设备」，其他手机的叫法也可能略有不同。")

        Heading("4. 弹窗别关")
        Shot("pair-4-code-dialog.png")
        Para("系统会弹出一个 6 位配对码。这个弹窗要一直开着：设置页面一离开前台（比如切回 MotoDeck 全屏），弹窗就会自己关掉，配对码也跟着作废。")

        Heading("5. 在通知里输入配对码")
        Para("下拉通知栏，找到 MotoDeck 的通知「已找到配对弹窗，请输入配对码」。")
        Shot("pair-6-notification-button.png")
        Para("「输入配对码」按钮收在通知里面，要点通知右边的箭头展开。小米会把同一个 App 的几条通知收成一组，可能要展开两次才能看到按钮。")
        Shot("pair-7-notification-input.png")
        Para("点「输入配对码」，填弹窗上的 6 位数字，点发送。配对成功后，通知会变成「配对成功，点此返回」，回到 MotoDeck 会自动进入下一步。")

        Heading("通知里输不了？用小窗输入")
        Para("有的手机通知里没有输入框，展开也找不到「输入配对码」。这时可以把 MotoDeck 开成小窗：")
        Shot("pair-8-small-window.png")
        Bullet("把 MotoDeck 开成小窗，或者和设置分屏。小窗的开法各品牌不同，一般是在最近任务里长按 App，或者从屏幕边缘的侧边栏拖出来。")
        Bullet("在设置里点「使用配对码配对设备」，让配对码弹窗一直开着。")
        Bullet("MotoDeck 处于小窗或分屏时，配对页最上面会出现输入框。对照弹窗上的 6 位数字输入，点「配对」。")
        Para("小米还可以先试试把通知样式改为「原生样式」（设置 → 通知与状态栏，或通知与控制中心 → 通知样式），改完通知里一般就有输入框了。", dim = true)

        Heading("常见问题")
        Question("通知一直是「正在找系统的配对弹窗…」")
        Para("这时通知里还没有输入框是正常的，要等 MotoDeck 找到弹窗。一直找不到时，依次试试：")
        Bullet("确认已经点进「无线调试」页面，并点了「使用配对码配对设备」，6 位配对码的弹窗还开着。")
        Bullet("把「无线调试」开关关掉再打开，再点一次「使用配对码配对设备」。")
        Bullet("允许 MotoDeck 在后台运行。很多手机会断开后台 App 的网络，MotoDeck 就找不到弹窗。vivo、OPPO 等手机还要在电池设置里允许 MotoDeck「后台高耗电」。")
        Question("提示「配对码不对」")
        Para("对照弹窗上的数字重新输入。弹窗关掉再打开后，配对码会变，要用新的。")
        Question("提示「连不上系统的配对弹窗」")
        Para("弹窗已经关了。回到设置重新点「使用配对码配对设备」，MotoDeck 会自动找到新弹窗，再输入新的配对码。")
        Question("配对完以后还要做什么？")
        Para("配对只需要做一次。之后每次投屏，MotoDeck 会用无线调试或 USB 调试在后台拉起投屏服务，投屏期间至少要开着其中一个。")
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun Heading(text: String) {
    Text(text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp))
}

@Composable
private fun Question(text: String) {
    Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
}

@Composable
private fun Para(text: String, dim: Boolean = false) {
    Text(text, fontSize = if (dim) 13.sp else 15.sp, color = if (dim) Moto.TextDim else Moto.Text)
}

@Composable
private fun Bullet(text: String) {
    Text("•  $text", fontSize = 15.sp)
}

/** 截图的边框：截图也是深色界面，不加框容易被当成真按钮。 */
private val SHOT_BORDER = Color(0xFF3A404A)

/** 教程截图：在后台线程解码，宽度不超过 360dp，居中，带细边框。 */
@Composable
private fun Shot(name: String) {
    val ctx = LocalContext.current
    val image by produceState<ImageBitmap?>(null, name) {
        value = withContext(Dispatchers.IO) {
            runCatching { ctx.assets.open(name).use { BitmapFactory.decodeStream(it)?.asImageBitmap() } }.getOrNull()
        }
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        image?.let {
            Image(
                it, contentDescription = null, contentScale = ContentScale.FillWidth,
                modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp)).border(1.dp, SHOT_BORDER, RoundedCornerShape(12.dp)),
            )
        }
    }
}
