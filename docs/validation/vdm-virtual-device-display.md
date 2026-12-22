# 虚拟屏建在虚拟设备上（锁屏续投，issue #13）

- 日期：2026-12-21
- 设备：小米 17 Pro，HyperOS 4，Android 17（`ro.build.version.sdk=37`），手机主屏 1220×2656 / 520dpi，自动息屏 2 分钟
- 被测：分支 `claude/vdm-display-3a171b` 的 debug 包，代码等于 c6915ac（虚拟设备只在 Android 17 及以上启用）
- 驱动：`DebugCommandReceiver` 的 `PROJECT`、`TAP`、`RESIZE`、`STATS`，以及 App 主界面里点快捷应用（真实用户路径）
- 守护进程：debug 版重装后 App 显示「还没有配对」（原因未查，见第 6 节），本次由电脑用与 `Protocol.launchCommand` 相同的命令以 shell 身份拉起
- 导航用固定的公共坐标（天安门 39.908722, 116.397499）；截图只留在本机临时目录，不进本记录

## 1. 配对命令（建屏前手工核实）

| 项目 | 结果 |
|---|---|
| `cmd companiondevice help` | 写的是 `associate USER_ID PACKAGE --mac-address … --profile …` 选项格式 |
| 按选项格式执行 | ❌ `IllegalArgumentException: --mac-address was not a valid MAC address`：实现仍按位置参数解析 |
| `associate 0 com.android.shell 02:00:00:4d:44:01 android.app.role.COMPANION_DEVICE_APP_STREAMING` | ✅ 建成；`list 0` 输出为 `Association{mId=1, … mPackageName='com.android.shell', mDeviceMacAddress=02:00:00:4d:44:01, … mDeviceProfile='…APP_STREAMING' …}` 一行一个；shell 成为 `COMPANION_DEVICE_APP_STREAMING` 角色持有者 |
| `disassociate 0 com.android.shell 02:00:00:4d:44:01` | ✅ 配对删除，角色持有者随之清空 |

所以代码先用位置参数，查不到配对再试选项格式；三种 `list` 格式（AOSP 14、AOSP main、本机）都有单元测试。

## 2. 建屏

| 项目 | 结果 |
|---|---|
| `PROJECT --es app com.autonavi.minimap` | ✅ 日志「已建虚拟设备 deviceId=1（配对 id=2）」「建屏（虚拟设备）id=342 3111x1711/520 flags=0xe88」 |
| App 主界面点快捷应用「高德地图」 | ✅ 「建屏（虚拟设备）id=343 3040x1710/520」，预览正常 |
| 屏的标记 | `0xe88` = PRESENTATION、TRUSTED、ALWAYS_UNLOCKED、TOUCH_FEEDBACK_DISABLED、OWN_FOCUS；没有 OWN_DISPLAY_GROUP、ROTATES_WITH_CONTENT |
| 显示组 / 电源组（`dumpsys display`、`dumpsys power`） | ✅ 屏 342 在显示组 3、电源组 3；屏 343 在显示组 4、电源组 4；都不在默认组 0 |
| 高德能否上屏（`canDisplayOnRemoteDevices`） | ✅ 高德正常启动并横屏显示，没有被拦截页 |
| 名字 `motodeck-main`、截屏 | ✅ `dumpsys SurfaceFlinger --display-id \| grep motodeck-main` 照样找得到，`screencap -d` 正常 |
| letterbox 破局 | ✅ 两次建屏都检测到竖条、宽高对调一次后 `letterbox=false`，dpi 520 不变 |

## 3. 现有行为

