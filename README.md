<p align="center">
  <img src="docs/images/logo.png" width="128" alt="MotoDeck">
</p>

<h1 align="center">MotoDeck</h1>

<p align="center">安卓手机通用的后台投屏方案：把手机上任意 App 投到摩托车 / 电动车仪表上，手机锁屏放兜里照样出画面。</p>

> **状态**：开发中。凯越 450RR 曼岛一代（亿连仪表）已在实车上测试通过，450R 24 款（亿连仪表）由车友实车验证（2026-12-09），其余车型都还**没有上过实车**。目前只在小米 17 Pro（Android 17 / HyperOS 4）一台手机上验证过；投屏协议的单元测试和手机端自测已通过，详见[验证记录](docs/validation/README.md)。

## 为什么做

仪表投屏现在有两条路，各有绕不过去的问题：

- **车厂官方投屏 App**：投屏时手机不能息屏，也没法同时干别的，耗电快；导航用的是投屏专用的地图，不支持摩托车 / 电动车导航。
- **CarWithin**：借手机厂商的车机 App（小米 CarWith、OPPO Car+ 等）出画面，再转发到仪表。画面来源被车机 App 卡住：高德被降级成车机地图卡片，用不了摩托车 / 电动车导航；部分手机能绕过去打开手机版高德，但做法复杂，每家手机都要单独适配，厂商一更新就可能失效。画面还要先由车机 App 编码一次、解码后再按仪表协议编码一次。

MotoDeck 换了个思路：**自己建虚拟屏**，不借任何车机 App。

| | 车厂官方 App | CarWithin | MotoDeck |
|---|---|---|---|
| 投什么 | 官方 App 自己的界面 | 手机厂商车机 App 的界面 | 手机上任意 App |
| 摩托车 / 电动车导航 | 不支持 | 默认不支持，部分手机可以绕 | 直接用手机版高德 |
| 手机锁屏 / 干别的 | 不行 | 取决于车机 App | 可以，投屏在后台跑 |
| 画面比例 | 由官方 App 决定 | 固定成车机协商的尺寸（例如 848×480）再缩放 | 按仪表原生分辨率建屏，与仪表同比例 |
| 适用手机 | 看官方 App | 要有对应的手机厂商车机 App | 安卓手机通用，不看品牌 |

## 能用来干什么

- **完全后台运行**：投屏时手机可以锁屏放进兜里，也可以照常拿来做别的事，仪表上的画面不受影响。
- **摩托车 / 电动车导航**：手机版高德直接跑在仪表上，摩托车、电动车导航和语音播报都能用。
- **运动相机实时监看**：把大疆、影石等运动相机的 App 放到仪表上，就能实时看取景画面。
- **停车时看视频**：等人、休息时把视频 App 投上去。骑行中请不要看。
- 任何其他 App：在手机上点「快捷应用」就能切换仪表上显示的 App，像车机一样在几个 App 之间来回切。

<p align="center">
  <img src="docs/images/demo.gif" width="320" alt="在 MotoDeck 里切换高德地图、DJI Mimo、百度地图">
  <br>
  <sub>在快捷应用里点一下，虚拟屏上的 App 就跟着切换（手机端预览，地图画面已打码）</sub>
</p>

## 怎么做到的

1. 借系统自带的 `app_process` 拉起一个 shell 身份的守护进程（和 scrcpy、Shizuku 的启动方式相同）。不 Root，也不需要装 Shizuku。
2. shell 身份本来就有建「受信任虚拟屏」和注入触控的权限。守护进程按仪表的原生分辨率建一块虚拟屏，App 开在上面，锁屏后照常渲染。
3. MotoDeck 把虚拟屏画面硬件编码，按各款仪表的协议发出去。多 App 切换、预览、点按这些车机逻辑都在 MotoDeck 里实现。

细节见[技术方案白皮书](docs/whitepaper.md)。

## 下载

预览版安装包在 [Releases](https://github.com/zhanxin-xu/MotoDeck/releases) 页面。预览版只在一台手机、一款车上实测过，请先看发布说明里的已知限制。

## 支持的车型

已从 CarWithin 移植 PXC（亿连等）、ThinkerRide、九号、首驱、Yunmo、凯越 TCP 六套协议、47 款车型（凯越、本田、春风、无极、升仕、极核、台铃、九号、首驱、摩托莫里尼等）。其中凯越 450RR 曼岛一代、450R 24 款（亿连仪表）已实车验证通过，其余车型都**待实车测试**，在车型列表里标「实验」。完整列表、每款车的参数和来源见[车辆适配说明](docs/vehicles/README.md)。

## 代价与限制

- **要开一个调试开关**：投屏期间 USB 调试或无线调试至少要开一个，检测调试状态的银行 App 可能会提示风险。
- **启动那一刻要连 Wi‑Fi**：手机刚开机、没连 Wi‑Fi 时拉不起守护进程；拉起来以后 Wi‑Fi 断了也不影响。
- **系统要求**：目前需要 Android 14 及以上。华为纯血鸿蒙不是 Android，不支持；旧版鸿蒙可能没有无线调试。小米以外的手机还没实测，有些品牌要在开发者选项里多开或关一两个开关，见[白皮书兼容性一节](docs/whitepaper.md#11-兼容性)。
- **小仪表上字会偏小**：为了让高德横屏铺满，分辨率很小的仪表上字会比较小。

## 文档

- [技术方案白皮书](docs/whitepaper.md)：背景、架构、通信、生命周期、安全设计、兼容性、验证结果与路线图
- [验证记录](docs/validation/README.md)：每次真机验证的设备、版本与逐项结果
- [Android 工程](android/README.md)：App、守护进程与 Binder 接口
- [车辆适配说明](docs/vehicles/README.md)：每款车用了哪些参数、为什么、来源与验证状态
- [技术验证程序](poc/README.md)：验证用的守护进程、探针 App 与 M0 验证 App 源码，以及复现步骤

## 交流

- QQ 群：1139587363（版本发布提醒机器人由 [serverless-agent-gateway](https://github.com/zhanxin-xu/serverless-agent-gateway) 提供支持）
- 问题反馈：[GitHub Issues](https://github.com/zhanxin-xu/MotoDeck/issues)

## 许可

MotoDeck 按 [GNU Affero General Public License v3.0 only](LICENSE)（AGPL-3.0-only）分发。

仪表协议部分（蓝牙配网、Wi‑Fi 直连、PXC / ThinkerRide 投屏协议与车型参数）的代码移植自 [CarWithin](https://github.com/xmz28/CarWithin)（xmz28，AGPL-3.0-only），其中 ThinkerRide 协议 CarWithin 又移植自 [MOTO-HUB](https://github.com/vincenzobpt/MOTO-HUB)（Vincenzo Buonomano，AGPL-3.0-only）；虚拟屏、守护进程与界面由 MotoDeck 自己实现。逐个文件的来源与许可见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

MotoDeck 与 CarWithin、scrcpy、Shizuku 及各手机、车辆厂商均无官方关联。

Copyright © 2026 XuZhanXin and MotoDeck contributors
