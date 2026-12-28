// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.provider.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay

/** Wi‑Fi 打开后等这么久再连，和亿连骑行 5.3.0 一致：系统的 Wi‑Fi 直连要晚一点才可用。 */
private const val CONTINUE_DELAY_MS = 3_000L

/**
 * 手机 Wi‑Fi 没开时的弹窗，照亿连骑行 5.3.0 的蓝牙配网流程（docs/vehicles/easyride.md）：
 * 点「打开」弹出系统的 Wi‑Fi 面板（Android 10 起普通 App 不能直接打开 Wi‑Fi），打开后自动接着连。
 */
@Composable
internal fun WifiOffPrompt(onCancel: () -> Unit, onReady: () -> Unit) {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        // 粘性广播：注册时就会收到当前状态
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                on = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN) == WifiManager.WIFI_STATE_ENABLED
            }
        }
        ctx.registerReceiver(receiver, IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION), Context.RECEIVER_NOT_EXPORTED)
        onDispose { ctx.unregisterReceiver(receiver) }
    }
    LaunchedEffect(on) {
        if (on) {
            delay(CONTINUE_DELAY_MS)
            onReady()
        }
    }
    AlertDialog(
        onDismissRequest = onCancel,
        text = { Text(if (on) "Wi‑Fi 已开启，正在继续连接…" else "请开启手机 Wi‑Fi 后再使用") },
        confirmButton = {
            if (!on) TextButton(onClick = { ctx.startActivity(Intent(Settings.Panel.ACTION_WIFI)) }) { Text("打开") }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } },
    )
}
