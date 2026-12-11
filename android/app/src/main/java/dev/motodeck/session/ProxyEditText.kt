// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.session

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.widget.EditText

/**
 * 代理输入在手机上的隐形输入框（白皮书 6.3）。
 *
 * 为什么不用 Compose 的输入框：每次把字写进投屏应用时，焦点会离开 MotoDeck 几十毫秒
 * （系统对无障碍写入先把目标窗口设为焦点），这期间经窗口分发的按键事件会被系统丢掉。
 * 输入法的退格、部分英文和数字是以按键事件发来的，会丢键（docs/validation/vd-ime-proxy.md）。
 * 这里在输入连接里直接把这些按键变成删除 / 上屏，不经过窗口，焦点在不在都不丢。
 */
@SuppressLint("ViewConstructor")
class ProxyEditText(context: Context, private val onChange: (String) -> Unit, private val onSubmit: (String) -> Unit) :
    EditText(context) {

    init {
        // 看不见但仍算「对用户可见」：无障碍要能找到它把焦点拿回来，所以不用透明度 0 或 GONE
        setTextColor(Color.TRANSPARENT)
        setHintTextColor(Color.TRANSPARENT)
        background = null
        isCursorVisible = false
        isLongClickable = false
        setTextIsSelectable(false)
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        isSingleLine = true
        setOnEditorActionListener { _, _, _ -> submit(); true }
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable) = sync()
        })
    }

    /** 把已上屏的部分（去掉还在组字的）同步过去；和上次写过去的一样就不写。 */
    private fun sync() {
        if (resetting) return
        val s = text ?: return
        val cs = BaseInputConnection.getComposingSpanStart(s).takeIf { it >= 0 }
        val ce = BaseInputConnection.getComposingSpanEnd(s).takeIf { it >= 0 }
        val committed = ProxyText.committed(s.toString(), cs, ce)
        if (committed != sent) {
            sent = committed
            onChange(committed)
        }
    }

    private var resetting = false
    /** 上次写过去的内容。拼音组字中内容不变，不重复写（每次写入焦点都会跳一下）。 */
    private var sent = ""

    /**
     * 新的一次输入：换成对方输入框现有的内容，不当作用户输入写回去。
     * 密码框从空白开始（读到的原内容多半是圆点，接着打会把圆点写回去），打第一个字就整体替换原密码。
     */
    fun reset(initial: String, password: Boolean) {
        val t = if (password) "" else initial
        resetting = true
        inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
        setText(t)
        setSelection(t.length)
        sent = t
        resetting = false
    }

    /** 光标固定在末尾：看不见的输入框里移动光标没有意义，也免得写过去的内容和光标对不上。 */
    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        val n = text?.length ?: 0
        if (selStart != n || selEnd != n) setSelection(n)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(base, true) {
            // 输入法只把组字确认下来、不改文字时，文字变化监听不触发，这里补一次同步
            override fun finishComposingText(): Boolean = super.finishComposingText().also { sync() }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                val down = event.action == KeyEvent.ACTION_DOWN
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DEL -> {
                        if (down) deleteBackward(this)
                        return true
                    }
                    KeyEvent.KEYCODE_FORWARD_DEL -> return true  // 光标总在末尾，后面没有字
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (down) submit()
                        return true
                    }
                }
                val ch = event.unicodeChar
                if (ch != 0 && event.action != KeyEvent.ACTION_MULTIPLE) {
                    if (down) commitText(String(Character.toChars(ch)), 1)
                    return true
                }
                return super.sendKeyEvent(event)
            }
        }
    }

    /** 搜索：收起键盘、交出焦点，再让对方执行。 */
    private fun submit() {
        val t = text?.toString().orEmpty()
        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
        clearFocus()
        onSubmit(t)
    }

    private fun deleteBackward(ic: InputConnection) {
        val t = text ?: return
        val a = selectionStart
        val b = selectionEnd
        if (a in 0 until b) t.delete(a, b) else ic.deleteSurroundingTextInCodePoints(1, 0)
    }
}
