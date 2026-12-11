// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.motodeck.launch.AppLog
import dev.motodeck.session.ProxyEditText
import dev.motodeck.session.ProxyInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 代理输入（白皮书 6.3）的手机端：一个看不见的输入框（[ProxyEditText]）。在预览里点了投屏应用的输入框后，
 * 它拿到焦点、弹出手机系统键盘，用户打的字立即写进投屏应用的输入框，在预览里直接看到；
 * 拼音组字由键盘自己的候选栏显示，选定后才同步。键盘上的搜索键让对方执行搜索；收起键盘就结束这次输入。
 * 放在页面最外层，哪个页面的预览触发都一样。
 */
@OptIn(ExperimentalLayoutApi::class)  // WindowInsets.isImeVisible
@Composable
fun ProxyInputHost() {
    val field by ProxyInput.field.collectAsState()
    val f = field ?: return
    val context = LocalContext.current
    val imm = remember(context) { context.getSystemService(InputMethodManager::class.java) }
    val fieldNow by rememberUpdatedState(f)
    val edit = remember {
        ProxyEditText(
            context,
            onChange = { ProxyInput.update(fieldNow, it) },
            onSubmit = { ProxyInput.submit(fieldNow, it) },
        )
    }
    /** 确认过这次输入的键盘弹出来了。之后键盘收起才算用户结束输入。 */
    var keyboardShown by remember(f.serial) { mutableStateOf(false) }
    // 看键盘显没显示，不看它占了底部多高：悬浮键盘不占底部空间，按高度判断会当成没弹出而结束输入
    val imeVisible = WindowInsets.isImeVisible
    val imeVisibleNow by rememberUpdatedState(imeVisible)
    val end: () -> Unit = {
        imm.hideSoftInputFromWindow(edit.windowToken, 0)
        edit.clearFocus()
        ProxyInput.dismiss(fieldNow)
    }

    LaunchedEffect(f.serial) {
        edit.reset(f.initialText, f.password)
        // 输入框刚放进界面时还没挂到窗口、没布局，这时拿焦点、弹键盘都会失败，无障碍也找不到它：先等它就绪
        withTimeoutOrNull(500) { while (!(edit.isAttachedToWindow && edit.isLaidOut)) delay(16) }
        // 预览里的点击注入到虚拟屏，系统会把窗口焦点带过去，要先用无障碍要回来键盘才弹得出来。
        // 投屏应用自己也会请求弹键盘，两边的请求可能互相取消，所以弹完要确认，没弹出来就重来
        for (attempt in 1..3) {
            edit.requestFocus()
            val ok = withContext(Dispatchers.IO) { ProxyInput.returnFocusBlocking() }
            imm.showSoftInput(edit, 0)
            val shown = withTimeoutOrNull(800) { snapshotFlow { imeVisibleNow }.first { it } } != null &&
                run { delay(200); imeVisibleNow && imm.isActive(edit) }
            AppLog.i("代理输入：第 $attempt 次弹键盘，拿回焦点${if (ok) "成功" else "失败"}，键盘${if (shown) "已弹出" else "没弹出"}")
            if (shown) {
                keyboardShown = true
                return@LaunchedEffect
            }
        }
        // 一直弹不出来：结束这次输入，不让看不见的输入框占着焦点、吞掉返回键。用户再点一下输入框会重来
        AppLog.i("代理输入：键盘弹不出来，结束这次输入")
        end()
    }
    // 用户收起了键盘（键盘上的收起键、返回键）：这次输入结束。弹出前的闪现（投屏应用自己的请求）不算
    LaunchedEffect(f.serial, keyboardShown, imeVisible) {
        if (keyboardShown && !imeVisible) end()
    }
    BackHandler(onBack = end)

    AndroidView(factory = { edit }, modifier = Modifier.size(1.dp))
}
