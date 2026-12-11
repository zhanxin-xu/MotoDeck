// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.motodeck.launch.AppLog
import dev.motodeck.session.ProxyInput
import dev.motodeck.session.ProxyText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 代理输入栏（白皮书 6.3）：在预览里点了投屏应用的输入框后出现在屏幕底部，弹手机系统键盘，
 * 打的字实时同步到投屏应用的输入框；拼音还在组字时不同步。点「搜索」或键盘上的搜索键让对方执行搜索。
 * 放在页面最外层，哪个页面的预览触发都一样。
 */
@Composable
fun ProxyInputBar(modifier: Modifier = Modifier) {
    val field by ProxyInput.field.collectAsState()
    val f = field ?: return
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    var value by remember(f.serial) { mutableStateOf(TextFieldValue(f.initialText, TextRange(f.initialText.length))) }
    var sent by remember(f.serial) { mutableStateOf(f.initialText) }

    LaunchedEffect(f.serial) {
        focus.requestFocus()
        // 预览里的点击注入到虚拟屏，系统会把焦点带过去；先把焦点要回来，键盘才弹得出来
        // 输入框刚 requestFocus，无障碍那边可能还没看到，没找到就隔 100ms 再试
        var ok = false
        for (i in 1..5) {
            ok = withContext(Dispatchers.IO) { ProxyInput.returnFocusBlocking() }
            if (ok) break
            delay(100)
        }
        AppLog.i("代理输入：拿回焦点 ${if (ok) "成功" else "失败"}")
        keyboard?.show()
    }
    BackHandler { ProxyInput.dismiss() }

    val submit: () -> Unit = {
        ProxyInput.submit(f.displayId, value.text)
        keyboard?.hide()
    }
    Row(
        modifier.fillMaxWidth().background(Moto.CardHigh).padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = { ProxyInput.dismiss(); keyboard?.hide() }) { Text("收起", color = Moto.TextDim) }
        OutlinedTextField(
            value = value,
            onValueChange = { v ->
                value = v
                val text = ProxyText.committed(v.text, v.composition?.start, v.composition?.end)
                if (text != sent) {
                    sent = text
                    ProxyInput.update(f.displayId, text)
                }
            },
            modifier = Modifier.weight(1f).focusRequester(focus),
            singleLine = true,
            placeholder = { Text("输入内容会同步到投屏的应用", color = Moto.TextDim) },
            visualTransformation = if (f.password) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onAny = { submit() }),
            colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Moto.Accent, cursorColor = Moto.Accent),
        )
        Button(
            onClick = submit,
            modifier = Modifier.padding(start = 8.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Moto.Accent),
        ) { Text("搜索") }
    }
}
