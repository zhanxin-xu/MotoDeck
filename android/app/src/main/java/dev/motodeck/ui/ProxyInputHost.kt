// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.motodeck.launch.AppLog
import dev.motodeck.session.ProxyInput
import dev.motodeck.session.ProxyText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 代理输入（白皮书 6.3）的手机端：一个看不见的输入框。在预览里点了投屏应用的输入框后，它拿到焦点、弹出手机系统键盘，
 * 用户打的字实时写进投屏应用的输入框，在预览里直接看到；拼音组字由键盘自己的候选栏显示，选定后才同步。
 * 键盘上的搜索键让对方执行搜索；收起键盘就结束这次输入。光标始终在末尾。
 * 放在页面最外层，哪个页面的预览触发都一样。
 */
@Composable
fun ProxyInputHost() {
    val field by ProxyInput.field.collectAsState()
    val f = field ?: return
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    var value by remember(f.serial) { mutableStateOf(TextFieldValue(f.initialText, TextRange(f.initialText.length))) }
    var sent by remember(f.serial) { mutableStateOf(f.initialText) }
    var keyboardShown by remember(f.serial) { mutableStateOf(false) }

    LaunchedEffect(f.serial) {
        focus.requestFocus()
        // 预览里的点击注入到虚拟屏，系统会把焦点带过去；先把焦点要回来，键盘才弹得出来。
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
    // 结束前先清掉焦点：输入框直接移除时，焦点会跳到页面上下一个按钮，显示一个高亮框
    val focusManager = LocalFocusManager.current
    val end: () -> Unit = {
        focusManager.clearFocus(force = true)
        ProxyInput.dismiss()
    }
    // 用户收起了键盘（键盘上的收起键、返回键）：这次输入结束
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    LaunchedEffect(imeVisible) {
        if (imeVisible) keyboardShown = true
        else if (keyboardShown) end()
    }
    BackHandler(onBack = end)

    BasicTextField(
        value = value,
        onValueChange = { v ->
            // 光标固定在末尾：看不见的输入框里移动光标没有意义，也免得写过去的内容和光标对不上
            value = v.copy(selection = TextRange(v.text.length))
            val text = ProxyText.committed(v.text, v.composition?.start, v.composition?.end)
            if (text != sent) {
                sent = text
                ProxyInput.update(f.displayId, text)
            }
        },
        modifier = Modifier.size(1.dp).alpha(0f).focusRequester(focus),
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (f.password) KeyboardType.Password else KeyboardType.Text,
            imeAction = ImeAction.Search,
        ),
        keyboardActions = KeyboardActions(onAny = {
            focusManager.clearFocus(force = true)
            keyboard?.hide()
            ProxyInput.submit(f.displayId, value.text)
        }),
    )
}
