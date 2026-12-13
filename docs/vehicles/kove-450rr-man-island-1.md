# 凯越 450RR 曼岛一代（亿连仪表）

> **2026-12-13 起并入[亿连骑行通用](easyride.md)**：车型列表不再单列这款车，选车页「凯越」下的「亿连骑行通用」写着参考车型；已保存的车自动迁移，绑定的仪表照旧。新做法在这台车上实车通过（[记录](../validation/easyride-450rr.md)）。下面是并入前按 CarWithin 写死的做法（450RR 做法），配置 `Vehicles.KOVE_450RR_MAN_ISLAND_1` 保留为「设置 → 诊断与日志」里的手动入口，也是对照测试的基准。

- 车辆配置：`Vehicles.KOVE_450RR_MAN_ISLAND_1`
- 协议族：PXC（亿连 CarbitLink 的 RV 投屏，TCP）；连接方式：亿连蓝牙配网 + 手机建 5GHz Wi-Fi 直连组
- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 合并后的 `EasyConnBleProtocol.kt`、`EasyConnBleLink.kt`、`TailingConnection.java` 中 `easyConnBle()` 路径、`StreamProfile.kove450RREasyConn()`；实车排查过程见 CarWithin `docs/凯越450RR曼岛一代-适配与试错记录.md`（作者在小米 17 Pro 上实车验证通过）
- MotoDeck 状态：**实车测试通过（2026-12-09，用户在自己的车上测）**，详见下方「实车测试」。协议收发字节按 CarWithin 实车通过的版本逐项保留，未做改动；2026-12-09 起车型状态为「实车验证通过」（`Status.VERIFIED`），列表里不再标「实验」

## 仪表与连接

| 项 | 值 | 说明 |
|---|---|---|
| 蓝牙广播名 | `KY` 开头（如 `KY055D46`） | 扫描时也接受广播了亿连服务 UUID 的设备 |
| 蓝牙服务 / 特征值 | `00006967-…` / `0000b362-d6d8-c7ec-bdf0-eab1bfc6bcbc` | 亿连 BTP 帧：`0x24 cmd len payload xor 0x0A`，按 20 字节分包写 |
| 配网流程 | `0x30` 握手 → `0x59` → `0x50` 建网（`-1` 每 600ms 重试，`2` = 手机建组）→ `0x52` 下发热点名和密码 → `0x53` 仪表 IP | |
| Wi-Fi 拓扑 | 手机为 5GHz Wi-Fi 直连组主（`p2p0`，通常 `192.168.49.1`），仪表连入 | 不调 `Network.bindSocket()`：Android 16+ 上 `p2p0` 是本地网络，普通 App 绑定会 `EPERM`，直接按本地地址绑定走内核路由 |
| 画面 | 640×352，30fps，4194304 bps，H.264 Baseline | 以仪表在媒体协商里报的尺寸为准 |
| 界面字段 | 仪表尺寸未填（不确定，列表里不显示寸数）；`clusterInput = false`（仪表不能操作，只看）；重连退避用默认 1/2/4/8 秒、最多 5 次（未实车验证仪表是否接受重新握手） | 连接方式显示为「蓝牙 + Wi‑Fi 直连」，准备提示「在仪表上打开「连接设置 → WIFI连接」页面」（由亿连蓝牙连接方式给出，所有用这种连接的车共用） |
| 虚拟屏 | 640×352 / 78dpi（按统一规则自动算，未手动指定） | 与仪表分辨率相同，不缩放；sw = 722dp，高德配合兼容开关为平板式横屏布局；原自动值 93dpi（sw 605dp）下新启动的高德会竖屏（白皮书 6.2 的 2026-12-09 晚复测）。CarWithin 用 1280×704 画布再缩放 |

## PXC 参数（`PxcVariant`）

协议层只认这些参数。下表左列是 CarWithin 里控制该行为的判断，右列是这款车的取值。

