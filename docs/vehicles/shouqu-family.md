# 首驱族（4.3 / 5 / 6.2 寸）

首驱仪表开着自己的 Wi‑Fi（热点或 Wi‑Fi 直连，名称 `WJMT_…`）。手机连上后，**先在手机上监听好几个端口，再连仪表 10930 发投屏请求**；仪表接受后回连手机，交换身份、报尺寸，然后从手机拉帧（或接收手机推的流）。
控制帧格式和 PXC 相同（`[command][size][tag][id][json]`，小端），配套帧直接用 PXC 的 `PxcFraming`。四款车只差画面方式和允许的尺寸，写成 `ShouquParams`，协议代码里没有车型名。

来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` 的 `ShouquConnection.java`（注明基于 CarWithin iOS v1.0.8 的 `ShouquConnection` / `ShouquProtocol`）、`MirrorSession.java`（`runShouqu()` 与 SQ 分支）、`StreamProfile.java`（`shouqu43()`、`shouqu5Jpeg()`、`shouquSq()`）、`InstrumentOutput.kt`（`SHOUQU_43`、`SHOUQU_FIVE`、`SHOUQU_FIVE_JPEG`、`SHOUQU_62`、`usesNamedAp`、`matches()`）、`DeviceCatalog.shouquCandidate`，测试夹具来自 iOS 冒烟测试 `Tools/ShouquProtocolSmoke.swift`。CarWithin 的协议依据是一份用户提供的「首驱投屏-源码与协议包」（协议规范、PC 参考实现、iOS 移植，CarWithin `docs/shouqu-source-evidence.json` 只记录了文件哈希，注明没有拷入原 App 素材）；MotoDeck 没有拿到、也没有引入这份资料。#271~#280 没有改动这些文件。

## 代码在哪

| 内容 | 位置 | 说明 |
|---|---|---|
| 车型配置 | `cluster/vehicle/Vehicles.kt`（`shouqu()`、`shouquJpeg()`） | 分辨率、帧率、码率、JPEG 质量与上限、名称规则、画面方式、允许的高 |
| 参数 | `cluster/protocol/shouqu/ShouquSession.kt`（`ShouquParams`） | 画面方式、端口、各种等待；默认值即 CarWithin 的值 |
| 报文 | `cluster/protocol/shouqu/ShouquFrames.kt` | 控制帧（含 SQ 固定 tag）、投屏请求、视区回包、6.2 寸媒体配置回包、本机信息、身份回显 |
| 会话 | `cluster/protocol/shouqu/ShouquSession.kt` | 监听、投屏请求、各端口处理、拉帧 / 推流 |
| 本机身份 | `PrefsPxcIdentityStore(app, "shouqu_identity")` | RSA 2048 + phoneUUID，和 CarWithin 一样与 PXC 分开存 |
| JPEG 上限 | `VideoSpec.jpegMaxBytes` + `JpegEncoder` | 超过 40KB 依次降到质量 50 / 35 / 20，还超过就丢帧（CarWithin `runShouqu()`） |
| 连接方式 | `LinkSpec.ClusterWifi`（带 `Hotspot`，网关不固定） | 和本田、春风一样：Wi‑Fi 直连或仪表热点都行 |

## 连接方式

| 车型 | 设备名 / 热点名（整体匹配，不区分大小写） | 来源 |
|---|---|---|
| 4.3 寸、5 寸 JPEG、6.2 寸 | `WJMT_…` 或 `DIRECT-WJMT_…` | `DeviceCatalog.shouquCandidate` |
| 5 寸 H.264 | 同上，或 `SQ_` / `DIRECT-SQ_` 加 4~16 位十六进制 | `InstrumentOutput.matches()` |

CarWithin 里首驱属于 `usesNamedAp`（按名称连仪表热点）。MotoDeck 不读热点名，热点方式下只要求手机当前连着一个 Wi‑Fi、默认网关就是仪表；连接页按 `ssidHint` 提示热点长什么样。

## 时序

1. 手机监听 10922（控制）、10711（视区）；拉帧方式再监听 10710，推流方式再监听 10921（媒体配置）和 10920（视频）。只接受仪表地址的回连。
2. 手机连仪表 10930 发投屏请求（`{"packageName":"com.skymotor.wujie","phoneType":"iOS"}`），仪表回 `0x70000011` 且 `status` 为真。连不上或超时每 1.2 秒重试，最多 4 次。
3. 控制通道（10922）：仪表发 `0x10010` 带 HUID，手机回 `0x70000020`（第一次）和 `0x10011` 本机信息（带用本机私钥加密的 HUID 和本机公钥）。仪表通常先连一次、断开、再连一次。`0x20000` 之后手机按时间表发 6 条初始化消息，之后每秒一个心跳 `0x70000000`。
4. 视区通道（10711）：仪表报尺寸（`0x10`），手机回显；再报视区（`0x60`），手机回 `{"viewAreaConfig":{"state":0}}`。4.3 寸在这里核对仪表回显的加密 HUID。
5. 图像：拉帧方式仪表在 10710 连上后反复发 `0x72` 拉帧，手机回 `[长度][帧]` 或 4 个 0；推流方式仪表在 10921 报媒体配置、手机回尺寸，10920 连上后手机直接写 `[长度][H.264]`。

控制通道就绪、尺寸协商完、图像（或推流）通道接上，三件都齐了才算握手成功（20 秒内）；返回仪表上报的尺寸，虚拟屏和编码器按它来。

## 三种画面方式

| 方式 | 车型 | 控制帧 | 尺寸从哪来 | 送帧 |
|---|---|---|---|---|
| `JPEG_PULL` | 4.3 寸、5 寸 JPEG | 普通（tag = command ^ size） | 视区 `0x60` 里的 `viewAreas[0]` | 不阻塞：换成待拉的帧；和上一张相同不换；画面不变时至少隔 1 秒把上一张再给一次；仪表换拉帧连接时先给最近一张；拉帧连接断了 3 秒后重发投屏请求，12 秒内没回连判失败 |
| `H264_PULL` | 5 寸 H.264 | **SQ**：仪表发来的 tag 不校验，手机回的 9 种报文用抓包里的固定 tag，其中 6 种 id 固定 0 | 视区 `0x10` 的前 4 字节（宽、高） | 上一帧没被拉走时等，最多 5 秒；帧最大 200KB |
| `H264_PUSH` | 6.2 寸 | 普通 | 10921 媒体配置（宽取偶、高向上取偶） | 直接写 10920 |

停止时只关 socket、不发报文（CarWithin 也没有告别报文）。

## 和 CarWithin 的差异

| 项 | CarWithin | MotoDeck | 原因 |
|---|---|---|---|
| 四种仪表 | 按 `StreamProfile` 的宽和编码判断（`push = 宽 1024`、`jpeg5 = 宽 800 的 JPEG`） | `ShouquParams.mode`、`heights`、`verifyViewIdentity` | 车辆是配置 |
| 5 寸 SQ 允许的高 | 等于预设高，或「预设 512 时 544」（SQ 只有 5 寸用，这一条用不到） | `432..432` | 去掉用不到的分支 |
| 投屏请求 | Android 版紧凑 JSON（70 字节）；iOS 抓包带缩进（81 字节） | 跟 Android 版 | 和 CarWithin Android 字节一致 |
| JPEG 画面 | 按协商尺寸新建位图，`Scale.FIT` 画进去 | 虚拟屏直接调到协商尺寸 | MotoDeck 通用做法，不留黑边 |
| 身份回显用错密钥 | 抛底层的解密异常 | 报「首驱媒体通道身份校验失败」 | 报错可读 |
| 断线后 | 未核对（CarWithin 的重启逻辑不在协议代码里，README 写过改善了首驱断线处理） | 自动重试 1 次（`RetrySpec(maxAttempts = 1)`） | 一次握手最长约 40 秒，默认 5 次太久 |
| 仪表自动启动（4.3 寸） | 有（默认关） | **没有移植** | 不在协议主路径上，等实车再说 |
| 本机身份 | 首驱单独一份 | 首驱单独一份（`shouqu_identity_2048`） | 相同；但和手机上 CarWithin 的身份不同，仪表会认作另一台手机 |

## 验证

- `ShouquFramesTest`（8 项）：iOS 冒烟测试的字节夹具（投屏请求报头规则、视区回显、拉帧回包、SQ 固定 tag 的确认帧），以及 SQ / 普通控制帧的读写、6.2 寸媒体配置回包的取偶与范围、东八区对时、本机信息里的加密 HUID 与回显核对。
- `ShouquLoopbackTest`（12 项）：回环假仪表按冒烟测试的时序跑完 4.3 寸（身份核对、拉帧、去重、1 秒补帧、超限不发、换连接、初始化消息与心跳）、身份回显不对、5 寸 SQ（固定 tag、拉 H.264、3 字节起始码补齐）、5 寸 SQ 尺寸不符、5 寸 JPEG 按上报的高、6.2 寸报 512 和 544 两种高并推流；投屏请求被拒、仪表不在、仪表不回连超时、取消、缺仪表地址、默认值。
- `VehiclesTest.shouquFamilyMatchesCarWithin`：分辨率、帧率、码率、JPEG 质量与上限、画面方式、允许的高、名称规则。
- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器，每项 4 秒，整轮开始前结束一次高德）：编码器自测通过。
  - JPEG 480×208 质量 65：提交 20 次、输出 20 帧，全部完整，没有超过 40KB 被丢的帧。
  - H.264 Baseline 800×432 20fps 320kbps：输出 79 帧，关键帧 8 个，首帧带 SPS / PPS / IDR。
  - JPEG 800×480 质量 65：提交 20 次、输出 20 帧，全部完整，没有超过 40KB 被丢的帧（最后一帧 28.5KB）。
  - H.264 Baseline 1024×512 20fps：输出 79 帧，关键帧 8 个，首帧带 SPS / PPS / IDR。
- 画面方向（每次先结束高德再冷启动）：四款都是高德横屏铺满；4.3 寸原先因 dpi 下限 60 竖屏加白边，下限改为 40 后正常。
- **没有实车测试**。
