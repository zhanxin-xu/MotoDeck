# 摩托莫里尼 X-Cape 1200

- 车辆配置：`Vehicles.MORINI_X_CAPE_1200`（id `morini-x-cape-1200`）
- 协议族：Yunmo（TCP 8200 推 JPEG）；连接方式：仪表自己开 Wi‑Fi，手机加入（Wi‑Fi 直连 / 热点）
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` 的 `InstrumentOutput.kt` 中 `MORINI_XCAPE_1200`（标题「摩托莫里尼 X-Cape 1200（实验）」）、`StreamProfile.moriniXCape1200()` = `yunmo(1024, 464)`、`YunmoConnection.java`；CarWithin 的 Yunmo 实现移植自 MOTO-HUB（`16b14b8`，Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors，AGPL-3.0）
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）。CarWithin 里同样标「实验」，没有实车记录
- 共用部分：连接方式、握手与推送、与 CarWithin 的差异见 [Yunmo 族](yunmo-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 1024×464，10fps，JPEG 质量 80 | 仪表要报出同样的尺寸，否则握手失败 |
| 虚拟屏 | 1024×464 / 103dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 720dp，横屏布局 |
| 直连设备名 | 没有规则（CarWithin 只要求名字非空），连接页列出附近全部设备，由用户选，不自动连 | `InstrumentOutput.matches()` |
| 仪表热点 | 支持：网关必须是 `192.168.4.1`，连仪表 TCP 8200 | `InstrumentOutput.apGateway` |
| 准备 | 在仪表上打开互联页面 | |
| 界面字段 | 仪表尺寸：未填（CarWithin 没有记录）；`clusterInput = false`；重连退避用默认 1/2/4/8 秒、最多 5 次 | 连接方式显示为「Wi‑Fi 直连 / 热点」；品牌按 CarWithin 菜单分组写「摩托莫里尼」 |

## 本车要注意的

- 与 625X 只差分辨率。CarWithin 的分辨率来源没有单独说明（MOTO-HUB 的车型资料 `TBoxModelProfile.kt` 没读过）；仪表报的尺寸不是 1024×464 时握手会失败并在提示里写出仪表实际尺寸，届时改车辆配置即可。

## 尚未处理

- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器，每项 4 秒，整轮开始前结束一次高德）：编码器自测通过。JPEG 1024×464 质量 80：输出 40 帧，全部完整。
- 画面方向（每次先结束高德再冷启动）：高德横屏铺满。
- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`YunmoLoopbackTest`）和字节夹具测试（`YunmoFramesTest`）。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
