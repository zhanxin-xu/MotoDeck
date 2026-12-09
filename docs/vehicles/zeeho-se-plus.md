# 极核 SE+

- 车辆配置：`Vehicles.ZEEHO_SE_PLUS`（id `zeeho-se-plus`）
- 协议族：PXC 厂商自家 App 分支（TCP），方言 `PxcVendorDialects.ZEEHO_SE_PLUS`；连接方式：手机加入仪表的 Wi‑Fi 直连组
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `InstrumentModel.ZEEHO_SEPLUS`（标题「极核 SE+ 5/5.5 寸（实验）」）、`StreamProfile.zeehoSePlus()`、`TailingConnection.java` 的非 EasyConn 路径
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）。CarWithin 里同样标「实验」；致谢名单记有「极核 SE+ 5/5.5 寸适配」（`SupporterStore.kt`）
- 共用部分：握手流程、方言逐项取值与来源见 [PXC 厂商自家 App 族](pxc-vendor-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 800×480，25fps，2500000 bps，H.264 Baseline | 预期值；实际按仪表在媒体协商里报的尺寸编码 |
| 虚拟屏 | 800×480 / 106dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 724dp，高德为横屏布局 |
| 直连设备名 | `ZEEHO-` + 6 位十六进制（整体匹配，区分大小写） | CarWithin `DeviceCatalog` |
| 仪表热点 | 不支持 | CarWithin 这款车没有热点方式 |
| 界面字段 | 仪表尺寸：未填（不确定，列表里不显示寸数）；`clusterInput = false`；重连退避用默认 1/2/4/8 秒、最多 5 次 | 连接方式显示为「Wi‑Fi 直连」，准备提示「让仪表进入投屏模式」 |

## PXC 参数

用方言 `ZEEHO_SE_PLUS`，逐项取值与 CarWithin 来源见 [族说明的方言表](pxc-vendor-family.md#协议方言pxcvendordialects)。
本车没有改方言里的任何字段。

## 本车要注意的

- 照仪表报的尺寸编码（64~1920 × 64~1080，横屏，宽高都是偶数）；800×480 只是预期值，握手后虚拟屏按实际尺寸就地调整。
- 扩展通知 `0x103b0/0x103a0/0x10470/0x104a0/0x10020` 一律回 `cmd+1`（只有这个方言这样）。
- 仪表有 5 寸和 5.5 寸两种，`screenInch` 不填。

## 尚未处理

- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`PxcVendorLoopbackTest` 的对应方言）。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
