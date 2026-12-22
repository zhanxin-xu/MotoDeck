# MotoDeck 开发指南（给 AI 编程助手和新贡献者）

MotoDeck 是不需要 Root 的 Android 投屏 App：用 `app_process` 拉起 shell 身份的守护进程，建受信任虚拟屏，把手机上任意 App 开在上面，硬件编码后按各款摩托车 / 电动车仪表的协议推过去。手机可以锁屏，投屏在后台运行。

- 设计与取舍：[docs/whitepaper.md](docs/whitepaper.md)（改架构前先读对应章节）
- 真机验证记录：[docs/validation/](docs/validation/README.md)
- 车型适配说明：[docs/vehicles/](docs/vehicles/README.md)
- 提交流程与代码分区：[CONTRIBUTING.md](CONTRIBUTING.md)；安全问题：[SECURITY.md](SECURITY.md)

文档、注释、日志、界面文案、提交信息都用简体中文。

## 仓库结构

| 路径 | 内容 |
|---|---|
| `android/protocol` | App 与守护进程共用的 Binder 接口 `IMotoDeckDaemon.aidl`、`Protocol.java`（协议版本、拉起命令） |
| `android/daemon` | 守护进程（shell uid 2000，`app_process` 启动）：建屏、启动 Activity、注入输入、兼容开关、letterbox 检测。只能用 Android 框架类 |
| `android/app` | 界面（Compose）、本机配对与自连拉起（`launch/`）、虚拟屏会话与预览（`session/`）、快捷应用（`dock/`）、车辆（`garage/`）、开机自动拉起（`auto/`）、仪表投屏（`cluster/`） |
| `android/app/src/main/java/dev/motodeck/cluster/` | `vehicle/` 车辆配置；`link/` 蓝牙、Wi‑Fi 配网与连接；`protocol/` 按协议族实现的握手与推流；`video/` H.264 / JPEG 编码；`ClusterSession.kt` 编排 |
| `android/app/src/debug/` | 只在 debug 版里的 `DebugCommandReceiver`：电脑通过 adb 广播驱动测试 |
| `docs/releases/` | 每个版本的发布说明 `v<版本号>.md`，CI 发版时必需 |
| `poc/` | 早期技术验证程序（守护进程、探针 App、M0），不参与构建 |
| `.github/workflows/release.yml` | 推 `v*` 标签时跑测试、打正式签名包、建草稿发布 |

## 构建与测试

需要 JDK 21 和 Android SDK（compileSdk 37，`android/local.properties` 里写 `sdk.dir`）。最低支持 Android 14。

```bash
cd android
./gradlew :app:assembleDebug :app:testDebugUnitTest :daemon:testDebugUnitTest
```

- macOS 上 JDK 不在默认位置时，先 `export JAVA_HOME=/opt/homebrew/opt/openjdk@21`。
- 单元测试覆盖协议报文、假仪表回环、车辆配置与虚拟屏规则，不需要手机。结果在 `*/build/test-results/testDebugUnitTest/*.xml`。
- `NinebotLoopbackTest` 偶尔因本机端口占用失败（`BindException` / `SocketTimeoutException`），单独重跑通过即可。
- 改了 `cluster/vehicle/` 要跑 `VehiclesTest` 和 `DisplaySpecTest`：已验证车型必须链接存在的验证记录，其余车型必须标「实验」。
- 实车反馈 issue 模板（`.github/ISSUE_TEMPLATE/vehicle-report.yml`）的「车型」「版本」下拉由 `IssueTemplateTest` 按选车型列表和 `docs/releases/` 生成，不要手改。加车型、发版后跑 `UPDATE_ISSUE_TEMPLATE=1 ./gradlew :app:testDebugUnitTest --tests '*IssueTemplateTest'` 更新；不更新时这个测试失败。

## 架构约定

### 守护进程与 Binder 接口

- `IMotoDeckDaemon.aidl` 的方法顺序就是 transaction code：**只能在末尾追加**，同时递增 `Protocol.VERSION`。
- 守护进程每次调用都要校验调用方 uid；显示相关操作只接受自己建的 displayId（查询前台应用另外允许 0，即手机主屏）；启动组件、改兼容开关先校验参数，再以参数数组交给 `am`，不拼 shell 字符串。不提供执行任意命令的接口。
- App 进程死亡时，守护进程要释放它建的所有屏。改这部分时验证停止投屏和进程退出后的资源清理。

### 虚拟屏（白皮书第 5 节、6.2、13.5）

