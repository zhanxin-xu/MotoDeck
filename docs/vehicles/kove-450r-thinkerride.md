# 凯越 450R（思骑仪表）

> **历史配置，已从列表撤下。** 请改选[思骑出行通用（实验）](thinkerride.md)。以下保留旧版参数与测试来源，现行流程见[协议说明](thinkerride-family.md)。

> **更正（2026-12-21）**：目前没有证据表明有用思骑仪表的凯越 450R。CarWithin 的 `KOVE_450R` 很可能指的是 450 Rally（450 Rally 用 1280×640 实车出画有开源项目佐证，见 [thinkerride.md「屏幕形状」](thinkerride.md#屏幕形状)）；国内 24 款 450R 用的是亿连仪表（[kove-450r-2024.md](kove-450r-2024.md)）。旧车型编号 `kove-450r-thinkerride` 只用来迁移旧车辆，形状选择的已知车型里不列 450R。下文保留原样。

- 车辆配置：`Vehicles.KOVE_450R`（id `kove-450r-thinkerride`）
- 协议族：ThinkerRide（TCP 推送 + 蓝牙配对）；连接方式：手机先连上仪表热点，连接页扫描并记住仪表蓝牙
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `InstrumentOutput.kt` 中 `KOVE_450R`（标题「凯越 450R（曼岛一代）（实验）」）、`StreamProfile.kove450R()`；CarWithin 的 ThinkerRide 实现移植自 MOTO-HUB（`16b14b8`，Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors，AGPL-3.0）
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）。CarWithin 里同样标「实验」
- 共用部分：连接方式、握手流程、与 CarWithin 的差异见 [ThinkerRide 族](thinkerride-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 1280×640，30fps，2457600 bps（宽×高×3），H.264 Baseline | 推送尺寸就是这个，仪表不协商；视频头里报同样的宽高 |
| 虚拟屏 | 1280×640 / 142dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 721dp，横屏布局 |
| 仪表蓝牙 | 广播 ThinkerRide 服务 UUID 的设备，名字不限 | 连接页按 UUID 过滤 |
| 网络 | 手机当前连着的 Wi‑Fi（优先活动网络），不要求默认路由 | 仪表地址由仪表回连得到 |
| 界面字段 | 仪表尺寸：未填（CarWithin 没有记录）；`clusterInput = false`；不自动重新握手（每次都要骑手在仪表上操作，见族说明） | 连接方式显示为「蓝牙 + 仪表热点」 |

## 本车要注意的

- **不要和 450R 24 款（亿连仪表）混淆**：同叫 450R，但那款是亿连仪表、走 PXC（[kove-450r-2024.md](kove-450r-2024.md)）；仪表蓝牙名 `KY` 开头的是亿连版。
- **不要和凯越 450RR 曼岛一代混淆**：那是亿连蓝牙配网 + PXC（[kove-450rr-man-island-1.md](kove-450rr-man-island-1.md)），本车是 ThinkerRide。**凯越没有「450R 曼岛一代」这款车**（用户指出；据用户提供的资料，450R 是街车，「曼岛」是 450RR 系列的名字，MotoDeck 没有另行查证）。CarWithin 的标题「凯越 450R（曼岛一代）」把两者混在了一起，MotoDeck 去掉了「曼岛一代」，在型号里加「思骑仪表」（思骑即 ThinkerRide），和 450RR 区分开。CarWithin 这一档是不是真给 450R 用的，没有实车无法确认。
- CarWithin 里这一款单独写了 `byteCatBLE = false`，另两款用默认值（也是 false），三款蓝牙行为相同。

## 尚未处理

- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器，每项 4 秒，整轮开始前结束一次高德）：编码器自测通过。H.264 Baseline 1280×640 30fps：输出 119 帧，关键帧 8 个，首帧带 SPS / PPS / IDR。
- 画面方向（每次先结束高德再冷启动）：高德横屏铺满。
- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`ThinkerRideProtocolTest`）。蓝牙配对没连过真仪表。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
