# 免 Root 独立虚拟屏 App 技术验证（2026-12-09）

> 这是 MotoDeck 方案的原始验证记录与验证程序，不是正式实现。整理后的结论见 [技术方案白皮书](../docs/whitepaper.md)。

目标：验证不借道小米 CarWith，由一个**独立 App + 内置 `app_process` shell 守护进程**，直接把高德（或任意 App）放进自建虚拟屏，并满足息屏不断流、跨屏触控、输入法。

- 设备：小米 17 Pro（`25098PN5AC`），Android 17 / SDK 37，HyperOS `OS4.0.8.0.XBLCNXM`
- 高德 `17.05.0.2005`（targetSdk 35），百度地图（targetSdk 33），输入法：微信输入法
- 全程**未触碰** `com.xmz28.carwithin`（未安装、未 force-stop、未 grant、未 appops）。测试包为独立的 `dev.vdpoc.probe`，验证后已卸载。

## 结论速览

| # | 验证项 | 结果 |
|---|---|---|
| 1 | shell(uid 2000) 是否持有关键权限 | ✅ `ADD_TRUSTED_DISPLAY` / `ADD_ALWAYS_UNLOCKED_DISPLAY` / `INJECT_EVENTS` / `INTERNAL_SYSTEM_WINDOW` / `WRITE_SECURE_SETTINGS` 均 granted |
| 2 | `app_process` 守护进程创建受信任虚拟屏 | ✅ `TRUSTED \| OWN_DISPLAY_GROUP \| ALWAYS_UNLOCKED \| OWN_FOCUS \| DEVICE_DISPLAY_GROUP` 全部生效，`setDisplayImePolicy(LOCAL)` 成功 |
| 3 | 高德启动到虚拟屏 | ✅ `am start --display <id>` 后高德 `topResumed`，渲染**完整手机版地图**（非 CarWith 伴侣页），HyperOS `ActivityStarterImpl` 无 102 / redirect |
| 4 | 任意 App（百度地图） | ✅ 同样完整运行。日志有 `findMapActivityInHistory result=null`，但**没有**重定向——102 拦截只针对 CarWith 的屏 |
| 5 | 横屏铺满 | ✅ 虚拟屏 1280×720 **160dpi**（sw=720dp，属大屏）+ 去掉 `ROTATES_WITH_CONTENT` + `am compat enable UNIVERSAL_RESIZABLE_BY_DEFAULT com.autonavi.minimap` → 高德以平板式横屏布局铺满。百度无需开关即横屏。240dpi 或不开该兼容开关时高德是竖屏 letterbox |
| 6 | 反射注入触控（`InputManagerGlobal.injectInputEvent` + `setDisplayId`） | ✅ 点击/拖动均生效，不依赖 `input` 命令 |
| 7 | 锁屏 + 主屏 Doze 下持续出帧 | ✅ 5.5 分钟浸泡：主屏 `DOZE_SUSPEND`、keyguard 显示，虚拟屏持续出帧（每 18 秒约 +178 帧），虚拟屏上**不显示锁屏界面** |
| 8 | HyperOS Greezer 冻结 | ✅ 未冻结（`cgroup.freeze=0`）。系统日志：`updateFreezeOp: uid=10315 discarding, app is fg/visible reason=TOP_APP` |
| 9 | 虚拟屏输入法 | ⚠️ **解锁状态** ✅ 微信输入法显示在虚拟屏上，注入点击可打字（出现拼音候选），但在 160dpi 横屏下是全屏 extract 模式。**锁屏状态**下高德的弹键盘请求被取消（`onCancelled at PHASE_CLIENT_REPORT_REQUESTED_VISIBLE_TYPES`）——当时是高德，解锁测试时是百度，变量未分离，**锁屏下能否用输入法未确认** |
| 10 | 守护进程脱离 adb 存活 | ✅ `setsid` 后 ppid=1；`adb kill-server` 30 秒再连回仍存活；关闭无线调试（USB 调试开着）存活；关闭 USB 调试（无线调试开着）存活 |
| 11 | **USB 调试 + 无线调试都关** | ❌ adbd 被 init 停掉，守护进程 **1 秒内被连带杀掉**（它的 cgroup 是 `/system/uid_0/pid_<adbd>`），adbd 重启后不会回来 |
| 12 | 普通 App → 守护进程 `LocalSocket` | ❌ **SELinux 拒绝**：`avc: denied { connectto } scontext=untrusted_app_34 tcontext=shell tclass=unix_stream_socket` |
| 13 | 普通 App ↔ 守护进程 **Binder** | ✅ 守护进程用显式广播把 `Binder` 放进 `Bundle` 发给 App，App 可反向 transact（`Binder.getCallingUid()=10330`） |
| 14 | **App 自己的 Surface 交给守护进程建屏** | ✅ App 创建 `ImageReader` Surface → 经 Binder 交给守护进程 → 建出受信任虚拟屏 → 高德启动上去 → **App 进程直接收到帧**（12 秒 706 帧） |
| 15 | App 用 `WRITE_SECURE_SETTINGS` 切换 `adb_wifi_enabled` | ✅ 0/1 写入立即生效 |
| 16 | App 用 `NsdManager` 发现 `_adb-tls-connect._tcp` | ✅ 30~75ms 内解析出端口（同时出现 WLAN IP 与 `192.168.49.1` p2p 两条） |
| 17 | 本机 ADB TLS 配对 + 回环自连拉起 | ⏸ **未验证**（需要实现配对与 TLS 客户端，本次未做） |
| 18 | 手机重启后 | ⏸ 未验证；守护进程必然消失，需要重新经 ADB 拉起 |

