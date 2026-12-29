# MotoDeck 技术方案白皮书

> 版本 0.1 · 2026-12-09 · 状态：技术验证完成，进入工程化
>
> MotoDeck（中文名待定）是一个 Android 应用：不 Root、不依赖 Shizuku、不借道手机厂商车机 App，把高德等任意 App 运行在 MotoDeck 自建的虚拟屏上，再把画面投送到摩托车 / 电动车仪表。

## 1. 背景

CarWithin 的 Android 版本通过"本机 CarLife"链路取画面：由小米 CarWith、OPPO Car+、vivo Jovi 等系统车机 App 充当 CarLife 端，把它们的虚拟屏编码成 H.264 推给 CarWithin，CarWithin 解码后再按各款仪表的协议重新编码发出。

这条链路能用，但画面的来源被厂商车机 App 卡住：

| 问题 | 表现 |
|---|---|
| 地图被降级 | 小米 CarWith 默认把高德作为内置地图卡片，在隐藏虚拟屏拉起 `UcarMapActivity`，手机版高德退化成无语音、无退出键、距离和时间显示 `--` 的伴侣页 |
| 启动被拦截 | 切换默认地图后，HyperOS `ActivityStarterImpl` 拦截向 CarWith 虚拟屏冷启动高德（`findMapActivityInHistory result=null` → `redirect to inner CarWith`，返回 `102`），只能靠 `startActivities` 把高德预先塞进任务历史来绕开 |
| 分辨率和策略受限 | 画布被固定成 CarLife 协商的尺寸，例如 848×480；输入法策略 `mShouldShowIme` 由 CarWith 决定，第三方 App 改不了；低分辨率下输入法被裁切 |
| 依赖厂商 | 每家厂商的车机 App 行为不同，需要分别适配；厂商一次更新就可能打断链路 |
| 普通 App 自建不了 | `ADD_TRUSTED_DISPLAY`、`INJECT_EVENTS` 是系统签名级权限，普通 App 建出的虚拟屏不受信任，锁屏后会被系统终止 |

## 2. 核心思路

Android 的 `shell` 身份（uid 2000）本身就持有建受信任虚拟屏和注入输入所需的权限。用系统自带的 `/system/bin/app_process` 把 APK 里的一个独立入口类拉起为 shell 进程（scrcpy 和 Shizuku 用的都是这个机制），就能由 MotoDeck 自己完成以前要借厂商车机 App 才能做的事。

在小米 17 Pro（Android 17 / SDK 37，HyperOS OS4.0.8）上，shell 持有的相关权限实测如下：

| 权限 | 用途 |
|---|---|
| `ADD_TRUSTED_DISPLAY` | 虚拟屏可承载任意 App，可获得焦点和输入法 |
| `ADD_ALWAYS_UNLOCKED_DISPLAY` | 锁屏时虚拟屏不显示锁屏界面，照常渲染 |
| `INJECT_EVENTS` | 向指定 displayId 注入触控和按键 |
| `INTERNAL_SYSTEM_WINDOW` | 设置虚拟屏的输入法策略 |
| `WRITE_SECURE_SETTINGS` | 切换调试开关（守护进程侧也可以做） |

## 3. 总体架构

```mermaid
flowchart LR
    subgraph App["MotoDeck App（普通应用，untrusted_app）"]
        UI[界面 / 前台服务]
        ENC[编码器 Surface<br/>MediaCodec / ImageReader]
        OUT[仪表协议与传输<br/>P2P / KCP / TCP / BLE]
        BOOT[拉起器<br/>本机 ADB TLS 客户端]
    end
    subgraph Daemon["MotoDeck 守护进程（app_process，shell uid 2000）"]
        VD[虚拟屏管理]
        INJ[输入注入]
        LAUNCH[启动 App 到指定屏]
    end
    SYS[(system_server<br/>DisplayManager / WM / Input / ATM)]
    METER[[仪表]]

    BOOT -- "adb 自连执行 app_process（只在拉起时）" --> Daemon
    Daemon -- "显式广播送出 IBinder" --> App
    UI -- "Binder 调用（校验调用方 uid）" --> Daemon
    ENC -- "Surface 经 Binder 交给守护进程" --> VD
    VD --> SYS
    INJ --> SYS
    LAUNCH --> SYS
    SYS -- "虚拟屏画面直接写进 App 的 Surface" --> ENC
    ENC --> OUT --> METER
```

分工原则：**守护进程只做需要特权的少量操作，画面、编码、仪表协议全部留在 App 里。**

- 守护进程：建屏、销毁屏、设置输入法策略、把指定 App 启动到指定屏、注入触控和按键、切换兼容开关。
- App：界面、前台服务、编码器、各款仪表的协议与传输、调试开关的记账与恢复、拉起和重连守护进程。

这样守护进程的代码量小、攻击面小，App 升级时也很少需要动它。

## 4. 进程间通信：Binder

**结论：不能用 `LocalServerSocket`，必须用 Binder。**

验证中普通 App 连接 shell 进程的抽象命名空间 socket 被 SELinux 拒绝：

```
avc: denied { connectto } scontext=u:r:untrusted_app_34 tcontext=u:r:shell:s0 tclass=unix_stream_socket
```

采用与 Shizuku 相同的模式：

1. 守护进程启动后创建一个 `Binder`，放进 `Bundle`，通过**显式广播**（指定 MotoDeck 的包名和接收器类名）发给 App。
2. App 收到后保存 `IBinder`，并用 `linkToDeath` 感知守护进程退出。
3. 之后所有调用都是 App 主动 `transact` 到守护进程。

验证中已打通：普通 App（uid 10330）收到 Binder 并反向调用，守护进程用 `Binder.getCallingUid()` 正确识别调用方。

### 接口（M1 已实现）

定义在 [`IMotoDeckDaemon.aidl`](../android/protocol/src/main/aidl/dev/motodeck/protocol/IMotoDeckDaemon.aidl)，`Surface`、`MotionEvent`、`KeyEvent` 直接作为 Parcelable 传递。

| 方法 | 参数 | 返回 / 说明 |
|---|---|---|
| `hello` | 协议版本、App 的令牌 Binder | pid、uid、协议版本、APK 路径、已建的屏；App 据此判断是否当前版本，不一致时关闭旧进程重新拉起 |
| `createDisplay` | 名称、宽、高、dpi、`Surface` | displayId；flags 固定为 6.1 的组合，并把输入法策略设为显示在该屏上（6.3）；最多 4 块 |
| `setDisplaySurface` | displayId、`Surface` | 换输出目标 |
| `resizeDisplay` | displayId、宽、高、dpi | — |
| `releaseDisplay` | displayId | — |
| `startActivity` | displayId、组件名 | `am start` 的输出；只能启动到本 App 建的屏上。应用正在手机上时，系统会把整个任务移到虚拟屏（「放回仪表」就是再调一次） |
| `getTopActivity` | displayId（本 App 建的屏或 0） | 该屏最上面可见任务的顶层 Activity，没有时为空串；反射 `IActivityTaskManager.getAllRootTaskInfosOnDisplay`，失败时解析 `am stack list`。App 每 2 秒查一次，判断应用是否被移到手机上或已退出。协议版本 4 起提供 |
| `isDisplayLetterboxed` | displayId | 解析 `dumpsys activity activities` 判断指定屏最顶层 Activity 是否处于竖屏 letterbox（`areBoundsLetterboxed=true` 且窗口不是横的），用于触发横屏破局脉冲（6.2）。协议版本 5 起提供 |
| `injectMotion` / `injectKey` | displayId、`MotionEvent` / `KeyEvent` | 是否成功；只能注入到本 App 建的屏上 |
| `setLandscapeCompat` | 包名、开 / 关 | 只操作 `UNIVERSAL_RESIZABLE_BY_DEFAULT` 这一个兼容开关（6.2）。开：已开着就什么都不做，否则打开（仅这一次会结束该应用）；关 = reset 回默认（会结束该应用）。协议版本 3 起开关长期保持 |
| `setImePolicy` | 屏 id、策略（0 虚拟屏 / 1 手机主屏 / 2 不显示） | 输入法显示在哪（6.3）；建屏时默认 1。协议版本 2 起提供 |
| `shutdown` | — | 释放所有屏后退出（oneway）；兼容开关保持不动 |
| `setInputListener` | `IMotoDeckInputListener` 或 null | 代理输入（6.3）：开始 / 停止监听本 App 建的屏上的输入框焦点；App 只在预览显示时开着。协议版本 6 起提供 |
| `setFocusedText` | displayId、输入编号、文字（最长 500 字） | 写进该屏当前获得焦点的可编辑输入框，写完把焦点还给 MotoDeck 的输入框；输入编号不是最近一次焦点通知给的就不写。协议版本 6 起 |
| `submitFocusedText` | displayId、输入编号 | 对该屏的焦点输入框执行输入法动作（搜索 / 完成）；编号不对不执行。协议版本 6 起 |
| `returnInputFocus` | — | 把焦点还给手机主屏上 MotoDeck 获得焦点的输入框，弹键盘前调用。协议版本 6 起 |
| `endInput` | displayId、输入编号 | App 结束了这次输入（收起键盘、键盘弹不出来）；之后同一个输入框再获得焦点算新的输入。协议版本 6 起 |
| `getGlobalSetting` | 键（只允许 `adb_enabled`、`development_settings_enabled`、`adb_wifi_enabled`） | 以 shell 身份用 `settings get global` 读真实值，返回 0 / 1，读不到为 -1。Android 17 QPR1 起系统对应用把前两项一律报成 0，App 靠它知道 USB 调试的真实状态（8.3）。协议版本 7 起 |

接口只暴露上面这些固定能力，**不提供执行任意 shell 命令的接口**。

## 5. 画面链路

验证中已打通：App 创建 `ImageReader`，把它的 `Surface` 经 Binder 交给守护进程；守护进程用这个 Surface 建出受信任虚拟屏，把高德启动上去，App 进程直接收到帧（12 秒 706 帧）。

据此分两条输出路径：

