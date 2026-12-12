# 凯越 800X（思骑仪表）

> **历史配置，已从列表撤下。** 请改选[思骑出行通用（实验）](thinkerride.md)。以下保留旧版参数与测试来源，现行流程见[协议说明](thinkerride-family.md)。

- 车辆配置：`Vehicles.KOVE_800X`（id `kove-800x-thinkerride`）
- 协议族：ThinkerRide（TCP 推送 + 蓝牙配对）；连接方式：手机先连上仪表热点，连接页扫描并记住仪表蓝牙
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `InstrumentOutput.kt` 中 `KOVE_800X`（标题「凯越 800X（实验）」）、`StreamProfile.thinkerRide(600, 1024)`；CarWithin 的 ThinkerRide 实现移植自 MOTO-HUB（`16b14b8`，Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors，AGPL-3.0）
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）。CarWithin 里同样标「实验」
- 共用部分：连接方式、握手流程、与 CarWithin 的差异见 [ThinkerRide 族](thinkerride-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 600×1024，30fps，1843200 bps（宽×高×3），H.264 Baseline | 推送尺寸就是这个，仪表不协商；视频头里报同样的宽高 |
| 虚拟屏 | 600×1024 / 266dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 360dp，竖屏布局 |
| 仪表蓝牙 | 广播 ThinkerRide 服务 UUID 的设备，名字不限 | 连接页按 UUID 过滤 |
| 网络 | 手机当前连着的 Wi‑Fi（优先活动网络），不要求默认路由 | 仪表地址由仪表回连得到 |
| 界面字段 | 仪表尺寸：未填（CarWithin 没有记录）；`clusterInput = false`；不自动重新握手（每次都要骑手在仪表上操作，见族说明） | 连接方式显示为「蓝牙 + 仪表热点」 |

## 本车要注意的

- **竖屏**仪表：600×1024，虚拟屏按竖屏规则算 dpi，高德等应用是手机竖屏布局。
- CarWithin 另有一款「凯越 800X 硬汉」走凯越 TCP 协议（592×800），是不同的仪表，不在这一族。

## 尚未处理

- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器，每项 4 秒，整轮开始前结束一次高德）：编码器自测通过。H.264 Baseline 600×1024 30fps：输出 119 帧，关键帧 8 个，首帧带 SPS / PPS / IDR。
- 画面方向（每次先结束高德再冷启动）：竖屏尺寸（与 CarWithin 一致），高德用手机竖屏布局。
- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`ThinkerRideProtocolTest`）。蓝牙配对没连过真仪表。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
