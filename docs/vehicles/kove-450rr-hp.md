# 凯越 450RR 高性能版

> **2026-12-30 起并入[亿连骑行通用](easyride.md)**：车型列表不再单列，选车页「凯越」下的「亿连骑行通用」写着参考车型；已保存的车自动迁移，原来绑定的 Wi‑Fi 直连设备照旧按名称连接。原因：车友反馈本车型配置（仪表自己开 Wi‑Fi）搜不到仪表，官方软件是亿连骑行；按亿连蓝牙能搜到（蓝牙名 KY 开头），仪表对握手回了 118 字节的 `0x30`，旧版不认识这种回应而超时。0.1.0-preview.16 已处理，2026-12-30 车友反馈已连上（没有拿到日志，所用版本、连接方式、画面和投屏时长待确认）。`Vehicles.KOVE_450RR_HP` 已删除，下文保留作历史记录。

- 车辆配置：`Vehicles.KOVE_450RR_HP`（id `kove-450rr-hp`）
- 协议族：PXC（亿连 RV 投屏，TCP），方言 `EasyConnDialects.GENERIC`（CarWithin `EASYCONN_TCP`，通用亿连）；连接方式：仪表自己开 Wi‑Fi，手机加入（Wi‑Fi 直连）
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `InstrumentModel.KOVE_450RR_HP`（标题「凯越 450RR 高性能版（实验）」）、`StreamProfile.easyConn(800,480,30,3500000…)`、`TailingConnection.java` 的亿连路径
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）。CarWithin 里同样标「实验」；CarWithin 的致谢名单（`SupporterStore.kt`）里没有这款车的单独记录
- 共用部分：连接方式、方言逐项取值与来源、身份字段规则见 [亿连 Wi‑Fi 族](easyconn-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 800×480，30fps，3500000 bps，H.264 Baseline | CarWithin 的画布；以仪表在媒体协商里报的尺寸为准 |
| 虚拟屏 | 800×480 / 106dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 724dp，高德配合兼容开关为横屏布局 |
| 直连设备名 | 没有规则（CarWithin `matches()` 返回 false），连接页列出附近全部设备，由用户选，不自动连 | CarWithin `InstrumentModel.matches()` |
| 仪表热点 | 不支持（CarWithin `supportsAp` 为假） | |
| 界面字段 | 仪表尺寸：未填（不确定，列表里不显示寸数）；`clusterInput = false`；重连退避用默认 1/2/4/8 秒、最多 5 次 | 连接方式显示为「Wi‑Fi 直连」，准备提示「在仪表上打开手机投屏（亿连）页面」（由连接方式给出） |

## PXC 参数

用方言 `GENERIC`，逐项取值与 CarWithin 来源见 [族说明的方言表](easyconn-family.md#协议方言easyconndialects)。
本车没有改方言里的任何字段。

## 本车要注意的

- 和 [450RR 曼岛一代](kove-450rr-man-island-1.md) 不是一个方案：曼岛一代走亿连蓝牙配网，高性能版走通用亿连 Wi‑Fi。

## 尚未处理

- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`PxcDialectLoopbackTest` 的对应方言）。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
