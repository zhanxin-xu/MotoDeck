# MotoDeck Android 工程

| 模块 | 内容 |
|---|---|
| `protocol` | App 与守护进程共用的 `IMotoDeckDaemon` AIDL 接口、协议常量、拉起命令 |
| `daemon` | 守护进程（`app_process`，shell uid 2000）：建屏、启动 App、注入输入、兼容开关；只能用框架类 |
| `app` | 界面、虚拟屏会话与预览、投屏前台服务、本机配对与自连拉起、开机后自动拉起 |

设计见 [白皮书](../docs/whitepaper.md)，验证结果见 [docs/validation/m1-skeleton.md](../docs/validation/m1-skeleton.md)。

## 构建

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@21 ./gradlew :app:assembleDebug
```

需要 `local.properties` 里的 `sdk.dir`。最低 Android 14（`getSentFromUid()` 需要 API 34）。

## debug 版测试入口

debug 版带一个只接受 shell 广播的接收器（要求发送方有 `android.permission.DUMP`），用来让电脑通过 adb 驱动测试：

```bash
adb shell am broadcast -n dev.motodeck/.debug.DebugCommandReceiver -a dev.motodeck.debug.LAUNCH --ez interactive true
```

| 命令 | 作用 |
|---|---|
| `PAIR_START`、`PAIR_CODE --es code 123456` | 开始配对、交配对码 |
| `LAUNCH`、`STOP`、`HELLO` | 自连拉起、停止并恢复开关、握手 |
| `PROJECT --es app <包名> --ez landscape true`、`UNPROJECT` | 建虚拟屏投 App、结束 |
| `TAP --ef x 640 --ef y 360`、`STATS` | 注入点击、帧统计 |
| `AUTO_ENABLE --ez on true`、`AUTO_SCHEDULE`、`AUTO_RUN` | 开关自动拉起、排任务（模拟开机）、立即执行检查 |

日志：App 在 `files/motodeck.log`（`adb shell run-as dev.motodeck cat files/motodeck.log`），守护进程在 `/data/local/tmp/motodeck/motodeckd.log`。
