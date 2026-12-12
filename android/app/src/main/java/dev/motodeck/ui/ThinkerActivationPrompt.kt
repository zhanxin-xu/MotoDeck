// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.motodeck.cluster.ClusterSession

/**
 * 思骑仪表连上后一直不回版本和激活结果时出现。思骑出行凭账号下「已绑定、已激活」的记录直接放行，
 * MotoDeck 没有账号，由用户确认一次，记进这台车的绑定，以后不再询问。仪表明确回未激活时不出现。
 */
@Composable
fun ThinkerActivationPrompt(cluster: ClusterSession) {
    val ask by cluster.thinkerAsk.collectAsState()
    if (!ask) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            "仪表没有回复激活状态。如果这台车已在思骑出行里激活过，可以直接投屏；MotoDeck 会记住，下次不再询问。",
            fontSize = 14.sp, color = Moto.Text,
        )
        OutlinedButton(onClick = { work { cluster.trustThinkerActivation() } }) { Text("已在思骑出行激活过，直接投屏") }
        Text("还没激活的仪表点了也不会显示画面，请先用思骑出行激活。", fontSize = 12.sp, color = Moto.TextDim)
    }
}
