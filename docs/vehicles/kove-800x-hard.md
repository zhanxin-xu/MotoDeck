# 凯越 800X 硬汉

- 车辆配置：`Vehicles.KOVE_800X_HARD`（id `kove-800x-hard`）
- 协议族：凯越 TCP（控制口 11113 + 视频口 11111，H.264 Main，整帧封装）；连接方式：仪表自己开 Wi‑Fi，手机加入（热点 / Wi‑Fi 直连）
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` 的 `InstrumentOutput.kt` 中 `KOVE_800X_HARD`（标题「凯越 800X 硬汉（实验）」）、`StreamProfile.kove800XHard()`、`Kove450RRConnection.java`（`koveHard` 分支）、`ProjectionService.displayArea()`；`koveHard` 分支参考 CarWithin iOS 1.0.9 的 `Kove800XEYOutput.swift`，后者改写自 xxjtong/carwithin-kove（`e4c8651`，AGPL-3.0）
- MotoDeck 状态：**已移植，待实车测试**（列表标「实验」）。CarWithin 里同样标「实验」
- 共用部分：连接方式、握手与推送、与 CarWithin 的差异见 [凯越 TCP 族](kove-tcp-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 592×800（竖屏），30fps，2500000 bps，**H.264 Main** | CarWithin 对凯越 TCP 用 Main |
| 虚拟屏 | 592×800 / 263dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；竖屏按手机布局，sw = 360dp |
| 直连设备名 | 没有规则（CarWithin 只要求名字非空），连接页列出附近全部设备，由用户选，不自动连 | `InstrumentOutput.matches()` |
| 仪表热点 | 支持：网关必须是 `192.168.13.1` | `InstrumentOutput.apGateway` |
| 参数 | 发 EY `activate`；等 `OK` 20 秒；`OK` 只要求前两个尺寸非 0；整帧封装；每发 30 帧报一次 800×592 | 逐项见族说明 |
| 准备 | 连接后在仪表上按 ESC 键进入投屏页；等 `OK` 时状态显示「请在仪表上按 ESC 键进入投屏页（最多等 20 秒）」 | CarWithin：「正在协商凯越 800X 硬汉，请在仪表按 ESC」 |
| 界面字段 | 仪表尺寸：未填（CarWithin 没有记录）；`clusterInput = false`；**只自动重新握手 1 次** | 每次握手最多等 20 秒骑手按键，默认 5 次要等很久才报失败；连接方式显示为「Wi‑Fi 直连 / 热点」 |

## 本车要注意的

- 和 [800X（思骑仪表）](kove-800x-thinkerride.md) 是不同的仪表方案，配置和协议都不共用。
- **底部 30 像素**：CarWithin 对这款车默认在底部留 30 像素黑边（`OutputDisplayArea(bottom = 30)`，可调），推测是仪表底部被遮住或有状态栏。MotoDeck 没有这个机制，虚拟屏铺满 592×800，底部内容可能看不到。实车确认后再决定要不要在车辆配置里加通用的「留边」字段。
- 握手时 CarWithin 先发启动报文 592、800，仪表的 `OK` 里报什么尺寸都不比对（只要非 0），推送尺寸始终是 592×800。
- CarWithin README：贡献者已用公开版实车出画（iOS，issue #163）；Android 版没有实车记录。

## 尚未处理

- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器，每项 4 秒，整轮开始前结束一次高德）：编码器自测通过。H.264 Main 592×800 30fps：输出 119 帧，关键帧 8 个，首帧带 SPS / PPS / IDR。
- 画面方向（每次先结束高德再冷启动）：竖屏尺寸（与 CarWithin 一致），高德用手机竖屏布局。
- 未在 MotoDeck 上实车测试；只有假仪表回环测试（`KoveTcpLoopbackTest`）和字节夹具测试（`KoveTcpFramesTest`）。
- 底部 30 像素留边：未移植（见上）。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