- **虚拟屏 dpi 固定等于手机主屏 dpi**（`DisplaySpec.hostDpi`）。尺寸 = 仪表比例 × 最短边 526dp（竖屏仪表 360dp），由 `session/GlScaler` 用 GPU 缩放到仪表分辨率输出。用户在「显示区域」里收过边（`DisplaySpec.insets`）时，比例按剩下的区域算，画进输出画面中间，四周涂黑；投屏中重算尺寸要带上虚拟屏当前的 `insets`。
- **运行中不要改虚拟屏的 dpi**：dpi 一变，高德、百度布局就会乱，正在进行的导航也会结束；只改尺寸 / 比例没问题。
- 交给虚拟屏的 Surface 尺寸必须等于虚拟屏尺寸：两者不一致时系统不会缩放，一帧都不出。
- 横屏 letterbox 破局：检测到竖条后，dpi 不变、宽高对调约 0.8 秒再换回，期间冻结画面并提示「正在自动调整画面比例…」。只对白名单（`QuickApps.LETTERBOX_BREAKOUT_PACKAGES`）和用户设为「总是」的应用做；同一应用失败两次后，本次投屏在同样或更窄的形状下不再做，变宽后重新试。
- 横屏虚拟屏改尺寸走 `DisplaySession.resize`，不要直接调 `resizeDisplay`：宽高同向变化时小米手机主屏会闪一下旧画面，`DisplaySpec.resizeSizeFrom` 会微调几个像素避开。
- `ImageReader`、`VirtualDisplay` 必须强引用，否则被 GC 后停帧；旧的 `ImageReader` 只能在出帧线程上关。

### 车辆与协议（用户定的长期原则）

1. **车辆是配置**：分辨率、帧率、编码、协议及参数都是 `Vehicles.kt` 里的数据。
2. **协议按协议族复用，不按车型名写分支**。
3. 单款车的特殊适配必须写清楚：为什么需要、和协议族默认行为差在哪、来源、是否实测。每款车在 `docs/vehicles/` 有一份说明；只有实车验证过的车型才能标 `Status.VERIFIED`，并链接 `docs/validation/` 里的记录。
4. `layoutDpi` 是仪表等效 dpi（`DisplaySpec.clusterDpi`），只决定字号。

### 第三方代码

- 每个源文件以 `SPDX-License-Identifier: AGPL-3.0-only` 和版权行开头。
- 移植自 CarWithin 的文件，在头部写 `部分代码来自 CarWithin（xmz28，AGPL-3.0）：<具体函数或文件>（上游 4e2ebf2 + #271~#280）`，并更新 `THIRD_PARTY_NOTICES.md`。移植基准是 xmz28/CarWithin 上游 main `4e2ebf2` 合并 #271、#276~#280 后的状态。保留协议字节层，按上面的原则重写组合方式。
- 来自 scrcpy 等 Apache-2.0 代码同样保留原版权，并登记到 `THIRD_PARTY_NOTICES.md`。

## 文档约定

- 每次真机验证写一份 `docs/validation/*.md`：日期、设备与系统、被测提交、逐项结果，并登记到该目录的 README。**写完只追加更正，不改写结果**。README 和白皮书只放链接和结论。
- 改了行为，就同步改白皮书对应章节和受影响的车型文档。
- 区分清楚：哪些只跑过单元测试、假仪表或手机端自测，哪些用实车验证过。

## 发版

1. 在 `android/app/build.gradle.kts` 里递增 `versionCode`（每版 +1），改 `versionName`（目前是 `0.1.0-preview.N`）。
2. 写 `docs/releases/v<versionName>.md`，结构照上一版：
   - 首段「MotoDeck 第 N 个测试预览版。可以直接覆盖安装之前任意预览版，签名不变，数据保留。」
   - `> ⚠️ **预览版**：…` 写清哪些车型实车验证过、本版哪些改动还没上实车。
   - `## 本版变化`：每条以 `**修复**：`、`**新增**：` 或 `**优化**：` 开头，后面一句话客观描述用户能感觉到的变化。不夸大（以前时有时无的功能写「修复…有时不…」，不写「能…了」），不写实现细节；条数尽量少，相关的改动合成一条。
   - 一行「使用条件、已知限制见 0.1.0-preview.1 的发布说明」链接。
   - `## 安装`：安装包名 `MotoDeck-<版本>.apk`、`.sha256`、证书 SHA-256（注明是否与上一版相同）。
   - 末行许可与 CarWithin 致谢、「骑行中请专注路况」。
3. 提交 `release: <版本>；<要点，用顿号分隔>`（例：`release: 0.1.0-preview.5；同 dpi 渲染字更大、导航不被打断、高德百度自动横屏`），只改版本号、发布说明和实车反馈模板三个文件（写好发布说明后按「构建与测试」里的命令更新模板的版本下拉）。
4. 打附注标签 `git tag -a v<versionName> -m "MotoDeck <versionName>"`，推送 main 和标签。
5. CI 跑测试、用正式密钥打包，建标题为 `MotoDeck <版本>` 的草稿发布。下载安装包核对 `.sha256` 和证书后，公开为正式版（不标预发布）：`gh release edit <标签> --draft=false --latest`。

CI 的硬性检查（不满足就发版失败）：标签必须等于 `v` + `versionName`；必须有 `docs/releases/<标签>.md`；安装包证书必须是下面的正式证书。