| 参数 | 本车取值 | CarWithin 中的来源 | 为什么 |
|---|---|---|---|
| `wakePort` / `controlPort` / `mediaPort` / `videoPort` | 10930 / 10922 / 10921 / 10920 | `videoPort()`、`mediaPort()`（非升仕 150D） | 亿连默认端口 |
| `hostPackage` | `net.easyconn.carman.easyride` | `pxcPackage()` 的 `easyConnBle()` 分支 | 仪表只接受亿连骑行的包名 |
| `wakePhoneType` | `Android` | 唤醒包 `phoneType` | |
| `wakeAttempts` / `wakeRetryDelayMs` | 4 / 1200 | `start()` 中 `profile.easyConn()` 的重试 | 仪表连上热点后 10930 不一定马上就绪 |
| `identityKeyBits` | 1024（HUID 最长 117 字节） | `loadIdentity()`：`easyConn() && !easyConnBle()` 才用 2048 | 实车日志：RSA-1024 PKCS1 签 HUID |
| `identityVersionCode` / `identityFingerprint` | 100 / `1.0.0` | `easyRideLike` | 模仿亿连骑行 |
| `echoSupportFunction` | 是 | `easyRideLike ? info.optInt("supportFunction")` | 回显仪表的 `supportFunction` |
| `supportFunctionEx` | 0 | `if (profile.easyConnBle()) put("supportFunctionEx",0)` | 实车需要 |
| `identityBluetoothName` | `CarWithin` | 固定值 | 首次实车前保持与 CarWithin 实测字节一致；出图后再单独测改成 `MotoDeck` |
| `serialClientSet` | 空字符串 | `clientSet=(hondaWake()||easyConnBle())?"":"easy_conn"` | 亿连骑行 `onlinecheck` 返回空 `setInfo`（适配记录第 3 条） |
| `serialResultOverReverseControl` | 是 | `0x103e0` 分支里 `easyConnBle()` 走 P2C | 发在 C2P 上仪表不认（适配记录第 3 条） |
| `sendDisplayOnReverseReady` | 是 | `0x20000` 分支 `easyConnBle()` 发 `0x20020` | 实车需要 |
| `reverseKeepaliveMs` | 2000 | `easyConnP2cKeepalive` | 不发则仪表 10 秒空闲断流（适配记录第 4 条） |
| `replyExtendedNotifications` | 是 | `0x10040/0x10430/0x103b0/0x104a0/0x10630` 的判断含 `easyConnBle()` | 回 `cmd+1` |
| `timeSyncWithDateTime` | 是 | `0x10450` 判断含 `easyConnBle()` | 回 `time`、`currentTime`、`currentTimeZone`、`dateTime` |
| `replyUnknownRequests` | 是 | `default` 分支含 `easyConnBle()` | 除奇数命令、`0x8…`/`0x6…` 高位与固定排除列表外都回 `cmd+1` |
| `mediaReplyEncoder` | 3 | `0x10` 媒体协商里 `putInt(0,3)` | 仪表报 `wantEncoder=2`，必须回 3 |
| `keepMediaReplyTrailingByte` | 是 | `(!hondaTft()&&!easyConnBle())||response[8]==0` | 第 9 字节非 0 时保留 9 字节回包 |
| `switchFrontAfterMediaConfig` / `switchFrontAfterFirstFrame` | 是 / 是 | `0x10` 回包后、首帧后发 `0x201d0` | 实车需要两次 `SWITCH_FRONT`（适配记录第 3 条） |

## 实车测试

2026-12-09 晚，用户在自己的 450RR 曼岛一代上实测，反馈「实测通过」。验证记录见 [m2-real-bike-450rr.md](../validation/m2-real-bike-450rr.md)。日志取自手机上 App 的 `files/motodeck.log`（经 Tailscale 远程 adb 读取），手机为小米 17 Pro，仪表蓝牙名 `KY055D46`，仪表识别为 `CARBITJ60666F37376`。

| 时间 | 过程 | 结果 |
|---|---|---|
| 21:23:34 | 蓝牙握手 → `0x50` 第 1 次 `-1`、第 2 次 `2` → 建 5GHz 组 → `0x53` 回报仪表 IP → 10930 唤醒一次成功 → 媒体协商 640×352、`encoder=3` → `0x70` 开流 | 约 9 秒出首帧（首帧带 SPS），投约 7 秒后「投屏已结束」：会话是被停止的，不是出错（这句只在收到停止请求时出现），随后虚拟屏关闭又重建 |
| 21:24:30 | 同上 | 约 10 秒出画面，稳定投屏约 70 秒，平均约 20 帧/秒（配置 30fps，仪表逐帧拉取）；仪表约每 15 秒发一次 `0x10430`，P2C 心跳正常 |

- 第二次在 21:25:51 结束：蓝牙断开（`status=8`）与画面读取超时同时发生，之后 10930 一直连不上（部分为 `EHOSTUNREACH`），按 1/2/4/8/8 秒退避重新握手 5 次后放弃，虚拟屏保留。用户确认是测完后自己熄火，属于正常结束。
- 因此「仪表断开后能否重新握手」仍未验证：这次重试时仪表已不可达。
- 高德在 640×352 / 78dpi 虚拟屏上横屏布局，用户未反馈画面问题。

## 尚未处理

- 仪表按键 / 触摸回传：CarWithin 也未实现，M3 再看。
- 投屏中途仪表断开后的重新握手（见上方「实车测试」）。
- `identityBluetoothName` 改成 `MotoDeck` 是否被仪表接受，未测。
