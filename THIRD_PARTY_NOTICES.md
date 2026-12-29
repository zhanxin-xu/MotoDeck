# 第三方声明 / Third-party notices

MotoDeck 整体按 [AGPL-3.0-only](LICENSE) 分发。下列第三方代码保留各自的版权声明与许可。

## 已收录

### scrcpy

- 来源：<https://github.com/Genymobile/scrcpy>
- 版权：Copyright (C) 2018 Genymobile；Copyright (C) 2018-2026 Romain Vimont
- 许可：Apache License 2.0，见 [LICENSES/Apache-2.0.txt](LICENSES/Apache-2.0.txt)
- 用途：`poc/daemon/VdPoc.java` 中在 `app_process` 进程里构造 `ActivityThread`、系统 Context 与 `FakeContext`（以 `com.android.shell` 身份调用系统服务），以及通过 `DisplayManager(Context)` 私有构造创建虚拟屏的做法，参照 scrcpy server 的 `Workarounds`、`FakeContext`、`DisplayManager` 改写。M1 起同样的做法用在 `android/daemon` 的 `Workarounds.kt`、`DaemonService.kt`（建屏与输入注入）中。

### CarWithin

- 来源：<https://github.com/xmz28/CarWithin>，main `4e2ebf2` 合并 #271（`d97caf2`）、#276（`9d56b2a`）、#277（`9a969cb`）、#278（`319903f`）、#279（`1e99445`）、#280（`ef0da94`）后的状态
- 版权：Copyright © 2026 xmz28 and CarWithin contributors
- 许可：AGPL-3.0-only，与 MotoDeck 相同，见 [LICENSE](LICENSE)
- 用途：M2 凯越 450RR 曼岛一代（亿连蓝牙配网 + PXC RV 投屏）这一条路径，亿连 Wi‑Fi 族（仪表自己开 Wi‑Fi 的亿连车型），台铃 / 极核（PXC 厂商自家 App 分支），ThinkerRide（凯越 450R / 450 Rally / 800X），九号（4.3 / 5 / 7 寸），首驱（4.3 / 5 / 6.2 寸），Yunmo（凯越 625X / 摩托莫里尼 X-Cape 1200），以及凯越 TCP（450RR 曼岛二代 / 800X 硬汉）。每个文件头部注明"部分代码来自 CarWithin"及对应上游文件：

