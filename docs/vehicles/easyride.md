# 亿连骑行通用（实验）

在「添加车辆 → 通用仪表」里选「亿连骑行通用」，适用于用亿连骑行 App（`net.easyconn.carman.easyride`）投屏的仪表。

- 车辆配置：`Vehicles.EASYRIDE`；协议：`ProtocolSpec.EasyRide` → `protocol/pxc/EasyRideSession.kt`、`EasyRideReplies.kt`
- 协议族：PXC（亿连 CarbitLink 的 RV 投屏）。监听、唤醒、帧格式与 [450RR 曼岛一代](kove-450rr-man-island-1.md) 共用 `PxcSessionBase` / `PxcFraming`
- 来源：投屏协议对照亿连骑行 5.3.0（versionCode 39），连接部分对照 5.4.1（versionCode 42）；只对比行为，没有使用其代码
- 状态：**实验**。在 450RR 曼岛一代上按默认做法实车投屏正常（[验证记录](../validation/easyride-450rr.md)）；其他仪表、其他连接方式没有实车验证
- 2026-12-13 起，凯越 450RR 曼岛一代、450R 24 款（亿连仪表）并入本档，2026-12-30 起 450RR 高性能版也并入，车型列表不再单列，见下方「适用车型」。亿连 Wi‑Fi 族其余 21 款仍按原来的车型配置走

## 适用车型

亿连骑行没有公开的车型清单，安装包里也没有：它不按车型判断，只核对仪表握手时报的 `flavor`。

### 选车页的入口

和思骑出行通用一样，「通用仪表」下是本档本身，品牌下放写明车型的快捷入口，选哪个都是同一份配置（`VehicleCatalog`）：

| 品牌 | 参考车型 | 依据 |
|---|---|---|
| 凯越 | 450RR 曼岛一代、450RR 高性能版、450R 24 款（亿连仪表，蓝牙名 KY 开头） | 450RR 高性能版：车友反馈官方软件是亿连骑行，旧版卡在蓝牙握手；2026-12-30 车友反馈已连上（没有拿到日志，所用版本、连接方式、画面和投屏时长待确认）（[说明](kove-450rr-hp.md)）；450RR 曼岛一代：用户实车，仪表报 `flavor=50`（[记录](../validation/easyride-450rr.md)）；450R 24 款：车友用 450RR 做法实车通过（[记录](../validation/kove-450r-2024-rider.md)），**本档的默认做法在这款车上没有实车验证** |

450RR 曼岛一代和 450R 24 款并入前是单独的车型（[450RR 曼岛一代](kove-450rr-man-island-1.md)、[450R 24 款](kove-450r-2024.md)）。已保存的车读取时自动迁移到本档（`Vehicles.currentId`），绑定的蓝牙仪表照旧。原来的 450RR 做法保留在「设置 → 诊断与日志」的手动入口，本档连不上时可以用它对照。

暂不放入口的：

- 银钢「智能互联仪表」：厂商说明书写的是用亿连骑行扫仪表二维码连 Wi‑Fi。扫码连接已经做了，等有人实车试过再放入口，现在可以从「通用仪表」里的本档连。
- 赛科龙 RT150E：仪表接受亿连骑行的包名，但它是仪表自己开 Wi‑Fi（[车型说明](zongshen-rt150e.md)）。本档已能扫码连仪表热点，但没在这款车上试过，继续用原车型配置。
- 钛极未界 150 等：只有车友视频标题，连法不明。

### 怎么判断一块亿连仪表适不适合本档

亿连骑行连上仪表后，用仪表报的 `flavor` 核对自己的包名，不符就断开。`flavor` 是亿连分给每个宿主 App 的编号，由仪表固件决定，与车型名无关。按亿连骑行 5.3.0 的对照表（只列两轮车相关，品牌是按包名推断）：

