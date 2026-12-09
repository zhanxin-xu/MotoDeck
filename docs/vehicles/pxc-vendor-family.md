# PXC 厂商自家 App 族（台铃 / 极核）

这一族的仪表和亿连车型一样讲 PXC，但对接的是厂商自家的手机 App（台铃 TL-DASH、极核），走的是 CarWithin `TailingConnection.java` 里**非 EasyConn** 的那条路径。
控制流程和亿连分支差别很大，所以 MotoDeck 把它做成 PXC 的第二个分支：连接骨架两支共用（`PxcSessionBase`），控制 / 媒体 / 拉帧各自实现，参数各自一份（`PxcVendorVariant`），协议代码里没有车型名。

来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 的 `TailingConnection.java`（`handle()` 非 EasyConn 分支、`auxiliary()`、`phoneInfo()`、`zeehoKeepalive()`、`send()`、`sendAvc()`、`finishMedia()`）、`TailingProtocol.java`、`StreamProfile.java`（`isZeeho()`、`adaptiveZeeho()`、`usesNewZeehoMedia()`、`acceptsMediaSize()` 与各预设）、`DeviceCatalog.java`（`tailingCandidate`、`zeehoCandidate`、`matchesZeehoHuName`）、`MirrorSession.runTailing()`、`InstrumentOutput.kt`。这些文件在 #271~#280 里都没有改动。

## 代码在哪

| 内容 | 位置 | 说明 |
|---|---|---|
| 车型配置 | `cluster/vehicle/Vehicles.kt` | 每款车一份 `VehicleProfile`：分辨率、帧率、码率、画面格式、连接方式、方言 |
| 方言 | `cluster/vehicle/PxcVendorDialects.kt` | 5 份完整的 `PxcVendorVariant`，纯数据 |
| 参数定义 | `cluster/protocol/pxc/PxcVendorVariant.kt` | 每个字段的含义 |
| 协议 | `cluster/protocol/pxc/PxcVendorSession.kt` | 按参数走，没有车型判断 |
| 共用骨架 | `cluster/protocol/pxc/PxcSessionBase.kt` | 监听三个端口、唤醒、接入、关闭；亿连分支 `PxcSession` 也用它 |
| JPEG 编码 | `cluster/video/JpegEncoder.kt` | 台铃用；`FrameEncoder.create()` 按 `VideoSpec.codec` 选 H.264 或 JPEG |
| 连接方式 | `LinkSpec.ClusterWifi`（无热点） | 手机加入仪表的 Wi‑Fi 直连组，和亿连 Wi‑Fi 族同一套（`WifiDirectClientLink`） |

## 连接方式

和 CarWithin 一样：仪表进入投屏模式后开 Wi‑Fi 直连组，手机扫描、选中仪表、系统弹窗确认后加入。没有热点方式（CarWithin 的 `apGateway` / `usesNamedAp` 都不含这几款）。
准备提示用 CarWithin 的通用说法「让仪表进入投屏模式」（上游没有这几款专门的提示）。

| 品牌 | 直连设备名（整体匹配，区分大小写） | 来源 |
|---|---|---|
| 台铃 | `TL-DASH-` + 6 位十六进制 | `DeviceCatalog.tailingCandidate` |
| 极核（含钱江赛 450 / 骁 650） | `ZEEHO-` + 6 位十六进制 | `DeviceCatalog.zeehoCandidate` |

连接层核对过直连组主人的 MAC 和名字后，把选中的设备名随路由交给协议层（`ClusterRoute.peerName`），极核的身份核对要用它。

## 握手流程（与亿连分支的区别）

1. 唤醒：连 10930 发 `0x70000010`（`phoneType` Android、`packageName`），**只试一次**；台铃的回包第 4 字段必须为 0。
2. 仪表回连控制 10922（C2P、P2C 两条）、媒体 10921、拉帧 10920。
3. 控制通道：默认**每个请求都回 `cmd+1`**，没见过的命令直接判失败（亿连分支相反：默认不回、只记日志）。`0x103e0` 只回 `0x103e1`，没有 `0x201c0` 授权结果。身份 `0x10010` 要核对 `HUName`。
4. P2C（`0x20000`）建好后按方言打招呼（见下表）。
5. 媒体 `0x10`：核对尺寸；最多等 5 秒身份交换完成；请求第 32 字节起是 Base64 的签名 HUID，必须与本次签出的一致，且用公钥解开要等于 HUID。回包固定 8 字节（encoder + 宽高）。`0x70` 开流回 `0x71`。`0x30` 回 `(5002, 1)`，`0x60` 回 `{"supportFunction":0}`，`0x40` 回空，`0x20`（触摸）不执行，其他回 `0x7f02`。
6. 拉帧：台铃发配套帧 `0x72` 要一帧，回 4 字节长度 + 整张 JPEG；极核发恰好 8 字节 `72 00 00 00 00 00 00 00`，第一帧前先发 8 个 0，之后 4 字节长度 + H.264（不补起始码）。
7. 正常停止时（极核）在 P2C 上发 `0x20590 {"control":0}` 交还控制；出错断开时不发。

