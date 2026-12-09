# 验证记录：横屏虚拟屏高德竖屏 letterbox 死锁排查、高 dp 破局脉冲与预览比例同步

- **日期**：2026-12-10
- **设备**：小米 17 Pro（`25098PN5AC`），Android 17 / HyperOS 4
- **被测应用**：高德地图 `17.05.0.2005`（`com.autonavi.minimap`，targetSdk 35）、系统设置（`com.android.settings`）
- **被测分支与提交**：`fix/landscape-letterbox-breakout`（`3438658`、`6d6b65a`）

## 1. 现象与根因

### 1.1 为什么连车前后或从手机切入虚拟屏时，高德会卡在竖屏居中黑边？

通过 `dumpsys activity activities` 抓取虚拟屏上的顶层 `ActivityRecord` 确认：

1. 高德在 `UNIVERSAL_RESIZABLE_BY_DEFAULT=true` 开启的情况下，仍需由自身在运行时检测到 `sw ≥ 686dp`（实测阈值在 678~686dp 之间）后主动调用 `setRequestedOrientation(SCREEN_ORIENTATION_UNSPECIFIED)`，才会切出平板横屏布局。
2. 所有 42 款横屏车型默认按 `DisplaySpec.LANDSCAPE_MAP_DP = 720` 计算 DPI，满屏 `sw = 720~726dp`。
3. 当高德从手机主屏（`display 0`）热启切入虚拟屏、或从竖屏/不同分辨率切换过来时，Activity 仍携带着 `overrideOrientation=SCREEN_ORIENTATION_PORTRAIT`。
4. Android / HyperOS 对带竖屏请求的活动施加 `fixedOrientationLetterboxAspectRatio = 1.22` 裁切：
   - 例如 `640×352 / 78dpi`（满屏 `sw = 722dp`）被裁为 `Rect(176, 0 - 465, 352)`（宽 `289px`），传给高德的 `CurrentConfiguration` 变成 **`sw = 593dp`（`722 / 1.22`）**；
   - `1280×720 / 160dpi` 被裁为 **`sw = 590dp`**。
5. 因为裁切后的 `sw < 686dp`，高德误判自己在手机上、继续保持 `SCREEN_ORIENTATION_PORTRAIT`，形成 **系统 1.22 letterbox ↔ 高德拒绝解锁横屏** 的永久死锁。
6. 排除无效方案：对死锁虚拟屏实测 `wm set-ignore-orientation-request -d <vdId> true` 与 `OVERRIDE_ANY_ORIENTATION_TO_USER` 均无法消除 letterbox。

### 1.2 额外发现：主界面预览框 `resize` 后比例未同步

- `DisplaySession.spec` 原先不是 `StateFlow`，虚拟屏原地 `resize` 到不同宽高比（如 `640×352` → 竖屏 `480×720` 或超宽 `480×208`）时，`MainScreen` / 全屏页 / 诊断页的预览框仍沿用旧 `aspectRatio`，`VdPreview` 直接拉伸绘制导致肉眼看到画面被横向拉扁或纵向拉高（仪表实际推流帧比例正常）。

## 2. 修复思路与实现

1. **守护进程协议升级到 v5**（`IMotoDeckDaemon.aidl`、`Protocol.java`、`DaemonService.kt`）：
   - 新增 `isDisplayLetterboxed(displayId)`：解析 `dumpsys activity activities` 判断指定屏最顶层 Activity 是否处于 `areBoundsLetterboxed=true`（回退检查 `CurrentConfiguration` 的 `letterBoxed=true`）。
   - 将守护进程 `MIN_DPI` 从 `40` 放宽至 `32`，以容纳最小横屏仪表破局脉冲所需的 `37dpi`。
2. **高 dp 瞬时破局脉冲**（`VehicleProfile.kt`、`DisplaySession.kt`）：
   - 新增 `DisplaySpec.LETTERBOX_BREAKOUT_DP = 880`、`PULSE_MIN_DPI = 32` 与 `breakoutDpi(width, height, currentDpi)`，确保即使处于 1.22 裁切下，有效最短边仍 `≥ 880 / 1.22 = 721dp > 686dp`。
   - **纯 DPI 脉冲**：不杀进程、不断导航、不换 `ImageReader` / `Surface`（H.264 编码器不中断）。在 `launch` / `resize` 后异步检测，仅确认 `isDisplayLetterboxed == true` 时短暂压低 DPI（650ms）再立即恢复原 DPI（字号不缩水）。
   - **保守触发策略（防纯竖屏应用闪烁）**（`QuickApps.kt`）：无状态策略（不做持久化失败黑名单），仅对已知带平板布局的白名单应用（当前为 `com.autonavi.minimap`）在「自动」模式下触发，以及用户手动设为「总是」的应用触发；非白名单应用在「自动」模式下永不脉冲，竖屏仪表和「关闭」模式一律不脉冲。
