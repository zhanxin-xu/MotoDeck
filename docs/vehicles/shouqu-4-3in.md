# 首驱 4.3 寸仪表车型

- 车辆配置：`Vehicles.SHOUQU_43`（id `shouqu-4-3in`）
- 协议族：首驱，画面方式 `ShouquParams.Mode.JPEG_PULL`；连接方式：仪表 Wi‑Fi（直连或热点）
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` 的 `InstrumentOutput.kt` 中 `SHOUQU_43`（标题「首驱 4.3 寸（实验）」）、`StreamProfile.shouqu43()`、`ShouquConnection.java`
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）
- 共用部分：时序、三种画面方式、与 CarWithin 的差异见 [首驱族](shouqu-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 480×208，5fps，1500000 bps，JPEG 质量 65，一帧 ≤40KB | 握手后以仪表上报的尺寸为准 |
| 虚拟屏 | 480×208 / 60dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 554dp，横屏布局 |
| 设备名 / 热点名 | `WJMT_…` / `DIRECT-WJMT_…`（整体匹配，不区分大小写） | 附近只有一块时自动连 |
| 仪表热点 | 支持，网关不固定 | 只要求手机当前连着一个 Wi‑Fi |
| 准备 | 在仪表上打开手机投屏页面 | |
| 界面字段 | 仪表尺寸 4.3 寸；`clusterInput = false`；断线后自动重试 1 次 | 一次握手最长约 40 秒 |

## 本车要注意的

- 10711 握手时核对仪表回显的加密 HUID，对不上就失败。
- 虚拟屏 480×208 按统一规则算出的 dpi 很低（最低 60），屏上字很小，实车后再按观感调 `layoutDpi`。
- CarWithin 说明：首驱成功反馈只覆盖一台测试仪表；4.3 寸静止画面会定时补帧（这里 1 秒一次）。

## 尚未处理

- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器，每项 4 秒，先结束高德再冷启动测）：编码器自测通过。JPEG 480×208 质量 65：提交 20 次、输出 20 帧，全部完整，没有超过 40KB 被丢的帧。
- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`ShouquLoopbackTest`）和字节测试（`ShouquFramesTest`）。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