## 协议方言（`PxcVendorDialects`）

CarWithin 用 `Transport` 加按宽高判断的 `usesNewZeehoMedia()`（`ZEEHO_TCP` 且 1024×600 / 2048×968 / 1600×770 时为真）区分。MotoDeck 不再按宽高推断，"新一代"直接写在方言里（`extendedControl`）。

| 方言 | CarWithin 对应 | 车型 |
|---|---|---|
| `TAILING_DASH` | `TAILING_TCP` | 台铃 4.3 寸 |
| `ZEEHO_LEGACY` | `ZEEHO_TCP`，1024×480（`usesNewZeehoMedia()` 为假） | 极核 6.2 寸 |
| `ZEEHO_FIXED` | `ZEEHO_TCP`，1024×600 / 2048×968 / 1600×770 | 极核 AE5i Pro、AE4i Pro+、AE6、AE3 / AE3i |
| `ZEEHO_SE_PLUS` | `ZEEHO_SE_PLUS_TCP` | 极核 SE+、钱江赛 450 / 骁 650 |
| `ZEEHO_AE2` | `ZEEHO_AE2_TCP` | 极核 AE2 Pro |

| 参数 | TAILING_DASH | ZEEHO_LEGACY | ZEEHO_FIXED | ZEEHO_SE_PLUS | ZEEHO_AE2 | CarWithin 来源 |
|---|---|---|---|---|---|---|
| `hostPackage` / `identityVersionCode` | `com.xmz28.carwithin` / 7 | 同 | 同 | 同 | 同 | `pxcPackage(context.getPackageName())`、`BuildConfig.VERSION_CODE` |
| `instrumentTagsFrames` | **否**（第 4 字段必须为 0） | 是 | 是 | 是 | 是 | `TailingProtocol.read(in, zeeho())` |
| `identityKeyBits` | 1024 | 1024 | **2048** | 2048 | 2048 | `loadIdentity()`：`usesNewZeehoMedia()` |
| `huName` | 等于 `TL-DASH-V2` | 直连名是 `ZEEHO-` 族，且 HUName 等于直连名或是 `CFDL`+2 位数字+`-`+4 位十六进制 | 同 | 同 | 同 | `handle()` 的 `0x10010`、`matchesZeehoHuName` |
| `requireScreenMirroring` | 否 | 是 | 是 | 是 | 是 | 同上 |
| `supportH264IFrame` | 否 | 是 | 是 | 是 | 是 | `phoneInfo()`：`zeeho()` |
| `supportFunction` / `supportFunctionEx` / `mirrorRequestReconnect` | 128 / 不带 / 否 | 不带 / **1073741952** / 否 | 128 / 不带 / **是** | 同 FIXED | 同 FIXED | `phoneInfo()` |
| `extendedControl` | 否 | 否 | **是** | 是 | 是 | `usesNewZeehoMedia()` 的几处判断 |
| `ackExtensionNotices` | 否 | 否 | 否 | **是** | 否 | `transport()==ZEEHO_SE_PLUS_TCP` |
| `acceptCapabilityMessages` | 否 | 是 | 是 | 是 | 是 | `0x10690/0x10780/0x103e0`：`zeeho()` |
| `reverseGreeting` | `DASHBOARD` | `MIRROR_CONTROL` | `MIRROR_CONTROL_FULL` | 同 FIXED | 同 FIXED | `cmd==0x20000` 的两个分支 |
| `mediaEncoder` | 1 | 2 | 2 | 2 | 2 | `putInt(zeeho()?2:1)` |
| `mediaSize` | 固定，必须等于配置 | 固定，接受 1024×480 / 1024×488，按 1024×480 | 固定，必须等于配置 | 照仪表：64~1920 × 64~1080，横屏，宽高偶数 | 照仪表：240~1920 × 240~1080，向下取偶 | `acceptsMediaSize()`、`adaptiveZeeho()` |
| `pull` | `JPEG` | `H264` | `H264` | `H264` | `H264` | `send()` / `sendAvc()` |
| `releaseControlOnClose` | 否（台铃从不记反向控制通道） | 是 | 是 | 是 | 是 | `finishMedia()` |

`extendedControl` 在上游是同一个判断，这里也不拆：回包 id 照抄请求（否则 0）；就绪还要等 P2C；P2C 建好后控制连接空闲不限时、读到首字节后 5 秒内读完（否则 10 秒读超时）；`0x103b0` 照常回、`0x103a0/0x10470/0x104a0/0x10020` 不回、没见过的命令只记日志（否则都判失败）。

P2C 招呼：