| flavor | 宿主 App | 推断的品牌 |
|---|---|---|
| **50** | 亿连骑行 `net.easyconn.carman.easyride`（钱江的燃油摩托 App 在渠道 default / 9975 时也认 50） | **本档** |
| 51 | `net.easyconn.easyride.wws` | 亿连骑行海外版 |
| 48 / 49 | `net.easyconn.carman.motofun` / `net.easyconn.motofun.wws` | 摩托范 |
| 52 | `net.easyconn.carman.guangyang` | 光阳 |
| 65536 / 65537 / 65540 | `com.lxt.cfmoto` / `com.cfmoto` / `com.cfmoto.cfmotointernational` | 春风 |
| 65541 | `com.cfmoto.zeeho` | 极核 |
| 65538 / 65545 | `com.cmcciot.lifanmoto` / `com.lifan.pfmoto` | 力帆 |
| 65539 | `com.qianjiang.ranyoumotorcycle` | 钱江 |
| 65546 | `com.gwm.motorcycle` | 长城摩托 |
| 65550 | `com.yadea.smartmotoen` | 雅迪 |
| 65553 | `com.segway.orv` | 赛格威 |
| 65554 / 65556 | `com.jczy.cyclone` / `com.jczy.senlan` | 赛科龙 / 森蓝 |
| 65555 | `com.zhiche.kovemoto` | 凯越自家 App |
| 65561 | `tayo.com.ZontesIntelligence` | 升仕 |
| 65569 | `com.benda.motor` | 奔达 |

连接日志里「仪表已识别 …；channel=…，flavor=…」一行写着仪表报的值：

- `flavor=50`：亿连骑行的仪表，用本档。
- 其他值：官方亿连骑行会断开。MotoDeck 只记录不断开，所以本档也许能连，但这些品牌 App 的协议细节不一定和亿连骑行相同，先找有没有对应品牌的车型配置（如[亿连 Wi‑Fi 族](easyconn-family.md)、[PXC 厂商分支](pxc-vendor-family.md)）。

亿连骑行另按渠道号给十来个仪表定了 dpi（渠道和车型的对应在亿连服务器上，包里查不到），MotoDeck 的 dpi 按自己的规则（见下方「与亿连骑行的已知差异」）。

公开资料（2026-12-13 查）：应用商店介绍和亿连官网都没有车型表；官网称 60 多个两轮品牌在用亿连的互联产品，但没有名单，而且很多品牌用的是亿连 SDK 加自家 App（春风、极核、九号、雅迪、台铃等），不是亿连骑行。能明确对上亿连骑行的只有银钢智能互联仪表（厂商说明书）和凯越 450RR 曼岛一代（实车）。

## 和按车型的亿连档有什么不同

按车型的亿连档照 CarWithin 写死了每款车的方言（[easyconn-family.md](easyconn-family.md)）。亿连骑行自己不按车型区分：所有仪表走同一套代码，回包按仪表在握手里报的字段决定。这一档照亿连骑行的做法，不再按车型选方言。

## 逐项对照（亿连骑行 5.3.0 → 本档默认；450RR 做法可切换）

「亿连骑行」一列都是读亿连骑行 5.3.0 的代码得出的行为，没有实车抓包。「450RR」一列是 450RR 曼岛一代车型配置的做法（CarWithin 实测，MotoDeck 实车验证过）。

