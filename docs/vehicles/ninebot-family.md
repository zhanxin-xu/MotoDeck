# 九号族（4.3 / 5 / 7 寸）

九号仪表进入投屏模式后开 Wi‑Fi 直连组，手机加入后**往仪表推 UDP**：视频口 5012、控制口 5013，报文是按实车抓包写的类 RTP / RTCP，不是标准格式。
三种仪表只差画面方式，写成 `NinebotParams.Mode` 一个参数；协议代码里没有车型名。

来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `NinebotProtocol.java`、`NinebotJpegProtocol.java`、`NinebotJpegHeartbeat.java`、`Kcp.java`、`MirrorSession.java`（`socket()`、`run()` 的 UDP / KCP 分支、`runJpeg()`、`openJpegSockets()`）、`StreamProfile.java`（`jpeg43()`、`defaults()`、`sevenInch()`）、`InstrumentOutput.kt`（`NINEBOT_JPEG`、`NINEBOT_FIVE`、`NINEBOT_SEVEN` 与 `matches()`）、`DeviceCatalog.java`（`ninebotCandidate`、`ninebotFiveCandidate`）、`ProjectionService.kt`（帧率设置），测试 `ProtocolTest.java`、`JpegProtocolTest.java`、`NinebotJpegHeartbeatTest.java`、`ProfileTest.java`。CarWithin 注明这些仪表输出代码来自其维护者的 Ninebot Pro；`Kcp.java` 是 [KCP](https://github.com/skywind3000/kcp)（Copyright (c) 2017 Lin Wei，MIT）的 Java 移植。#271~#280 没有改动这些文件。

## 代码在哪

| 内容 | 位置 | 说明 |
|---|---|---|
| 车型配置 | `cluster/vehicle/Vehicles.kt`（`ninebot()`） | 分辨率、帧率、码率、画面格式、直连名规则、画面方式 |
| 参数 | `cluster/protocol/ninebot/NinebotSession.kt`（`NinebotParams`） | 画面方式、端口、各种等待上限；默认值即 CarWithin 的值 |
| 报文 | `cluster/protocol/ninebot/NinebotFrames.kt` | H.264 / JPEG 分段、心跳、BYE、4.3 寸心跳状态 |
| 会话 | `cluster/protocol/ninebot/NinebotSession.kt` | 三种方式的握手、推送、心跳、结束 |
| KCP | `cluster/protocol/ninebot/Kcp.java` | 原样移植，只改包名 |
| 连接方式 | `LinkSpec.ClusterWifi`（无热点） | 手机加入仪表的 Wi‑Fi 直连组（`WifiDirectClientLink`，手机当组主时拒绝） |

## 连接方式

和 CarWithin Android 版一样只走 Wi‑Fi 直连（CarWithin 这三款没有热点方式；它 iOS 版说明里的 `192.168.169.1`、`192.168.1.1` 是 iPhone 连仪表热点时的地址，Android 版不用）。

| 车型 | 直连设备名（整体匹配） | 自动连 | 来源 |
|---|---|---|---|
| 4.3 寸 | `DIRECT-9c4h` + 4~16 位字母数字（区分大小写） | 是 | `DeviceCatalog.ninebotCandidate` |
| 5 寸 | 同上，或（不区分大小写）`c7…` / `DIRECT-c7…` / `DIRECT-082g` + 8 位 | 是 | `DeviceCatalog.ninebotFiveCandidate` |
| 7 寸 | `DIRECT-` + 8 位字母数字 | **否** | `InstrumentOutput.matches()` |

7 寸的规则几乎能匹配任何 Wi‑Fi 直连设备（很多设备都叫 `DIRECT-xxxxxxxx`）。连接页「附近只有一块就直接连」会向认错的陌生设备发直连邀请，所以 7 寸关掉了自动连（`LinkSpec.ClusterWifi.autoConnect = false`），用户核对后自己点。

**让仪表进入投屏模式。** CarWithin 有两种做法：
1. 在九号出行 App 里开启投屏导航，之后把它留在后台（CarWithin README 的手动做法）；
2. 绑定车辆蓝牙，自动唤醒仪表（`NinebotVehicleBle.kt`，来自 NineCast iOS 的车辆配对与导航协议，只在开了「自动输出」且绑定过车辆时用）。

**MotoDeck 没有移植第 2 种（车辆蓝牙唤醒）**，只能用第 1 种：准备提示写的是「让仪表进入投屏模式（可在九号出行 App 里开启投屏导航，之后把它留在后台）」。车辆蓝牙是一整套独立的配对、加密与导航协议（642 行，另有来源与许可要核对），等有实车用户需要自动唤醒时再单独移植。
CarWithin 说明里强调过顺序：九号出行先占用了手机的 5012 端口时，CarWithin 会绑定失败（`Address already in use`）。MotoDeck 遇到这种情况的报错写明「先退出九号出行的投屏导航和其他投屏 App，再按先连 MotoDeck、后开投屏导航的顺序重试」。在 MotoDeck 上这个顺序还没实车验证过。

## 三种画面方式

| 方式 | 车型 | 握手 | 推送 | 心跳 | 结束 |
|---|---|---|---|---|---|
| `H264_RTP` | 5 寸 | 无，加入直连组后直接推 | Annex-B 每 1380 字节一段，20 字节头（序号、毫秒时间戳、关键帧 / 首段 / 末段标记、10 位时间戳扩展） | 第 1 秒起每秒一个 20 字节心跳（计数从 1 起），回应只记日志 | 控制口发 4 字节 BYE |
| `H264_KCP` | 7 寸 | 控制口发心跳 0 和 BYE，3 秒内等 24 字节回应，第 20~23 字节（小端）是 KCP 会话号 | 同上的分段报文整个送进 KCP（`setNodelay(1,10,2,true)`、MTU 1400、窗口 10240），经视频口发出，视频口收确认 | 同上 | 同上 |
| `JPEG_RTP` | 4.3 寸 | 立刻开始每秒一个 16 字节 `mpv` 心跳（计数从 0 起），收到**本会话近期探测**的有效回应才算就绪 | 整张 JPEG 每 1400 字节一段，头里带随机 SSRC，时间戳 = 随机起点 + 毫秒 | 已就绪后 4 秒没有新的有效回应判掉线，会话结束 | 在线时发 SR + BYE 复合包（72 字节） |

握手成功（`start()` 返回）就算连接成功、保存车辆。画面推送断了会按车辆配置重新握手；握手成功后画面连续推了 10 秒以上再断，重试次数才清零（所有车型都是这条规则：5 寸握手总能成功，若握手一成功就清零，仪表端口不通时会无限重试）：
- 5 寸没有握手，这时只说明加入了直连组，不代表仪表在收画面（和 CarWithin 一样）；
- 7 寸要 KCP 协商完成；
- 4.3 寸要收到第一个有效心跳回应。CarWithin 一直等，MotoDeck 最多等 30 秒（`readyTimeoutMs`），并且只自动重试 1 次（默认 5 次要等三分多钟才报失败）。CarWithin 里 4.3 寸的开关 `NINEBOT_JPEG43_ENABLED` 是打开的。

停止时：`cancel()` 只叫醒正在进行的等待，不发报文；BYE / SR+BYE 由 `close()` 在后台线程发（Android 不允许在主线程发网络报文）。

## 和 CarWithin 的差异

| 项 | CarWithin | MotoDeck | 原因 |
|---|---|---|---|
| 三种仪表 | `MirrorSession` 里按 `Transport` / `Codec` 分支 | `NinebotParams.Mode` 一个参数 | 车辆是配置 |
| 本地 / 仪表端口 | 相同（5012 / 5013） | 默认相同，可分开设 | 回环测试两端不能绑同一端口 |
| 心跳、KCP 确认 | 和编码在同一个循环里 | 一个后台线程，一把锁；编码循环只管送帧 | MotoDeck 编码循环是通用的 |
| 7 寸积压 | 待确认 ≥256 段时不再喂编码器 | 送帧阻塞等待，最多 5 秒，超时判失败 | 同样的背压，放在协议层 |
| 4.3 寸等待回应 | 一直等 | 最多 30 秒，自动重试 1 次 | 连接页需要一个结果 |
| 4.3 寸画面不变时 | 每 500ms 重发一次 | 按帧率（10fps）重发同一张 JPEG | MotoDeck 编码循环按帧率送帧（`JpegEncoder` 复用上一张，不重新压缩） |
| 5 寸帧率 | 预设 20fps，实际用设置里的帧率（默认 60）压到 30 以内 | 固定 30fps | 实际值是 30 |
| 关键帧重发（`repeatKey`） | 仪表输出里一直是 false | `repeatKeyFrames = false` | 相同 |
| 车辆蓝牙唤醒 | 有 | **没有移植** | 见上 |
| 自动连 | 不适用（CarWithin 由用户点选） | 4.3 / 5 寸开、7 寸关 | 见上 |

## 验证

- `NinebotFramesTest`（17 项）：CarWithin `ProtocolTest`、`JpegProtocolTest`、`NinebotJpegHeartbeatTest` 的抓包字节与期望值逐项移植（首个 IDR 头、时间戳扩展、关键帧重发、序号回绕、心跳与回应校验、7 寸回应与会话号、KCP 报头 / 分片 / 重传 / 确认、JPEG 头与重组、`mpv` 心跳、SR+BYE、坏 JPEG、JPEG 序号回绕、4.3 寸心跳状态）。
- `NinebotLoopbackTest`（10 项）：回环假仪表跑完 5 寸推送 + 心跳 + BYE、7 寸 KCP 协商 + 用另一个 KCP 实例收齐报文、7 寸协商超时、4.3 寸等有效回应（不认别的计数）+ 推 JPEG + SR/BYE、4.3 寸等不到回应、取消立刻结束、缺仪表地址；仪表端口没人收时 5 寸失败（不一直推）、4.3 寸照样等到超时。
- `VehiclesTest.ninebotFamilyMatchesCarWithin`：分辨率、帧率、码率、画面方式，CarWithin `ProfileTest` 的名称用例，大小写与整体匹配，7 寸不自动连。
- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器，每项 4 秒，整轮开始前结束一次高德）：编码器自测通过。
  - JPEG 480×272 质量 80：输出 40 帧，全部完整。
  - H.264 Baseline 848×480 30fps：输出 119 帧，关键帧 8 个，首帧带 SPS / PPS / IDR。
  - H.264 Baseline 1024×600 25fps：输出 99 帧，关键帧 8 个，首帧带 SPS / PPS / IDR。
- 画面方向（每次先结束高德再冷启动）：三款都是高德横屏铺满。
- **没有实车测试**。