| 项目 | 结果 |
|---|---|
| 注入触摸（`TAP`，虚拟屏像素坐标） | ✅ 点地图、点搜索框都生效 |
| 改尺寸（`RESIZE` 2800×1400，再改回 3040×1710） | ✅ 尺寸变化，dpi 保持 520 |
| 输入法策略 | ✅ 建屏后系统设成 LOCAL，守护进程改回 FALLBACK：在虚拟屏上点搜索框时输入法窗口在主屏（display 0），屏 343 上没有输入法窗口 |
| 代理输入（预览里点高德搜索框，屏幕键盘逐键点击，没用 `input text`） | ✅ 键盘弹在主屏；打 `jiayouzhan` 组字中不同步，选「加油站」后高德输入框显示「加油站」并出联想（写入 3 字 84ms）；退格后变 2 字（93ms）；返回键收起键盘，输入结束 |
| 「拿回焦点失败，键盘已弹出」 | ⚠️ 出现一次；普通虚拟屏上以前也有同样记录（[easyride-450rr.md](easyride-450rr.md) 第 1 条），不是本次改动带来的；不影响打字 |
| 导航语音 | 高德 AudioTrack 走手机扬声器（`AUDIO_DEVICE_OUT_SPEAKER`），和普通虚拟屏一样 |
| `am start` 不带 `--display` | 点过虚拟屏后，它成了焦点屏，测试时用 `am start` 开 MotoDeck 被开到了虚拟屏上；测试操作问题，普通虚拟屏同样如此，记下备查 |

## 4. 锁屏续投

屏 343 上开高德摩托车导航（目的地为上面的公共坐标，手机放在室内不动），11:52:04 用 `adb shell input keyevent KEYCODE_POWER` 息屏锁屏，约 5.5 分钟后（11:57:32）应用户要求停止。

锁屏 5 秒后的状态：

| 项目 | 结果 |
|---|---|
| `dumpsys power` | 主屏电源组 0、副屏电源组 1 为 Dozing（3）；虚拟设备的电源组 4 为 Awake（1） |
| `dumpsys window displays` | 主屏 `mSleeping=true`，休眠令牌 `keyguard`、`Display-off`；屏 343 `mSleeping=false`、`mAllSleepTokens=[]` |
| `dumpsys activity activities` | 屏 343 `isSleeping=false`，主屏 `isSleeping=true` |

报告人描述的「锁屏后虚拟屏进入 sleeping」在虚拟设备的屏上没有出现。

锁屏期间每分钟读一次 `STATS`（预览出帧计数，没接仪表）并截一次虚拟屏：

| 时间 | 累计帧数 | 帧率 | 画面 |
|---|---|---|---|
| 锁屏前 11:51:52 | 1687 | 约 6 fps | 导航页 |
| 11:53:22 | 2285 | 6.0 | 完整导航页，剩余 16 小时 27 分，预计 04:20 到达 |
| 11:54:24 | 2657 | 5.9 | 同上，画面有变化 |
| 11:55:26 | 3037 | 6.0 | 剩余 16 小时 27 分，预计 04:22 到达 |
| 11:56:28 | 3413 | 6.0 | 画面有变化 |
| 11:57:31 | 3784 | 6.0 | 剩余 16 小时 28 分，预计 04:25 到达 |

- 截图看过内容（第 1、3、5 分钟）：都是完整的横屏导航页，没有黑屏、锁屏界面或拦截页。手机没移动（高德提示卫星信号弱、车速「--」），地图不动；底部剩余时长和预计到达时间随时间刷新，说明高德一直在运行，虚拟屏一直在出新画面。
- 帧率锁屏前后一样，约每分钟 370 帧。
- 锁屏时 App 退到后台，代理输入随之停止监听（11:52:05），符合预期。
- **未验证**：移动中的锁屏导航（地图跟着走）、超过 5.5 分钟、接仪表时的编码出帧、PixelOS 17（issue #13 的原机型）。
- 后台记录脚本里查电源组、屏休眠状态的两列 grep 写错，没取到值；上表只用锁屏 5 秒时手动查的结果。

## 5. 清理

| 场景 | 结果 |
|---|---|
| App 进程被杀（`am start -S` 重开 MotoDeck） | ✅ 守护进程日志「App 进程已死亡」→「已释放 1 块屏」→「已关闭虚拟设备并删除配对」；`cmd companiondevice list 0` 无配对，`dumpsys virtualdevice` 0 个设备，`dumpsys display` 无 `motodeck-main`，shell 的串流角色被收回；高德随屏销毁（`DESTROY_CONTENT_ON_REMOVAL`） |
| 删配对、收回角色时守护进程 | ✅ 没被连带杀掉（pid 不变，2 秒后重新握手） |
| 停止投屏（`UNPROJECT`） | ✅ 「释放屏 343」→「已关闭虚拟设备并删除配对」；配对 0 个、虚拟设备 0 个、`motodeck-main` 屏 0 块 |
| 守护进程被强杀后重启清残留配对 | **未测**（用户离开，提前结束） |
| `SHUTDOWN` | **未测**，走的是和 App 死亡相同的 `releaseEverything` |

