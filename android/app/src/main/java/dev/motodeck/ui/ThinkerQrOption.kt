// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.app.Activity
import android.content.Intent
import android.net.wifi.WifiNetworkSuggestion
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.unit.sp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.motodeck.cluster.protocol.thinkerride.ThinkerHotspot

/** 相机只在扫码时使用。系统确认保存网络后，让用户核对当前热点再投屏。 */
@Composable
internal fun ThinkerQrOption() {
    var pending by remember { mutableStateOf<ThinkerHotspot?>(null) }
    var hint by remember { mutableStateOf("") }
    val manual = "请在 Wi‑Fi 设置里按仪表显示的信息手动连接。"
    val add = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val code = result.data?.getIntegerArrayListExtra(Settings.EXTRA_WIFI_NETWORK_RESULT_LIST)?.firstOrNull()
        hint = if (result.resultCode == Activity.RESULT_OK &&
            (code == Settings.ADD_WIFI_RESULT_SUCCESS || code == Settings.ADD_WIFI_RESULT_ALREADY_EXISTS)
        ) "热点已保存，请打开 Wi‑Fi 设置确认已连上自己的仪表，再开始投屏。" else manual
    }
    val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@rememberLauncherForActivityResult
        val parsed = ThinkerHotspot.parse(raw)
        pending = parsed?.takeIf { it.ap }
        hint = when {
            parsed == null -> "未识别思骑热点码。$manual"
            !parsed.ap -> "此码未标明仪表热点模式。$manual"
            else -> ""
        }
    }
    Link("扫描仪表二维码") {
        scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt("将思骑仪表的 Wi‑Fi 二维码放入框内").setBeepEnabled(false))
    }
    if (hint.isNotEmpty()) Text(hint, fontSize = 14.sp, color = Moto.TextDim)
    pending?.let { info ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("确认仪表热点") },
            text = { Text("请与仪表上的名称核对：${info.ssid}。确认后由系统保存网络，MotoDeck 不保存密码。") },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    try {
                        val network = WifiNetworkSuggestion.Builder().setSsid(info.ssid).setWpa2Passphrase(info.password).build()
                        add.launch(Intent(Settings.ACTION_WIFI_ADD_NETWORKS)
                            .putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(network)))
                    } catch (_: RuntimeException) { hint = manual }
                }) { Text("打开系统确认") }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("取消") } },
        )
    }
}
