# 九号 4.3 寸仪表车型

- 车辆配置：`Vehicles.NINEBOT_43`（id `ninebot-4-3in`）
- 协议族：九号 UDP，画面方式 `NinebotParams.Mode.JPEG_RTP`；连接方式：手机加入仪表的 Wi‑Fi 直连组
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `InstrumentOutput.kt` 中 `NINEBOT_JPEG`（标题「九号 4.3 寸」）、`StreamProfile.jpeg43()`、`MirrorSession.java` 的九号分支
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）
- 共用部分：连接方式、三种画面方式、与 CarWithin 的差异见 [九号族](ninebot-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 480×272，10fps，1500000 bps，JPEG 质量 80 | 仪表不协商尺寸，推的就是这个 |
| 虚拟屏 | 480×272 / 60dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 725dp，横屏布局 |
| 直连设备名 | `DIRECT-9c4h` + 4~16 位字母数字（区分大小写）（整体匹配） | 附近只有一块时自动连：是 |
| 仪表热点 | 不支持 | CarWithin Android 版只走直连 |
| 准备 | 让仪表进入投屏模式（可在九号出行 App 里开启投屏导航，之后把它留在后台） | MotoDeck 没有移植车辆蓝牙唤醒 |
| 界面字段 | 仪表尺寸 4.3 寸；`clusterInput = false`；画面中断后 1 秒自动重试 1 次（每次最多等 30 秒仪表回应） | 连接方式显示为「Wi‑Fi 直连」 |

## 本车要注意的

- 收到本会话心跳探测的有效回应才发画面；已在线后 4 秒没有新回应，会话结束（CarWithin 说明：已在一台实车上验证配对、自动唤醒与投屏，MotoDeck 没有移植自动唤醒）。
- 虚拟屏 480×272 自动算出 60dpi，恰好是允许的最低值；4.3 寸屏上字很小，实车后再按观感调 `layoutDpi`。
- CarWithin 标题不带「实验」；MotoDeck 没有实车验证，标「实验」。

## 尚未处理

- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器，每项 4 秒，整轮开始前结束一次高德）：编码器自测通过。JPEG 480×272 质量 80：输出 40 帧，全部完整。
- 画面方向（每次先结束高德再冷启动）：高德横屏铺满。
- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`NinebotLoopbackTest`）和抓包字节测试（`NinebotFramesTest`）。
- 车辆蓝牙自动唤醒：未移植。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
