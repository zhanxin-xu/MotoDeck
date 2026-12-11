# 凯越 450RR 曼岛二代

- 车辆配置：`Vehicles.KOVE_450RR_MAN_ISLAND_2`（id `kove-450rr-man-island-2`）
- 协议族：凯越 TCP（控制口 11113 + 视频口 11111，H.264 Main，逐 NAL 封装）；连接方式：先选仪表蓝牙，由手机建 Wi‑Fi 直连组或本地热点，再连接仪表返回的 IP
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` 的 `InstrumentOutput.kt` 中 `KOVE_450RR_MAN_ISLAND_2`（标题「凯越 450RR 曼岛Ⅱ H.264（实验）」）、`StreamProfile.kove450RR()`、`Kove450RRConnection.java`（非 `koveHard` 分支）
- MotoDeck 状态：**已验证**（据用户反馈，列表不再标「实验」）。[验证记录](../validation/kove-450rr-man-island-2-owner.md)。CarWithin Android 版标「实验」；iOS 版已去掉「实验」（原厂仪表实车出画，见下）。
- 共用部分：TCP 握手与推送、与 CarWithin 的差异见 [凯越 TCP 族](kove-tcp-family.md)；这里只写本车的取值和差异

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 画面 | 640×352，30fps，2000000 bps，**H.264 Main** | CarWithin 对凯越 TCP 用 Main；原厂 App 的流也是 Main 3.0 640×352。码率 2 Mbps 是 CarWithin 自定的编码目标 |
| 虚拟屏 | 640×352 / 78dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 722dp，横屏布局 |
| 仪表蓝牙 | 扫描广播名 `KY_`、`iTE` 或 `AAA0` 服务，由用户选中仪表 | 支持展开附近蓝牙设备 |
| 配网 | 读 `AAA4` 判断模式，手机建 Wi-Fi 后依次写 `AAA2`、`AAA3`、`AAA4`，读 `AAA1` 获取地址 | 无需扫码，地址由仪表返回 |
| 参数 | `KoveTcpParams()` 默认值：不发 `activate`、等 `OK` 8 秒、`OK` 必须是 640/352/640/352/30/2000、逐 NAL、每 2 秒报一次 640×352 | 逐项见族说明 |
| 准备 | 先退出凯越官方 App，再在仪表上打开互联页面 | CarWithin 测试指南：官方 App 没退出时控制口 11113 会连接超时 |
| 界面字段 | 仪表尺寸：未填（CarWithin 没有记录）；`clusterInput = false`；重连退避用默认 1/2/4/8 秒、最多 5 次 | 连接方式显示为「蓝牙配网 + Wi‑Fi」 |

## 本车要注意的

- 已保存旧 Wi-Fi 绑定的车辆需要重新绑定仪表蓝牙。只有蓝牙模式时，在仪表上切到「WIFI连接」再重试。
- 和 [450RR 曼岛一代](kove-450rr-man-island-1.md)（亿连蓝牙，PXC）是两套完全不同的仪表方案，配置和协议都不共用。
- CarWithin 实车记录（`docs/凯越450RR曼岛II-测试与交付.md`、`docs/凯越450RR曼岛II-协议分析与实现.md`，iOS）：一台原厂 TFT 出画 640×352，导航、启停、前后台都正常；2026-12-02 两段投屏共 20 分 36 秒，其间视频 TCP 被仪表重置过一次，靠手动重启恢复。`OK` 字节 `4F 4B 80 02 60 01 80 02 60 01 1E D0 07` 来自原厂 App 的抓包。
- 原厂 App 还会用独立端口 11112 查询版本（回 8.17）；CarWithin 和 MotoDeck 都不连这个口。

## 尚未处理

- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器，每项 4 秒，整轮开始前结束一次高德）：编码器自测通过。H.264 Main 640×352 30fps：输出 119 帧，关键帧 8 个，首帧带 SPS / PPS / IDR。
- 画面方向（每次先结束高德再冷启动）：高德横屏铺满。
- 仓库内的自动化验证包括假仪表回环测试（`KoveTcpLoopbackTest`）和字节夹具测试（`KoveTcpFramesTest`）。
- iOS 版的自动恢复（10 秒内重连并等首个关键帧）没有移植，用通用的重新握手代替。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