| 项 | 亿连骑行 / 本档默认 | 450RR | 切换项 |
|---|---|---|---|
| 唤醒 `0x70000010` | `phoneType=Android`，`packageName` 为亿连骑行包名；最多 5 次、间隔 500 ms，仪表先回连就不再唤醒。扫码和局域网发现另有次数和间隔（直连 10 次、热点 5 次，间隔 1 秒），mDNS 公布了端口就用它 | 同包名，4 次 / 1200 ms | `replies` |
| 身份回包 `0x10011` | `versionCode` 39，指纹 `V:5.3.0(39)-…-ONLINE`，`phoneOsVersion` 报 SDK 版本号，蓝牙名 `MotoDeck`，RSA‑1024 | 版本 100、指纹 `1.0.0`、报系统版本名、蓝牙名 `CarWithin` | `identity` |
| 能力字段 | 仪表报了 `supportFunctionEx` 就只回 `supportFunctionEx = 0xFFBFFFDF & 仪表值`；否则只回显 `supportFunction`（没报为 0） | 回显 `supportFunction`，另加 `supportFunctionEx=0` | `capability` |
| 授权 `0x103e0` | C2P 回 `0x103e1`；结果走 P2C `0x201c0`（P2C 未就绪时等它就绪再发） | 同 | — |
| 授权结果内容 | 亿连骑行会拿仪表 id 去亿连服务器校验。**MotoDeck 不连亿连服务器**，默认按「校验通过」的样子回（`errCode 0`，`client_set` 空）；也可切成「手机没网」的样子（`errCode -100`） | `errCode 0`，`client_set` 空 | `serial` |
| 时间同步 `0x10450` | 回 `time / currentTime / currentTimeZone`；仪表报 `supportSyncCorrectTime=true` 才带 `dateTime`（渠道 21312 / 21313 用 `dd:MM:yyyy`，其余 `dd.MM.yyyy`） | 总带 `dateTime` | `replies` |
| 其他请求 | 亿连骑行处理的约 60 个请求回空的 `cmd+1`；不认识的回「不支持」`0x80000010`；奇数命令丢弃 | 除排除列表（`0x10200`、`0x10600`、`0x102b0`、`0x40010`、`0x30020`~`0x30040`、`0x60xxxxxx`）外都回 `cmd+1` | `replies` |
| P2C 就绪 | 回 `0x20001`，发 `0x20020` 前台状态（mode 2，竖屏尺寸，旋转 0） | 同 | — |
| SWITCH_FRONT `0x201d0` | 亿连骑行没有固定时机：在首次请求权限、开始镜像、切换页面、按键、语音等事件里发，只有仪表报 `flavor=3` 时固定在连上时发。MotoDeck 没有这些事件，默认 P2C 就绪后发一次（`ON_CONNECT`）；`FLAVOR3_ONLY` 只照固定的那一条 | 媒体协商后、首帧后各发一次 | `switchFront` |
| P2C 心跳 | 空闲每 2 秒一次：第 1、8、15…次发命令 0 探测（仪表回「不支持」），其余发 `0x70000000` | 每 2 秒 `0x70000000` | `probe` |
| 媒体协商 `0x10` | encoder 照仪表要求（0 视为 1；1 / 2 / 4 原样；其他回 0） | **固定 3** | `encoder` |
| 画面尺寸 | 各边余数大于 8 进到下一个 16 的倍数，否则舍去；面积超过上限按比例缩（亿连骑行看编码质量和手机屏幕，MotoDeck 统一按 1920×1080） | 宽取偶数、高向上取偶数 | `geometry` |
| 媒体回包长度 | 请求第 30 字节非 0 才回 9 字节 | 同 | — |
| 身份回显 | 媒体请求 32 字节后带了签名 HUID 就校验，不符回 `VerifyFail`（32515） | 不校验 | `echoCheck` |
| 版本查询 `0x30` | 回 `5002, 1` | 回 `3, 1` | `replies` |
| 扩展配置 `0x60` | 回显仪表的 `supportFunction`（带了可视区域时附 `{"state":0}`）；第 0 位为 1 时之后每帧后附 8 字节时间戳 | 回 `{"state":0}`，不带时间戳 | `replies` |
| 媒体通道其他命令 | 回「不支持」（32514） | 不回 | `replies` |
| 拉帧 `0x72` | 小端 4 字节长度 + 帧 | 同 | — |

身份回包里的蓝牙名：亿连骑行报手机的系统蓝牙名，那通常含有机主名字，MotoDeck 固定报 `MotoDeck`。

`EasyRideOptions.KOVE`（Debug 命令 `preset kove`）把上表全部切到 450RR 一列，发给仪表的报文与 450RR 曼岛一代车型配置逐字节相同（`EasyRideKoveParityTest`）。

### 读代码时没有完全确认的地方

- 身份回包：亿连骑行组回包时还会合并调用方传进来的额外字段，这里没有追全，表里只列了固定字段。
- `0x10600`（仪表自定义协议）：按「注册过的请求回空 `cmd+1`」处理，具体回包内容没有逐行确认。
- 身份回显：「媒体请求没带签名 HUID 时照常放行」是推断；亿连骑行在控制通道已连上时可能也会校验。实车上如果默认做法回了 `VerifyFail`，先用 `--ez echoCheck false` 排除。

## 实车对照（Debug 版）

默认全按亿连骑行。如果仪表不出画面，可以在电脑上用 adb 逐项切回 450RR 做法，找出是哪一项（下一次连接生效）：

