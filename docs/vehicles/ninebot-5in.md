# 九号 5 寸仪表车型

- 车辆配置：`Vehicles.NINEBOT_5`（id `ninebot-5in`）
- 协议族：九号 UDP，画面方式 `NinebotParams.Mode.H264_RTP`；连接方式：手机加入仪表的 Wi‑Fi 直连组
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `InstrumentOutput.kt` 中 `NINEBOT_FIVE`（标题「九号 5 寸」）、`StreamProfile.defaults()`、`MirrorSession.java` 的九号分支
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）
- 共用部分：连接方式、三种画面方式、与 CarWithin 的差异见 [九号族](ninebot-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 848×480，30fps，2000000 bps，H.264 Baseline | 仪表不协商尺寸，推的就是这个 |
| 虚拟屏 | 848×480 / 106dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 724dp，横屏布局 |
| 直连设备名 | 4.3 寸的规则，或（不区分大小写）`c7…` / `DIRECT-c7…` / `DIRECT-082g` + 8 位（整体匹配） | 附近只有一块时自动连：是 |
| 仪表热点 | 不支持 | CarWithin Android 版只走直连 |
| 准备 | 让仪表进入投屏模式（可在九号出行 App 里开启投屏导航，之后把它留在后台） | MotoDeck 没有移植车辆蓝牙唤醒 |
| 界面字段 | 仪表尺寸 5 寸；`clusterInput = false`；重连退避用默认 1/2/4/8 秒、最多 5 次 | 连接方式显示为「Wi‑Fi 直连」 |

## 本车要注意的

- 没有握手：加入直连组就开始推，「已连接」只说明直连组通了，不代表仪表在收画面（和 CarWithin 相同）。
- 帧率 30：CarWithin 预设写 20fps，但实际用设置里的帧率（默认 60）压到 30 以内。
- CarWithin 说明：九号 KZ110 5 寸已验证 OPPO 同机 CarLife 到仪表出画；CarWithin 标题不带「实验」。

## 尚未处理

- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器，每项 4 秒，整轮开始前结束一次高德）：编码器自测通过。H.264 Baseline 848×480 30fps：输出 119 帧，关键帧 8 个，首帧带 SPS / PPS / IDR。
- 画面方向（每次先结束高德再冷启动）：高德横屏铺满。
- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`NinebotLoopbackTest`）和抓包字节测试（`NinebotFramesTest`）。
- 车辆蓝牙自动唤醒：未移植。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
