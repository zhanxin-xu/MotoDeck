# 验证记录

每份记录对应一次真机验证，写明设备、系统版本、被测 commit 与日期；写完后只追加更正，不改写结果。

| 记录 | 日期 | 内容 |
|---|---|---|
| [vd-poc.md](vd-poc.md) | 2026-12-09 | 免 Root 独立虚拟屏：受信任虚拟屏、任意 App 上屏、横屏、触控、锁屏出帧、冻结、IPC、守护进程存活 |
| [m0-selflaunch.md](m0-selflaunch.md) | 2026-12-09 | M0：不接电脑，本机配对、自连 adb、拉起守护进程并恢复调试开关 |
| [m1-skeleton.md](m1-skeleton.md) | 2026-12-09 | M1：正式工程骨架（Binder 接口、建屏投屏、注入、清理）与开机后自动拉起 |
| [m2-cluster-port.md](m2-cluster-port.md) | 2026-12-09 | M2：凯越 450RR 曼岛一代移植（实车前）：单元测试、假仪表回环、手机建 Wi-Fi 直连组；HyperOS 蓝牙扫描被拦 |
| [m2-real-bike-450rr.md](m2-real-bike-450rr.md) | 2026-12-09 | 凯越 450RR 曼岛一代实车：蓝牙配网、PXC 握手、约 70 秒稳定投屏、手动停止、熄火后退避重试 |
| [kove-450r-2024-rider.md](kove-450r-2024-rider.md) | 2026-12-09 | 凯越 450R 24 款（亿连仪表）：车友实车验证（据用户告知与 CarWithin PR #298），MotoDeck 自己的日志待补 |
| [landscape-letterbox.md](landscape-letterbox.md) | 2026-12-10 | 横屏虚拟屏高德 1.22 letterbox 死锁排查、高 dp 瞬时破局脉冲、全量 47 车型核查、预览比例同步与跨 DPI 布局边界 |
| [same-dpi-render.md](same-dpi-render.md) | 2026-12-10 | 布局乱与导航被结束的根因是 dpi 变化；同 dpi 渲染 + GPU 缩放、宽高对调破局、首页 / 导航 / 百度 / 纯竖屏应用全场景与装机复测 |
| [vd-ime-proxy.md](vd-ime-proxy.md) | 2026-12-11 | 预览里键盘时有时无的根因（主屏键盘控制目标的遗留状态）；代理输入：无障碍写入抢焦点与还焦点、高德 / 百度真机打字实时同步 |
| [pairing-cancel.md](pairing-cancel.md) | 2026-12-11 | 取消配对后后台不再找弹窗、不再重新弹出配对通知；取消后重新开始正常 |
| [pairing-flow.md](pairing-flow.md) | 2026-12-11 | 配对引导：输错码、弹窗已关、弹窗重开后换端口重试；正确配对码成功流程本轮未重测 |
| [preview7-acceptance.md](preview7-acceptance.md) | 2026-12-11 | 0.1.0-preview.7 发版前验收：代理输入、配对取消与输错码、用户本人配对成功 |
| [kove-450rr-man-island-2-owner.md](kove-450rr-man-island-2-owner.md) | 2026-12-11（反馈日期） | 凯越 450RR 曼岛二代：用户确认已验证，测试版本与分项结果未提供 |
| [kove-525x-2022-thinkerride.md](kove-525x-2022-thinkerride.md) | 2026-12-12（反馈日期） | 凯越 525X 22 款思骑仪表：控制和视频回连的脱敏日志、R2 复测目标及 R3、R4 更正（版本命令字识别错误，兼容握手已删除；R4 对齐视频重连与蓝牙），实车出画待确认 |
| [easyride-450rr.md](easyride-450rr.md) | 2026-12-13 | 亿连骑行通用 × 450RR 曼岛一代实车：默认全按亿连骑行 5.3.0 的做法，两次各稳定投屏约 15、10 分钟，约 20 帧/秒；顺带记下代理输入拿回焦点失败、保留的虚拟屏上破局失败两处待查问题 |
| [android17-dev-settings-redacted.md](android17-dev-settings-redacted.md) | 2026-12-17 | issue #10：Android 17 QPR1 对应用隐藏开发者选项和 USB 调试状态；在小米上模拟屏蔽，运行检查不再卡住、自动拉起按确认判断、拉起和停止都不写 USB 调试；追加：PixelOS 17 用户反馈 preview.12 已能配对、投屏，日志间接显示守护进程读到 USB 调试为开 |
| [vdm-virtual-device-display.md](vdm-virtual-device-display.md) | 2026-12-21 | issue #13：Android 17 上虚拟屏建在始终解锁的虚拟设备上；小米 17 Pro 配对命令核实、自成显示组和电源组、高德上屏、触摸、改尺寸、破局、代理输入照旧；锁屏约 5.5 分钟虚拟屏无休眠令牌、导航持续刷新；App 被杀和停止投屏后屏、设备、配对清干净；守护进程被强杀后重启能清掉残留配对和角色；追加报告人反馈：PixelOS 17 上锁屏不再黑屏 |
| [safe-area.md](safe-area.md) | 2026-12-22 | issue #11「显示区域」手机端：四边拖动、取消与确定、发给仪表的画面方向、触摸换算、竖屏；修正收得很扁时误判竖条。补测松手就重新渲染：修正主屏闪旧画面、拖窄再拖回停在竖条。没连仪表 |
| [home-portrait.md](home-portrait.md) | 2026-12-22 | issue #13：主页固定竖屏；模拟横拿手机，旧版复现主页横着显示，新版进出全屏预览后都回到竖屏。没连仪表 |
