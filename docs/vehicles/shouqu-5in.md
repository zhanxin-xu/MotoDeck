# 首驱 5 寸仪表车型（H.264）

- 车辆配置：`Vehicles.SHOUQU_5`（id `shouqu-5in`）
- 协议族：首驱，画面方式 `ShouquParams.Mode.H264_PULL`；连接方式：仪表 Wi‑Fi（直连或热点）
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` 的 `InstrumentOutput.kt` 中 `SHOUQU_FIVE`（标题「首驱 5 寸 H.264（实验）」）、`StreamProfile.shouquSq(800,432)`、`ShouquConnection.java`
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）
- 共用部分：时序、三种画面方式、与 CarWithin 的差异见 [首驱族](shouqu-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 800×432，20fps，320000 bps，H.264 Baseline | 握手后以仪表上报的尺寸为准 |
| 虚拟屏 | 800×432 / 96dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 720dp，横屏布局 |
| 设备名 / 热点名 | `WJMT_…`，或 `SQ_` / `DIRECT-SQ_` 加 4~16 位十六进制（整体匹配，不区分大小写） | 附近只有一块时自动连 |
| 仪表热点 | 支持，网关不固定 | 只要求手机当前连着一个 Wi‑Fi |
| 准备 | 在仪表上打开手机投屏页面 | |
| 界面字段 | 仪表尺寸 5 寸；`clusterInput = false`；断线后自动重试 1 次 | 一次握手最长约 40 秒 |

## 本车要注意的

- 控制帧用 SQ 格式：手机回的几种报文用抓包里的固定 tag。
- 码率只有 320kbps（CarWithin 预设：宽 800 时用这个值）。
- 和「5 寸 JPEG」是同一块仪表的两个实验档；哪个能出画要实车试。

## 尚未处理

- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器，每项 4 秒，整轮开始前结束一次高德）：编码器自测通过。H.264 Baseline 800×432 20fps 320kbps：输出 79 帧，关键帧 8 个，首帧带 SPS / PPS / IDR。
- 画面方向（每次先结束高德再冷启动）：高德横屏铺满。
- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`ShouquLoopbackTest`）和字节测试（`ShouquFramesTest`）。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