```bash
# 全部按 450RR 做法 / 全部按亿连骑行 / 恢复车型默认
adb shell am broadcast -n dev.motodeck.debug/dev.motodeck.debug.DebugCommandReceiver -a dev.motodeck.debug.EASYRIDE --es preset kove
adb shell am broadcast -n dev.motodeck.debug/dev.motodeck.debug.DebugCommandReceiver -a dev.motodeck.debug.EASYRIDE --es preset official
adb shell am broadcast -n dev.motodeck.debug/dev.motodeck.debug.DebugCommandReceiver -a dev.motodeck.debug.EASYRIDE --es preset clear
# 只改一项，例如 encoder 固定 3
adb shell am broadcast -n dev.motodeck.debug/dev.motodeck.debug.DebugCommandReceiver -a dev.motodeck.debug.EASYRIDE --es encoder FIXED_3
```

可切换项：`encoder`（ECHO / FIXED_3）、`switchFront`（ON_CONNECT / FLAVOR3_ONLY / KOVE_TWICE / NONE）、`geometry`（ROUND16 / EVEN）、`replies`（OFFICIAL / KOVE）、`identity`（OFFICIAL / KOVE）、`capability`（OFFICIAL / KOVE）、`serial`（ONLINE_OK / OFFLINE）、`probe`（true / false）、`echoCheck`（true / false）。每次连接开头的日志写着本次用的做法；身份交换后记下仪表报的 `channel`、`flavor`、`supportFunction` 等字段，媒体协商记下仪表要的尺寸、encoder 和扩展标记。

## 连接方式

对照的是亿连骑行 5.4.1（versionCode 42）的行为。**除了「蓝牙配网、`0x50` 回 2」这一条在 450RR 曼岛一代上实车用过（那次是改动前的写法），本节其余内容只跑过单元测试或只编译通过，没有实车验证。**

### 先扫码，蓝牙是第二个入口

亿连骑行的连接页默认打开扫码，蓝牙是旁边的另一个标签。本档照做：添加车辆或重新绑定时直接打开相机，仪表没有二维码时点「用蓝牙连接」。保存过的车辆按记住的方式直连，不用再扫。

二维码是一个网址，参数里写着怎么连，MotoDeck 只在手机上解析、不访问它（`EasyConnQr`）：

| 二维码内容 | 做法 |
|---|---|
| `action` 含 512，带 `ssid` / `pwd` / `ip` | 请求系统连上仪表热点（`EasyConnApLink`）。仪表地址依次取码里的 `ip`、热点里 mDNS 找到的、网关 |
| `action` 含 2 或 8，或是老码（`wifi`、空、0），带 `name` | 按设备名找仪表，走 Wi‑Fi 直连（`EasyConnP2pLink`），谁当组主由系统协商。手机当组主时，仪表地址依次取码里的 `ip`、系统给的（Android 15 起）、mDNS 找到的 |
| `action` 只有 128，带 `bm` | 转到蓝牙配网，扫到这个地址就连。亿连骑行的扫码页不处理这种码，是别的页面在用 |
| `action=wifi`，没有 `name`、只有热点名和密码 | 提示这是给 iPhone 的码，请在仪表上切换 |
| 其他 | 提示不支持 |

热点密码用系统密钥库加密后随车辆保存；不勾选「记住」时只在这次用，下次连接改用手机当前连着的仪表热点，或者重新扫码。

### 蓝牙配网

`EasyConnBleLink`，顺序和亿连骑行一致：

1. **扫描**：认亿连服务（`b360`、`6967`）、名字含 CARBIT / EASYCONN 或以 KY 开头的设备。`fff0`、`2902` 很多别的设备也用，只列出来、不自动连。找不到时用「显示附近全部设备」。
2. **选通道**：`b364` 一个特征收发（内容要编码）→ `b364` 收、`b363` 写 → `b362` 一个特征收发。都不符合时，任何服务里有 `b362` 就用（MotoDeck 以前的做法）。
3. **握手**：通知启用 1 秒后发 `0x30`；连接阶段断开最多重连 3 次；仪表要求加密时先配对。写入默认要仪表确认。6 秒没有回应再发一次，仪表支持时改用不确认的写法（450RR 实车验证时用的写法），仍没有回应就提示改用扫码。
4. **握手回应**：`0x59` 和老的 `0x30` JSON 都认，按其中的能力位决定 `0x52` 带不带手机 IP。0.1.0-preview.15 及以前只认 `0x59`，回 `0x30` 的仪表会一直停在「正在与仪表蓝牙握手」直到超时（车友的一块凯越 450RR 高性能版仪表就是这样，回应 118 字节，2026-12-30）。没有声明建网能力的仪表，亿连骑行不会请求建网；MotoDeck 试一次，10 秒没有回应就提示改用扫码。回 `0x58` 的仪表蓝牙只收导航信息，没有建网能力，亿连骑行也不用它投屏，所以提示改用扫码。
5. **建网 `0x50`**：

