// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import dev.motodeck.launch.WifiState
import kotlinx.coroutines.delay

/** 手机是否连着 Wi‑Fi，每秒重读：从系统 Wi‑Fi 面板回来时往往还没连上，只在切回页面时读一次会一直停在「没连」。 */
@Composable
internal fun rememberWifiConnected(): Boolean {
    val ctx = LocalContext.current
    var connected by remember { mutableStateOf(WifiState.isConnected(ctx)) }
    LaunchedEffect(Unit) {
        while (true) {
            connected = WifiState.isConnected(ctx)
            delay(1000)
        }
    }
    return connected
}

/** 手机蓝牙是否关着，每秒重读；没有蓝牙的设备算没关（打开也没用）。 */
@Composable
internal fun rememberBluetoothOff(): Boolean {
    val ctx = LocalContext.current
    var off by remember { mutableStateOf(bluetoothOff(ctx)) }
    LaunchedEffect(Unit) {
        while (true) {
            off = bluetoothOff(ctx)
            delay(1000)
        }
    }
    return off
}

private fun bluetoothOff(ctx: Context): Boolean =
    ctx.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == false

/** 弹系统的「允许打开蓝牙」；弹不出来时退到蓝牙设置。[onEnabled] 只在用户点了允许时调用。 */
@Composable
internal fun BluetoothOnLink(fontSize: TextUnit = 14.sp, onEnabled: () -> Unit = {}) {
    val ctx = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) onEnabled()
    }
    Link("打开蓝牙", fontSize = fontSize) {
        runCatching { ask.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
            .onFailure { runCatching { ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) } }
    }
}
