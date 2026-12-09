# 第三方声明 / Third-party notices

MotoDeck 整体按 [AGPL-3.0-only](LICENSE) 分发。下列第三方代码保留各自的版权声明与许可。

## 已收录

### scrcpy

- 来源：<https://github.com/Genymobile/scrcpy>
- 版权：Copyright (C) 2018 Genymobile；Copyright (C) 2018-2026 Romain Vimont
- 许可：Apache License 2.0，见 [LICENSES/Apache-2.0.txt](LICENSES/Apache-2.0.txt)
- 用途：`poc/daemon/VdPoc.java` 中在 `app_process` 进程里构造 `ActivityThread`、系统 Context 与 `FakeContext`（以 `com.android.shell` 身份调用系统服务），以及通过 `DisplayManager(Context)` 私有构造创建虚拟屏的做法，参照 scrcpy server 的 `Workarounds`、`FakeContext`、`DisplayManager` 改写。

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