| MotoDeck 文件（`android/app/src/main/java/dev/motodeck/cluster/`） | 上游文件 | 改动 |
|---|---|---|
| `link/EasyConnBleFrames.kt` | `EasyConnBleProtocol.kt` | 只改了名字 |
| `link/EasyConnBleLink.kt` | `EasyConnBleLink.kt`（含 #276） | 交出 MotoDeck 的 `ClusterRoute`；蓝牙名前缀改由车辆配置提供；权限只保留 Android 13+ |
| `protocol/pxc/PxcFraming.kt` | `TailingProtocol.java` | 只保留 PXC 主帧与配套帧 |
| `protocol/pxc/PxcSession.kt`、`PxcIdentity.kt` | `TailingConnection.java` 的亿连路径 | 按车型的判断改成 `PxcVariant` 参数；身份存储、手机信息改为注入，便于单元测试 |
| `video/GpuEncoderSurface.java` | `GpuEncoderSurface.java` | 改了包名；位图尺寸变化时重新分配纹理 |
| `video/H264Encoder.kt`、`video/Avc.kt` | `MirrorSession.java`、`StreamProfile.avcLevel()` | 只取编码器配置与输出处理 |
| `vehicle/Vehicles.kt` | `StreamProfile`、`InstrumentModel`、`TailingConnection` 中的 450RR 与亿连 Wi‑Fi 族车型参数 | 改写成车辆配置 |
| `vehicle/EasyConnDialects.kt` | `TailingConnection` 亿连路径里按 `Transport` / `hondaWake()` 等的判断 | 展开成每种方言一份 `PxcVariant` |
| `protocol/pxc/PxcReplies.kt` | `TailingConnection.easyConnCaptureReply()`、`zontes150DCaptureReply()`、`easyConnTimeSyncReply()` | 按车型的判断改成参数，时间由调用方传入 |
| `link/WifiDirectClientLink.kt` | `P2pController.java`、`Target.java` | 一个实例只连一块仪表，交出 `ClusterRoute`；扫描拆成独立的 Scanner |
| `link/ClusterHotspotLink.kt` | `ProjectionService.connectInstrumentAp()` | 不读 SSID；主动连出的 socket 绑定到热点网络，监听断开；亿连热点与 ThinkerRide 的选网差异写成 `Rule` 参数 |
| `protocol/pxc/PxcSessionBase.kt` | `TailingConnection.java` 的 `start()`、`outbound()`、`accept()`、`sendControl()`、`display()`、`fail()`/`close()` | 两条 PXC 分支共用的骨架 |
| `protocol/pxc/PxcVendorSession.kt` | `TailingConnection.java` 的非 EasyConn 路径（`handle()`、`auxiliary()`、`phoneInfo()`、`zeehoKeepalive()`、`send()`、`sendAvc()`、`finishMedia()`）、`MirrorSession.runTailing()` | 按车型的判断改成 `PxcVendorVariant` 参数 |
| `vehicle/PxcVendorDialects.kt` | `StreamProfile`（`isZeeho()`、`adaptiveZeeho()`、`usesNewZeehoMedia()`、`acceptsMediaSize()`）、`DeviceCatalog` | 展开成每种方言一份 `PxcVendorVariant`，"新一代"不再按宽高推断 |
| `video/JpegEncoder.kt` | `MirrorSession.runTailing()` 的 `Bitmap.compress` | 画面不变时复用上一张 |
| `protocol/thinkerride/ThinkerRideFrames.kt` | `ThinkerRideProtocol.java` | 控制状态和放行条件按思骑 3.7.1 的行为重写；连接名称固定为 MotoDeck；蓝牙 104 字节封包按思骑 3.7.1 的行为独立实现 |
| `protocol/thinkerride/ThinkerRideSession.kt` | `ThinkerRideConnection.java`、`MirrorSession.java` 的 ThinkerRide 部分 | 端口和等待时长可配置，蓝牙在连接层处理，未激活时不断开只不推流，退出导航后继续投屏 |
| `protocol/thinkerride/ThinkerRideBle.kt` | `ThinkerRideBle.kt` | 实现 MotoDeck 的扫描器接口；写入改为 104 字节封包、包序与重发 |
| `vehicle/Vehicles.kt`（`thinkerRide()`） | `InstrumentOutput.kt` 的 `KOVE_450R`、`KOVE_450_RALLY`、`KOVE_800X`，`StreamProfile.thinkerRide()` | 改写成车辆配置 |
| `protocol/ninebot/NinebotFrames.kt` | `NinebotProtocol.java`、`NinebotJpegProtocol.java`、`NinebotJpegHeartbeat.java`（CarWithin 注明来自其维护者的 Ninebot Pro） | 只改成 Kotlin |
| `protocol/ninebot/NinebotSession.kt` | `MirrorSession.java` 的九号部分（`socket()`、UDP / KCP 分支、`runJpeg()`） | 三种画面方式成为参数；心跳与 KCP 确认放到后台线程 |
| `protocol/ninebot/Kcp.java` | `Kcp.java`（KCP 的 Java 移植，见下文 KCP） | 只改包名 |
| `vehicle/Vehicles.kt`（`ninebot()`） | `InstrumentOutput.kt` 的 `NINEBOT_JPEG`、`NINEBOT_FIVE`、`NINEBOT_SEVEN`，`StreamProfile`，`DeviceCatalog` 的九号名称规则 | 改写成车辆配置 |
| `protocol/shouqu/ShouquFrames.kt` | `ShouquConnection.java` 的控制帧读写（含 SQ 固定 tag）、`pushMediaReply`、`phoneInfo`、视区回包（CarWithin 注明基于其 iOS v1.0.8 的 `ShouquConnection` / `ShouquProtocol`，协议依据是用户提供的「首驱投屏-源码与协议包」，MotoDeck 未引入这份资料） | 只改成 Kotlin |
| `protocol/shouqu/ShouquSession.kt` | `ShouquConnection.java`，`MirrorSession.java` 的 `runShouqu()` 与 SQ 分支 | 四种仪表成为参数 |
| `video/JpegEncoder.kt`（一帧上限与降质量重压） | `MirrorSession.runShouqu()` | 改写成编码器参数 |
| `vehicle/Vehicles.kt`（`shouqu()`） | `InstrumentOutput.kt` 的 `SHOUQU_43`、`SHOUQU_FIVE`、`SHOUQU_FIVE_JPEG`、`SHOUQU_62`，`StreamProfile`，`DeviceCatalog.shouquCandidate` | 改写成车辆配置 |
| 测试 `ShouquFramesTest.kt`、`ShouquLoopbackTest.kt` 的夹具与假仪表时序 | `Tools/ShouquProtocolSmoke.swift` | 改成 Kotlin / JUnit |
| `protocol/yunmo/YunmoFrames.kt` | `YunmoConnection.java` 的帧格式（`header()`、`simple()`、`send()`、`read()`）（CarWithin 移植自 MOTO-HUB，见下文） | 只改成 Kotlin、拆成单独文件 |
| `protocol/yunmo/YunmoSession.kt` | `YunmoConnection.java`、`MirrorSession.runYunmo()` | 端口与等待时长成为参数；停止分成 `cancel()` / `close()` |
| `vehicle/Vehicles.kt`（`yunmo()`） | `InstrumentOutput.kt` 的 `KOVE_625X`、`MORINI_XCAPE_1200`、`apGateway`，`StreamProfile.yunmo()` | 改写成车辆配置 |
| `protocol/kovetcp/KoveTcpFrames.kt` | `Kove450RRConnection.java` 的 `packetize()`、`hardVideoPacket()`、`packet()`、`dimensions()`、EY `activate`（`koveHard` 部分经 CarWithin 引入 carwithin-kove，见下文） | 只改成 Kotlin、拆成单独文件 |
| `protocol/kovetcp/KoveTcpSession.kt` | `Kove450RRConnection.java`、`MirrorSession.java` 的凯越部分（`start()`、`tick()`、`send()`） | `koveHard` 拆成独立参数；尺寸报文由宽高推出；2 秒尺寸报文放到后台线程 |
| `protocol/leqi/LeqiSession.kt` | 经 MotoDeck 的 `KoveTcpSession.kt` 间接沿用 `Kove450RRConnection.java` 的会话骨架（读线程、出错关连接） | 握手、传输方式、时序与取值按乐骑机车 2.0.7 的行为重写（只对比行为，没有使用其代码），见 `docs/vehicles/leqi.md` |
| `vehicle/Vehicles.kt`（`koveTcp()`） | `InstrumentOutput.kt` 的 `KOVE_450RR_MAN_ISLAND_2`、`KOVE_800X_HARD`、`apGateway`，`StreamProfile.kove450RR()`、`kove800XHard()` | 改写成车辆配置 |