| 仪表类型 | 路径 |
|---|---|
| H.264 仪表 | 虚拟屏直接画进 `MediaCodec.createInputSurface()`，零拷贝 |
| JPEG 仪表 | 虚拟屏画进 `ImageReader`，取 RGBA 帧压 JPEG |

第一版可以统一走 `ImageReader` → Bitmap，直接复用 CarWithin 基于 `MirrorSession.FrameSource` 的全部仪表实现；之后再为 H.264 仪表切到零拷贝路径。

**2026-12-10 起：虚拟屏先按手机 dpi 渲染，再由 GPU 缩放到仪表分辨率**（`session.GlScaler`）：守护进程把虚拟屏画进 App 的 `SurfaceTexture`（逻辑尺寸，例如 3111×1711），App 用 OpenGL 画进仪表尺寸的 `ImageReader`（例如 640×352），后面的取帧、预览、编码不变，CPU 开销与原来相同。不能直接把小尺寸 `Surface` 交给大尺寸虚拟屏：实测两者尺寸不一致时系统不缩放，一帧都不出。原因见 6.2「同 dpi 方案」。

**2026-12-22 起：四边可以收边**（「显示区域」，[设计](design/safe-area.md)）：有的仪表把自己的界面盖在画面边上，用户在预览上拖四条线把画面往里收。`GlScaler` 每帧先整屏涂黑，再把虚拟屏画进中间剩下的区域；编码尺寸和协议不变，仪表收到的仍是整屏画面。手机上验证过（[记录](validation/safe-area.md)），未上实车。

> 实现注意：`ImageReader`、`VirtualDisplay` 必须被强引用。验证中曾因它们只存在于局部变量里被 GC，`BufferQueue has been abandoned` 后 SurfaceFlinger 报 `dequeueBuffer ... error -19` 并停帧。

## 6. 虚拟屏策略

### 6.1 flags

```
PUBLIC | PRESENTATION | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | DESTROY_CONTENT_ON_REMOVAL
| TRUSTED | OWN_DISPLAY_GROUP | ALWAYS_UNLOCKED | TOUCH_FEEDBACK_DISABLED
| OWN_FOCUS | DEVICE_DISPLAY_GROUP
```

- **不加** `ROTATES_WITH_CONTENT`：否则手机版高德请求竖屏时整块屏会跟着转，输出画面旋转 90°。
- `OWN_FOCUS`（Android 14+）让虚拟屏拥有独立焦点，在仪表上打字不会被手机主屏抢走输入法。
- `DESTROY_CONTENT_ON_REMOVAL`：销毁虚拟屏时，上面的 Activity 一起销毁，而不是跑到手机主屏上。

#### 建在虚拟设备上（锁屏续投）