测完：关闭了测试虚拟屏、结束导航、force-stop 高德，MotoDeck 引导还原到第 1 步（测试前另一会话留下的状态）。手机随后断开 USB，角色持有者、高德进程、引导状态没能在断开前再查一遍。debug 守护进程仍在运行（和测试前一样）。

## 6. 其他

- debug 版重装后 App 显示「还没有配对」：`files/` 里原来没有 `adbkey.enc`，重装后新生成；之前是否配过对、为什么丢，没查。正式版不受影响。

## 7. 追加：守护进程强杀后重启（同日 13:48）

补测第 5 节标「未测」的一项。设备、系统和被测提交不变（手机上仍是 11:46 安装的 `c6915ac` 构建）；守护进程从电脑上按 `Protocol.launchCommand` 拉起，同第 2 节。

| 步骤 | 结果 |
|---|---|
| 投屏（`PROJECT`） | ✅ 「建屏（虚拟设备）」屏 344，虚拟设备 deviceId=3、配对 id=4，shell 持有 `COMPANION_DEVICE_APP_STREAMING` 角色 |
| `kill -9` 守护进程 | 系统随 Binder 死亡关掉了虚拟设备和屏（`dumpsys virtualdevice` 0 个设备，`motodeck-main` 屏 0 块），App 记「守护进程已退出」；**配对 id=4 和 shell 的串流角色留下了**，就是要清的残留 |
| 重新拉起守护进程 | ✅ 启动后 0.3 秒记「已删除上次留下的虚拟设备配对 id=4」；`cmd companiondevice list 0` 无配对，角色持有者为空；守护进程没被连带杀掉，随后正常给 App 发 Binder、握手 |
| 清理后再投屏、停止 | ✅ 新建虚拟设备 deviceId=4、配对 id=5，屏 345 flags=0xe88；`UNPROJECT` 后「已关闭虚拟设备并删除配对」，配对 0 个、角色为空、虚拟设备 0 个、`motodeck-main` 屏 0 块 |

另：第一次 `PROJECT` 广播比守护进程送达 Binder 早约 0.2 秒，App 报「守护进程未运行」，是测试脚本时序问题，等握手后重发即正常。

测完：force-stop 高德，停掉本次拉起的 debug 守护进程，复查配对 0 个。

## 8. 追加：报告人在 PixelOS 17 上的反馈（2026-12-21）

[issue #13](https://github.com/zhanxin-xu/MotoDeck/issues/13) 报告人（一加 Ace 3，PixelOS 17，凯越 525X 22 款思骑仪表）装 0.1.0-preview.13 后反馈：锁屏后投屏画面不黑屏、不中断，能正常刷新。以下来自他贴回的日志，不是我们自己的实测。

| 项目 | 结果 |
|---|---|
| 建屏方式 | ✅ 守护进程日志「已建虚拟设备 deviceId=1（配对 id=3）」「建屏（虚拟设备）id=6 3168x1584/480 flags=0xe88」，没有退回普通虚拟屏 |
| 接仪表时的出帧 | ✅ 最长一段 18:51:36～18:53:04，约 88 秒，发送 2394 帧以上，约每秒 28 帧，中间没有停顿 |
| 停止投屏后的清理 | ✅ 「已关闭虚拟设备并删除配对」 |

- 日志不记录锁屏和亮屏的时刻。代理输入停止监听（App 退到后台或锁屏）最长一段约 30 秒，所以更长时间的锁屏续投只有报告人的描述，没有日志佐证。
- 他同时反馈画面仍被仪表自带界面遮挡，见 issue #11 和[显示区域](safe-area.md)。
