# 验证记录：M0 本机配对与自连拉起（2026-12-09）

> 路线图 M0：不接电脑，在手机上由 App 自己配对、自己连上 adb、拉起守护进程，并按白皮书 8.3 恢复调试开关。
> 验证 App 源码与使用说明见 [`poc/m0-selflaunch/`](../../poc/m0-selflaunch/README.md)。

- 设备：小米 17 Pro（`25098PN5AC`），Android 17 / SDK 37，HyperOS `OS4.0.8.0.XBLCNXM`
- 网络：已连接普通 Wi-Fi（mDNS 同时广播 WLAN IP 与 `192.168.49.1` p2p 地址，自连一律走 `127.0.0.1`）
- 被测版本：commit `1dff710`（`dev.motodeck.m0` 0.0.1-m0，守护进程协议 v1）
- 全程未触碰 `com.xmz28.carwithin`

## 结果

| 场景 | 结果 |
|---|---|
| 通知栏输入配对码配对 | ✅ 一次成功（HyperOS 需「原生样式」通知） |
| USB 开、无线开，自连拉起 | ✅ 5.1s；首次自动授予 WRITE_SECURE_SETTINGS；守护进程 uid 2000、PPID 1、cgroup `/system/uid_0/pid_<adbd>` |
| App 被 force-stop 后重开 | ✅ 2s 内重新收到 Binder，守护进程不受影响 |
| USB 开、无线关 | ✅ 5.8s；临时开无线 → 握手后恢复为关；守护进程存活 |
| **拔线，USB 与无线都关**（真正的无电脑场景） | ✅ 6.5s；临时开两个 → 握手后无线恢复为关、USB 留着保活；守护进程存活约 2.5 分钟（期间用户锁屏）直到手动停止。存活依据是 SHUTDOWN 送达仍在运行的守护进程；锁屏后的「检查状态」未留下日志 |
| 停止并恢复 | ✅ SHUTDOWN 后 USB 调试自动关回 |

拔线场景的 App 日志（节选）：

```
11:52:45.754 ==== 启动守护进程 ==== USB 调试=关，无线调试=关
11:52:48.762 临时打开 无线调试（原本是关的，已记账）
11:52:48.764 临时打开 USB 调试（原本是关的，已记账）
11:52:51.982 ✅ adb 自连成功 127.0.0.1:41719
11:52:52.284 ✅ 握手：pid=11541 uid=2000 daemonV=1 appV=1 已运行 0s
11:52:52.292 已恢复 无线调试 为关
11:55:18.385 守护进程已停止
11:55:18.387 已恢复 USB 调试 为关
```

## 踩坑

1. `shell:` 命令里 `setsid app_process ... &` 后若 sh 立刻退出，adbd 清理进程组时后台子进程还没执行到 `setsid()`，会被连带杀掉（daemon.log 为空、logcat 无 ART 启动日志）。在同一条命令里轮询 `pidof` 直到守护进程出现再返回即可。
2. libadb-android 的 `AdbStream.read()` 在对端关闭后再读会抛 `IOException("Stream closed.")` 而不是返回 -1，读 shell 输出时要当作 EOF 处理。
3. 小米 HyperOS 的通知样式不是「原生样式」时，通知里可能没有 RemoteInput 输入框，配对码无处可填（用户提示）。

## 未验证

- ~~重启后（系统会关闭无线调试）能否直接拉起~~ → 已验证，见下方「追加：重启」
- 只有 Wi-Fi 直连、没有连 Wi-Fi 时能否自连
- 在**从未开过无线调试的 Wi-Fi**（新网络、手机热点、仪表的 Wi-Fi）上，App 写 `adb_wifi_enabled=1` 会不会弹确认框或直接失败

## 追加：重启（2026-12-09 13:45）

被测版本同上（`1dff710`）。用户重启手机，开机后 USB 调试为开、无线调试被系统关闭，用户打开 App 点「启动守护进程」。

| 检查项 | 结果 |
|---|---|
| 配对记录 | ✅ 保留，不需要重新输配对码 |
| App 自授的 `WRITE_SECURE_SETTINGS` | ✅ 保留（`granted=true`） |
| App 重新打开无线调试并自连 | ✅ 打开后 0.8s mDNS 拿到新端口 45991，2.6s 连上 |
| 拉起与恢复 | ✅ 用时 5.9s（开机约 1 分钟时）；握手后无线调试恢复为关；守护进程 PPID 1，cgroup 换成新 adbd 的 `pid_3101` |

系统日志：

```
13:46:21.007 AdbSettingsObserver: onChange content://settings/global/adb_wifi_enabled
13:46:21.019 AdbDebuggingManager: Network {bssid=…, ssid="EVG_GUEST"} is a trusted network
13:46:21.019 AdbDebuggingManager: adb start wireless adb
13:46:21.020 AdbDebuggingManager: Received tls port=45991
```

结论：重启后不需要任何人工步骤，一键即可重新拉起。

注意：`AdbDebuggingManager` 在打开无线调试前会检查当前 Wi-Fi 是否是**受信任网络**。EVG_GUEST 之前手动开过无线调试，所以直接通过。在新网络上是否需要用户确认，尚未验证；这对骑行场景很关键（路上手机连的通常是仪表或热点的网络），列入 M4。本次重启场景 USB 调试是开的；「两个都关」的场景已在重启前验证。

## 追加：关闭 Wi-Fi 后拉起（2026-12-09 13:47）

用户在下拉面板关闭 Wi-Fi（13:47:44），停止守护进程后重新点「启动守护进程」：

| 检查项 | 结果 |
|---|---|
| App 写 `adb_wifi_enabled=1` | ❌ 系统拒绝开启：`AdbDebuggingManager: Not connected to any wireless network. Not enabling adbwifi.` |
| App 的失败处理 | ✅ 12 秒 mDNS 超时后报「没找到无线调试端口」，并把无线调试开关恢复为关 |
| 已在运行的守护进程在关 Wi-Fi 后 | ✅ 继续存活（关 Wi-Fi 后约 4 秒被用户手动停止，观察时间很短） |

结论：**没有 Wi-Fi 连接时无法从零拉起守护进程**，这是系统限制（白皮书 8.4）。关 Wi-Fi 时 Wi-Fi 直连也一并关闭（`WifiP2pService: Wifi enabled=false`）。已经拉起的守护进程只依赖 USB 调试开着，不依赖 Wi-Fi。

改进项（M1）：拉起前先检查是否连着 Wi-Fi，没连就直接提示，不要等 12 秒 mDNS 超时。
