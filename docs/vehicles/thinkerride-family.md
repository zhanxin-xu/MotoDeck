# 思骑（ThinkerRide）族（凯越 450R / 450 Rally / 800X）

思骑是 ThinkerRide 的中文名；界面上的车型名用「思骑仪表」，代码和协议说明里仍写 ThinkerRide。

这几款凯越的仪表用的是 ThinkerRide 方案，和亿连 / PXC 没有关系：**手机监听、仪表回连、手机推送 H.264**，配对和"开始镜像"走仪表的蓝牙。
CarWithin 的这部分移植自 MOTO-HUB，MotoDeck 再从 CarWithin 移植：协议代码里没有车型名，三款车只差分辨率。

来源：
- CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `ThinkerRideProtocol.java`、`ThinkerRideConnection.java`、`ThinkerRideBle.kt`、`MirrorSession.java`（ThinkerRide 部分：从第一个关键帧开始推送）、`ProjectionService.kt`（`connectInstrumentAp()` 的 `usesThinkerRide` 分支、`startOutput()`）、`InstrumentOutput.kt`（`KOVE_450R`、`KOVE_450_RALLY`、`KOVE_800X`）、`StreamProfile.thinkerRide()`、测试 `ThinkerRideProtocolTest.java`。这些文件在 #271~#280 里都没有改动 ThinkerRide 的部分。
- CarWithin 的实现又来自 MOTO-HUB（<https://github.com/vincenzobpt/MOTO-HUB>，`16b14b8`）的 `ThinkerRideProtocol.kt`、`ThinkerRideTransport.kt`、`ThinkerRideBleLink.kt`：Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors，AGPL-3.0-only。

## 代码在哪

| 内容 | 位置 | 说明 |
|---|---|---|
| 车型配置 | `cluster/vehicle/Vehicles.kt`（`thinkerRide()`） | 三款车只差宽高；30fps，码率 = 宽×高×3，H.264 Baseline |
| 参数 | `cluster/protocol/thinkerride/ThinkerRideSession.kt`（`ThinkerRideParams`） | 三个端口、握手设备名、最长等待；默认值即 CarWithin 实测值 |
| 帧格式 | `cluster/protocol/thinkerride/ThinkerRideFrames.kt` | 控制 JSON、心跳、握手、视频头、蓝牙 JSON 分块与重组（**大端**，PXC 是小端） |
| 会话 | `cluster/protocol/thinkerride/ThinkerRideSession.kt` | 监听 → 蓝牙配对 → 仪表回连 → 推送 |
| 蓝牙 | `cluster/protocol/thinkerride/ThinkerRideBle.kt` | GATT 配对与镜像开关（实现 `ThinkerRideSession.Signal`）；连接页的扫描器 |
| 连接方式 | `LinkSpec.ThinkerRide` → `link/ClusterHotspotLink.kt` 的选网规则 | 见下 |

## 连接方式

1. 用户先在**系统 Wi‑Fi** 里连上仪表的热点（名称不固定，MotoDeck 不读 SSID）。
2. 连接页扫描的是**仪表蓝牙**（按 ThinkerRide 服务 UUID `0000e0ff-3c17-d293-8e48-14fe2e4da212` 过滤），选中后记进「我的车辆」。以后连接按记住的蓝牙地址直接连，不再扫描。
3. 选网规则（CarWithin `connectInstrumentAp()` 的 `usesThinkerRide` 分支，写成 `ClusterHotspotLink.Rule(gatewayIsCluster = false, preferActive = true)`）：只看 Wi‑Fi 网络、**不要求默认路由**、优先系统当前的活动网络，否则只能有一个候选；**事先不知道仪表地址**（`ClusterRoute.remote = null`），由会话取第一条回连的地址，之后三条通道都必须来自它。
4. 需要「附近设备」里的蓝牙扫描和蓝牙连接权限，不需要附近 Wi‑Fi 权限。

**没有移植 Wi‑Fi 直连方式。** CarWithin 的直连扫描对这几款车用的是"任何非空名字都算"的通用规则，没有专门的直连流程；它的 ThinkerRide 选网代码（`usesThinkerRide` 分支）和测试（「Current Wi-Fi AP has no preconfigured dashboard address」）都只覆盖手机连仪表热点这一种，所以 MotoDeck 只做热点这一条。MOTO-HUB 原始代码没有读过，它是否支持直连不确定。

## 握手流程

