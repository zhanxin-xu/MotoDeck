# 第三方声明 / Third-party notices

MotoDeck 整体按 [AGPL-3.0-only](LICENSE) 分发。下列第三方代码保留各自的版权声明与许可。

## 已收录

### scrcpy

- 来源：<https://github.com/Genymobile/scrcpy>
- 版权：Copyright (C) 2018 Genymobile；Copyright (C) 2018-2026 Romain Vimont
- 许可：Apache License 2.0，见 [LICENSES/Apache-2.0.txt](LICENSES/Apache-2.0.txt)
- 用途：`poc/daemon/VdPoc.java` 中在 `app_process` 进程里构造 `ActivityThread`、系统 Context 与 `FakeContext`（以 `com.android.shell` 身份调用系统服务），以及通过 `DisplayManager(Context)` 私有构造创建虚拟屏的做法，参照 scrcpy server 的 `Workarounds`、`FakeContext`、`DisplayManager` 改写。M1 起同样的做法用在 `android/daemon` 的 `Workarounds.kt`、`DaemonService.kt`（建屏与输入注入）中。

## 构建依赖（M0 验证 App：`poc/m0-selflaunch`）

以 Gradle 依赖形式引入，未复制源码；随 APK 分发时需附带下列许可：

| 依赖 | 版权 | 许可 | 用途 |
|---|---|---|---|
| [libadb-android](https://github.com/MuntashirAkon/libadb-android) 3.1.1 | Copyright 2021 Muntashir Al-Islam | GPL-3.0-or-later 或 Apache-2.0 双许可，本项目选 Apache-2.0 | adb 配对与 TLS 连接 |
| [spake2-java](https://github.com/MuntashirAkon/spake2-java)（libadb 的传递依赖） | Copyright 2021 Muntashir Al-Islam；Ed25519 部分改自 ed25519-java（CC0） | LGPL-3.0 | 配对用的 SPAKE2 |
| [Conscrypt](https://github.com/google/conscrypt) 2.5.3 | Copyright The Android Open Source Project | Apache-2.0 | TLSv1.3 与 exportKeyingMaterial |
| [Bouncy Castle](https://www.bouncycastle.org/) bcprov / bcpkix 1.81 | Copyright The Legion of the Bouncy Castle Inc. | Bouncy Castle License（MIT 风格） | 生成 adb 客户端自签证书 |
| AndroidX Annotation | Copyright The Android Open Source Project | Apache-2.0 | 注解 |

## 构建依赖（MotoDeck App：`android/`）

除上表的 libadb-android、spake2-java、Conscrypt、Bouncy Castle（bcpkix 1.81）外，还引入：

| 依赖 | 版权 | 许可 | 用途 |
|---|---|---|---|
| Kotlin 标准库 | Copyright JetBrains s.r.o. and Kotlin Programming Language contributors | Apache-2.0 | Kotlin 运行时 |
| AndroidX Core、Lifecycle、Activity（及传递依赖） | Copyright The Android Open Source Project | Apache-2.0 | App 基础组件 |
| Jetpack Compose UI、Material 3（BOM 2026.02.01） | Copyright The Android Open Source Project | Apache-2.0 | 界面 |

## 计划引入（尚未收录）

工程实现阶段将从 [CarWithin](https://github.com/xmz28/CarWithin)（Copyright © 2026 xmz28，AGPL-3.0-only）引入仪表协议与传输代码。CarWithin 自身包含多个上游来源，引入哪个文件就在此登记哪个文件的来源，并随附对应许可原文。预计涉及：

| 上游 | 许可 | 说明 |
|---|---|---|
| CarWithin | AGPL-3.0-only | 仪表协议、传输、`MirrorSession` 等 |
| Ninebot Pro（xmz28） | 以 CarWithin 收录为准 | P2P 设备核验、九号封包、台铃 / 极核传输、视频编码 |
| KCP（skywind3000） | MIT | `Kcp.java` 可靠 UDP |
| MOTO-HUB（Vincenzo Buonomano and contributors） | AGPL-3.0-only | Yunmo TCP/JPEG 协议 |
| carwithin-kove（xxjtong） | AGPL-3.0-only | 凯越 800X EY/H.264 |
| CarNine（xiaolu5hao） | Apache-2.0（含 NOTICE） | 仅当引入 CarLife 相关代码时；MotoDeck 方案本身不需要 CarLife |
| maibms | MIT | 仅当引入 BMS 电池功能时 |
| 电岭 BMS / Bouncy Castle | Apache-2.0 / Bouncy Castle License | 仅当引入 BMS 电池功能时 |