| `reverseGreeting` | 发什么 |
|---|---|
| `DASHBOARD` | 每次 `0x20000` 都发，id 0：`0x20490 {"status":0}`、`0x20020`（显示参数 mode 2）、`0x20030`（mode 1）、`0x20050`、`0x205a0 {"isMaskVisible":false}`；之后每 2 秒重发 `0x20030` |
| `MIRROR_CONTROL` | 只第一次：`0x20590 {"control":1}`（id 0）；之后每 1 秒心跳 `0x70000000`（id 0） |
| `MIRROR_CONTROL_FULL` | 只第一次，id 1~6：`0x204c0 {"state":0,"msg":""}`、`0x20020` mode 2、`0x20030` mode 1、`0x20050`、`0x205a0`、`0x20590 {"control":1}`；之后每 2 秒心跳，id 从 7 递增 |

显示参数 mode 2 报手机竖屏尺寸、旋转 0；mode 1 报手机当前方向的真实尺寸和当前旋转（`Display.getRotation()`），与 CarWithin 一致。

## 身份字段为什么照抄 CarWithin

和亿连 Wi‑Fi 族一样：首次实车出图前，所有发给仪表的字段与 CarWithin 实测时逐字节一致（包名 `com.xmz28.carwithin`、versionCode 7、`phoneOsVersion` 报 SDK 版本号而不是版本名、`bluetoothName` 为空、不带 `appVersionFingerPrint`）。出图后再单独试改成 MotoDeck 自己的。

## 虚拟屏

尺寸 = 仪表分辨率，dpi 按统一规则自动算（横屏仪表最短边 ≥ 720dp，高德横屏）。SE+ / AE2 照仪表报的尺寸编码，握手后虚拟屏就地调整成协商尺寸。台铃 480×272 自动算出 60dpi，恰好是允许的最低值；4.3 寸屏上字会很小，没有实车前不手动改。

## CarWithin 里的状态

| 车型 | CarWithin 标题 | 致谢名单（`SupporterStore.kt`） |
|---|---|---|
| 台铃 4.3 寸 | 「台铃 4.3 寸」，**没有**「实验」标记 | — |
| 极核 6.2 寸 | 「极核 6.2 寸」，**没有**「实验」标记 | 「ANT BMS 容量显示与极核实车测试」（未注明车型） |
| AE5i Pro | 「极核 AE5i Pro 6.2 寸（实验）」 | 「极核 AE5i Pro 6.2 寸档位」 |
| SE+ | 「极核 SE+ 5/5.5 寸（实验）」 | 「极核 SE+ 5/5.5 寸适配」 |
| AE2 Pro | 「极核 AE2 Pro 5 寸（实验）」 | 「极核 AE2 Pro 5 寸适配」 |
| AE4i Pro+ | 「极核 AE4i Pro+ 6.2 寸（实验）」 | 「极核 AE4i Pro+ 6.2 寸适配与实车测试」「极核 AE4i Pro+ 握手修复与 AE6 Pro 车把按键实测」 |
| AE3 / AE3i | 「极核 AE3 / AE3i 5 寸（实验）」 | 「极核 AE3／AE3i 五寸档位与协议验证」 |
| AE6 | 「极核 AE6 系列 6.2 寸（实验）」 | 见 AE4i Pro+ |
| 钱江赛 450 / 骁 650 | 「钱江赛 450／骁 650（实验）」 | — |

台铃 4.3 寸、极核 6.2 寸在 CarWithin 里是正式支持的车型；MotoDeck 还没在实车上跑过，一律标「实验」。

## 验证

- 假仪表回环测试 `PxcVendorLoopbackTest`：5 种方言的唤醒、身份字段、回包 id、P2C 招呼顺序和心跳、媒体尺寸（固定 / 照仪表 / 取偶）、身份回显核对、两种拉帧格式（含只发一次的 8 字节前缀、token 非 0 拒绝）、正常停止交还控制；以及身份不符、尺寸不符、回显不符、未支持的扩展通知时会话失败。
- `VehiclesTest`：移植 CarWithin `ZeehoIdentityTest`、`ProfileTest` 的尺寸用例和别名车型用例；名称规则；画面格式与拉帧格式一致。
- 手机上（无车，2026-12-09，高通 `c2.qti.avc.encoder` 硬件编码器）：编码器自测通过，每项 4 秒。
  - 台铃 JPEG 480×272 质量 80：输出 80 帧，全部是完整 JPEG。
  - 极核 H.264 Baseline 25fps：1600×770（770 不是 16 的倍数）、2048×968（宽 2048）、800×480 都输出 99 帧，其中关键帧 8 个；首帧带 SPS、PPS、IDR。

## 尚未处理

- 未在 MotoDeck 上实车测试。
- 仪表按键 / 触摸回传（媒体 `0x20`）：CarWithin 也不执行。
- 台铃的「逐帧反馈」统计（CarWithin 界面上的 FPS / 反馈次数）没有移植，只在日志里记发送帧数。
