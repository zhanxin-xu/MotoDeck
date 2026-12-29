// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.motodeck.cluster.link.ClusterDevice
import dev.motodeck.cluster.link.EasyConnBinding
import dev.motodeck.cluster.link.EasyConnQr
import dev.motodeck.launch.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 扫亿连仪表的二维码，按码里写的连法连接。二维码只在手机上解析，不访问里面的网址；
 * 热点密码不进日志、Intent 或可恢复的界面状态。[openAtOnce] 时第一次显示就打开相机。
 */
@Composable
internal fun EasyConnQrOption(modelId: String, openAtOnce: Boolean, onDevice: (ClusterDevice) -> Unit, onBluetooth: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    val connect by rememberUpdatedState(onDevice)
    val bluetooth by rememberUpdatedState(onBluetooth)
    var pending by remember { mutableStateOf<EasyConnQr.Hotspot?>(null) }
    var keep by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf("") }
    val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@rememberLauncherForActivityResult
        hint = ""
        when (val target = EasyConnQr.parse(raw)) {
            is EasyConnQr.P2p -> { AppLog.i("亿连扫码：Wi‑Fi 直连"); connect(EasyConnBinding.device(target)) }
            is EasyConnQr.Hotspot -> { AppLog.i("亿连扫码：仪表热点"); keep = true; pending = target }
            is EasyConnQr.Ble -> { AppLog.i("亿连扫码：蓝牙配网"); bluetooth(target.mac) }
            is EasyConnQr.Rejected -> { AppLog.i("亿连扫码：${target.reason}"); hint = "${target.reason}。" }
        }
    }
    fun open() = scan.launch(
        ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt("将仪表上的二维码放入框内").setBeepEnabled(false),
    )
    var opened by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (openAtOnce && !opened) { opened = true; open() } }

    Button(onClick = ::open, Modifier.fillMaxWidth().height(52.dp), enabled = !busy, shape = RoundedCornerShape(14.dp)) { Text("扫描仪表二维码") }
    if (hint.isNotEmpty()) Text(hint, fontSize = 14.sp, color = Moto.Yellow)
    pending?.let { target ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("连接仪表热点") },
            text = {
                Column {
                    Text("请核对仪表上的热点名称：${target.ssid}\n接下来系统会弹窗询问，点「连接」。")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = keep, onCheckedChange = { keep = it })
                        Text("加密记住这个热点，下次不用再扫码")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    busy = true
                    scope.launch {
                        val device = withContext(Dispatchers.IO) { runCatching { EasyConnBinding.device(modelId, target, keep) }.getOrNull() }
                        busy = false
                        if (device == null) hint = "无法加密保存，请重新扫码并取消勾选记住热点。" else connect(device)
                    }
                }) { Text("连接") }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("取消") } },
        )
    }
}
