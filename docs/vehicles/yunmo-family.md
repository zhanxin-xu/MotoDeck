# Yunmo 族（凯越 625X / 摩托莫里尼 X-Cape 1200）

这两款车的仪表用 Yunmo 方案：**手机连仪表的 TCP 8200，推 JPEG，仪表逐张确认**。和亿连 / PXC、ThinkerRide 都没有关系。
CarWithin 的这部分移植自 MOTO-HUB，MotoDeck 再从 CarWithin 的 Android 版移植：协议代码里没有车型名，两款车只差分辨率。

来源：
- CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` 的 `YunmoConnection.java`、`MirrorSession.runYunmo()`、`StreamProfile.java`（`kove625x()`、`moriniXCape1200()`、`yunmo()`）、`InstrumentOutput.kt`（`KOVE_625X`、`MORINI_XCAPE_1200`、`apGateway`、`matches()`）。#271~#280 没有改动这些部分。CarWithin Android 版没有 Yunmo 的测试；字节夹具取自 iOS 版的 `Tools/MotorcycleProtocolSmoke.swift`（Yunmo 用例）。
- CarWithin 注明 `YunmoConnection.java` 是其 iOS 1.0.8 `YunmoConnection.swift` / `YunmoProtocol.swift` 的 Android 移植，iOS 版又改写自 MOTO-HUB（<https://github.com/vincenzobpt/MOTO-HUB>，`16b14b8`）的 `YunmoProtocol.kt`、`YunmoTransport.kt`：Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors，AGPL-3.0-only。

## 代码在哪

| 内容 | 位置 | 说明 |
|---|---|---|
| 车型配置 | `cluster/vehicle/Vehicles.kt`（`yunmo()`） | 两款车只差宽高；JPEG 质量 80、10fps（码率字段 1500000 只是沿用 CarWithin 的值，JPEG 用不到） |
| 参数 | `cluster/protocol/yunmo/YunmoSession.kt`（`YunmoParams`） | 端口、各种等待时长、最多几张未确认；默认值即 CarWithin 的值 |
| 帧格式 | `cluster/protocol/yunmo/YunmoFrames.kt` | 短帧外壳与校验、JPEG 外壳、读帧与重新同步、尺寸与确认 |
| 会话 | `cluster/protocol/yunmo/YunmoSession.kt` | 连接 → 查询 → 等确认 → 等尺寸 → 推 JPEG |
| 连接方式 | `LinkSpec.ClusterWifi`（无名称规则 + 热点网关 `192.168.4.1`） | 见下 |

## 连接方式

照 CarWithin Android 版：
- **仪表热点**：手机在系统 Wi‑Fi 里连上仪表热点，网关必须是 `192.168.4.1`（`InstrumentOutput.apGateway`），仪表地址就是网关。CarWithin README 写的就是这种（「默认连接 `192.168.4.1:8200`，无需扫码」）。
- **Wi‑Fi 直连**：CarWithin 的 `matches()` 对这两款只要求设备名非空，即附近任何直连设备都算候选。MotoDeck 不按名字认（`namePattern = null`）：扫描时列出附近全部设备、由用户选，不自动连。直连这条路在 CarWithin 的说明里没有提到，实车多半是热点。

准备提示：「在仪表上打开互联页面」（CarWithin README：「打开仪表互联页面，让 iPhone 加入仪表 Wi‑Fi」）。

## 握手与推送

字节都来自 `YunmoConnection.java`；帧外壳里的长度和仪表报的尺寸是大端；JPEG 扩展头的各字段和确认帧里的帧序号是小端。

| 步骤 | 内容 |
|---|---|
| 帧外壳 | `FE FE FE FE`、命令、长度（16 位）、长度两字节之和、载荷、尾校验（命令起到载荷末的字节和）。载荷最多 10240 字节；前面有杂字节时逐字节重新同步，4096 字节内找不到帧头判失败。命令 `0x41`、长度 513、尾字节 0 的帧不校验（625X 实车会发；iOS 版只对 625X 放过，Android 版不分车型） |
| 连接 | `route.local` 上随机端口连仪表 8200，连接超时 4 秒；读超时 15 秒（仪表 15 秒不发任何东西判掉线）；`TCP_NODELAY` |
| 查询 | `FE FE FE FE B0 00 03 03 01 00 01 B8` |
| 确认 | 发 `A0 06`，等仪表回 `A0 06`，最多 3 次、每次 2 秒。**等不到也继续**（上游如此） |
| 尺寸 | 等仪表的 `0x32` / `0x33` 帧，载荷第 4~7 字节是宽、高（去掉最低位，限 16~1920 × 16~1080），最多 3 秒。尺寸必须和车辆配置相同，否则失败；之后尺寸再变也失败 |
| 推 JPEG | 40 字节头：8 字节外壳（命令 `0x1D`，长度按 32 字节计 = 补齐后长度 / 32 + 1），之后小端的 JPEG 长度（4 字节）、JPEG 字节和低 16 位（2 字节）、帧序号（4 字节，从 0 递增），其余为 0；接 JPEG，再补 0 到 32 字节整数倍。没有尾校验 |
| 确认帧 | 仪表回 `A0 00` + 帧序号（小端 32 位）。未确认的达到 2 张时，下一张最多等 6 秒，等不到判失败 |
| 结束 | 仪表发 `0x34`（拒绝显示）或 `A0 02` / `A0 05`（退出互联）时会话失败。手机结束时直接关 TCP，不发报文 |

`start()` 在仪表报出尺寸、且和配置相同之后才返回。`cancel()` 只叫醒握手和等确认，不发报文、不关连接；`close()` 关连接。

## 和 CarWithin 的差异

| 项 | CarWithin | MotoDeck | 原因 |
|---|---|---|---|
| 两款车 | `StreamProfile.yunmo(w, h)`，`MirrorSession.runYunmo()` 按 `Transport.YUNMO_TCP` 分支 | 车辆配置 + `ProtocolSpec.Yunmo` | 车辆是配置 |
| 等待时长、端口 | 写死 | `YunmoParams`，默认值相同 | 回环测试要改短 |
| 取消 | `close()` 关 socket 叫醒一切 | `cancel()` 只叫醒等待，`close()` 关连接 | MotoDeck 的停止流程约定（`cancel()` 可能在主线程） |
| 发 JPEG | 头、JPEG、补齐分三次写 | 拼好一次写 | 线上字节相同 |
| 帧率 | 10fps，画面没变也按节拍重新压缩发送 | 10fps，画面没变时重发上一张 JPEG（`JpegEncoder` 复用，不重新压缩） | MotoDeck 编码循环是通用的 |
| 尺寸不符的提示 | 「与此实验档不符」 | 「与车辆配置 w×h 不符」 | 协议代码里不提车型 |
| 结束报文 | Android 版不发；iOS 版关闭时发 `A0 02`、`A0 05` | 不发 | 以 Android 版为准；实车出画后再看要不要加 |

## 验证

- `YunmoFramesTest`（8 项）：CarWithin iOS `MotorcycleProtocolSmoke.swift` 的 Yunmo 用例逐项移植（查询帧字节、解码、杂字节重新同步、坏校验、`0x41` 例外与其余组合、JPEG 外壳各字段、尺寸与越界、确认序号），另加长度上限。
- `YunmoLoopbackTest`（10 项）：回环假仪表跑完握手（查询字节与夹具相同）+ 推 JPEG + 两张未确认时等确认 + 关连接；不确认时发满 3 次继续；尺寸不符、等不到尺寸；仪表拒绝 / 退出；等确认超时；取消叫醒握手和等确认；缺仪表地址；连不上；仪表不说话读超时。
- `VehiclesTest.yunmoFamilyMatchesCarWithin`：分辨率、帧率、画面格式、端口、热点网关、名称规则、标「实验」、和凯越其他车型不混。
- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器，每项 4 秒，整轮开始前结束一次高德）：编码器自测通过。
  - JPEG 640×480 质量 80：输出 40 帧，全部完整。
  - JPEG 1024×464 质量 80：输出 40 帧，全部完整。
- 画面方向（每次先结束高德再冷启动）：两款都是高德横屏铺满。
- **没有实车测试**。CarWithin README 说一台 625X 实车已确认出画（iOS），Android 版和摩托莫里尼没有实车记录。
