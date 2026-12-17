// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.protocol;

import dev.motodeck.protocol.IMotoDeckInputListener;

import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

/**
 * 守护进程（shell uid 2000）对 MotoDeck App 暴露的全部能力。白皮书第 4 节。
 * 只允许 MotoDeck 自己的 uid 调用；不提供执行任意命令的接口。
 * 方法顺序决定 transaction code，只能在末尾追加，并递增 Protocol.VERSION。
 */
interface IMotoDeckDaemon {
    /**
     * 握手。clientToken 是 App 进程里的一个 Binder：App 死亡时守护进程释放它建的所有屏。
     * 返回 Bundle：protocol(int)、pid(int)、uid(int)、apk(String)、uptimeMs(long)、displays(int[])。
     */
    Bundle hello(int protocolVersion, IBinder clientToken);

    /** 建受信任虚拟屏（白皮书 6.1 的 flags），返回 displayId。surface 可为 null。 */
    int createDisplay(String name, int width, int height, int densityDpi, in Surface surface);

    /** 换输出 Surface；传 null 时屏和上面的 App 继续运行，只是不出画面。 */
    void setDisplaySurface(int displayId, in Surface surface);

    void resizeDisplay(int displayId, int width, int height, int densityDpi);

    void releaseDisplay(int displayId);

    /** 把组件（包名/类名）启动到本守护进程建的屏上。返回 am 的输出。 */
    String startActivity(int displayId, String component);

    /**
     * 某块屏最上面一个可见任务的顶层 Activity（包名/类名），没有时返回空串。
     * displayId 只能是本守护进程建的屏或 0（手机主屏，用来判断应用是否被移到了手机上）。
     */
    String getTopActivity(int displayId);

    /** 注入触摸，坐标为虚拟屏像素。 */
    boolean injectMotion(int displayId, in MotionEvent event);

    boolean injectKey(int displayId, in KeyEvent event);

    /** 横屏铺满所需的兼容开关（白皮书 6.2）。enable=false 时 reset。 */
    /** 横屏铺满兼容开关。打开后长期保持（已开着则什么都不做）；关 = reset，会结束该应用。 */
    void setLandscapeCompat(String packageName, boolean enable);

    /** 输入法显示在哪：0 = 虚拟屏自己（LOCAL），1 = 手机主屏（FALLBACK_DISPLAY），2 = 不显示（HIDE）。 */
    void setImePolicy(int displayId, int policy);
    oneway void shutdown();

    /** 本守护进程建的虚拟屏顶层 Activity 当前是否被系统裁成 letterbox（协议版本 5 起）。 */
    boolean isDisplayLetterboxed(int displayId);

    /**
     * 代理输入（协议版本 6 起，白皮书 6.3）：传非 null 时开始监听本守护进程建的屏上的输入框焦点，传 null 停止。
     * 只在 App 显示预览时开着；监听期间系统里算有一个无障碍连接。
     */
    void setInputListener(IMotoDeckInputListener listener);

    /**
     * 把 text 写进本守护进程建的屏 displayId 上当前获得焦点的可编辑输入框，写完把焦点还给手机主屏上
     * MotoDeck 自己的输入框，键盘不收起。fieldId 必须是最近一次 onTextFieldFocused 给的编号，否则不写。
     * text 最长 Protocol.MAX_PROXY_TEXT 个字符。返回是否写成功。
     */
    boolean setFocusedText(int displayId, int fieldId, String text);

    /** 对编号为 fieldId 的输入框执行输入法动作（搜索 / 完成 / 前往），编号不是当前的就不执行。返回是否执行成功。 */
    boolean submitFocusedText(int displayId, int fieldId);

    /**
     * 把焦点还给手机主屏上 MotoDeck 自己获得焦点的输入框。在预览里点输入框时，注入的点击会把焦点带到虚拟屏，
     * App 弹自己的键盘前先调用这个。返回是否找到了 MotoDeck 的输入框。
     */
    boolean returnInputFocus();

    /**
     * App 这边结束了编号为 fieldId 的输入（用户收起键盘、键盘弹不出来）。之后同一个输入框再获得焦点
     * （比如对方应用回到搜索页、复用了同一个输入框）算新的一次输入，会再通知 App。
     */
    void endInput(int displayId, int fieldId);

    /**
     * 以 shell 身份读 Settings.Global 里的调试开关（协议版本 7 起）。Android 17 QPR1 起系统对普通应用把
     * adb_enabled、development_settings_enabled 一律报成 0，App 自己读不到真实值。
     * key 只能是 Protocol.isReadableGlobalSetting 允许的几个；返回 0 / 1，没有这一项或读不懂时返回 -1。
     */
    int getGlobalSetting(String key);
}
