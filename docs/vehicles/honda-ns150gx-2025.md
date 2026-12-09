# 本田 NS150GX（25 款）

- 车辆配置：`Vehicles.HONDA_NS150GX`（id `honda-ns150gx-2025`）
- 协议族：PXC（亿连 RV 投屏，TCP），方言 `EasyConnDialects.SUNDIRO_HONDA_GX`（CarWithin `NS150GX_TCP` / `hondaWake()`）；连接方式：仪表自己开 Wi‑Fi，手机加入（Wi‑Fi 直连 / 热点）
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `InstrumentModel.HONDA_NS150GX`（标题「本田 NS150GX（25 款，实验）」）、`StreamProfile.easyConn(1600,700,30,4000000…)`、`TailingConnection.java` 的亿连路径
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）。CarWithin 里同样标「实验」；CarWithin 的致谢名单记有「本田 NS150GX（25 款）适配与实车测试」（`SupporterStore.kt`）
- 共用部分：连接方式、方言逐项取值与来源、身份字段规则见 [亿连 Wi‑Fi 族](easyconn-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 1600×700，30fps，4000000 bps，H.264 Baseline | CarWithin 的画布；以仪表在媒体协商里报的尺寸为准 |
| 虚拟屏 | 1600×700 / 155dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 722dp，高德配合兼容开关为横屏布局 |
| 直连设备名 | `DIRECT-go-SDH-` 开头 | CarWithin `InstrumentModel.matches()` |
| 仪表热点 | 支持：先在系统 Wi‑Fi 里连上仪表热点（名称类似 `DIRECT-go-SDH-xxxxxx`），再点「用热点连接」。MotoDeck 不读热点名，只要求当前只连着一个 Wi‑Fi（见族说明） | |
| 界面字段 | 仪表尺寸：未填（不确定，列表里不显示寸数）；`clusterInput = false`；重连退避用默认 1/2/4/8 秒、最多 5 次 | 连接方式显示为「Wi‑Fi 直连 / 热点」，准备提示「在仪表上打开手机投屏（亿连）页面」（由连接方式给出） |

## PXC 参数

用方言 `SUNDIRO_HONDA_GX`，逐项取值与 CarWithin 来源见 [族说明的方言表](easyconn-family.md#协议方言easyconndialects)。
本车没有改方言里的任何字段。

## 本车要注意的

- 与 NS150LA 的直连设备名规则相同（都是 `DIRECT-go-SDH-` 开头）：添加时如果附近同时有两款车，按名字分不出车型，要用户自己确认选的车型对。

## 尚未处理

- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`PxcDialectLoopbackTest` 的对应方言）。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
