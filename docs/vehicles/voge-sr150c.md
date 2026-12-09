# 无极 SR150C

- 车辆配置：`Vehicles.VOGE_SR150C`（id `voge-sr150c`）
- 协议族：PXC（亿连 RV 投屏，TCP），方言 `EasyConnDialects.GENERIC`（CarWithin `EASYCONN_TCP`，通用亿连）；连接方式：仪表自己开 Wi‑Fi，手机加入（Wi‑Fi 直连）
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `InstrumentModel.VOGE_SR150C`（标题「无极 SR150C（实验）」）、`StreamProfile.easyConn(480,800,30,3500000…)`、`TailingConnection.java` 的亿连路径
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）。CarWithin 里同样标「实验」；CarWithin 的致谢名单（`SupporterStore.kt`）里没有这款车的单独记录
- 共用部分：连接方式、方言逐项取值与来源、身份字段规则见 [亿连 Wi‑Fi 族](easyconn-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 480×800，30fps，3500000 bps，H.264 Baseline | CarWithin 的画布；以仪表在媒体协商里报的尺寸为准 |
| 虚拟屏 | 480×800 / 213dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 360dp，竖屏仪表按手机布局 |
| 直连设备名 | 没有规则（CarWithin `matches()` 返回 false），连接页列出附近全部设备，由用户选，不自动连 | CarWithin `InstrumentModel.matches()` |
| 仪表热点 | 不支持（CarWithin `supportsAp` 为假） | |
| 界面字段 | 仪表尺寸：未填（不确定，列表里不显示寸数）；`clusterInput = false`；重连退避用默认 1/2/4/8 秒、最多 5 次 | 连接方式显示为「Wi‑Fi 直连」，准备提示「在仪表上打开手机投屏（亿连）页面」（由连接方式给出） |

## PXC 参数

用方言 `GENERIC`，逐项取值与 CarWithin 来源见 [族说明的方言表](easyconn-family.md#协议方言easyconndialects)。
本车没有改方言里的任何字段。

## 本车要注意的

- 竖屏仪表：虚拟屏按手机布局，高德为竖屏布局。

## 尚未处理

- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`PxcDialectLoopbackTest` 的对应方言）。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
