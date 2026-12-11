# 预览里的输入法：根因排查与代理输入

- 日期：2026-12-11
- 设备：小米 17 Pro，Android 17 / HyperOS 4，手机主屏 1220×2656 / 520dpi
- 应用：高德地图、百度地图
- 被测：
  - 第 1~3 节：main 3ab8b86 及其上的实验包；调试广播 `IME_POLICY` 切换虚拟屏输入法策略；会话临时目录里的无障碍探针（`app_process` 运行，没有进仓库）
  - 第 4 节：分支 `feat/vd-proxy-ime` 的 debug 包，内容等于 dd005ff（dd005ff 相对被测包只改了一行注释里的文档路径）
- 测试输入用固定的公共词「加油站」「附近」；搜索结果、历史记录和剪贴板内容只留在本机临时目录的截图里，不进本记录。

## 1. 现象与根因：键盘退回主屏不可靠

虚拟屏输入法策略为 `DISPLAY_IME_POLICY_FALLBACK_DISPLAY`（白皮书 6.3）。在预览里点高德的搜索框，键盘有时弹在手机主屏，有时完全不弹。

用日志和 `dumpsys window displays` 看主屏（display 0）的 `mImeControlTarget`：

| 主屏键盘控制目标 | 结果 |
|---|---|
| MotoDeck 的窗口（MotoDeck 拿过焦点后新开预览留下的状态） | 能弹 |
| `RemoteInsetsControlTarget{displayId=0 requestedVisibleTypes=503}`（不含输入法位；弹过一次、锁屏解锁、拉过通知栏之后） | 每次都在 `PHASE_SERVER_ABORT_SHOW_IME_POST_LAYOUT` 被中止 |

- 「层级目标为空」不是原因：层级目标是 MotoDeck 时照样中止。
- 给预览窗口加 `FLAG_ALT_FOCUSABLE_IM`（未推送的 8078226）后，新开预览只有第一次能弹，之后连续点都失败。
- 让 MotoDeck 先拿一次焦点，控制目标确实回到 MotoDeck；但回到预览再点搜索框，MotoDeck 作为控制目标报告「不需要键盘」（`IME_REQUESTED_CHANGED_LISTENER`），键盘照样被收起。

结论：能不能弹取决于主屏键盘控制目标的遗留状态，改窗口 flag 只是碰运气。远程控制器为什么不接受另一块屏上应用的弹键盘请求，是 AOSP 行为还是 HyperOS 的问题，**没有查明**。

## 2. 其他方案

| 方案 | 结果 | 结论 |
|---|---|---|
| 策略 `LOCAL`：键盘画在虚拟屏里 | 能弹 | 键盘出现在预览和仪表上，用户否决 |
| MotoDeck 显示自己的输入栏，打完一次性写入 | — | 用户认为体验差，要求实时同步 |
| 代理输入：守护进程读写对方输入框，键盘连着 MotoDeck | 见下 | 采用 |

## 3. 代理输入可行性（无障碍探针）

- 以 shell 身份用 `UiAutomation(Looper, IUiAutomationConnection)` 构造，`connect(FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)`，不暂停用户已开的无障碍服务。`getWindowsOnAllDisplays()` 能看到虚拟屏上的窗口。
- 在预览里点高德搜索框，约 170ms 后收到 `TYPE_VIEW_FOCUSED`，源节点是可编辑的 EditText。
- `ACTION_SET_TEXT` 写中文成功，高德的联想跟着更新；`ACTION_IME_ENTER` 触发搜索。百度地图同样通过。
- 探针连着时，后来的 `uiautomator dump` 被系统杀掉（退出码 137）：同一时间只允许一个 UiAutomation。

**写入会抢焦点**：
- 现象：虚拟屏策略为 `HIDE` 时，点 MotoDeck 自己的输入框，键盘能弹；但每次 `ACTION_SET_TEXT` 都会把全局焦点（`mTopFocusedDisplayId`）拉到虚拟屏，系统以 `HIDE_DISPLAY_IME_POLICY_HIDE` 收起键盘。只连接、不写字时不会。
- 源码依据：AOSP `AbstractAccessibilityServiceConnection.performAccessibilityActionInternal` 对除无障碍焦点以外的所有动作，执行前都会调用 `requestWindowFocus`。

**写完立刻还焦点**：
- 做法：策略改回 `FALLBACK_DISPLAY`，写完立即对主屏上 MotoDeck 自己的焦点输入框执行 `ACTION_FOCUS`，隔 30ms 再执行一次。
- 结果：连续 5 次写入，键盘一直没收；录屏 175 帧里键盘区域没有一帧闪烁。焦点 12~35ms 回到 MotoDeck，输入法 `mCurClient` 始终是 MotoDeck。

## 4. 实现后的实测（真机，屏幕键盘逐键点击）

| 项目 | 结果 |
|---|---|
| 预览里点高德搜索框 | 约 0.3s 后键盘弹在手机主屏；只报 1 次「获得焦点」，「拿回焦点 成功」 |
| 第一版（显示输入栏）布局 | 全面屏下窗口不随键盘缩小，输入栏被键盘盖住；改成外层统一让开键盘后，各页面的 Scaffold 又让了一次，页面变空。改成只在最外层让开后正常 |
| 打拼音 `jiayouzhan` 未选词 | 高德输入框保持空白（组字中不同步） |
| 选「加油站」→ 打 `fujin` 未选 → 选「附近」 | 高德依次显示「加油站」联想、保持不变、显示「加油站附近」结果；接着打字时拼音组字没被打断 |
| 连删两字 | 两边都是「加油站」 |
| 切英文快速打 12 个字母、连删 3 个 | 两边都是「加油站kfcstarbu」，没丢字 |
| 写入用时 | 每次 41~108ms（含查找节点、写入、还焦点）；打字快时只写最新内容 |
| 键盘上的搜索键 / 输入栏的「搜索」 | 高德执行搜索，键盘收起，输入结束 |
| 无感知版：不显示输入栏 | 只弹键盘，拼音在键盘候选栏，选定的字直接出现在预览里高德的输入框 |
| 收起键盘后再点搜索框 | 键盘带着已有的 5 个字重新弹出；删一个字后高德变成「加油站附」；按搜索键执行 |
| 百度地图 | 点搜索框弹键盘，选「加油站」后百度出联想；搜索键执行搜索 |
| 输入结束后焦点 | 起初焦点跳到设置按钮、显示高亮框；改成结束前先清焦点后消失 |
| 关闭预览 | 守护进程日志「代理输入：已停止监听」 |

其他：
- 一次点「关闭」没生效（当时虚拟屏有焦点、刚执行完搜索），原因没查；之后两次正常。
- 脚本一次连发 9 个退格，只生效 7 个。漏在键盘这一环：同步写过去的内容和 MotoDeck 输入框里的一致。

**未验证**：
- 锁屏时的行为；
- 带密码框的应用；
- 仪表实车投屏中使用；
- 用户开着其他无障碍服务时的影响。
