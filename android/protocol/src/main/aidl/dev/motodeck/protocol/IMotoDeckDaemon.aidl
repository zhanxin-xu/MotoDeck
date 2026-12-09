// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.protocol;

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
}
