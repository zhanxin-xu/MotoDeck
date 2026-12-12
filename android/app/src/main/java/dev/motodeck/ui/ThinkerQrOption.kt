// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.Manifest
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.motodeck.cluster.protocol.thinkerride.ThinkerHotspot
import dev.motodeck.cluster.protocol.thinkerride.ThinkerNetwork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 扫码只在手机上处理。热点密码不进日志、Intent 或可恢复的界面状态。 */
@Composable
internal fun ThinkerQrOption(scanIfOffline: Boolean = false, onNetwork: (ThinkerNetwork) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(onNetwork)
    var pending by remember { mutableStateOf<ThinkerHotspot?>(null) }
    var save by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf("") }
    fun prepare() {
        val ap = pending ?: return
        pending = null
        busy = true
        scope.launch {
            val network = withContext(Dispatchers.IO) { runCatching { ThinkerNetwork.fromScan(ap, save) }.getOrNull() }
            busy = false
            if (network == null) hint = "无法加密保存，请重新扫码并取消勾选记住热点。"
            else latest(network)
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) prepare() else {
            pending = null
            hint = "未授权附近设备，请在 Wi‑Fi 设置中手动连接。"
        }
    }
    val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@rememberLauncherForActivityResult
        pending = ThinkerHotspot.parse(raw)
        save = false
        hint = if (pending == null) "未识别思骑热点码，请手动连接。" else ""
    }
    fun openScanner() {
        scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt("将思骑仪表的 Wi‑Fi 二维码放入框内").setBeepEnabled(false))
    }
    var checked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (scanIfOffline && !checked) {
            checked = true
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val onLocalWifi = manager.allNetworks.any { network ->
                val caps = manager.getNetworkCapabilities(network)
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
            if (!onLocalWifi) openScanner()
        }
    }
    Link("扫描仪表二维码", enabled = !busy) { openScanner() }
    if (hint.isNotEmpty()) Text(hint, fontSize = 14.sp, color = Moto.TextDim)
    pending?.let { info ->
        var reveal by remember(info) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(if (info.ap) "确认仪表热点" else "手动连接仪表") },
            text = {
                Column {
                    Text("请核对仪表上的网络名称 ${info.ssid}")
                    if (info.ap) {
                        Text("由 Android 请求连接。首次使用可能需要允许附近设备。")
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = save, onCheckedChange = { save = it })
                            Text("投屏成功后加密记住此热点，供下次连接")
                        }
                    } else {
                        Text("仪表未启用自动加网，请在系统 Wi‑Fi 设置中手动连接。")
                        if (reveal) Text(info.password)
                        TextButton(onClick = { reveal = !reveal }) { Text(if (reveal) "隐藏密码" else "查看密码") }
                        WifiSettingsLink()
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (!info.ap) pending = null
                    else if (context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) ==
                        PackageManager.PERMISSION_GRANTED) prepare()
                    else permission.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
                }) { Text(if (info.ap) "使用此热点" else "知道了") }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("取消") } },
        )
    }
}