| 仪表回 | 做法 |
|---|---|
| -2 | 仪表拒绝，提示在仪表上允许 |
| -1 | 没准备好，600 ms 后再问 |
| 0 | 已在同一个局域网：用 mDNS（`_EasyConn._tcp`）找 12 秒，找不到改由手机建网 |
| 1 | 加入仪表给出的 Wi‑Fi 直连设备（`mode` 8）；其他 `mode` 亿连骑行也不处理，提示改用扫码 |
| 2 | 手机建 5GHz 直连组；仪表指定了频率（`phoneApFrequency`）就用那个频率，建不了退回 5GHz、再退回系统默认 |

仪表问时间（`0x01`、`0x55`）时照答；`0x01` 亿连骑行只加标准时区偏移，MotoDeck 把夏令时也算上（国内没有区别）。仪表要许可结果时回 `0x60` = 0：亿连骑行在线校验通过、或没法联网校验时都发这个值，MotoDeck 不连亿连服务器。

连不上时，日志里有仪表的服务和特征编号、选中的通道、收到多少数据，可以据此判断仪表走的是哪一种。

**手机 Wi‑Fi 关着时**：直连组要求 Wi‑Fi 开着（不需要连上网络），关着时系统会拒绝建组。

- 亿连骑行 5.3.0：蓝牙握手后，仪表要求手机建网时才检查。没开就弹窗「请开启手机wifi后再使用」，点「打开」在 Android 10 及以上弹出系统的 Wi‑Fi 面板；收到 Wi‑Fi 已打开的广播后收起弹窗，等 3 秒继续建网。
- MotoDeck：弹窗、系统面板和等 3 秒继续的做法相同，区别是**连蓝牙之前就检查**，免得先建好虚拟屏、打开地图才发现连不了。从通知栏重新连接时没有界面可弹窗，到建组这一步直接以「请开启手机 Wi‑Fi 后再使用」结束，不再反复请求。
- 亿连的扫码和蓝牙配网都先检查（`ClusterLinks.needsWifiOn`）。状态：单元测试通过，未上实车。

还没有做的：沿用手机已经开好的个人热点、iPhone 用的二维码。

## 与亿连骑行的已知差异

- 不连亿连服务器：授权结果按固定样子回（见上表），`client_set` 不是服务器给的值。
- 定位、天气、网络状态这类请求只回空的 `cmd+1`，不提供数据。
- 亿连骑行会按仪表报的 `flavor` 核对自己的包名，不符就断开；MotoDeck 只记录，不断开。
- 首次连接新仪表时亿连骑行会请用户授权；MotoDeck 不弹。
- 虚拟屏 dpi 仍按 MotoDeck 的统一规则（白皮书 13.5），不按亿连骑行的 dpi 表。

## 验证

- 单元测试：`EasyRideRepliesTest`（尺寸、encoder、时间、扩展配置），`EasyRideLoopbackTest`（假仪表分别跑默认做法、450RR 做法，以及 flavor=3、supportFunctionEx、手机没网、身份回显不符等分支），`EasyRideKoveParityTest`（450RR 做法与 450RR 车型配置逐字节相同）。
- 连接部分的单元测试：`EasyConnBleChannelTest`（选通道、编码结果与官方一致）、`EasyConnBleFramesTest`（握手回应、建网状态、时间和许可帧）、`EasyConnQrTest`（二维码、加密保存、局域网名称和网段）。Wi‑Fi 直连、连仪表热点、mDNS、蓝牙配对和重试都要真机和真仪表，**没有测过**。
- 实车：2026-12-13 在 450RR 曼岛一代上按默认做法（全部按亿连骑行）连了两次，各稳定投屏约 15、10 分钟，约 20 帧/秒，画面正常，不需要切回任何一项 450RR 做法，见 [easyride-450rr.md](../validation/easyride-450rr.md)。各切换项、扫码等其他连接方式和其他仪表都没有实车验证。
