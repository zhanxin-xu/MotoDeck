# MotoDeck

把高德等任意 App 运行在 MotoDeck 自建的虚拟屏上，再投送到摩托车 / 电动车仪表。

- 不 Root，不依赖 Shizuku，不借道手机厂商的车机 App（小米 CarWith、OPPO Car+ 等）
- 利用系统自带的 `app_process` 拉起一个 shell 身份的守护进程，由它创建受信任虚拟屏、启动 App、注入触控
- 手机锁屏息屏时持续出画面

> 状态：M1 工程骨架完成（小米 17 Pro / Android 17 / HyperOS 4）：可在 App 内把任意 App 投到虚拟屏并预览、点击，开机后连上 Wi‑Fi 自动拉起守护进程。下一步 M2 接入仪表。

## 文档

- [技术方案白皮书](docs/whitepaper.md)：背景、架构、通信、生命周期、安全设计、兼容性、验证结果与路线图
- [验证记录](docs/validation/README.md)：每次真机验证的设备、版本与逐项结果
- [Android 工程](android/README.md)：App、守护进程与 Binder 接口
- [技术验证程序](poc/README.md)：验证用的守护进程、探针 App 与 M0 验证 App 源码，以及复现步骤

## 许可

MotoDeck 按 [GNU Affero General Public License v3.0 only](LICENSE)（AGPL-3.0-only）分发。

部分代码将来自 [CarWithin](https://github.com/xmz28/CarWithin)（xmz28，AGPL-3.0-only）；第三方代码的来源与许可见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

MotoDeck 与 CarWithin、scrcpy、Shizuku 及各手机、车辆厂商均无官方关联。

Copyright © 2026 XuZhanXin and MotoDeck contributors
