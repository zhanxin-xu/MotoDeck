# 春风 800MT-X

- 车辆配置：`Vehicles.CFMOTO_800MTX`（id `cfmoto-800mt-x`）
- 协议族：PXC（亿连 RV 投屏，TCP），方言 `EasyConnDialects.CFMOTO_MTX`（CarWithin `CFMOTO_800MTX_TCP` / `cfmoto800Mtx()`）；连接方式：仪表自己开 Wi‑Fi，手机加入（Wi‑Fi 直连 / 热点）
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `InstrumentModel.CFMOTO_800MTX`（标题「春风 800MT-X（实验）」）、`StreamProfile.easyConn(448,736,30,3500000…)`、`TailingConnection.java` 的亿连路径
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）。CarWithin 里同样标「实验」；CarWithin 的致谢名单记有「春风 800MT-X 仪表适配、双通道保活与竖屏画幅」，未注明实车测试（`SupporterStore.kt`）
- 共用部分：连接方式、方言逐项取值与来源、身份字段规则见 [亿连 Wi‑Fi 族](easyconn-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 448×736，30fps，3500000 bps，H.264 Baseline | CarWithin 的画布；以仪表在媒体协商里报的尺寸为准 |
| 虚拟屏 | 448×736 / 199dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 360dp，竖屏仪表按手机布局 |
| 直连设备名 | `(DIRECT-)CFMOTO-` 或 `CFMOTO_` 加字母数字 | CarWithin `InstrumentModel.matches()` |
| 仪表热点 | 支持：先在系统 Wi‑Fi 里连上仪表热点（名称类似 `CFMOTO-xxxx`），再点「用热点连接」。MotoDeck 不读热点名，只要求当前只连着一个 Wi‑Fi（见族说明） | |
| 界面字段 | 仪表尺寸：未填（不确定，列表里不显示寸数）；`clusterInput = false`；重连退避用默认 1/2/4/8 秒、最多 5 次 | 连接方式显示为「Wi‑Fi 直连 / 热点」，准备提示「在仪表上打开手机投屏（亿连）页面」（由连接方式给出） |

## PXC 参数

用方言 `CFMOTO_MTX`，逐项取值与 CarWithin 来源见 [族说明的方言表](easyconn-family.md#协议方言easyconndialects)。
本车没有改方言里的任何字段。

## 本车要注意的

- 竖屏仪表：虚拟屏按手机布局，高德为竖屏布局。
- 媒体协商按 16 对齐，并允许竖屏高清（宽高各到 1920、总像素不超过 1920×1080）；448×736 本身就是 16 的倍数。

## 尚未处理

- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`PxcDialectLoopbackTest` 的对应方言）。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