CarWithin 自身收录的上游里，引入了 MOTO-HUB 的 ThinkerRide 与 Yunmo、carwithin-kove 和 KCP（见下三节）；KoveMirror（MIT，只用于未移植的 800X 2024 旅行版）、CarNine、NineCast（九号车辆蓝牙）等其他上游都没有引入。

### MOTO-HUB（经 CarWithin 引入）

- 来源：<https://github.com/vincenzobpt/MOTO-HUB>，`16b14b80065ef0a5d58af5c77cd4aa4965267df6`
- 版权：Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors
- 许可：AGPL-3.0-only，与 MotoDeck 相同，见 [LICENSE](LICENSE)（CarWithin 保存的 `App/MOTO-HUB-LICENSE.txt` 与之逐字相同）
- 用途：ThinkerRide 协议（上游 `apps/android/app/src/main/java/io/motohub/android/tbox/` 的 `ThinkerRideProtocol.kt`、`ThinkerRideTransport.kt`、`ThinkerRideBleLink.kt`）。CarWithin 先改写成 Swift、再移植到 Android，MotoDeck 从 CarWithin 的 Android 版移植；`protocol/thinkerride/` 下三个文件和对应测试的文件头都保留了 MOTO-HUB 的版权行。
- 用途：Yunmo 协议（同一目录的 `YunmoProtocol.kt`、`YunmoTransport.kt`）。同样经 CarWithin iOS 1.0.8 的 `YunmoProtocol.swift` / `YunmoConnection.swift` 再到 Android 的 `YunmoConnection.java`；`protocol/yunmo/` 下两个文件和对应测试（`YunmoFramesTest` 的夹具来自 CarWithin iOS 的 `Tools/MotorcycleProtocolSmoke.swift`）的文件头都保留了 MOTO-HUB 的版权行。

### carwithin-kove（经 CarWithin 引入）

- 来源：<https://github.com/xxjtong/carwithin-kove>，`e4c86510ca153a6c58661fb8ad434fca511242ac`（v1.0.7.3）
- 版权：上游仓库归 xxjtong（CarWithin 的贡献者）所有；CarWithin 的声明里没有给出单独的版权行
- 许可：AGPL-3.0-only，与 MotoDeck 相同，见 [LICENSE](LICENSE)
- 用途：凯越 800X 硬汉的 EY/H.264 适配（控制口 EY `activate`、整帧封装、每 30 帧报尺寸）。CarWithin iOS 1.0.9 把它改写成 `Kove800XEYOutput.swift`，Android 版并进 `Kove450RRConnection.java` 的 `koveHard` 分支（CarWithin Android 的 `THIRD_PARTY_NOTICES.md` 登记了这一来源），MotoDeck 从 Android 版移植到 `protocol/kovetcp/` 的两个文件。
- CarWithin 收录的 KoveMirror（MIT）只用于 800X 2024 旅行版（iOS 的 `Kove24*`），CarWithin Android 版和 MotoDeck 都没有这款车，没有引入。

### KCP（经 CarWithin 引入）

