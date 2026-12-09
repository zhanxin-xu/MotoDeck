# 极核 AE3 / AE3i

- 车辆配置：`Vehicles.ZEEHO_AE3`（id `zeeho-ae3`）
- 协议族：PXC 厂商自家 App 分支（TCP），方言 `PxcVendorDialects.ZEEHO_FIXED`；连接方式：手机加入仪表的 Wi‑Fi 直连组
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `InstrumentModel.ZEEHO_AE3`（标题「极核 AE3 / AE3i 5 寸（实验）」）、`StreamProfile.zeehoAe3()`、`TailingConnection.java` 的非 EasyConn 路径
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）。CarWithin 里同样标「实验」；致谢名单记有「极核 AE3／AE3i 五寸档位与协议验证」（`SupporterStore.kt`）
- 共用部分：握手流程、方言逐项取值与来源见 [PXC 厂商自家 App 族](pxc-vendor-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 1600×770，25fps，6000000 bps，H.264 Baseline | 仪表在媒体协商里报的尺寸必须与此相符，编码用这个尺寸 |
| 虚拟屏 | 1600×770 / 171dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 720dp，高德为横屏布局 |
| 直连设备名 | `ZEEHO-` + 6 位十六进制（整体匹配，区分大小写） | CarWithin `DeviceCatalog` |
| 仪表热点 | 不支持 | CarWithin 这款车没有热点方式 |
| 界面字段 | 仪表尺寸：5 寸；`clusterInput = false`；重连退避用默认 1/2/4/8 秒、最多 5 次 | 连接方式显示为「Wi‑Fi 直连」，准备提示「让仪表进入投屏模式」 |

## PXC 参数

用方言 `ZEEHO_FIXED`，逐项取值与 CarWithin 来源见 [族说明的方言表](pxc-vendor-family.md#协议方言pxcvendordialects)。
本车没有改方言里的任何字段。

## 本车要注意的

- CarWithin 注释：媒体协商上报 1600×770，按上报尺寸原样编码。770 不是 16 的倍数，编码器会在内部补齐；这个尺寸的手机编码器自测已通过（高通硬件编码器，见 [PXC 厂商族](pxc-vendor-family.md)）。

## 尚未处理

- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`PxcVendorLoopbackTest` 的对应方言）。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
