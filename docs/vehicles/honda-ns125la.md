# 本田 NS125LA（TFT 仪表）

- 车辆配置：`Vehicles.HONDA_NS125LA`（id `honda-ns125la`）
- 协议族：PXC（亿连 RV 投屏，TCP），方言 `EasyConnDialects.EASYRIDE_TFT`（CarWithin `hondaTft()`）；连接方式：仪表自己开 Wi‑Fi，手机加入（Wi‑Fi 直连 / 热点）
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `InstrumentModel.HONDA_NS125LA`（标题「本田 NS125LA 5 寸 TFT（实验）」）、`StreamProfile.easyConn(800,480,24,4194304…)`、`TailingConnection.java` 的亿连路径
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）。CarWithin 里同样标「实验」；CarWithin 的致谢名单记有「本田 NS125LA iOS 适配与实车测试」和「NS125LA 协议资料」（实车测试注明的是 iOS 版，Android 这条路径未注明）（`SupporterStore.kt`）
- 共用部分：连接方式、方言逐项取值与来源、身份字段规则见 [亿连 Wi‑Fi 族](easyconn-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 800×480，24fps，4194304 bps，H.264 Baseline | CarWithin 的画布；以仪表在媒体协商里报的尺寸为准 |
| 虚拟屏 | 800×480 / 106dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 724dp，高德配合兼容开关为横屏布局 |
| 直连设备名 | `DIRECT-LA-` 开头 | CarWithin `InstrumentModel.matches()` |
| 仪表热点 | 支持：先在系统 Wi‑Fi 里连上仪表热点（名称类似 `DIRECT-LA-xxxxxx`），再点「用热点连接」。MotoDeck 不读热点名，只要求当前只连着一个 Wi‑Fi（见族说明） | |
| 界面字段 | 仪表尺寸：5 寸；`clusterInput = false`；重连退避用默认 1/2/4/8 秒、最多 5 次 | 连接方式显示为「Wi‑Fi 直连 / 热点」，准备提示「在仪表上打开手机投屏（亿连）页面」（由连接方式给出） |

## PXC 参数

用方言 `EASYRIDE_TFT`，逐项取值与 CarWithin 来源见 [族说明的方言表](easyconn-family.md#协议方言easyconndialects)。
本车在方言之外改的字段：

- `hostPackage` = `com.sundirohonda.app`（`pxcPackage()` 的 `hondaTft()` 分支）

## 尚未处理

- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`PxcDialectLoopbackTest` 的对应方言）。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