- 来源：<https://github.com/skywind3000/kcp>（`ikcp.c` 的可靠 UDP 核心，CarWithin 的 `Kcp.java` 是其 Java 移植）
- 版权：Copyright (c) 2017 Lin Wei (skywind3000 at gmail.com)
- 许可：MIT，全文见 [LICENSES/KCP-MIT.txt](LICENSES/KCP-MIT.txt)
- 用途：`android/app/src/main/java/dev/motodeck/cluster/protocol/ninebot/Kcp.java`，九号 7 寸的画面可靠发送

## 构建依赖（M0 验证 App：`poc/m0-selflaunch`）

以 Gradle 依赖形式引入，未复制源码；随 APK 分发时需附带下列许可：

| 依赖 | 版权 | 许可 | 用途 |
|---|---|---|---|
| [libadb-android](https://github.com/MuntashirAkon/libadb-android) 3.1.1 | Copyright 2021 Muntashir Al-Islam | GPL-3.0-or-later 或 Apache-2.0 双许可，本项目选 Apache-2.0 | adb 配对与 TLS 连接 |
| [spake2-java](https://github.com/MuntashirAkon/spake2-java)（libadb 的传递依赖） | Copyright 2021 Muntashir Al-Islam；Ed25519 部分改自 ed25519-java（CC0） | LGPL-3.0 | 配对用的 SPAKE2 |
| [Conscrypt](https://github.com/google/conscrypt) 2.5.3 | Copyright The Android Open Source Project | Apache-2.0 | TLSv1.3 与 exportKeyingMaterial |
| [Bouncy Castle](https://www.bouncycastle.org/) bcprov / bcpkix 1.81 | Copyright The Legion of the Bouncy Castle Inc. | Bouncy Castle License（MIT 风格） | 生成 adb 客户端自签证书 |
| AndroidX Annotation | Copyright The Android Open Source Project | Apache-2.0 | 注解 |

## 构建依赖（MotoDeck App：`android/`）

除上表的 libadb-android、spake2-java、Conscrypt、Bouncy Castle（bcpkix 1.81）外，还引入：

| 依赖 | 版权 | 许可 | 用途 |
|---|---|---|---|
| Kotlin 标准库 | Copyright JetBrains s.r.o. and Kotlin Programming Language contributors | Apache-2.0 | Kotlin 运行时 |
| AndroidX Core、Lifecycle、Activity（及传递依赖） | Copyright The Android Open Source Project | Apache-2.0 | App 基础组件 |
| Jetpack Compose UI、Material 3（BOM 2026.02.01） | Copyright The Android Open Source Project | Apache-2.0 | 界面 |

仅单元测试使用、不进 APK：JUnit 4.13.2（EPL-1.0）、org.json 20240303（Public Domain，代替 Android 自带的 `org.json` 在 JVM 上跑测试）。

## 仪表扫码（思骑、亿连）

- [ZXing Core 3.5.3](https://github.com/zxing/zxing) 和 [ZXing Android Embedded 4.3.0](https://github.com/journeyapps/zxing-android-embedded) 通过 Gradle 引入，仅用于在手机本地识别仪表二维码。两者均采用 [Apache License 2.0](LICENSES/Apache-2.0.txt)。
- 亿连骑行 5.3.0、5.4.1 仅用于核对设备通信行为，未使用其代码、资源或服务器。
- 思骑 3.7.1 仅用于核对设备通信行为。MotoDeck 使用自己的连接界面和实现，未打包思骑程序、资源或服务器配置。

## 计划引入（尚未收录）

后续移植其他车型时，可能从 CarWithin 引入更多文件。CarWithin 自身包含多个上游来源，引入哪个文件就在此登记哪个文件的来源，并随附对应许可原文。预计涉及：

| 上游 | 许可 | 说明 |
|---|---|---|
| CarWithin | AGPL-3.0-only | 其他协议族与连接方式（九号、Yunmo、凯越 TCP 等） |
| Ninebot Pro（xmz28） | 以 CarWithin 收录为准 | P2P 设备核验、九号封包、台铃 / 极核传输、视频编码 |
| KCP（skywind3000） | MIT | `Kcp.java` 可靠 UDP |
| MOTO-HUB（Vincenzo Buonomano and contributors） | AGPL-3.0-only | Yunmo TCP/JPEG 协议 |
| carwithin-kove（xxjtong） | AGPL-3.0-only | 凯越 800X EY/H.264 |
| CarNine（xiaolu5hao） | Apache-2.0（含 NOTICE） | 仅当引入 CarLife 相关代码时；MotoDeck 方案本身不需要 CarLife |
| maibms | MIT | 仅当引入 BMS 电池功能时 |
| 电岭 BMS / Bouncy Castle | Apache-2.0 / Bouncy Castle License | 仅当引入 BMS 电池功能时 |
