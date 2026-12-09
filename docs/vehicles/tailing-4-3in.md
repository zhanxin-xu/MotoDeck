# 台铃 4.3 寸仪表车型

- 车辆配置：`Vehicles.TAILING_43`（id `tailing-4-3in`）
- 协议族：PXC 厂商自家 App 分支（TCP），方言 `PxcVendorDialects.TAILING_DASH`；连接方式：手机加入仪表的 Wi‑Fi 直连组
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `InstrumentModel.TAILING`（标题「台铃 4.3 寸」）、`StreamProfile.tailing43()`、`TailingConnection.java` 的非 EasyConn 路径
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）。CarWithin 里**没有**「实验」标记（CarWithin 里是正式支持的车型）；致谢名单里没有这款车的记录（`SupporterStore.kt`）
- 共用部分：握手流程、方言逐项取值与来源见 [PXC 厂商自家 App 族](pxc-vendor-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 480×272，20fps，1500000 bps，JPEG 质量 80 | 仪表在媒体协商里报的尺寸必须与此相符，编码用这个尺寸 |
| 虚拟屏 | 480×272 / 60dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 725dp，高德为横屏布局 |
| 直连设备名 | `TL-DASH-` + 6 位十六进制（整体匹配，区分大小写） | CarWithin `DeviceCatalog` |
| 仪表热点 | 不支持 | CarWithin 这款车没有热点方式 |
| 界面字段 | 仪表尺寸：4.3 寸；`clusterInput = false`；重连退避用默认 1/2/4/8 秒、最多 5 次 | 连接方式显示为「Wi‑Fi 直连」，准备提示「让仪表进入投屏模式」 |

## PXC 参数

用方言 `TAILING_DASH`，逐项取值与 CarWithin 来源见 [族说明的方言表](pxc-vendor-family.md#协议方言pxcvendordialects)。
本车没有改方言里的任何字段。

## 本车要注意的

- 画面是 JPEG：每帧一张完整 JPEG，没有关键帧，画面不变时复用上一张。
- 仪表报的尺寸必须正好是 480×272，否则判失败（CarWithin `acceptsMediaSize`）。
- 虚拟屏 480×272 自动算出 60dpi，恰好是允许的最低值；4.3 寸屏上字很小。没有实车前不手动改 `layoutDpi`，实车后再按观感调。
- 台铃仪表 `HUName` 必须是 `TL-DASH-V2`（CarWithin 只抓过这一种）；控制帧第 4 字段必须为 0。

## 尚未处理

- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`PxcVendorLoopbackTest` 的对应方言）。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
