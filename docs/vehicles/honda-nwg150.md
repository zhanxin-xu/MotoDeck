# 本田 NWG150

- 车辆配置：`Vehicles.HONDA_NWG150`（id `honda-nwg150`）
- 协议族：PXC（亿连 RV 投屏，TCP），方言 `EasyConnDialects.SUNDIRO_HONDA_LA`（CarWithin `NS150LA_TCP` / `hondaWake()`）；连接方式：仪表自己开 Wi‑Fi，手机加入（Wi‑Fi 直连 / 热点）
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `InstrumentModel.HONDA_NWG150`（标题「本田 NWG150 7 寸（实验）」）、`StreamProfile.easyConn(1024,608,30,4000000…)`、`TailingConnection.java` 的亿连路径
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）。CarWithin 里同样标「实验」；CarWithin 的致谢名单（`SupporterStore.kt`）里没有这款车的单独记录
- 共用部分：连接方式、方言逐项取值与来源、身份字段规则见 [亿连 Wi‑Fi 族](easyconn-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 1024×608，30fps，4000000 bps，H.264 Baseline | CarWithin 的画布；以仪表在媒体协商里报的尺寸为准 |
| 虚拟屏 | 1024×608 / 135dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 720dp，高德配合兼容开关为横屏布局 |
| 直连设备名 | `(DIRECT-go-)NWG150-` 加 6 位字母数字 | CarWithin `InstrumentModel.matches()` |
| 仪表热点 | 支持：先在系统 Wi‑Fi 里连上仪表热点（名称类似 `DIRECT-go-NWG150-xxxxxx`），再点「用热点连接」。MotoDeck 不读热点名，只要求当前只连着一个 Wi‑Fi（见族说明） | |
| 界面字段 | 仪表尺寸：7 寸；`clusterInput = false`；重连退避用默认 1/2/4/8 秒、最多 5 次 | 连接方式显示为「Wi‑Fi 直连 / 热点」，准备提示「在仪表上打开手机投屏（亿连）页面」（由连接方式给出） |

## PXC 参数

用方言 `SUNDIRO_HONDA_LA`，逐项取值与 CarWithin 来源见 [族说明的方言表](easyconn-family.md#协议方言easyconndialects)。
本车没有改方言里的任何字段。

## 本车要注意的

- CarWithin 的实车观察（`HondaNwg150Test` 注释）：Wi‑Fi 直连设备名是 `NWG150-C885B9`，`DIRECT-go-` 前缀只出现在热点名 `DIRECT-go-NWG150-C885B9` 上，所以两种写法都认。
- 与 NS150LA 共用方言（CarWithin 里它复用 `NS150LA_TCP`），只是画布不同。

## 尚未处理

- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`PxcDialectLoopbackTest` 的对应方言）。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