[issue #13](https://github.com/zhanxin-xu/MotoDeck/issues/13)：PixelOS 17（一加 Ace 3）上手机锁屏后仪表黑屏，亮屏不解锁就恢复；同一版本在 LineageOS 21（Android 14）、小米 HyperOS 4（Android 17）上正常。报告人的诊断是锁屏时虚拟屏本身仍是 ON，但屏或上面的应用随锁屏 / 息屏的休眠信号进入 sleeping。社区资料（NectarLink 等）指向 Android 17 的 `separate_timeouts` 改动：普通虚拟屏归到默认电源组，跟手机一起睡。

做法（`daemon/VirtualDeviceHost.kt`）：**Android 17（API 37）及以上一律先**通过 VirtualDeviceManager 建一个虚拟设备，再在它上面建屏；任何一步失败就自动退回上面的普通虚拟屏。不加开关，不按机型切换。

**16 及以下不走虚拟设备**，保持普通虚拟屏，守护进程也不建、不查、不清配对，不给旧系统新增副作用（用户决定）。理由：锁屏黑屏只在 Android 17 上出现；虚拟设备接口虽然 14 起就有，但 14 会给设备上的屏强加 `ROTATES_WITH_CONTENT`（见下），而且检测不到；14～16 都没有实测。

1. 以 shell 身份建 CDM 配对：`cmd companiondevice associate <用户> com.android.shell <地址> android.app.role.COMPANION_DEVICE_APP_STREAMING`（参数数组执行）。地址是 MotoDeck 自己的本地管理地址，正式版 `02:00:00:4d:44:01`、debug 版 `…:02`，两个版本的守护进程互不删对方的配对，也不会删到别的工具的。小米 17 Pro 上 `help` 写的是 `--mac-address` 选项格式，实际实现仍按位置参数解析，所以先用位置参数，查不到配对再试选项格式。
2. 隐藏构造函数 `VirtualDeviceManager(IVirtualDeviceManager, Context)` 传 FakeContext（同 DisplayManager 的做法），`VirtualDeviceParams.Builder().setLockState(LOCK_STATE_ALWAYS_UNLOCKED)`，`createVirtualDevice(配对 id, params)`。息屏超时、变暗时长不设，默认 0 表示设备上的屏不因无操作息屏。
3. 用虚拟设备的 `createVirtualDisplay(VirtualDisplayConfig, …)` 建屏，名字仍是 `motodeck-…`。标记同上，只去掉 `OWN_DISPLAY_GROUP`：带了它屏会自成一组，不进虚拟设备的显示组；`TRUSTED` 必须留，系统只把受信任的屏放进设备显示组。
4. 建好后系统会把这块屏的输入法策略设成 LOCAL，守护进程随后照旧改回 FALLBACK（6.3）。
5. 最后一块屏释放后先关虚拟设备、再删配对；守护进程启动时删掉上次异常退出留下的本版本配对（虚拟设备本身随旧进程的 Binder 死亡已被系统关闭）。

退回的情况，日志会写「虚拟设备建屏失败，退回普通虚拟屏：原因」：

- 建不成配对、系统没有 virtualdevice 服务、反射失败；
- 系统给设备上的屏加了 `ROTATES_WITH_CONTENT`：AOSP 的 14、15（`consistentDisplayFlags` 关闭时）会强加这一位，与上面「不加」冲突，14 的 Display 上还看不到这一位。17 按源码不会再加，这条检查只是防厂商系统改动的保险：看到就释放并退回。

实测（小米 17 Pro，HyperOS 4）：屏进自己的显示组和电源组；锁屏约 5.5 分钟虚拟屏没有休眠令牌、高德导航持续刷新；触摸、改尺寸、破局、代理输入照旧；停止投屏和 App 被杀后屏、设备、配对都清掉；守护进程被强杀后，下次启动会删掉留下的配对和角色。issue #13 报告人装 0.1.0-preview.13 后反馈 PixelOS 17 上锁屏不再黑屏，日志确认走的是虚拟设备。见[验证记录](validation/vdm-virtual-device-display.md)。

参考：思路来自 NectarLink [#365](https://github.com/thtbee/nectarlink/pull/365)（GPL-3.0-or-later）及同一作者的 Scrcpy Launcher；MotoDeck 按 AOSP 接口独立实现，未复制其代码。

### 6.2 横屏铺满

手机版高德固定竖屏，在横屏虚拟屏上默认是竖条加左右黑边（letterbox）。实测有效的组合：

1. 虚拟屏的 sw（最短边 dp = 短边像素 × 160 / dpi）≥ 600，让系统把它当大屏。例如 1280×720 配 160dpi，sw = 720。
2. 守护进程执行 `am compat enable UNIVERSAL_RESIZABLE_BY_DEFAULT <包名>`（Android 16+ 可按包覆盖）。

这样高德以平板式横屏布局铺满整屏。该开关只在大屏上生效，手机主屏不受影响。`am compat enable/reset` 会结束目标应用，所以协议版本 3 起开关**打开后长期保持**：第一次打开时结束一次该应用，之后再投屏发现已开着就不动它，结束投屏、守护进程退出时也不恢复，避免打断导航。卸载 MotoDeck 后开关仍留在系统里，只影响大屏，可在设置里关闭（会结束该应用）。百度地图不用开关就是横屏。

**2026-12-09 复测（小米 17 Pro，Android 17）**，高德不开兼容开关的表现：

| 虚拟屏 | sw | 结果 |
|---|---|---|
| 1280×720 / 160dpi、1280×704 / 160dpi | 720 / 704 | 横屏铺满（与 PoC 不同，原因未查明，可能是系统或高德版本变化） |
| 640×352 / 80dpi（450RR 仪表原生分辨率） | 704 | 竖屏 letterbox；**开兼容开关后横屏铺满**，布局与 1280×704 缩小一半一致 |
| 640×352 / 120dpi | 469 | 竖屏 letterbox（未达大屏） |

所以按仪表原生分辨率建屏可行，但高德仍要开兼容开关。开关只在大屏生效，可以长期保持开着，用 `--no-kill` 设置以免打断正在运行的应用（下次启动生效）。

**2026-12-09 晚复测（同一台手机，高德已开兼容开关，每次都确认是新启动的高德进程）**：

| 虚拟屏 | sw | 结果 |
|---|---|---|
| 640×352 / 93dpi（原 450RR 自动值） | 605 | 竖屏 letterbox |
| 1280×720 / 192、184、176、170dpi；1920×600 / 160dpi | 600~678 | 竖屏 letterbox（1920×600 对角线 12.6 寸也一样，只看最短边） |
| 1280×720 / 168、166、165、162、160dpi；640×352 / 80、78dpi | 686~722 | 横屏铺满 |

- 分界在 sw 678~686dp 之间（实测阈值 `sw ≥ 686dp`），所以规则改为 `sw ≥ 720`（留余量）。600dp 不够：系统并没有在 600dp 的虚拟屏上忽略高德的竖屏要求；`OVERRIDE_ANY_ORIENTATION_TO_USER` 与 `wm set-ignore-orientation-request -d <id> true` 也试过，均无效。
- **2026-12-10 实机根因与「高 dp 瞬时破局脉冲」修复**（小米 17 Pro / Android 17 / HyperOS 4，高德 `17.05.0.2005`）：
  - **为什么热启动、手机↔虚拟屏切换或连车前后改分辨率后仍会卡竖屏？** 即使开了 `UNIVERSAL_RESIZABLE_BY_DEFAULT`，高德在手机主屏（display 0）打开后或从竖屏切过来时，Activity 仍带着 `overrideOrientation=SCREEN_ORIENTATION_PORTRAIT`。迁入横屏虚拟屏（例如 640×352/78dpi，满屏 `sw = 722dp`）后，Android / HyperOS 先按 `fixedOrientationLetterboxAspectRatio = 1.22` 把它裁成居中竖条（`Rect(176, 0 - 465, 352)`，实际宽度 `289px`），应用收到的配置变成 **`sw = 722 / 1.22 = 593dp`（1280×720/160dpi 下为 `590dp`）**。因为 `593dp < 686dp`，高德判断自己在手机上、继续保持 `SCREEN_ORIENTATION_PORTRAIT`，形成**系统 letterbox ↔ 高德不解锁的死锁**。
  - **破局方案（高 dp 瞬时破局脉冲）**：不杀进程、不断导航、不换编码器 `Surface`。应用启动或虚拟屏 `resize` 后，App 异步查询守护进程 `isDisplayLetterboxed(displayId)`；**只有确实检测到 letterbox 时**才触发一次纯 DPI 脉冲——像素宽高不变，仅把 DPI 临时压低到 `sw ≥ 880dp`（`DisplaySpec.LETTERBOX_BREAKOUT_DP`，使 1.22 裁切后的宽度仍 `≥ 880 / 1.22 = 721dp > 686dp`），保持约 650ms 让高德收到大屏配置并主动切回 `SCREEN_ORIENTATION_UNSPECIFIED` 铺满横屏，再立即恢复原 DPI（字号不缩水、横屏保持不变）。已正常横屏的应用完全不触发，零闪烁。
  - **保守触发策略（防纯竖屏应用闪烁）**：仅对已知具备平板横屏布局的白名单应用（当前为高德 `com.autonavi.minimap`）在「自动」模式下启用破局脉冲；其他应用在「自动」模式下永不脉冲，避免无横屏布局的纯竖屏应用出现无意义闪烁；若遇到未收录的同类应用，长按快捷应用图标将横屏铺满设为「总是」即可手动启用脉冲，设为「关闭」则一律不脉冲。
  - **全部 47 款已支持车型尺寸核查**：5 款竖屏仪表（448×736 ~ 600×1024，`sw = 360dp`）按竖屏手机布局，不触发脉冲；其余 42 款横屏仪表（最小首驱 4.3 寸 `480×208 / 46dpi`，最大 `2048×968`，宽高比 `1.17 ~ 2.31` 均未超过高德 `maxAspectRatio = 2.5`）的脉冲 DPI 落在 `37 ~ 176`（守护进程与 `DisplaySpec.PULSE_MIN_DPI` 下限放宽到 `32`），**42 款全部可仅靠纯 DPI 脉冲破局**。
- 代价（已被下面的「同 dpi 方案」取代）：横屏下字的大小由 sw 决定，和虚拟屏像素多少无关；当时按仪表原生分辨率建屏。
- **2026-12-10 晚：同 dpi 方案（现行规则）**（小米 17 Pro / Android 17，高德、百度，详见 [验证记录](validation/same-dpi-render.md)）：
  - **布局乱和导航被结束的共同根因是 dpi 变化**：运行中的高德、百度只要 dpi 变了（原地改 dpi，或从手机 520dpi 移到虚拟屏 78/107dpi），布局就会乱，正在进行的导航也会结束、回首页（高德自己在 `onConfigurationChanged` 里重置页面，不是系统重建）。只改尺寸 / 比例不受影响；冷启动总是正常。
  - **所以虚拟屏 dpi 固定等于手机主屏 dpi**（`DisplaySpec.hostDpi`），尺寸按「最短边 526dp × 仪表比例」算（450RR：3111×1711/520），渲染后缩放到仪表分辨率（第 5 节）。实测：手机上正在导航的高德移到仪表、再移回手机、再放回仪表，导航全程不断，并自动在横屏 / 竖屏导航布局间切换（导航中高德方向为 `USER`）。字号由最短边决定：526dp 比原来的 722dp 大约 37%，与 CarWithin 跳转高德的观感接近；440dp 起拥挤、文字被截断。
  - **破局改为「宽高对调」的尺寸脉冲**：高德首页（非导航）冷启动或从手机切过来仍会竖条（`overrideOrientation=PORTRAIT`），百度从手机切过来也会。dpi 不变、把宽高对调约 0.8 秒再换回，即切到横屏（连测 4 次全部一次成功，宽屏比例也成功）；只改 10 像素无效，必须明显改变「高」。导航中做尺寸脉冲不会结束导航（原来的 dpi 脉冲会）。破局成功后原地换比例（更宽、1024×600 比例、竖屏、再回横屏）都不需要再脉冲。脉冲期间仪表和预览冻结在上一帧并提示「正在自动调整画面比例…」，免得用户以为出了问题。
  - **触发范围**：白名单（高德、百度）在「自动」下破局，其他应用只有设为「总是」才破局；同一应用两次破局仍是竖条（没有横屏布局，或显示区域收得接近方形），本次投屏在这个形状或更窄时不再对它破局，不会反复闪；屏幕变宽后重新试。
  - **改尺寸时宽和高要反向变**：横屏虚拟屏的宽高同向变化时，小米 17 Pro（Android 17）会把切换动画的旧画面画到手机主屏上闪约 0.2 秒（[实验](validation/safe-area.md#主屏闪屏)）。`DisplaySpec.resizeSizeFrom` 把尺寸微调几个像素避开，比例不变。
  - **兼容开关在 526dp 下不再自动打开**：`UNIVERSAL_RESIZABLE_BY_DEFAULT` 只在最短边 ≥ 600dp 时生效。实测锁竖屏的系统计算器在 526、600、722dp 下开了开关都还是竖条，`OVERRIDE_ANY_ORIENTATION(_TO_USER)` 也无效（只测了这一个纯竖屏应用）；用户指出现在 720dp 下很多应用也只有竖屏，据此按字号优先取 526dp。关掉高德的兼容开关后重测，冷启动和从手机切过来都照样能靠宽高对调破局，所以自动模式不再打开它不影响高德。快捷栏的「横屏铺满」在横屏仪表上始终可设，用来控制是否破局。
- 系统应用（设置 targetSdk 37、便签、天气、计算器、时钟）在 600dp 和 720dp 的虚拟屏上都是竖屏 letterbox（未开兼容开关）。

**已解决**（同 dpi 方案）：仪表分辨率再小也按手机 dpi 渲染、最短边固定 526dp 再缩放，不再受仪表像素数限制。

**2026-12-10 实测补充：运行中的高德被原地调 dpi 会不会变形**（详参 [验证记录](validation/landscape-letterbox.md)）：
- 正常使用路径（`1280×720/160` → `640×352/78`、手机主屏冷启 → `640×352/78`、平板态切手机再「放回仪表」、`480×720` → `640×352/78`）均保持正常的左下角悬浮卡片平板布局；手机端预览框也已同步改为订阅 `DisplaySession.specState` + 等比居中绘制（`fitFrameRect`），不再因 `resize` 拉伸。
- 极端跨倍 DPI 跳变（例如同一高德进程从 `213dpi` 跳到 `46dpi`，或长期保活反复在 `520 / 213 / 78 / 46dpi` 间多次切换）时，高德自身缓存的卡片像素尺寸仍可能算乱（卡片变宽或首页底栏拉满全宽、图标裁切）；自动强杀会打断导航，已选车时优先按目标车原生分辨率建屏减少跳变，后续可考虑补手动「重启应用」兜底按钮。

### 6.3 输入法

- 守护进程建屏时调用 `IWindowManager.setDisplayImePolicy(displayId, DISPLAY_IME_POLICY_FALLBACK_DISPLAY)`：在虚拟屏里点输入框，**键盘弹在手机主屏上，打的字进虚拟屏里的输入框**。仪表上不出现键盘，虚拟屏分辨率也不必为了给键盘留地方而调高。接口 `setImePolicy` 可切换为 `LOCAL`（键盘在虚拟屏上）或 `HIDE`。
- 实测（2026-12-09，解锁状态，高德搜索框）：`FALLBACK_DISPLAY` 下输入法窗口在主屏（display 0）可见，在手机键盘上拼音选词后文字出现在虚拟屏的搜索框里；对照 `LOCAL`，键盘出现在虚拟屏上（即 CarWithin 等方案里键盘占掉小屏的问题）。
- 早先 `LOCAL` 下：微信输入法显示在虚拟屏上，注入点击可以打字，160dpi 横屏下会进入全屏 extract 模式。
- 锁屏状态下高德的弹键盘请求被取消（`onCancelled at PHASE_CLIENT_REPORT_REQUESTED_VISIBLE_TYPES`），**原因未确认**，需要单独验证。
- **退回主屏不可靠（2026-12-11）**：小米 17 Pro 上能不能弹，取决于主屏键盘控制目标的遗留状态。是 MotoDeck 窗口时能弹；变成系统远程控制器（弹过一次、锁屏、拉过通知栏之后）就每次都被中止。改窗口 flag 解决不了。见 [验证记录](validation/vd-ime-proxy.md)。

**代理输入（协议版本 6 起，预览里的输入走这条路）**：

- 守护进程以 shell 身份连接 `UiAutomation`（带 `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES`，不暂停用户的无障碍服务），监听本 App 建的屏上可编辑输入框的焦点事件，通知 App。
- App 让手机主屏上一个**看不见的输入框**拿焦点、弹系统键盘。用户打的字（拼音组字中的部分除外）由守护进程用 `ACTION_SET_TEXT` 实时写进对方输入框，在预览里直接看到。键盘上的搜索键对应 `ACTION_IME_ENTER`；收起键盘即结束这次输入；光标始终在末尾。
- 系统对每个无障碍动作都会先把目标窗口设为焦点（AOSP `performAccessibilityActionInternal` → `requestWindowFocus`），所以每次写完立即对 MotoDeck 的输入框 `ACTION_FOCUS`，把焦点拿回来。虚拟屏策略必须保持 `FALLBACK_DISPLAY`：`HIDE` 下焦点一过去系统就收起键盘。
- 每次输入框获得焦点，守护进程给一个输入编号，App 写入、执行时带上，对不上就不做；App 换输入框时丢掉还在排队的旧内容。这样切换输入框时，上一个输入框的内容不会写进新输入框。
- 用户收起键盘或执行搜索后，守护进程忘掉这次输入：对方应用回到搜索页、复用同一个输入框时，再获得焦点算新的输入。结束后 1 秒内同一个输入框的焦点通知（写入、搜索带来的焦点来回）不算。
- 密码框不把现有内容发给 App（读到的多半是圆点），隐形输入框从空白开始，打第一个字就整体替换原密码。
- 输入法只确认组字、不改文字时，也补一次同步。键盘连试 3 次都弹不出来就结束这次输入，不让隐形输入框占着焦点。
- 只在预览显示时监听。同一时间系统只允许一个 UiAutomation，监听期间电脑上的 `uiautomator dump` 会失败。
- 实测：高德、百度的拼音选词实时同步，收起后再点能继续，搜索键能执行。写入时焦点会离开 MotoDeck 几十毫秒，这期间经窗口分发的按键事件会被系统丢掉（输入法的退格是按键事件）。所以隐形输入框用原生 EditText，在输入连接里直接把退格、回车、单字符按键变成删除 / 搜索 / 上屏，不经过窗口；每次内容变化立即写，实测快速连删、卡在写入时刻删都不丢。锁屏、密码框和实车**未验证**。

## 7. 输入

- 仪表上的触摸和按键，换算成虚拟屏坐标后，由守护进程通过 `InputManagerGlobal.injectInputEvent` 并 `setDisplayId` 注入，实测点击和拖动都有效。
- 需要为每款仪表建立坐标映射（缩放、裁边、旋转）和按键映射。
- App 自己的预览窗口如果要支持点击透传，窗口必须是 `FLAG_NOT_FOCUSABLE`，否则会把输入法焦点从虚拟屏抢回主屏（CarWithin #271 的经验）。代理输入（6.3）之后，预览里的文字输入不再依赖输入法焦点留在虚拟屏。

## 8. 守护进程生命周期

### 8.1 拉起

```mermaid
sequenceDiagram
    participant A as MotoDeck App
    participant S as 系统设置
    participant D as adbd
    participant M as 守护进程
    A->>A: 尝试连接已有守护进程（广播请求 / 等待 Binder）
    alt 守护进程已在运行
        M-->>A: 送出 Binder
    else 需要拉起
        A->>A: 记账：保存两个调试开关的原始值
        A->>S: 按需临时打开无线调试（和 USB 调试）
        A->>A: NsdManager 发现 _adb-tls-connect._tcp 端口
        A->>D: 用已配对的密钥 TLS 自连 127.0.0.1:端口
        A->>D: setsid app_process 拉起守护进程
        M-->>A: 显式广播送出 Binder，HELLO 握手
        A->>S: 恢复无线调试原值
    end
```

`app_process` 拉起命令：

```sh
APK=$(pm path <包名> | cut -d: -f2 | tr -d '\r')
CLASSPATH=$APK setsid app_process /system/bin --nice-name=motodeck_daemon <包名>.daemon.DaemonMain <App uid> </dev/null >daemon.log 2>&1 &
# 必须在同一条命令里等守护进程出现再返回：sh 退出后 adbd 会清理进程组，
# 后台子进程若还没执行到 setsid() 会被连带杀掉（M0 实测踩坑）
for i in $(seq 1 50); do pidof motodeck_daemon && break; sleep 0.1; done
```

首次使用需要做一次配对：在系统"无线调试"里用配对码把 MotoDeck 内置 ADB 客户端的密钥加入信任列表，之后长期有效。配对实现（SPAKE2 + TLS）可参考 Shizuku 或 libadb-android（均为 Apache-2.0）。M0 已验证：配对、自连、拉起与开关恢复全部可行，重启后配对和授权都保留（[验证记录](validation/m0-selflaunch.md)）。

配对流程（用户看的图文教程：[docs/guide/pairing.md](guide/pairing.md)；App 配对页里的「看图文教程」打开同样内容的内置页面 `ui/PairingTutorial.kt`，截图在打包时取自 `docs/images/pairing/`，不联网也能看）：

- 系统「使用配对码配对设备」弹窗必须一直开着，切走就关、配对码作废。所以由前台服务在后台用 mDNS 找配对端口，找到后在通知里放「输入配对码」输入框（与 Shizuku 相同）。
- 配对页按进度提示下一步：还在找弹窗时通知里没有输入框是正常的；找了 20 秒还没找到、5 分钟没找到、配对码不对、弹窗已关，各给出处理办法。
- **通知里输不了时的兜底**：MotoDeck 开成小窗或和设置分屏，配对页最上面出现配对码输入框，对照弹窗输入。只在小窗 / 分屏时给：全屏切回 MotoDeck 时弹窗已经关了，那时输入必然失败。
- 配对失败分两类：端口明确拒绝配对码算「配对码不对」，留在输入状态直接重输；端口连不上算「弹窗已关」，重新找弹窗。记下的端口全连不上时，先找一次当前端口、用同一个配对码再试（弹窗重新打开过时换了端口）。
- 每条配对通知都带「取消」；取消后后台的查找、配对线程不再更新进度和通知（[验证记录](validation/pairing-cancel.md)）。

### 8.2 存活条件（实测）

| 场景 | 守护进程 |
|---|---|
| `setsid` 后电脑端 `adb kill-server`，30 秒后重连 | ✅ 存活（ppid = 1） |
| USB 调试开、无线调试关 | ✅ 存活 |
| USB 调试关、无线调试开 | ✅ 存活（adbd 不退出） |
| USB 调试和无线调试都关 | ❌ adbd 被 init 停止，守护进程 1 秒内被连带杀掉 |
| 主屏息屏锁屏 5.5 分钟 | ✅ 存活，持续出帧 |
| 手机重启 | ❌ 必然消失，需要重新拉起 |

被连带杀掉的原因：守护进程继承了 adbd 的 cgroup（`/system/uid_0/pid_<adbd>`），init 停止 adbd 时会清理整个进程组。shell 权限下目前没有已知办法脱离这个 cgroup。

### 8.3 调试开关策略（用户已确认）

**不强制用户平时关闭调试，也不改动用户的选择：开着的不动，关着的临时打开，用完恢复原样。**

| 用户原状态 | 拉起时 | 握手成功后 | 投屏结束后 |
|---|---|---|---|
| USB 开、无线开 | 不动 | 不动 | 不动 |
| USB 开、无线关 | 临时打开无线 | 立刻关回无线 | 不动 |
| USB 关、无线开 | 不动 | 临时打开 USB 保活（无线不动） | 关回 USB；无线不动 |
| USB 关、无线关 | 临时打开 USB 和无线 | 立刻关回无线，USB 留着保活 | 关回 USB（守护进程随之退出） |

「USB 关、无线开」这一行原来是全不动：守护进程只靠无线调试活着，一离开 Wi‑Fi 系统关掉无线调试，守护进程就退出了。
现在拉起成功后只要 USB 调试是关的，一律临时打开并记账；服务已在运行、USB 调试被关掉时，主界面提示条给「保持运行」做同一件事。
「投屏结束后」指停止后台服务；守护进程意外退出且 8 秒内没被重新拉起时，也关回临时打开的 USB 调试。
用户为配对手动打开的无线调试，第一次启动后是否关回（交互设计 Q3）待用户确认，目前不动。实现：`Launcher.keepAlive`、`Launcher.onDaemonDied`（待实测：本机 USB 调试常开，这条路径没走到）。

保护措施：

1. **先记账再修改**：原始值先写进持久化存储再改开关；App 崩溃或被杀后，下次启动发现有未恢复的记录就补上恢复。
2. **只恢复自己改过的开关**：恢复前检查当前值是否仍等于我们设置的值；如果期间用户手动改过，以用户为准。
3. **失败也恢复**：没连 Wi-Fi、自连超时、握手失败时，同样恢复原状。
4. 不改动开发者选项总开关 `development_settings_enabled`。

**Android 17 QPR1 起读不到开关状态**（[issue #10](https://github.com/zhanxin-xu/MotoDeck/issues/10)）：AOSP 给 `adb_enabled`、`development_settings_enabled` 加了 `@Readable(redactedValue = "0")`，普通应用（拿到 `WRITE_SECURE_SETTINGS` 也一样）读到的永远是 0；Pixel 从 QPR1 起生效，PixelOS 等跟着生效。shell 读到的是真实值、`adb_wifi_enabled` 不受影响，这两点来自 AOSP 改动和 LineageOS 的讨论，属资料推断，还没在受影响的手机上实测（拉起成功时日志会记下本机和守护进程的读数）。系统只会把 1 报成 0，且两项总是一起屏蔽，所以 App（`DevSettings`）这样判断：读到 1 就是开；本机读到开发者选项是 1 时，读到的 USB 调试 0 也可信；Android 17 以下读到 0 就是关；其余情况问守护进程（`getGlobalSetting`），守护进程不在就算「不知道」。「不知道」时：

- 运行检查的「开发者选项」「USB 调试保持打开」改成用户点「我已打开」确认；无线调试开着、或已经配对成功过，也算开发者选项开着。守护进程起来后，读到 USB 调试真实是开的就记成确认（App 临时打开的不算），读到是关的就撤销确认。开机自动启动在守护进程起来前靠这份确认判断 USB 调试是否常开。
- **不知道原值就不临时打开、不记账**：拉起时 USB 调试状态不明就不碰它，等守护进程起来后按真实值走上表。自动拉起一律不临时打开 USB 调试（本来就只在它常开时进行）；确认过时了（守护进程读到其实是关的）就只靠无线调试活着，并撤销确认。
- 0.1.0-preview.11 及以前在这类系统上每次拉起都会把 USB 调试误记成「临时打开」。升级后第一次启动时，如果读数可能被屏蔽且账上有这一笔，只删账、不动开关，免得按旧账关掉用户自己开着的 USB 调试。
- 恢复时读不到（守护进程已退出）就按账关回：账上有说明是我们从关打开的，用户期间只可能把它关掉，写 0 不改变什么；照顾不到的只有用户关掉后又自己打开。停止服务前先让守护进程读一次真实值，尽量不走这条路。

在受影响的系统上，目前只有 issue #10 报告人反馈 PixelOS 17 装 0.1.0-preview.12 后能完成配对（[验证记录](validation/android17-dev-settings-redacted.md)），报告人贴回的日志里 USB 调试显示为「开」（App 自己在这类系统上只会读到 0），间接说明守护进程读到了真实值；开机自动启动在受影响的系统上尚未验证。debug 版可以用 `FAKE_REDACT` 广播在不受影响的手机上模拟屏蔽。

### 8.4 Wi-Fi 依赖

无线调试只在手机连着 Wi-Fi 时才能打开：没连 Wi-Fi 时，无论 App 写设置还是用户手动打开，系统都会拒绝（`AdbDebuggingManager: Not connected to any wireless network. Not enabling adbwifi.`，已验证）；Wi-Fi 断开或切换网络时，系统也会关闭无线调试。所以**只有拉起守护进程的那一刻需要 Wi-Fi**；拉起后只要 USB 调试开着，Wi-Fi 怎么变都不影响守护进程（8.2）。Shizuku 的免 Root 启动有完全相同的限制。验证中 mDNS 同时在 WLAN 地址和 Wi-Fi 直连地址 `192.168.49.1` 上发现了无线调试服务。如果只连着仪表的 Wi-Fi 直连时也能自连拉起，路上就不依赖普通 Wi-Fi 了。**这一点尚未验证。**

另外，系统打开无线调试前会检查当前 Wi-Fi 是否是**受信任网络**（以前在这个网络上开过无线调试或勾选过「始终允许」）。在受信任网络上，App 写 `adb_wifi_enabled=1` 立即生效，重启后也一样（已验证）。在新网络上是否需要用户确认尚未验证。如果需要，应在家里或常用 Wi-Fi 上先拉起守护进程再出门，或在首次连接仪表网络时引导用户确认一次。

### 8.5 自动拉起（用户已确认，M1 实现）

借鉴 Shizuku 的开机自启：**开机后第一次连上 Wi-Fi 时，App 在后台自动拉起守护进程**，之后 Wi-Fi 怎么变都不影响。日常不需要手动拉起，出门前在家里或公司连着 Wi-Fi 时就已经就绪。

```mermaid
flowchart LR
    B[开机 BOOT_COMPLETED] --> W{已连 Wi-Fi?}
    W -- 否 --> C[排 JobScheduler 任务<br/>约束：Wi-Fi 网络]
    C -- 连上 Wi-Fi --> T
    W -- 是 --> T{该网络以前<br/>拉起成功过?}
    T -- 是 --> U{USB 调试<br/>本来就开着?}
    U -- 是 --> L[按 8.1 / 8.3 拉起并恢复开关]
    U -- 否 --> N
    T -- 否 --> N[不自动拉起<br/>通知提示手动拉起一次]
    L --> X[任务结束，本次开机不再触发]
```

规则：

1. **默认开启，首次引导配齐，可在设置里关闭**：避免手机半夜自动更新重启后，出门在没 Wi-Fi 的地方拉不起守护进程；在意部分银行 App 提示调试风险的用户可在设置里关闭，关闭后不注册任何回调。
2. **每次开机只排一次任务**（`BOOT_COMPLETED` 时）。App 升级会让旧守护进程退出，所以 `MY_PACKAGE_REPLACED` 时再排一次，升级后自动恢复。用户手动停止守护进程后，本次开机内不再自动拉起，不和用户抢；用户之后手动启动成功，则撤销这个标记。
3. **只在拉起成功过的网络上自动拉起**：App 自己记录拉起成功时的 Wi-Fi（按 BSSID）。系统会对未受信任的网络弹出确认框（8.4），后台自动触发会让用户莫名看到弹窗，所以新网络一律只发通知，由用户手动拉起一次。
4. **只有 USB 调试本来就开着才自动拉起**。如果 USB 调试是关的，自动拉起就得把它打开并一直留着保活（8.3 第四行），等于整个开机周期都开着 USB 调试，违背"临时打开、用完恢复"；这种情况只发通知，由用户手动拉起。无线调试照常临时打开、握手后关回。
5. 开关处理与手动拉起完全一致（8.3）：先记账、失败也恢复。
6. 不常驻服务等网络：开机广播里排一个带「Wi-Fi 网络」约束的 JobScheduler 任务，连上 Wi-Fi 时由系统在后台执行。不用 `registerNetworkCallback(PendingIntent)`，因为从它唤醒的广播里不能启动前台服务，而 Job 本身就允许在后台运行约 10 分钟。
7. 网络标识优先用 BSSID；没有定位权限时系统返回的 BSSID 是占位值 `02:00:00:00:00:00`，此时改用网关地址与网段作为标识（可能误判为同一网络，最坏结果是系统弹出一次确认框）。

M1 实测（[验证记录](validation/m1-skeleton.md)）：

- 打开「自启动」后两次重启都收到了 `BOOT_COMPLETED`，开机广播到达后约 7 秒守护进程就绪，全程不用打开 App。没有测不开自启动的情况。
- 开机广播里只排 JobScheduler 任务，没有碰到 Android 15 的开机前台服务限制。
- **开着 VPN 时**，App 的默认网络是 `WIFI|VPN`，网络请求必须去掉默认的 `NOT_VPN`，否则任务永远不执行；找 Wi-Fi 网络时也要排除 VPN。
- 没有定位权限时读不到 BSSID，网络标识用 IPv4 网关加网段。
- 拉起时读 adb shell 输出要设超时，并以收到守护进程 Binder 为准：开机高负载时实测出现过 libadb 收不到流结束、永久阻塞，导致开关没有恢复。现在先恢复开关再断开 adb；App 启动时，账上的无线调试无论守护进程是否存活都会补恢复。

## 9. 后台与冻结

- 守护进程是 shell 进程，不受应用待机和冻结策略管理。
- 被启动到受信任虚拟屏上的 App 属于前台可见。验证中 HyperOS Greezer 主动放弃冻结高德：`updateFreezeOp: uid=10315 discarding, app is fg/visible reason=TOP_APP`，5.5 分钟息屏锁屏期间 `cgroup.freeze=0`。
- MotoDeck App 本身仍需前台服务；在 HyperOS 上仍建议把省电策略设为"无限制"（CarWithin 的已知经验：锁屏时 Greezer 会冻结 App）。

## 10. 安全设计

守护进程以 shell 身份运行，能注入输入、启动 App。设计不当就是一个任何 App 都能利用的提权通道，因此：

1. **守护进程校验调用方**：每次 `onTransact` 都校验 `Binder.getCallingUid()` 等于 MotoDeck 的 uid（拉起时作为参数传入，守护进程启动时通过 `PackageManager.getPackagesForUid` 核对它属于 `dev.motodeck`，不属于就退出）。debug 版包名为 `dev.motodeck.debug`，拉起时把包名一并传入，守护进程只接受这两个包名；两个版本可同时安装，守护进程的进程名、目录、pid 文件按包名分开（正式版 `motodeckd`、`/data/local/tmp/motodeck`，debug 版 `motodeckd-debug`、`/data/local/tmp/motodeck-debug`），互不结束对方。签名核对尚未实现：同一包名在系统里只能装一个，且只有本 App 能执行拉起命令，暂不构成缺口。
2. **App 校验守护进程**：Binder 接收器校验发送方 uid 为 2000（API 34+ 用 `BroadcastReceiver.getSentFromUid()`；更低版本改用 ContentProvider `call()` 搭配 `Binder.getCallingUid()`）。
3. **最小接口面**：不提供执行任意命令的接口；`startActivity`、注入、代理输入的写入只允许作用于 MotoDeck 建的虚拟屏（代理输入只写获得焦点的可编辑输入框，长度有上限，日志只记长度、不记内容）；兼容开关只能动 `UNIVERSAL_RESIZABLE_BY_DEFAULT`；组件名、包名用正则校验，`am` 以参数数组执行，不经过 shell 解析。
4. **版本握手**：App 升级后，守护进程仍运行旧代码，`HELLO` 发现版本不一致时由 App 关闭旧进程并重新拉起。
5. 守护进程拉起后**常驻待命**（自动拉起要求它在出门前就已就绪），但不主动做任何事。App 在 `HELLO` 时交给守护进程一个令牌 Binder，守护进程 `linkToDeath`：App 进程死亡时，立即释放它建的所有虚拟屏（兼容开关长期保持，不恢复，见 6.2）。守护进程在收到 `SHUTDOWN`，或发现自己所在的 APK 已被替换（App 升级、卸载）时退出。

## 11. 兼容性

| 能力 | 最低版本 |
|---|---|
| 无线调试自连拉起 | Android 11 |
| 受信任屏、锁屏下保持解锁、独立显示组 | Android 13 |
| 虚拟屏独立焦点 | Android 14 |
| `UNIVERSAL_RESIZABLE_BY_DEFAULT` 按包覆盖 | Android 16 |

计划最低支持 Android 13，Android 14+ 为完整体验。M1 工程当前 `minSdk` 为 34（App 校验守护进程用的 `getSentFromUid()` 需要 API 34），支持 13 要改用 10.2 里的 ContentProvider 方案。

### 厂商差异

「实测」指在小米 17 Pro（HyperOS 4）上验证过；「资料」来自 [Shizuku 手册](https://shizuku.rikka.app/guide/setup/)与社区报告（Shizuku 的无线调试配对、启动方式与本方案相同，踩过的坑基本通用），未经本项目实测。

| 系统 | 需要用户做的设置 | 不做的后果 | 来源 |
|---|---|---|---|
| 小米 / 红米 / POCO（MIUI、HyperOS） | 通知样式改为「原生样式」；或把 MotoDeck 开成小窗 / 分屏，在配对页里输入配对码（8.1） | 配对通知里没有输入框，在通知里填不了配对码 | 实测；Shizuku 手册 |
| 同上 | 开发者选项里打开「USB 调试（安全设置）」 | shell 不能授权、不能注入输入：App 给自己授 `WRITE_SECURE_SETTINGS`、往虚拟屏点击都会失败 | Shizuku 手册；测试机已开（`persist.security.adbinput=1`），未测关闭的情况 |
| 同上 | 给 MotoDeck 开「自启动」 | 收不到开机广播，开机自动拉起不触发 | 实测开启时可用，未测不开 |
| 同上 | 用电脑 adb 安装需打开「USB 安装」（要登录小米账号）；用安装包安装不需要 | — | 实测 |
| OPPO / 一加 / realme（ColorOS） | 开发者选项里关闭「权限监控」 | shell 的权限操作被拦截 | Shizuku 手册 |
| 同上 | — | 有 ColorOS 14 报告：配对成功，但 Shizuku 服务起不来，原因不明 | [Shizuku issue #2241](https://github.com/RikkaApps/Shizuku/issues/2241) |
| vivo / iQOO（OriginOS） | 未知 | 没查到任何报告 | — |
| 华为 / 荣耀 | 旧版鸿蒙开发者选项里可能没有无线调试，本方案整体不可用；纯血鸿蒙不是 Android，不支持 | — | [Shizuku 讨论区 #431](https://github.com/RikkaApps/Shizuku/discussions/431) |
| 三星（One UI） | 未知 | 没查到相关报告 | — |

所有系统通用：

- **通知权限**：Android 13 起需要用户允许，否则没有配对通知。
- **允许后台运行**：配对时用户停在设置页，App 在后台用 mDNS 找配对端口。很多厂商会给后台 App 断网，结果一直找不到配对端口（Shizuku 手册有同样的提示）。OPPO、vivo 的后台管理一向比较严，最可能出问题。
- **自启动 / 关联启动**：各家名称不同，开机自动拉起都需要。

上架给别人用之前，至少要在一台 OPPO 和一台 vivo 上把「配对 → 拉起 → 投屏 → 重启自动拉起」完整测一遍。

目前**只在小米 17 Pro 一台设备上完成了验证**。

## 12. 技术验证结果（2026-12-09）

设备：小米 17 Pro（`25098PN5AC`），Android 17 / SDK 37，HyperOS `OS4.0.8.0.XBLCNXM`；高德 17.05（targetSdk 35），百度地图（targetSdk 33），微信输入法。

| # | 验证项 | 结果 |
|---|---|---|
| 1 | shell 进程创建受信任虚拟屏 | ✅ |
| 2 | 高德完整版运行在虚拟屏上，无 102 拦截 | ✅ |
| 3 | 任意 App（百度地图） | ✅ |
| 4 | 横屏铺满（sw ≥ 600 + 兼容开关） | ✅ |
| 5 | 反射注入触控 | ✅ |
| 6 | 锁屏息屏持续出帧（5.5 分钟） | ✅ |
| 7 | Greezer 不冻结虚拟屏上的 App | ✅ |
| 8 | 虚拟屏输入法（解锁） | ✅ |
| 9 | 虚拟屏输入法（锁屏） | ⚠️ 未确认 |
| 10 | 普通 App ↔ 守护进程 LocalSocket | ❌ SELinux 拒绝 |
| 11 | 普通 App ↔ 守护进程 Binder | ✅ |
| 12 | App 的 Surface 交给守护进程建屏 | ✅ |
| 13 | App 切换无线调试 / USB 调试 | ✅ |
| 14 | App 用 mDNS 获取无线调试端口 | ✅（30~75ms） |
| 15 | 守护进程脱离电脑 adb 后存活 | ✅ |
| 16 | 两个调试都关时存活 | ❌ |
| 17 | 本机 ADB 配对与自连拉起（含两个调试都关、拔线） | ✅（M0，约 5~6.5 秒） |
| 18 | 只连 Wi-Fi 直连时自连 | ⏸ 未验证 |
| 19 | 手机重启后自连拉起 | ✅（配对与授权都保留，一键拉起） |
| 20 | 在未受信任的 Wi-Fi 上打开无线调试 | ⏸ 未验证（系统会检查当前网络是否受信任） |
| 21 | 正式工程：Binder 接口建屏、启动、注入、App 死亡清理、升级后守护进程退出 | ✅（M1） |
| 22 | 开机后首次连上 Wi-Fi 自动拉起（含开着 VPN） | ✅（M1，两次重启） |

逐项细节见验证记录：[虚拟屏验证](validation/vd-poc.md)（1~16、18）、[M0 自连拉起](validation/m0-selflaunch.md)（17、19、20）、[M1 工程骨架](validation/m1-skeleton.md)（21、22）。验证程序与复现步骤见 [`poc/`](../poc/README.md)。

## 13. 路线图

| 阶段 | 内容 | 完成标准 |
|---|---|---|
| M0 | 本机配对与自连拉起 | 不接电脑，从 App 内拉起守护进程，并按 8.3 恢复开关。✅ 2026-12-09 完成（[记录](validation/m0-selflaunch.md)） |
| M1 | 项目骨架 | 守护进程入口、Binder 接口、版本握手、调用方校验、前台服务；开机后首次连上 Wi-Fi 自动拉起（8.5）；拉起前检查 Wi-Fi、识别新网络确认弹窗。✅ 2026-12-09 完成（[记录](validation/m1-skeleton.md)；新网络弹窗未实测） |
| M2 | 出图 | 从 CarWithin 引入仪表协议与传输；实现虚拟屏 `FrameSource`；先接通一款仪表（凯越 450RR 曼岛一代，设计见 13.5） |
| M3 | 交互 | 触控和按键映射、输入法、预览窗口点击透传 |
| M4 | 适配 | 各仪表分辨率与 dpi 策略、横屏兼容开关管理、Wi-Fi 直连自连与新网络信任、多机型验证 |

## 13.5 仪表协议层与车辆配置（M2）

### 原则（用户已确认）

1. **车辆是配置**：分辨率、帧率、码率、编码、用哪种连接方式、哪个协议族及其参数，都是一份车辆配置里的数据，不写成代码分支。
2. **协议按协议族抽象复用**：协议层只认参数，不出现车型名。CarWithin 把车型名混进 `Transport` 枚举、在 `TailingConnection` 里用 `profile.hondaTft()`、`easyConnBle()` 等十几个判断分支，这是 MotoDeck 要避免的写法。
3. **单车适配写清楚**：每款车一份适配说明（`docs/vehicles/`），写明用了哪些参数、为什么、来源、是否实测。确实无法用参数表达的特例才单独写代码，并在代码与说明里同时注明。

### 分层

```mermaid
flowchart LR
    VD[虚拟屏<br/>ImageReader] --> F[帧源<br/>最新一帧 Bitmap]
    F --> E[编码<br/>GL → MediaCodec H.264]
    E --> P[协议族会话<br/>如 PXC]
    L[连接<br/>如 亿连蓝牙配网 + Wi-Fi 直连] --> P
    C[车辆配置] -.参数.-> E & P & L & VD
```

| 层 | 包 | 职责 |
|---|---|---|
| 车辆配置 | `dev.motodeck.cluster.vehicle` | `VehicleProfile`：车名、仪表画面规格、连接方式及参数、协议族及参数、验证状态、适配说明链接 |
| 连接 | `dev.motodeck.cluster.link` | 找到仪表并建立网络，交出 `ClusterRoute`（本机接口、本机地址、仪表地址） |
| 协议族 | `dev.motodeck.cluster.protocol` | 握手、媒体协商、保活、按仪表节奏发帧；接口 `ClusterProtocol` |
| 编码 | `dev.motodeck.cluster.video` | 按仪表协商的尺寸建 H.264 编码器，按帧率重复送最新一帧（仪表逐帧拉取，画面不变时也要有帧） |
| 编排 | `dev.motodeck.cluster.ClusterSession` + `session.ProjectionService` | 虚拟屏与仪表会话生命周期分开：`ensureDisplay` 没有就建、有就调整到仪表分辨率（见下）→ 连接 → 协议 → 编码循环；仪表协商的尺寸与配置不同时就地调整虚拟屏；仪表会话任一环节失败只结束会话并释放热点，虚拟屏和应用保留，直到「关闭虚拟屏」、停止后台服务或守护进程退出。虚拟屏存在期间前台服务常驻一条低优先级通知（交互设计 5.5）。分级重连：画面推送断了而连接层还在时，按车辆配置 `reconnect` 退避自动重新握手；连接层断了（如熄火）结束会话，界面和通知给「重新连接」，按绑定的蓝牙地址直连。例外是 `reconnect.relink` 的车型（目前只有乐骑机车通用，照乐骑机车的做法）：画面断了或握手前蓝牙断了就全部释放，隔 200ms 从头连接，不设次数上限，只有原版会停下或出错的情况（协议抛 `ClusterProtocol.Fatal`）才结束 |

画面走 虚拟屏 → `SurfaceTexture` → GPU 缩放 → `ImageReader` → Bitmap → GL → 编码器（第 5 节），不做零拷贝。

**虚拟屏规则（所有车型统一，`DisplaySpec.forCluster`）**：

1. dpi = 手机主屏当前 dpi（`DisplaySpec.hostDpi`，手机改显示大小时跟着变）。应用在手机和仪表之间移动、仪表换比例时 dpi 都不变，高德不会重置页面、导航不会被结束（6.2「同 dpi 方案」）。
2. 逻辑尺寸 = 仪表比例 × 目标最短边：横屏仪表最短边 526dp（`TARGET_SW_DP`），竖屏仪表 360dp（手机布局）；长边超过 4096 时按比例缩小。输出尺寸 = 仪表分辨率，由 GPU 缩放（第 5 节）。握手时仪表报的尺寸不同，就地调整比例和输出尺寸，不重建屏、不改 dpi。用户收过边（`ScreenInsets`，四边各占整屏的百分比）时，比例和最短边按剩下的区域算，输出尺寸仍是整屏；投屏中重算尺寸时用虚拟屏当前的四边，不用连接时的旧值。
3. 车辆设置里的「显示大小」调的是仪表等效 dpi（`DisplaySpec.clusterDpi`：仪表分辨率下多大 dpi 才有同样的最短边，自动值 = `短边 × 160 ÷ 526`），车辆配置里的 `layoutDpi` 也是这个意思；限制在 40~480。

例（手机 520dpi）：450RR 640×352 → 3111×1711/520（仪表等效 107dpi）；没有车时 1280×720 → 3040×1710/520；竖屏 480×720 → 1172×1758/520（等效 213dpi）。输入法默认弹在手机主屏（6.3），所以不用为了键盘调高虚拟屏分辨率。

### 移植基准

- CarWithin 上游 `xmz28/CarWithin` main `4e2ebf2`，合并 #271（`d97caf2`）、#276（`9d56b2a`）、#277（`9a969cb`）、#278（`319903f`）、#279（`1e99445`）、#280（`ef0da94`）后的状态（用户已确认）。六个 PR 无冲突合并。
- 六个 PR 在 MotoDeck 中的处理：

| PR | 内容 | MotoDeck |
|---|---|---|
| #271 | 非全屏预览时不抢虚拟屏输入法焦点 | 原则已在第 7 节；M3 做预览点击透传时落实 |
| #276 | 亿连蓝牙建网轮询、Wi-Fi 直连组复用 / 清理、BUSY 重试、停播释放热点 | **已移植**（连接层与 `ClusterSession.stop()`） |
| #277 | CarLife 高清画布按目标尺寸转码 | 不适用：MotoDeck 不解码 CarLife，虚拟屏按仪表宽高比直接建 |
| #278 | CarLife 音频缓冲 | 不适用：没有 CarLife |
| #279 | 小米 CarWith 高德完整地图 | 不适用：高德直接跑在自己的虚拟屏上 |
| #280 | 全屏预览横屏适配 | M3 预览界面时参考 |

车辆相关页面按进入顺序逐层返回，顶部返回和系统返回采用相同规则。「我的车辆」弹层保留来源页，车型列表保留搜索词和滚动位置。返回时先退出搜索，再回到上一级列表。思骑连接准备页可以退回连接方式选择，添加车辆时再退回屏幕形状选择；重新绑定可以退回车辆设置。连接成功后清空本次选择历史并回首页。

从「我的车辆」进入添加或重新绑定时，连接页与首页一样检查后台服务是否运行当前版本。服务未就绪时可原地启动，启动完成后再扫描或连接。创建虚拟屏、启动默认应用时发生的异常直接在连接页提示并允许重试，仪表会话建立后的失败仍由会话上报。

### 已支持的协议族与车型

| 协议族 | 连接方式 | 车型（配置） | 状态 |
|---|---|---|---|
| PXC（亿连 / CarbitLink 的 RV 投屏，TCP） | 亿连蓝牙配网 + 手机建 5GHz Wi-Fi 直连组 | [凯越 450RR 曼岛一代（亿连仪表）](vehicles/kove-450rr-man-island-1.md)、[450R 24 款（亿连仪表）](vehicles/kove-450r-2024.md)：2026-12-13 起并入下方的亿连骑行通用，车型列表不再单列；原配置保留为诊断页的手动入口 | 实车测试通过（450RR 曼岛一代 2026-12-09；450R 24 款由车友验证） |
| PXC，亿连 Wi‑Fi 族的 6 种方言（[说明](vehicles/easyconn-family.md)） | 手机加入仪表的 Wi‑Fi 直连组；部分车型也可连仪表热点 | 本田 / 新大洲本田 4 款、赛科龙 RT150E、春风 7 款、贝纳利 2 款、无极 2 款、升仕 4 款、钱江 SRT550、凯越 450RR 高性能版，共 22 款（[车型表](vehicles/README.md)） | 已移植，待实车测试（实验） |
| PXC 厂商自家 App 分支，5 种方言（[说明](vehicles/pxc-vendor-family.md)） | 手机加入仪表的 Wi‑Fi 直连组 | 台铃 4.3 寸（JPEG）、极核 6.2 寸 / AE5i Pro / SE+ / AE2 Pro / AE4i Pro+ / AE3 / AE6、钱江赛 450 / 骁 650，共 9 款 | 已移植，待实车测试（实验） |
| [思骑出行通用](vehicles/thinkerride.md)（TCP 推送） | 手机连接仪表热点，按需启用蓝牙辅助 | 通用仪表及 6 个品牌入口置顶，共用同一档位，支持扫码；仪表不报尺寸，连接前选屏幕形状（列出已知车型，从品牌入口进来只列该品牌）。放行条件、版本识别和蓝牙封包按思骑出行 3.7.1 的行为核对，思骑凭账号放行已激活仪表的那一条改为本机记录加用户确认（[协议说明](vehicles/thinkerride-family.md)） | 实验，待实车测试 |
| [亿连骑行通用](vehicles/easyride.md)（PXC） | 先扫仪表二维码（加入仪表热点或 Wi‑Fi 直连），没有二维码时用亿连蓝牙配网 | 通用仪表入口，凯越下有快捷入口（450RR 曼岛一代、450R 24 款）。回包按仪表自己报的字段走，与亿连骑行 5.3.0 一致，不按车型分方言；与 450RR 做法不同的每一项都能在 Debug 版里切换，用于实车对照 | 实验；450RR 曼岛一代实车按默认做法投屏正常（[记录](validation/easyride-450rr.md)），其他仪表待测 |
| 九号 UDP（类 RTP，7 寸再套 KCP，[说明](vehicles/ninebot-family.md)） | 手机加入仪表的 Wi‑Fi 直连组 | 九号 4.3 寸（JPEG）/ 5 寸 / 7 寸，共 3 款 | 已移植，待实车测试（实验）；车辆蓝牙唤醒未移植 |
| 首驱（PXC 式控制帧，手机发投屏请求后仪表回连，[说明](vehicles/shouqu-family.md)） | 手机连仪表的 Wi‑Fi 直连或热点 | 首驱 4.3 寸 / 5 寸（H.264、JPEG 两档）/ 6.2 寸，共 4 款 | 已移植，待实车测试（实验） |
| Yunmo（TCP 推 JPEG、逐张确认，[说明](vehicles/yunmo-family.md)） | 手机连仪表热点（网关 192.168.4.1）或加入仪表的 Wi‑Fi 直连组 | 凯越 625X、摩托莫里尼 X-Cape 1200，共 2 款 | 已移植，待实车测试（实验） |
| 凯越 TCP（控制口 + 视频口，H.264 Main，[说明](vehicles/kove-tcp-family.md)） | 手机连仪表热点（网关 192.168.13.1）或加入仪表的 Wi‑Fi 直连组 | 凯越 450RR 曼岛二代、800X 硬汉，共 2 款 | 曼岛二代[已验证（用户反馈）](validation/kove-450rr-man-island-2-owner.md)；800X 硬汉待实车测试（实验），底部 30 像素留边未移植 |
| [乐骑机车通用](vehicles/leqi.md)（尔雅，与凯越 TCP 同一套报文） | 蓝牙配网，手机建 5GHz Wi‑Fi 直连组或本地热点；控制口有无、视频走 TCP 还是 UDP 按仪表的蓝牙特征 | 通用仪表入口。顺序、间隔、兜底照乐骑机车 2.0.7 的行为；按仪表 `OK` 里的横屏尺寸和帧率编码；会话和配网单独实现，凯越 TCP 族的代码不变 | 实验，只跑过单元测试和假仪表，待实车测试 |

亿连 Wi‑Fi 族与 CarWithin 的差异都在方言参数和连接方式里，没有按车型名写的分支（见 [easyconn-family.md](vehicles/easyconn-family.md)）。台铃 / 极核这一支 PXC 的控制流程与亿连相反（默认每个请求都回、没见过的命令判失败），所以做成 PXC 的第二个分支：连接骨架共用（`PxcSessionBase`），收发各自实现、参数各自一份（`PxcVendorVariant`），同样没有车型名分支（见 [pxc-vendor-family.md](vehicles/pxc-vendor-family.md)）。画面格式（H.264 / JPEG）也是车辆配置（`VideoSpec.codec`），编排层按它选编码器。ThinkerRide 是另一套协议（手机监听、仪表回连、手机推送，CarWithin 移植自 MOTO-HUB），蓝牙辅助按用户选择启用。扫码可以请求指定热点，用户可选加密记住热点。控制与视频就绪后开始推帧，无需等待蓝牙确认或镜像通道。网络保持时各 TCP 端口单独等待重接（见 [thinkerride-family.md](vehicles/thinkerride-family.md)）。九号三种仪表只差画面方式（UDP 直推 H.264、KCP 可靠发送、JPEG），写成一个参数（见 [ninebot-family.md](vehicles/ninebot-family.md)）。Yunmo 两款车只差分辨率（见 [yunmo-family.md](vehicles/yunmo-family.md)）。凯越 TCP 两款在 CarWithin 里靠一个 `koveHard` 开关区分，拆成独立参数（见 [kove-tcp-family.md](vehicles/kove-tcp-family.md)）。首驱四款只差画面方式（JPEG 拉帧、SQ H.264 拉帧、H.264 推流）和允许的尺寸，写成参数（见 [shouqu-family.md](vehicles/shouqu-family.md)）。

### 实现状态

| 部分 | 文件 | 验证 |
|---|---|---|
| 亿连蓝牙帧 | `link/EasyConnBleFrames.kt` | 单元测试：CarWithin 实车抓到的帧逐字节比对、分包重组；握手回应、建网状态等按亿连骑行 5.4.1 的字段布局构造用例 |
| 亿连蓝牙配网 + 建 5GHz Wi-Fi 直连组 | `link/EasyConnBleLink.kt` | 手机自测：建组（`p2p0` 192.168.49.1，5200MHz）、在组地址上监听三个端口、组内地址按 App uid 走 `p2p0`、释放组 ✅（VPN 连着时未测）；蓝牙扫描见下 |
| 亿连骑行的扫码连接、通道选择、局域网发现 | `link/EasyConnQr.kt`、`EasyConnApLink.kt`、`EasyConnP2pLink.kt`、`EasyConnDiscovery.kt`、`EasyConnBleChannel.kt`、`EasyConnBinding.kt` | 单元测试：二维码解析、选通道、内容编码与官方结果一致、热点加密保存；连网部分只编译通过，未在手机和仪表上跑过 |
| PXC 帧格式 | `protocol/pxc/PxcFraming.kt` | 单元测试：分片、心跳字节、仪表标记位、坏长度、半个帧头 |
| PXC 会话 | `protocol/pxc/PxcSession.kt` | 单元测试：本机回环上的假仪表按实车时序跑完唤醒、身份（验签）、授权、显示参数、媒体协商、开流、时间同步、拉帧、两次 SWITCH_FRONT、P2C 心跳 |
| 亿连 Wi‑Fi 族方言 | `vehicle/EasyConnDialects.kt`、`protocol/pxc/PxcReplies.kt` | 单元测试：每种方言一个假仪表回环用例（`PxcDialectLoopbackTest`）；CarWithin 的媒体协商、二进制时间同步、升仕 150D 回显用例按原期望字节移植（`PxcRepliesTest`）；450RR 的全部参数取值钉住不变（`VehiclesTest`） |
| 台铃 / 极核分支 | `protocol/pxc/PxcVendorSession.kt`、`PxcVendorVariant.kt`、`PxcSessionBase.kt`、`vehicle/PxcVendorDialects.kt`、`video/JpegEncoder.kt` | 单元测试：每种方言的假仪表回环用例与失败路径（`PxcVendorLoopbackTest`）；CarWithin `ZeehoIdentityTest`、尺寸用例移植到 `VehiclesTest`；抽出共用骨架后亿连分支与 450RR 的回环用例不变 |
| ThinkerRide | `protocol/thinkerride/ThinkerRideFrames.kt`、`ThinkerRideSession.kt`、`ThinkerRideBle.kt` | 单元测试：握手报文、早到视频、晚到镜像、激活状态、手动尺寸、广播标志、二维码解析（`ThinkerRideProtocolTest`）；蓝牙报文和配对条件跑过单元测试，系统加网、GATT 与出画面尚未实车验证 |
| 九号 | `protocol/ninebot/NinebotFrames.kt`、`NinebotSession.kt`、`Kcp.java` | 单元测试：CarWithin 的抓包字节用例（`ProtocolTest`、`JpegProtocolTest`、`NinebotJpegHeartbeatTest`）逐项移植（`NinebotFramesTest`）；回环假仪表跑三种画面方式、超时与取消（`NinebotLoopbackTest`） |
| 首驱 | `protocol/shouqu/ShouquFrames.kt`、`ShouquSession.kt` | 单元测试：CarWithin iOS 冒烟测试的字节夹具（`ShouquFramesTest`）；回环假仪表按冒烟测试的时序跑四款仪表、身份与尺寸核对、超时与取消（`ShouquLoopbackTest`） |
| Yunmo | `protocol/yunmo/YunmoFrames.kt`、`YunmoSession.kt` | 单元测试：CarWithin iOS `MotorcycleProtocolSmoke.swift` 的 Yunmo 字节用例逐项移植（`YunmoFramesTest`）；回环假仪表跑握手、推送与确认、超时与取消（`YunmoLoopbackTest`） |
| 凯越 TCP | `protocol/kovetcp/KoveTcpFrames.kt`、`KoveTcpSession.kt` | 单元测试：CarWithin `ProfileTest`、`BmsMeterProtocolTest` 的凯越用例和 iOS `Kove450RRSmoke.swift` 的字节夹具逐项移植（`KoveTcpFramesTest`）；回环假仪表跑两种参数的握手、推送、尺寸报文、仪表退出、超时与取消（`KoveTcpLoopbackTest`） |
| 乐骑机车通用 | `link/LeqiBleLink.kt`、`protocol/leqi/LeqiFrames.kt`、`LeqiSession.kt` | 单元测试：开始投屏尺寸的 2560 上限、尺寸报文、IDR 判断、`OK` 按无符号读并取偶数、蓝牙名前缀、组名、IP 取值（`LeqiFramesTest`）；回环假仪表跑四种传输组合、每秒重发开始投屏且不设上限、收到 `OK` 后 0.5 秒开始编码与再次 `OK` 重建编码器、不可用的 `OK` 报错结束、积压只放行 IDR、头 60 包定下次 TCP 缓冲区、超过 UDP 上限的包结束会话、本机 UDP 口被占用、控制口断开不影响投屏与连不上（`LeqiLoopbackTest`）；蓝牙配网、系统默认编码器和会话层的从头重连只编译通过，未在手机上跑过 |
| 加入仪表直连组、连仪表热点 | `link/WifiDirectClientLink.kt`、`link/ClusterHotspotLink.kt` | 只编译通过，未连过真仪表 |
| 编码（新画布） | 同上 | 手机自测：448×736、480×720、1600×700、896×768 硬件编码，首帧含 SPS/PPS/IDR ✅ |
| 编码 | `video/H264Encoder.kt`、`GpuEncoderSurface.java` | 手机自测（当时虚拟屏为 1280×704，现已改为原生 640×352）：→ 640×352 Baseline L3.0 硬件编码，4 秒 118 帧，首帧含 SPS/PPS/IDR，`ffprobe` 解析正常 ✅ |
| 编排、服务、界面 | `ClusterSession.kt`、`ProjectionService`、`ui/`（主界面、连接页、车辆） | 不连仪表的部分手机自测通过（验证记录 #12~#40）；出画面、重新握手、熄火后重新连接待实车 |
| 保存的车辆 | `garage/Garage.kt`、`garage/ClusterConnect.kt` | 车辆 = 车型 + 绑定的仪表 + 显示大小 + 显示区域；第一次连接出画面才保存；已绑定时按蓝牙地址直连不扫描。手机自测 ✅ |

**亿连的扫码和蓝牙配网都要求手机 Wi‑Fi 开着**（不需要连上网络）：直连组由系统 Wi‑Fi 服务管理，Wi‑Fi 关着时一律拒绝建组。界面在连接前检查，没开就弹窗带用户去系统面板打开，打开后自动继续；与亿连骑行的异同见 [easyride.md](vehicles/easyride.md#连接方式)。

HyperOS 的蓝牙扫描另有一层系统自己的拦截：锁屏时 MotoDeck 发起的扫描会被拒（日志 `MIUI PERMISSION DENIED`），解锁后正常。用户在解锁状态下点扫描不受影响；以后做锁屏自动重连时要考虑这一点。详见 [验证记录](validation/m2-cluster-port.md)。

## 14. 风险与限制

1. **调试开关必须开一个**：守护进程运行期间，USB 调试或无线调试至少要开一个。检测调试状态的银行 App 在此期间可能提示风险。
2. **拉起依赖 Wi-Fi**：没有 Wi-Fi 且手机刚重启时无法拉起，需要接电脑或等连上 Wi-Fi。
3. **依赖隐藏 API**：`DisplayManager` 私有构造、`InputManagerGlobal`、`IWindowManager` 等可能随系统版本变化，需要按版本适配（scrcpy 的经验可参考）。
4. **厂商策略可能收紧**：厂商可能限制 shell 建屏、启动 App 或无线调试。
5. **小尺寸仪表的布局**：手机版高德在最短边小于约 686dp 的屏上只有竖屏布局；为了横屏，小分辨率仪表上字会很小（450RR 约 78dpi）。
6. **虚拟设备建屏的副作用**（6.1）：投屏期间 shell 持有一个 CDM 应用串流配对和对应角色，停止投屏即删除；守护进程被强杀时配对会留到下次启动才清（已实测）。只在 Android 17 及以上启用；17 上只有小米 HyperOS 4 实测过、PixelOS 17 有一位用户反馈有效，其他 17 系统待验证，出问题时会自动退回普通虚拟屏（也就回到锁屏可能黑屏的老问题）。

## 15. 许可与来源

- MotoDeck 按 **AGPL-3.0-only** 分发，见 [LICENSE](../LICENSE)。
- M2 起引入了 CarWithin（Copyright © 2026 xmz28，AGPL-3.0-only）中凯越 450RR 曼岛一代这条路径的连接、协议与编码代码，在 [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md) 逐个文件登记来源；之后引入更多文件时同样登记。
- 守护进程的上下文初始化方式参考了 scrcpy（Apache-2.0）。
- 守护进程把虚拟屏建在虚拟设备上的思路参考了 NectarLink [#365](https://github.com/thtbee/nectarlink/pull/365) 和同一作者的 Scrcpy Launcher（GPL-3.0-or-later），只借鉴做法，代码按 AOSP 接口独立编写。
- MotoDeck 与 CarWithin、scrcpy、Shizuku 及各手机、车辆厂商均无官方关联。

## 附：发布与签名

- 正式版（`dev.motodeck`）由 GitHub Actions（`.github/workflows/release.yml`）在推 `v*` 标签时打包：先跑单元测试，再用正式密钥签名，校验签名证书 SHA-256 与固定值一致、标签与 `versionName` 一致，然后建草稿，人工看过再公开。从 0.1.0-preview.2 起按正式版本发布（不标预发布），公开后即为仓库首页的最新版本。发布说明放在 `docs/releases/<标签>.md`。
- 正式密钥只存在维护者本机（仓库外，`~/.motodeck/`）、离线备份和仓库 Secrets 里，从不提交。换打包机器不影响签名：签名只取决于这把密钥。证书 SHA-256：`6963f62e99811a0d97393877e0aaf862fa715794f522ef79ba6e5ad73bf512f9`。
- debug 版（`dev.motodeck.debug`，名称「MotoDeck Debug」）用各自机器的 debug 密钥，带 adb 测试入口，可与正式版同时安装；正式版不含测试入口、不可调试。