3. **47 款已支持车型核查**（`DisplaySpecTest.kt` 单测覆盖全部 `Vehicles.all`）：
   - 5 款竖屏仪表（`448×736` ~ `600×1024`，`sw = 360dp`）：不触发脉冲。
   - 42 款横屏仪表（最小首驱 4.3 寸 `480×208 / 46dpi` 脉冲 `37dpi`，最大 `2048×968` 脉冲 `176dpi`，宽高比 `1.17 ~ 2.31` 均 `≤` 高德 `maxAspectRatio = 2.5`）：42 款全部满足 `pulseDpi ≥ 32` 且裁后 `sw ≥ 686dp`。
4. **预览框比例同步与等比绘制**（`DisplaySession.kt`、`MainScreen.kt`、`AddAppsScreen.kt`、`DiagnosticsScreen.kt`）：
   - `DisplaySession` 暴露 `specState: StateFlow<DisplaySpec>`，`resize` 时实时更新；主界面竖屏预览限高 `340dp` 居中显示。
   - `VdPreview` 改为按帧实际宽高比居中缩放（`fitFrameRect`）并按实际绘制区域映射触控坐标。

## 3. 真机验证结果

### 3.1 破局脉冲与零闪烁策略（`dev.motodeck.debug`，协议 v5）

| 场景 | 脉冲日志 | 结果 |
|---|---|---|
| 手机热启高德 → `PROJECT 640×352/78` | `78→64→78dpi`，脉冲#1 `letterbox=false` | ✅ 同一进程未杀，铺满 `Rect(0,0-640,352)` |
| `1280×720/160` ↔ `640×352/78`（已横屏） | 无脉冲 | ✅ 零闪烁 |
| 切手机 `d0` → `REOPEN` 回 `640×352/78` | `78→64→78dpi`，脉冲#1 `letterbox=false` | ✅ 同一进程未杀，恢复横屏铺满 |
| 竖屏 `480×720/213` → `RESIZE 640×352/78` | 竖屏无脉冲；切横屏 `78→64→78dpi` 成功 | ✅ `areBoundsLetterboxed=false` |
| 最小屏 `480×208/46`（首驱 4.3 寸）从 `d0` → `REOPEN` | `46→37→46dpi`，脉冲#1 `letterbox=false` | ✅ `Rect(0,0-480,208)`，`46dpi` 恢复正常 |
| 非白名单纯竖屏应用（系统设置，`自动`模式） | 无脉冲 | ✅ 彻底零闪烁 |

### 3.2 高德平板布局与长驻进程跨 DPI 缓存边界（截图核对）

| 路径 | 预览框比例 | 高德内部布局 |
|---|---|---|
| 手机主屏冷启高德 → 投到 `640×352/78`（未杀进程） | ✅ 1.82:1 | ✅ 左下角悬浮卡片 + 全屏地图 |
| `1280×720/160` → `RESIZE 640×352/78` | ✅ 1.82:1 | ✅ 左下角悬浮卡片 + 全屏地图 |
| `640×352/78` → 手机主屏 → `REOPEN` | ✅ 1.82:1 | ✅ 左下角悬浮卡片 + 全屏地图 |
| 竖屏 `480×720/213` | ✅ 居中 2:3（限高 340dp） | ✅ 正常手机竖屏布局 |
| 竖屏 `480×720/213` → `RESIZE 640×352/78` | ✅ 1.82:1 | ✅ 左下角悬浮卡片 + 全屏地图 |
| 最小横屏 `480×208/46` 冷启 | ✅ 2.31:1 | ✅ 左下角紧凑卡片 + 约 75% 全屏地图 |
| 竖屏 `480×720/213` → `480×208/46`（触发 `46→37→46dpi` 脉冲） | ✅ 2.31:1 | ⚠️ 左下角平板卡片正常，但因 4.6 倍 DPI 跳变卡片略宽（约 38% vs 25%） |
| 同一高德进程连续经历 10+ 次多分辨率/DPI 剧烈跳变（`520↔213↔78↔46`） | ✅ | ⚠️ 高德自身 UI 尺寸缓存错乱：首页底栏被拉宽占满全宽、图标裁切；冷启/重建后立即恢复 |

## 4. 已知边界与后续待定项

- **高德自身跨 DPI 缓存错乱**：同一高德进程在后台长期存活并反复在手机（520dpi）与低 DPI 仪表（78 / 46dpi）之间多次切换后，高德 `onConfigurationChanged` 可能未重算全部 View 尺寸，导致首页卡片宽窄异常。
- **不建议默认自动 `force-stop`**：自动杀进程会打断进行中的导航路线。
- **待定增强**：可在虚拟屏工具栏或快捷应用长按菜单增加手动「重启应用」（`force-stop` 后原地拉回虚拟屏），平时保活不断导航，真遇到高德把界面算乱时一键 3 秒恢复干净平板布局。
