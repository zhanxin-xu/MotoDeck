// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.protocol;

/**
 * 守护进程通知 App：虚拟屏上有输入框获得 / 失去焦点（代理输入，白皮书 6.3）。
 * 只报告 MotoDeck 自己建的屏。方法顺序决定 transaction code，只能在末尾追加。
 */
oneway interface IMotoDeckInputListener {
    /**
     * 虚拟屏 displayId 上一个可编辑输入框获得焦点。fieldId 是守护进程给这次输入的编号，写入、执行时带上，
     * 对不上就不写（免得切换输入框时，还在排队的旧内容写进新输入框）。text 是它当前的内容
     * （显示提示文字时、密码框为空串）。
     */
    void onTextFieldFocused(int displayId, int fieldId, String text, boolean password);

    /** 编号为 fieldId 的那次输入，焦点离开了输入框。 */
    void onTextFieldCleared(int displayId, int fieldId);
}