1. 手机在本机 Wi‑Fi 地址上监听控制 17818、镜像 15457、视频 15456 三个端口（**必须先监听好**再开始蓝牙；测试里的假蓝牙开始时会再绑一次这三个端口，必须全部失败）。
2. 蓝牙：连 GATT（LE），请求 MTU 185，找服务、写特征 `ffe1`（无响应写）、通知特征 `ffe2` 并订阅；订阅成功后依次发 `{"msg_id":27,"func":"PAIR","act":"get_pairinfo"}`、`{"msg_id":13}`、`{"msg_id":25,"msg_type":18,"msg_source":2,"language":2}`、`{"msg_id":11,"time":"yyyy-MM-dd HH:mm:ss","tag":-1}`，之后每 5 秒心跳 `{"msg_id":25,"msg_type":24,"msg_source":2,"status":1}`。每次写入间隔 150ms，写超时 3 秒，JSON 按 MTU−3 原样切块。
3. 骑手在仪表上**确认蓝牙配对**，仪表通知 `{"act":"send_pairresult","result":1}`（35 秒内没确认判失败）；手机发 `msg_type` 23、21（`status` 1）开始镜像，400ms 后蓝牙这一半算就绪。连接页这时显示「请在仪表上确认蓝牙配对，并长按向上键（UP）开启投屏…」。
4. 仪表回连三个端口：
   - 控制：手机先发激活查询 `{"act":"GET","func":"TUC","msg_id":27}`；收到仪表第一个包后等 100ms，发 290 字节握手（设备名 `CarWithin`）和 `INSIDENAVI` 查询 2、1。仪表心跳（`02 01 00 00 00 00`）要回心跳；仪表回 `TUC` 且 `tucs` 不是 1 时判「仪表互联尚未激活」。读超时 15 秒。
   - 镜像：每 200ms 发一次心跳。
   - 视频：先发 69 字节视频头（`android` + 大端宽高），之后每 2 秒心跳。
5. 蓝牙就绪、握手已发、视频通道已接入三者齐了算握手成功；从开始监听算起最多等 90 秒（要等骑手操作）。
6. 推送：每帧 Annex-B 直接写到视频通道，与心跳互斥；**第一个关键帧之前的帧丢掉**（MotoDeck 的编码器在每个关键帧前带 SPS/PPS）。开始推送时立刻要一个关键帧、之后每 500ms 要一个，与 CarWithin `MirrorSession` 相同（MotoDeck 的 `keyFrameRequestMs` 默认值）。任何写入超过 2 秒判会话失败。
7. 停止：关三个通道和监听；蓝牙发 `msg_type` 23、21（`status` 0）停止镜像后断开（最多 2.5 秒，不阻塞主线程）。用户在等骑手操作时退出连接页，会话立刻结束（`cancel()` 结束等待），不会等满 90 秒。

## 和 CarWithin 的差异

| 项 | CarWithin | MotoDeck | 原因 |
|---|---|---|---|
| 车型差异 | `StreamProfile.thinkerRide(w, h)` | `Vehicles.thinkerRide(id, model, w, h)` | 车辆是配置 |
| 端口、握手设备名、最长等待 | 写死 | `ThinkerRideParams`，默认值不变 | 测试要错开端口；实车出画面前不改握手名 |
| 蓝牙 | `ThinkerRideBle` 直接传进连接 | 经 `ThinkerRideSession.Signal` 注入，每次握手新建 | JVM 单元测试用假蓝牙；蓝牙对象只能用一次 |
| ByteCat 蓝牙分帧 | 有，但这三款车都不启用 | **没有移植** | 没有车型用；需要时按上游 `ThinkerRideProtocol.ByteCat` 及其测试补 |
| Wi‑Fi 直连 | 通用规则下可选 | 不支持 | 见上 |
| 自动重新握手 | — | **不自动重试**（`RetrySpec(maxAttempts = 0)`）：首次握手失败或画面中断都直接结束，连接页给「重试」、主界面给「重新连接」 | MotoDeck 其他车型默认重试 5 次；这一族每次握手都要骑手确认配对、长按向上键，等待最长 90 秒，自动重试只会连续弹配对 |
| 读 SSID | 不读（这一支本来就不读） | 不读 | — |

## 验证

- 单元测试 `ThinkerRideProtocolTest`（13 项）：CarWithin `ThinkerRideProtocolTest` 的字节夹具（控制包、坏长度 / 标记 / 截断、TUC 激活、290 字节握手、69 字节视频头、蓝牙 JSON 分块与重组）逐项移植；回环假仪表按 CarWithin 的顺序跑完监听 → 蓝牙 → 回连 → 握手 → 推送 → 关闭；另加：蓝牙开始前三个端口确实在监听、关键帧前丢帧（关键帧带 SPS/PPS）、只认预期地址、蓝牙失败结束握手、取消立刻结束等待。
- `VehiclesTest.thinkerRideFamilyMatchesCarWithinPresets` 钉住三款车的分辨率、帧率、码率与重试次数。
- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器，每项 4 秒，整轮开始前结束一次高德）：编码器自测通过。
  - H.264 Baseline 1280×640 30fps：输出 119 帧，关键帧 8 个，首帧带 SPS / PPS / IDR。
  - H.264 Baseline 600×1024 30fps：输出 119 帧，关键帧 8 个，首帧带 SPS / PPS / IDR。
- 画面方向（每次先结束高德再冷启动）：450R 横屏铺满；800X 是竖屏尺寸（与 CarWithin 一致），高德用手机竖屏布局。
- **没有实车测试**；蓝牙配对、选网和推送都没连过真仪表。
