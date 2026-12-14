# 贡献指南

欢迎帮 MotoDeck 修问题、改进投屏体验，或补充车型适配与实车记录。

## 提 Issue

- **实车反馈**：请用[实车反馈表](https://github.com/zhanxin-xu/MotoDeck/issues/new?template=vehicle-report.yml)记录连接和投屏结果。成功、部分成功和失败的记录都有帮助。
- **Bug**：请写明 MotoDeck 版本、正式版或 Debug 版、手机型号和系统版本、车辆与仪表型号，以及复现步骤、预期结果和实际结果。连接问题请注明卡在蓝牙扫描、Wi-Fi 建网、仪表握手，还是开始出画之后。
- **功能建议**：说明使用场景和目前遇到的限制。建议适配新车型时，请附上具体年款、仪表版本，以及已知的官方连接方式。
- **安全问题**：按[安全策略](SECURITY.md)私下报告。公开日志、截图和录屏前，请打码配对码、热点密码、设备标识、位置和账户信息。

## 开发环境

需要 JDK 21 和 Android SDK（工程使用 Android 37 编译平台）。在 Android Studio 中打开 [android](android/README.md)，或配置 `android/local.properties` 的 `sdk.dir`。在 macOS、Linux 或 Windows Git Bash 中运行：

```bash
cd android
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

单元测试包含协议报文和假仪表回环，运行时无需手机或实车。手机端测试需要 Android 14 或以上。Debug 版包名为 `dev.motodeck.debug`，可与正式版同时安装，开发和测试可以使用本机的调试签名。手机端自测方法见 [Android 工程](android/README.md)。

## 提交代码

1. Fork 仓库，从 `main` 新建分支。一个 PR 聚焦一项改动。
2. 运行相关的构建和测试。修复报文解析、连接状态或重连问题时，补充能复现该问题的测试或夹具。
3. 同步更新受影响的[车型文档](docs/vehicles/README.md)和[验证记录](docs/validation/README.md)。
4. 在 PR 中说明改了什么、为什么改，以及验证结果。注明哪些只跑过单元测试、假仪表或手机端自测，哪些已经用实车验证。

## MotoDeck 的代码约定

| 改动 | 位置与约定 |
|---|---|
| 车型配置 | 在 `cluster/vehicle/` 维护连接方式、分辨率、编码参数和验证状态。优先复用同一仪表协议族的实现。 |
| 配网与连接 | `cluster/link/` 负责蓝牙、Wi-Fi 和连接生命周期。把已确认的仪表地址交给投屏会话，覆盖断开、取消和重试。 |
| 投屏协议 | `cluster/protocol/` 负责握手、报文和推流。报文测试使用可公开、已脱敏的数据。 |
| 虚拟屏与守护进程 | `daemon` 负责创建虚拟屏和注入输入，`protocol` 定义 Binder 接口。修改这部分时，请验证调用方身份校验、停止投屏和进程退出后的资源清理。 |

## 实车验证怎么记录

请在[验证记录](docs/validation/README.md)注明日期、车型与仪表、手机和系统、被测版本或提交，以及实际完成的步骤。有条件时，记录配网、首次出画、持续投屏、手动停止及断开重连。车友反馈请注明使用的是 MotoDeck 还是其他 App。车型标为「实车验证通过」时，请链接到对应记录。

请在车辆停稳时操作手机和仪表，使用自己的设备或已获得授权的设备测试。

## 许可证

提交的代码遵循 [AGPL-3.0-only](LICENSE)。引入或移植上游代码时，请保留版权与许可说明，在 PR 中注明来源及版本，并同步更新 [第三方声明](THIRD_PARTY_NOTICES.md)。