## 对 md 方案的修正

1. **IPC 必须改为 Binder，不能用 `LocalServerSocket`**（结论 12/13）。推荐模式与 Shizuku 相同：守护进程启动后把自己的 `IBinder` 发给 App（显式广播或 App 的 ContentProvider `call`），App 用 `linkToDeath` 感知守护进程死亡。接收端必须校验发送方（API 34+ 可用 `BroadcastReceiver.getSentFromUid()` 校验为 2000，或用 ContentProvider + `Binder.getCallingUid()`），否则任何 App 都能冒充守护进程。
2. **推荐架构：守护进程只做特权操作，画面留在 App 里**（结论 14）。App 创建 `MediaCodec` 编码器的 input Surface（或 ImageReader）交给守护进程建屏，编码与仪表协议继续在 App 内完成，守护进程不处理视频流。
3. **"拉起后关掉全部调试"做不到**（结论 11）。至少要保持 USB 调试或无线调试其中一个开着。md 方案的闭环是"只关无线调试、USB 调试保持开"，这个组合实测可行；但如果银行 App 检测 `adb_enabled`，在守护进程运行期间就没法躲开。要绕开这一点，只能想办法让守护进程脱离 adbd 的 cgroup，目前 shell 权限下没有已知可行路径。
4. **横屏需要**：虚拟屏 dpi 让 sw ≥ 600dp，并由守护进程执行 `am compat enable UNIVERSAL_RESIZABLE_BY_DEFAULT <pkg>`（只影响大屏，手机主屏仍是竖屏；用完 `am compat reset`）。
5. 守护进程必须**强引用** `ImageReader` / `VirtualDisplay`：验证中曾因只保存在局部变量里被 GC，`BufferQueue has been abandoned` 后 SurfaceFlinger 报 `dequeueBuffer ... error -19`，停帧。

## 目录

- `daemon/VdPoc.java`：shell 守护进程（`app_process` 入口）。建屏、IME 策略、反射注入触控、截图、Binder 桥（STAT / CREATE_VD(客户端 Surface) / START）、LocalSocket 调试通道（只供 shell 客户端使用）
- `daemon/soak.sh`：设备端浸泡脚本
- `probe/`：普通 App 侧探针（LocalSocket、`adb_wifi_enabled` 切换、NSD、Binder 接收、Surface 交接、关 USB 调试存活测试）
- `build.sh`：不依赖 Gradle 的构建脚本（javac + d8 + aapt2 + apksigner）

## 复现

```bash
./build.sh
adb shell mkdir -p /data/local/tmp/vdpoc
adb push out/vdpoc.dex /data/local/tmp/vdpoc/vdpoc.dex
adb shell 'CLASSPATH=/data/local/tmp/vdpoc/vdpoc.dex setsid app_process / VdPoc server 1280 720 160 fd4b </dev/null >/data/local/tmp/vdpoc/log.txt 2>&1 &'
adb shell 'am start --display $(cat /data/local/tmp/vdpoc/display_id) -f 0x10000000 -n com.autonavi.minimap/com.autonavi.map.activity.SplashActivity'
adb shell 'CLASSPATH=/data/local/tmp/vdpoc/vdpoc.dex app_process / VdPoc client "tap 640 360"'
adb shell 'CLASSPATH=/data/local/tmp/vdpoc/vdpoc.dex app_process / VdPoc client shot'
adb shell 'CLASSPATH=/data/local/tmp/vdpoc/vdpoc.dex app_process / VdPoc client quit'
```

注意：退出守护进程时虚拟屏会被移除（`DESTROY_CONTENT_ON_REMOVAL`），上面运行的高德 Activity 会被销毁。
