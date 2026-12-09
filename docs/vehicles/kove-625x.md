# 凯越 625X

- 车辆配置：`Vehicles.KOVE_625X`（id `kove-625x`）
- 协议族：Yunmo（TCP 8200 推 JPEG）；连接方式：仪表自己开 Wi‑Fi，手机加入（Wi‑Fi 直连 / 热点）
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` 的 `InstrumentOutput.kt` 中 `KOVE_625X`（标题「凯越 625X（实验）」）、`StreamProfile.kove625x()` = `yunmo(640, 480)`、`YunmoConnection.java`；CarWithin 的 Yunmo 实现移植自 MOTO-HUB（`16b14b8`，Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors，AGPL-3.0）
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）。CarWithin Android 版标「实验」；iOS 版已去掉「实验」（一台实车出画，见下）
- 共用部分：连接方式、握手与推送、与 CarWithin 的差异见 [Yunmo 族](yunmo-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 640×480，10fps，JPEG 质量 80 | 仪表要报出同样的尺寸，否则握手失败 |
| 虚拟屏 | 640×480 / 106dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 724dp，横屏布局 |
| 直连设备名 | 没有规则（CarWithin 只要求名字非空），连接页列出附近全部设备，由用户选，不自动连 | `InstrumentOutput.matches()` |
| 仪表热点 | 支持：网关必须是 `192.168.4.1`，连仪表 TCP 8200 | `InstrumentOutput.apGateway` |
| 准备 | 在仪表上打开互联页面 | |
| 界面字段 | 仪表尺寸：未填（CarWithin 没有记录）；`clusterInput = false`；重连退避用默认 1/2/4/8 秒、最多 5 次 | 连接方式显示为「Wi‑Fi 直连 / 热点」 |

## 本车要注意的

- CarWithin 实车记录（`docs/凯越仪表实验测试.md`，2026-12-01，iOS 定向测试包）：首次连 8200 失败、重试成功；仪表先发一帧校验不符的 513 字节 `0x41`（所以读帧时放过这一种），再报 `0x32` 尺寸 640×480 和一个空的 `0x33`；**显示模式（`A0 06`）一直没确认**，按上报尺寸发 JPEG，首帧 53474 字节，同秒收到帧号 0 的确认。MotoDeck 的握手同样不要求确认。
- 和凯越其他车型不是同一套协议：450RR 曼岛一代是亿连蓝牙，450R / 450 Rally / 800X 是 ThinkerRide，450RR 曼岛二代 / 800X 硬汉是凯越 TCP。

## 尚未处理

- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器，每项 4 秒，整轮开始前结束一次高德）：编码器自测通过。JPEG 640×480 质量 80：输出 40 帧，全部完整。
- 画面方向（每次先结束高德再冷启动）：高德横屏铺满。
- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`YunmoLoopbackTest`）和字节夹具测试（`YunmoFramesTest`）。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
