# 凯越 TCP 族（450RR 曼岛二代 / 800X 硬汉）

这两款凯越的原厂仪表开 Wi‑Fi 热点（网关 `192.168.13.1`），手机**主动连两个 TCP 口**：控制口 11113（EY JSON 事件）和视频口 11111（`AA BB CC` 报文），等仪表回 `OK` 能力报告后推 **H.264 Main**。
和凯越的其他车型不是同一套：450RR 曼岛一代是亿连蓝牙（PXC），450R / 450 Rally / 800X 是 ThinkerRide，625X 是 Yunmo。
两款车在 CarWithin 里是同一个类 `Kove450RRConnection` 加一个开关 `koveHard`；MotoDeck 把开关拆成几个独立参数（`KoveTcpParams`），协议代码里没有车型名。

来源：
- CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` 的 `Kove450RRConnection.java`、`MirrorSession.java`（`kove.start()`、`kove.tick()`、`kove.send()`，编码器对凯越用 Main 档）、`StreamProfile.java`（`kove450RR()`、`kove800XHard()`）、`InstrumentOutput.kt`（`KOVE_450RR_MAN_ISLAND_2`、`KOVE_800X_HARD`、`apGateway`、`matches()`）、`ProjectionService.kt`（`connectInstrumentAp()`、`displayArea()`），测试 `ProfileTest.java`（两项）、`BmsMeterProtocolTest.kt`（`hardVideoPacket`）。#271~#280 没有改动这些部分。
- 另取了 iOS 版的字节夹具：`Tools/Kove450RRSmoke.swift`（`fixtures()`、`lengthBoundaries()` 里 Android 版同样适用的用例），以及 `docs/凯越450RR曼岛II-协议分析与实现.md` 里原厂仪表的完整 `OK`。
- `Kove450RRConnection.java` 注明基于 CarWithin iOS 1.0.8 的 `Kove450RRConnection` / `Kove450RRProtocol`（CarWithin 按原厂 App 抓包写的；CarWithin 的第三方声明里没有为它登记第三方来源）。`koveHard` 分支（EY `activate`、整帧封装、每 30 帧报尺寸）按 CarWithin Android 的 `THIRD_PARTY_NOTICES.md` 参考了 iOS 1.0.9 的 `Kove800XEYOutput.swift`，后者改写自 [xxjtong/carwithin-kove](https://github.com/xxjtong/carwithin-kove/tree/e4c86510ca153a6c58661fb8ad434fca511242ac)（AGPL-3.0-only）。
- CarWithin 收录的 KoveMirror（MIT）只用于 800X 2024 旅行版（iOS 的 `Kove24*`），Android 版没有这款车，MotoDeck 也没有引入，所以不需要附 MIT 许可。

## 代码在哪

| 内容 | 位置 | 说明 |
|---|---|---|
| 车型配置 | `cluster/vehicle/Vehicles.kt`（`koveTcp()`） | 分辨率、帧率、码率、Main 档、热点网关、两款车各自的 `KoveTcpParams` |
| 参数 | `cluster/protocol/kovetcp/KoveTcpSession.kt`（`KoveTcpParams`） | 两个端口、各种等待、是否 `activate`、`OK` 怎么校验、逐 NAL 还是整帧、尺寸报文按时间还是按帧数；默认值即 CarWithin 曼岛二代（非 `koveHard`）的值 |
| 报文 | `cluster/protocol/kovetcp/KoveTcpFrames.kt` | 视频报文、尺寸报文、EY 帧、逐 NAL / 整帧封装、`OK` 能力报告 |
| 会话 | `cluster/protocol/kovetcp/KoveTcpSession.kt` | 连两个口 → 启动报文 → 等 `OK` → 推送 + 尺寸报文 |
| 连接方式 | `LinkSpec.ClusterWifi`（无名称规则 + 热点网关 `192.168.13.1`） | 见下 |

## 连接方式

照 CarWithin Android 版：
- **仪表热点**：手机在系统 Wi‑Fi 里连上仪表热点，网关必须是 `192.168.13.1`（`InstrumentOutput.apGateway`），仪表地址就是网关。CarWithin 的抓包和说明都是这种。
- **Wi‑Fi 直连**：CarWithin 的 `matches()` 对这两款只要求设备名非空。MotoDeck 不按名字认（`namePattern = null`）：扫描时列出附近全部设备、由用户选，不自动连。直连这条路没有任何实车记录。

## 握手与推送

视频口报文都是小端：`AA BB CC 命令`、4 字节 0、载荷长度（32 位）、载荷。控制口 EY 帧是大端。

| 步骤 | 曼岛二代（默认参数） | 800X 硬汉 |
|---|---|---|
| 连接 | 先连控制口 11113，再连视频口 11111；随机本地端口，连接超时 4 秒，`TCP_NODELAY` | 同左 |
| 控制口 | 只收，不写 | 连上后发 EY `{"fun":"activate","type":"1"}`（`activate = true`） |
| 启动报文 | 视频口发 0x04，载荷（短边、长边）= 352、640 | 592、800 |
| 等 `OK` | 最多 8 秒；13 字节 `4F 4B` + 四个 16 位 + 帧率 + 16 位尾值，必须**完全等于** 640、352、640、352、30、2000（`OkCheck.EXACT`） | 最多 20 秒（要等骑手在仪表上按 ESC）；只要求前两个尺寸非 0（`OkCheck.NONZERO_SIZE`） |
| 封装 | 逐 NAL：每个 NAL 一个 0x00 报文，载荷 = 毫秒时间戳 + `00 00 00 01` + NAL，同一帧共用时间戳；最多 256 个 NAL，NAL 头的禁止位、类型 0 或 >12、只有 1 字节的非 10 / 11 类型判无效 | 整帧：一个 0x00 报文，载荷 = 毫秒时间戳 + Annex-B，最多 512KiB，必须以起始码开头 |
| 尺寸报文 0x06 | 每 2 秒一次，载荷（长边、短边）= 640、352 | 每发 30 帧后一次，800、592 |
| 仪表事件 | 控制口 EY JSON（长度 ≤ 64KiB）：`mirrorControl` 且 `type = "0"` 时结束；视频口 `AA BB CC 0F` + JSON（≤ 4KiB）照收；格式不对判失败 | 同左 |
| 读超时 | 空闲时可以一直不说话；一条消息开了头，剩下的要在 5 秒内到 | 同左 |
| 结束 | 关两个 TCP，不发报文 | 同左 |

`OK` 的尾值 2000：CarWithin 的协议分析写明数值已确认、含义未证实（MOTO-HUB 在同一位置放的是码率 kbps），所以 MotoDeck 把它当作独立参数 `okTail`，不从码率推。

`start()` 在收到合格的 `OK` 之后才返回；之后仪表再发 `OK`（同一连接上）也照样校验，不合格就结束。任何一个口读出错都会关掉两个口。`cancel()` 只叫醒握手和尺寸报文线程，不发报文、不关连接；`close()` 关两个口。

## 和 CarWithin 的差异

| 项 | CarWithin | MotoDeck | 原因 |
|---|---|---|---|
| 两款车 | `Kove450RRConnection(koveHard)` 一个布尔开关 | `KoveTcpParams` 里 `activate`、`negotiateTimeoutMs`、`okCheck`、`packing`、`sizeReportMs` / `sizeReportFrames` 各自独立 | 车辆是配置，协议里没有车型名 |
| 两个尺寸报文 | 写死 352/640、640/352 和 592/800、800/592 | 由车辆配置的宽高推出：启动（短边、长边）、周期（长边、短边） | 字节相同（测试钉住） |
| `OK` 校验 | 写死 640、352、30、2000 | 宽高取车辆配置，帧率和尾值是参数（默认 30、2000） | 同上 |
| 2 秒尺寸报文 | 编码循环每轮 `tick()` | 后台线程按时钟发，和送帧共用一把写锁 | MotoDeck 编码循环是通用的；iOS 版同样是独立定时、和视频串行写 |
| 时间戳 | 编码器 PTS 减第一帧 PTS，毫秒 | 第一次送帧起的毫秒（单调时钟） | `ClusterProtocol.sendFrame` 不带 PTS；按帧率送帧，差别在毫秒级 |
| 出错文字 | 「与曼岛Ⅱ H.264 档不符」「凯越 800X 硬汉上报尺寸无效」 | 「与车辆配置不符」「凯越仪表上报尺寸无效」 | 协议代码里不提车型 |
| 取消 | `close()` 关 socket 叫醒一切 | `cancel()` 只叫醒等待，`close()` 关连接 | MotoDeck 的停止流程约定 |

## 没有移植的

- **800X 硬汉底部 30 像素**：CarWithin 对这款车默认把画面放在仪表上方、底部留 30 像素黑边（`ProjectionService.displayArea()` 的 `OutputDisplayArea(bottom = 30)`，用户可调）。MotoDeck 没有「输出区域」这个概念，虚拟屏铺满 592×800，**底部 30 像素可能被仪表遮住**。要做的话应当是车辆配置里的一个通用字段，留给主线决定。
- **iOS 版的自动恢复**（`Kove450RRRecovery`：断线后在 10 秒内重连并等首个关键帧）：Android 版没有，MotoDeck 用通用的重新握手（曼岛二代默认 1/2/4/8 秒、最多 5 次；硬汉每次握手要等骑手按键，只重试 1 次）。
- **iOS 版的 JPEG 档**（「凯越 450RR（曼岛二代）」Erya JPEG 420）和 **800X 2024 旅行版**（Kove24，KoveMirror MIT）：CarWithin Android 版都没有，不在这次移植范围。
- iOS 版对整批报文的总长度上限（`maximumWireBytes`）：Android 版没有，MotoDeck 也没有。

## 验证

- `KoveTcpFramesTest`（10 项）：CarWithin `ProfileTest` 的两项（逐 NAL 封装、空 NAL）、`BmsMeterProtocolTest` 的整帧封装逐字节移植；iOS `Kove450RRSmoke.swift` 的 SPS/PPS/IDR 夹具、时间戳边界、3 / 4 字节起始码混用、载荷上限 ±1、256 / 257 个 NAL、各种坏 Annex-B、启动 / 周期尺寸报文；协议分析文档里的完整 `OK`；EY `activate` 帧。
- `KoveTcpLoopbackTest`（11 项）：回环假仪表跑曼岛二代（启动报文、分片送来的 `OK`、视频口 JSON 事件、按送帧算时间戳、控制口从不被写、关连接）、2 秒尺寸报文与视频不交错、硬汉（控制口先收到 `activate`、只校验尺寸非 0、30 帧后报 800/592）、`OK` 不符 / 尺寸为 0、等不到 `OK`、仪表 `mirrorControl` 退出、坏 JSON 事件、取消叫醒握手、取消后不再发尺寸报文、缺仪表地址、连不上。
- `VehiclesTest.koveTcpFamilyMatchesCarWithin`：分辨率、帧率、码率、Main 档、两款的全部参数、热点网关、名称规则、和同名凯越车型不混。
- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器，每项 4 秒，整轮开始前结束一次高德）：编码器自测通过。
  - H.264 Main 640×352 30fps：输出 119 帧，关键帧 8 个，首帧带 SPS / PPS / IDR。
  - H.264 Main 592×800 30fps：输出 119 帧，关键帧 8 个，首帧带 SPS / PPS / IDR。
- 画面方向（每次先结束高德再冷启动）：450RR 曼岛二代横屏铺满；800X 硬汉是竖屏尺寸（与 CarWithin 一致），高德用手机竖屏布局。
- MotoDeck：曼岛二代[已验证（用户反馈）](../validation/kove-450rr-man-island-2-owner.md)，800X 硬汉仍待实车验证。CarWithin 记录：曼岛二代原厂仪表 iOS 实车出画（2026-12-02，两段共 20 分 36 秒）；800X 硬汉有贡献者实车出画（CarWithin issue #163）。