签名：正式密钥从 `~/.motodeck/keystore.properties` 或环境变量 `MOTODECK_KEYSTORE*` 读取。有正式密钥时 debug 版也用它签名（可直接覆盖安装）；没有时退回默认调试密钥。正式证书 SHA-256 是 `6963f62e99811a0d97393877e0aaf862fa715794f522ef79ba6e5ad73bf512f9`。**密钥和密码不打印、不提交**（`.gitignore` 已排除 `*.jks`、`*.keystore`）。

## 真机调试

debug 版包名是 `dev.motodeck.debug`，可与正式版 `dev.motodeck` 同时安装。

```bash
# 驱动测试（命令列表见 android/README.md 和 DebugCommandReceiver.kt）
adb shell am broadcast -n dev.motodeck.debug/dev.motodeck.debug.DebugCommandReceiver -a dev.motodeck.debug.<命令> [参数]
# App 日志
adb shell run-as dev.motodeck.debug cat files/motodeck.log
```

- `PROJECT` 不带 `width` 时按正式规则建屏（`--ei cw/ch` 指定仪表分辨率，默认 640×352）；带 `width/height/dpi` 时按给定的逻辑尺寸建，`ow/oh` 指定输出尺寸。`RESIZE` 只改给出的项。
- 截虚拟屏：`adb exec-out screencap -d <SurfaceFlinger 显示 id> -p`，id 用 `dumpsys SurfaceFlinger --display-id | grep motodeck-main` 查，不是逻辑 displayId。
- 不安装就想验证框架层代码时，可以把编好的 APK 推到 `/data/local/tmp`，再用 `CLASSPATH=<apk>:<测试 dex> app_process / <主类>` 以 shell 身份运行（参照 `daemon/Workarounds.kt` 构造 Context）。

### 在用户手机上操作的边界

- 绝不动手机上的 CarWithin（`com.xmz28.carwithin`）：不装、不 force-stop、不授权、不改 appops。测试用高德 / 百度。
- 调试开关：开着的不动；关着的可以临时打开，用完恢复。
- 配对只走「系统配对码 + MotoDeck 通知里输入」，不替用户输入配对码，也不点系统的安装确认。
- 不清除 App 数据。卸载 debug 版会丢失配对，要先征得用户同意。
- 用户正在用手机时暂停操作。测完关闭测试虚拟屏、结束测试中打开的导航，并 force-stop 被测应用，不要把以低 dpi 启动的高德留给用户。
- 日志、截图和文档里不写用户的位置、IP、Tailscale 地址、蓝牙地址和已装应用列表。测导航用固定的公共坐标。

## Git

- 提交信息用约定式格式 `类型(作用域): 中文描述`，作用域可省略。仓库没有钩子或 lint 强制，靠自觉保持：
  - 类型：`feat`、`fix`、`docs`、`style`（界面样式）、`test`、`build`、`ci`、`release`（只用于发版提交）。
  - 常用作用域：`cluster`、`vd`（虚拟屏）、`ui`、`kove` 等车型或协议族、`readme`、`whitepaper`、`vehicles`、`release`（发布说明）。
  - 标题写清结果；多件事用「；」分隔。正文写为什么改、怎么验证的，可以用 `- ` 列表。
  - 用 AI 智能体开发时，末尾加 `Co-Authored-By: <实际使用的模型> <邮箱>` 尾注，见下一条。
- **AI 署名尾注**：名字写本次实际用的模型（带版本）。邮箱优先用能在 GitHub 上对应到账号的，这样提交页才会显示对应头像和链接；不要用个人或公司的 Google 邮箱这类 GitHub 查不到、又不是工具官方署名的邮箱。

  | 智能体 | 尾注示例 | GitHub 账号 |
  |---|---|---|
  | Claude Code | `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` | `claude` |
  | Codex | `Co-Authored-By: Codex <codex@openai.com>` | `codex` |
  | Gemini / Antigravity（agy） | `Co-Authored-By: Gemini 4 Neon <176961590+gemini-code-assist[bot]@users.noreply.github.com>` | `gemini-code-assist[bot]` |

  其他工具优先用它在 GitHub 上的官方账号或机器人账号的 noreply 邮箱（格式 `<账号 id>+<登录名>@users.noreply.github.com`，id 用 `gh api users/<登录名>` 查）。查不到时也要写尾注，邮箱用该工具官方文档或默认配置里给的署名邮箱。
- 合并 PR 用 GitHub 默认的 merge commit；本地合并分支时写 `Merge 分支 <分支名>：<内容>`。
- 已推送的提交不 amend、不 rebase。合并别的分支、推送、发版前先得到用户同意。
- 不提交本机文件：`local.properties`、构建产物、`.claude/worktrees/`。
- `CLAUDE.md` 只有一行 `@AGENTS.md`（Claude Code 的导入语法），不用软链接，以免 Windows 上检出成只有一行字的文件。开发指南只改 `AGENTS.md`；只给 Claude 看的规则写在 `CLAUDE.md` 的导入行下面。
