# MotoDeck Android 工程

| 模块 | 内容 |
|---|---|
| `protocol` | App 与守护进程共用的 `IMotoDeckDaemon` AIDL 接口、协议常量、拉起命令 |
| `daemon` | 守护进程（`app_process`，shell uid 2000）：建屏、启动 App、注入输入、兼容开关；只能用框架类 |
| `app` | 界面、虚拟屏会话与预览、投屏前台服务、本机配对与自连拉起、开机后自动拉起；`cluster/` 下是仪表投屏（车辆配置、连接、协议族、编码，分层见白皮书 13.5） |

设计见 [白皮书](../docs/whitepaper.md)，验证结果见 [docs/validation/m1-skeleton.md](../docs/validation/m1-skeleton.md)。

## 构建

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@21 ./gradlew :app:assembleDebug
JAVA_HOME=/opt/homebrew/opt/openjdk@21 ./gradlew :app:testDebugUnitTest   # 帧格式与假仪表回环测试，不需要手机
```

需要 `local.properties` 里的 `sdk.dir`。最低 Android 14（`getSentFromUid()` 需要 API 34）。

## debug 版测试入口

debug 版带一个只接受 shell 广播的接收器（要求发送方有 `android.permission.DUMP`），用来让电脑通过 adb 驱动测试：

```bash
adb shell am broadcast -n dev.motodeck/.debug.DebugCommandReceiver -a dev.motodeck.debug.LAUNCH --ez interactive true
```

| 命令 | 作用 |
|---|---|
| `PAIR_START`、`PAIR_CODE --es code 123456`、`PAIR_STOP` | 开始配对、交配对码、取消配对（结束配对通知） |
| `LAUNCH`、`STOP`、`HELLO` | 自连拉起、停止并恢复开关、握手 |
| `CHECKS` | 把运行检查每一项的状态和调试开关读数写进日志，不改任何东西 |
| `FAKE_REDACT --ez on true\|false` | 模拟 Android 17 QPR1 对应用隐藏开发者选项和 USB 调试状态（issue #10），只在 App 进程内存里生效，App 重启后失效 |
| `PROJECT --es app <包名> --ez landscape true [--ei width 1280 --ei height 720 --ei dpi 160]`、`OPEN --es app <包名>`、`UNPROJECT` | 没有虚拟屏就建、有就调整尺寸，再打开 App；`OPEN` 只在现有虚拟屏上切应用；`UNPROJECT` 关闭虚拟屏 |
| `REVOKE_CHECK --es id MIUI_NOTIF_STYLE` | 撤销运行检查的一项手动确认（只改 App 自己的记录），检查「去处理」 |
| `ONBOARDING_RESET`、`ONBOARDING_DONE` | 从第 1 步重新走引导（只清引导进度，不清配对）/ 标记引导完成 |
| `GARAGE_ADD [--es vehicle 车型id] [--es address AA:BB:..] [--es name KY..] [--ei shape 屏幕形状] [--es brand 品牌]`、`GARAGE_CLEAR`、`FAKE_DISCONNECT` | 不连接直接保存一台车 / 删除全部车辆 / 模拟投屏中仪表断开，用来检查界面和通知 |
| `SCREEN_APP`、`REOPEN` | 打印虚拟屏上应用的状态（显示中 / 已切到手机上 / 已退出）；放回虚拟屏 |
| `RESIZE --ei width 640 --ei height 352 --ei dpi 93` | 就地调整当前虚拟屏尺寸（不重建） |
| `TAP --ef x 640 --ef y 360`、`STATS` | 注入点击、帧统计 |
| `AUTO_ENABLE --ez on true`、`AUTO_SCHEDULE`、`AUTO_RUN` | 开关自动拉起、排任务（模拟开机）、立即执行检查 |
| `CLUSTER_SCAN --ei seconds 8 [--ez all true]` | 扫描仪表蓝牙（`all` 列出所有有名字的设备）；HyperOS 锁屏时扫描会被拒 |
| `CLUSTER_CONNECT [--es address AA:BB:..] [--es app <包名>] [--es vehicle easyride]`、`CLUSTER_STATUS`、`CLUSTER_STOP` | 虚拟屏没有就按车辆配置建、有就调整到仪表分辨率，连接仪表并投屏；不给地址时先扫描取第一个；`vehicle` 是车型 id，默认 450RR 曼岛一代。`CLUSTER_STOP` 只断开仪表，虚拟屏保留 |
| `EASYRIDE [--es preset official\|kove\|clear] [--es encoder FIXED_3] …` | 亿连骑行通用：下一次连接按亿连骑行或 450RR 做法，可逐项切换（见 [easyride.md](../docs/vehicles/easyride.md)） |
| `ENCODER_SELFTEST [--es app <包名>] [--ei seconds 4] [--ez existing true]` | 不接仪表，按车辆配置建虚拟屏并编码几秒，码流写到 `files/encoder-selftest.h264`；`existing` 用现有虚拟屏、结束后不关 |
| `IME_POLICY --ei policy 1` | 当前虚拟屏的输入法显示位置：0 虚拟屏，1 手机主屏（默认），2 不显示 |
| `P2P_SELFTEST --el holdMs 8000` | 不接仪表，单独验证建 5GHz Wi-Fi 直连组、在组地址监听 10920~10922、释放组 |

日志：App 在 `files/motodeck.log`（`adb shell run-as dev.motodeck cat files/motodeck.log`），守护进程在 `/data/local/tmp/motodeck/motodeckd.log`。
