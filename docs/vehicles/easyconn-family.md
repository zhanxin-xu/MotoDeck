# 亿连 Wi‑Fi 族（仪表自己开 Wi‑Fi 的亿连车型）

这一族车的仪表跑亿连（CarbitLink）的 RV 投屏，和 [凯越 450RR 曼岛一代（亿连仪表）](kove-450rr-man-island-1.md) 是同一个 PXC 协议族；区别是**仪表自己开 Wi‑Fi**，手机去连它，不用蓝牙配网。本页写这一族共用的连接方式和协议方言，各车的适配说明只写自己的取值和差异。

- 来源：CarWithin（xmz28，AGPL-3.0）上游 `4e2ebf2` + #271~#280 合并后的 `InstrumentOutput.kt`（`InstrumentModel`）、`StreamProfile.java`、`TailingConnection.java` 的亿连路径（`easyConn()` 为真的分支）、`P2pController.java`、`Target.java`、`ProjectionService.connectInstrumentAp()`。其中只有 `ProjectionService.kt` 在 #271~#280 里有改动（停播时释放蓝牙连接、预览解码器尺寸），与 `connectInstrumentAp()` 无关；其余文件与 `4e2ebf2` 相同。
- MotoDeck 状态：**全部已移植，待实车测试**，列表里标「实验」。CarWithin 里这些车型也都标「实验」；它的致谢名单（`SupporterStore.kt`）记有本田 NS150LA、NS150GX 的「适配与实车测试」，NS125LA 的实车测试注明是 iOS 版，春风 5/6.2 寸、800MT-X、赛科龙 RT150E 只记了适配，其余车型没有单独记录。各车说明里写了各自的记录。
- 编码：H.264 level 与 CarWithin `StreamProfile.avcLevel()` 同一算法（按协商尺寸算）；在手机上用 448×736、480×720、1600×700、896×768 跑过硬件编码自检，首帧含 SPS/PPS/IDR。
- 验证：协议只有单元测试。`PxcDialectLoopbackTest` 用假仪表按 CarWithin 各分支的收发顺序跑完每种方言的握手和拉帧，`PxcRepliesTest` 原样保留了 CarWithin 的媒体协商、时间同步、升仕 150D 回显用例的期望字节，`VehiclesTest` 检查名称规则和各车画布。

## 代码在哪

| 内容 | 位置 | 说明 |
|---|---|---|
| 车型配置 | `cluster/vehicle/Vehicles.kt` | 每款车一份 `VehicleProfile`，只填分辨率、帧率、码率、连接方式和方言 |
| 方言 | `cluster/vehicle/EasyConnDialects.kt` | 每种方言一份完整的 `PxcVariant`，纯数据 |
| 连接方式 | `cluster/vehicle/VehicleProfile.kt` 的 `LinkSpec.ClusterWifi` | 直连设备名规则 + 可选的热点 |
| 加入仪表的 Wi‑Fi 直连组 | `cluster/link/WifiDirectClientLink.kt` | 移植自 `P2pController.java` |
| 连仪表热点 | `cluster/link/ClusterHotspotLink.kt` | 移植自 `connectInstrumentAp()` |
| 协议 | `cluster/protocol/pxc/PxcSession.kt`、`PxcReplies.kt` | 和 450RR 共用，按 `PxcVariant` 参数走，没有车型名判断 |

## 连接方式（`LinkSpec.ClusterWifi`）

**加入仪表的 Wi‑Fi 直连组（默认）**：仪表是 Wi‑Fi 直连组主，手机作为成员加入。

1. 添加车辆时扫描附近的直连设备，按车型的设备名规则过滤。只认出一块就直接连，认出多块让用户选。连接页有「找不到？显示附近全部设备」，对应 CarWithin 的「显示全部 P2P 设备」开关。
2. 连接请求用 PBC、组主意愿 0（让仪表当组主），手机上会弹系统确认框。
3. 组建好后要核对组主：设备地址相同，并且设备名或组名与所选仪表相同，才交出路由，否则报「组主不是所选仪表」。
4. 路由是直连组接口的本机 IPv4 → 组主 IPv4，不调 `Network.bindSocket()`（直连组走系统的本地网络路由表，见 `ClusterRoute`）。
5. 保存的车辆记住设备地址和设备名，下次直连，不扫描。CarWithin 的超时都保留：找目标 10 秒（每 800ms 查一次），整体 30 秒。
6. 断开时退出直连组。
7. 手机还在别的直连组里时，会先退出再找仪表。CarWithin 自动重连时会直接报错，手动连接时才退出旧组；MotoDeck 的连接都由用户点击发起，所以统一按手动连接处理。

**连仪表热点（部分车型）**：用户先在系统 Wi‑Fi 里连上仪表热点，再在连接页点「用热点连接」。选网规则保留了 CarWithin 的做法：

1. 只看 Wi‑Fi 网络，并且这个网络要有默认路由。
2. 车型配置了网关时，网关必须相同（升仕 150D 是 `192.168.13.1`）。
3. 只能有一个候选网络。

选中后，协议层主动连出的 socket 都**绑定到这个网络**。仪表热点不能上网，系统一般不会把它当默认网络。

与 CarWithin 的差异：**不读热点名（SSID）**。

- CarWithin 对春风、本田、赛科龙会读 SSID，并按名称规则核对。Android 上读 SSID 必须有精确定位权限，MotoDeck 的「附近设备」权限声明了不用于定位，所以不申请定位权限。
- 后果：这几款车也只按「当前只连着一个 Wi‑Fi、并且有默认路由」来认热点。如果手机连的是别的 Wi‑Fi，会连到那个网络的网关上；唤醒失败后报错，不会出别的问题。
- 热点名规则只写在连接页提示里（`Hotspot.ssidHint`）。
- 热点方式没有能稳定读到的设备标识，保存车辆时用「热点:车型 id」作标识（`ClusterDevice.hotspot`），所以同一车型只能记一台用热点连接的车。

哪些车型支持热点，和 CarWithin 的 `supportsAp` 一致：春风全系、本田全系、赛科龙 RT150E（CarWithin 的 `usesNamedAp`），以及升仕 150D（CarWithin 的 `apGateway`）。

**设备名规则**（CarWithin `InstrumentModel.matches()`，不区分大小写；春风、本田、赛科龙的规则同时用于直连设备名和热点名）：

| 车型 | 规则 |
|---|---|
| 本田 NS150LA（新大洲本田）、本田 NS150GX | `DIRECT-go-SDH-` 开头 |
| 本田 NS125LA | `DIRECT-LA-` 开头 |
| 本田 NWG150 | `(DIRECT-go-)NWG150-` + 6 位字母数字（实车观察：直连设备名没有 `DIRECT-go-` 前缀，热点名有） |
| 赛科龙 RT150E | `ZS_` 开头 |
| 春风全系 | `(DIRECT-)CFMOTO-` 或 `CFMOTO_` + 字母数字 |
| 贝纳利、无极、升仕、钱江、凯越 450RR 高性能版 | 没有规则：CarWithin 里这些车型的 `matches()` 返回 false，要打开「显示全部 P2P 设备」才能选。MotoDeck 对这些车型直接列出附近全部设备，由用户选，不自动连 |

## 协议方言（`EasyConnDialects`）

CarWithin 用 `StreamProfile.Transport` 加 `hondaWake()`、`hondaTft()`、`cfmoto800Mtx()`、`zontes150D()` 几个判断区分这一族。MotoDeck 把每种判断组合展开成一份完整的 `PxcVariant`：

| 方言 | CarWithin 对应 | 车型 |
|---|---|---|
| `GENERIC` | `EASYCONN_TCP` | 春风（800MT-X 除外）、贝纳利、无极、升仕 368E/368G/703RR、钱江 SRT550、凯越 450RR 高性能版 |
| `SUNDIRO_HONDA_LA` | `NS150LA_TCP`（`hondaWake()`） | 本田 NS150LA（新大洲本田）、本田 NWG150 |
| `SUNDIRO_HONDA_GX` | `NS150GX_TCP`（`hondaWake()`） | 本田 NS150GX |
| `EASYRIDE_TFT` | `NS125LA_TCP`、`RT150E_TCP`（`hondaTft()`） | 本田 NS125LA、赛科龙 RT150E（包名按车型填） |
| `CFMOTO_MTX` | `CFMOTO_800MTX_TCP`（`cfmoto800Mtx()`） | 春风 800MT-X |
| `ZONTES_150D` | `ZONTES_150D_TCP`（`zontes150D()`） | 升仕 150D |

逐项取值。左列是 `PxcVariant` 参数，「来源」是 CarWithin 里决定它的判断；「450RR」列是蓝牙配网那一支（`easyConnBle()`），用来对照：

| 参数 | GENERIC | HONDA_LA | HONDA_GX | EASYRIDE_TFT | CFMOTO_MTX | ZONTES_150D | 450RR | 来源 |
|---|---|---|---|---|---|---|---|---|
| `mediaPort` / `videoPort` | 10921 / 10920 | 同 | 同 | 同 | 同 | **10711 / 10710** | 10921 / 10920 | `mediaPort()`、`videoPort()` |
| `hostPackage` | `com.xmz28.carwithin` | `com.sundirohonda.app` | 同 LA | 车型填：NS125LA `com.sundirohonda.app`，RT150E `net.easyconn.carman.easyride` | `com.xmz28.carwithin` | `net.easyconn.carman.easyride` | 亿连骑行 | `pxcPackage()` |
| `wakePhoneType` | Android | Android | Android | Android | Android | **iOS** | Android | 唤醒包 `phoneType` |
| `wakeAttempts` / `wakeRetryDelayMs` | 4 / 1200 | 同 | 同 | 同 | 同 | 同 | 同 | `start()` 中 `easyConn()` 的重试 |
| `wakeOptionalOnceIdentified` | 否 | **是** | **是** | 否 | 否 | 否 | 否 | `if (hondaWake() && identified.getCount()==0) break` |
| `identityKeyBits` | 2048 | 2048 | 2048 | 2048 | 2048 | 2048 | 1024 | `loadIdentity()`：`easyConn() && !easyConnBle()` |
| `identityVersionCode` / `identityFingerprint` | 7 / `carwithin` | 同 | 同 | 100 / `1.0.0` | 7 / `carwithin` | 7 / `carwithin` | 100 / `1.0.0` | `easyRideLike = hondaTft() \|\| easyConnBle()` |
| `echoSupportFunction` / `supportFunctionValue` | 否 / 0 | 否 / 0 | 否 / 0 | 是 | 否 / **128** | 否 / 0 | 是 | `cfmoto800Mtx()?128:(easyRideLike?…:0)` |
| `supportFunctionEx` | 不带 | 不带 | 不带 | 不带 | 不带 | 不带 | 0 | `easyConnBle()` |
| `supportSyncCorrectTime` | 不带 | 不带 | 不带 | 不带 | **false** | 不带 | 不带 | `cfmoto800Mtx()` |
| `ackSerialCheck` | 是 | **否** | 是 | 是 | 是 | 是 | 是 | `transport()!=NS150LA_TCP` |
| `serialClientSet` | `easy_conn` | 空 | 空 | `easy_conn` | `easy_conn` | `easy_conn` | 空 | `(hondaWake()\|\|easyConnBle())?"":"easy_conn"` |
| `serialResultOverReverseControl` | 否 | 否 | 否 | 否 | 否 | 否 | 是 | `easyConnBle()` |
| `sendDisplayOnReverseReady` / `announceDisplayMode` | 否 | 否 | 否 | 否 | 否 | **是 / 是**（`0x202d0` id 4 + `0x20020` id 8） | 是 / 否 | `0x20000` 分支 |
| `reverseKeepaliveMs` | 0 | 0 | 0 | 0 | 0 | 0 | 2000 | `easyConnP2cKeepalive`（`easyConnBle()`） |
| `controlKeepaliveMs` | 0 | 0 | 0 | 0 | **2000**（每条控制连接，id 从 1 递增） | 0 | 0 | `cfmotoKeepalive` |
| `replyExtendedNotifications` | 否 | 是 | 是 | 是 | 是 | 否 | 是 | `0x10040…` 分支 |
| `timeSyncWithDateTime` | 否 | 是 | 是 | 是 | 是 | 是 | 是 | `0x10450` 分支 |
| `replyBinaryTimeSync` | 否 | 否 | 否 | 否 | **是** | 否 | 否 | `0x10600` 分支 |
| `ackNotification10200` | 否 | 否 | 否 | 否 | 否 | **是** | 否 | `0x10200` 分支（只回 `cmd+1`，不带内容） |
| `replyUnknownRequests` | 否 | 否 | **是** | 是 | 是 | 否 | 是 | `default` 分支：`hondaTft()`、`easyConnBle()`、`cfmoto800Mtx()`、`NS150GX_TCP` |
| `mediaReplyEncoder` | 照请求 | 3 | 照请求 | 3 | 照请求 | **2** | 3 | `0x10` 分支 `putInt(0,3)`；`zontes150DCaptureReply` 填 2 |
| `mediaReplyLength` | 9 | 8 | 9 | 第 9 字节非 0 时 9 | 9 | 8 | 第 9 字节非 0 时 9 | `(!hondaTft()&&!easyConnBle())\|\|response[8]==0` |
| `mediaGeometry` | 偶数、≤1080 | 同 | 同 | 同 | **16 对齐、总像素 ≤ 1920×1080** | 偶数、≤1080 | 偶数、≤1080 | `easyConnCaptureReply(…, cfmoto800Mtx)` |
| `verifyMediaIdentityEcho` | 否 | 否 | 否 | 否 | 否 | **是** | 否 | `zontes150DCaptureReply` |
| `switchFrontAfterMediaConfig` / `AfterFirstFrame` | 否 / 否 | 否 / 否 | 否 / 否 | **是** / 否 | 否 / 否 | 否 / 否 | 是 / 是 | `0x10` 回包后、首帧后发 `0x201d0` |
| `firstFramePrefixBytes` | 0 | 0 | 0 | 0 | 0 | **8** | 0 | `sendAvc()`：`zontes150D() && easyConnFramesSent == 0` |

`identityBluetoothName` 全族都是 `CarWithin`（CarWithin 写死）。HUID 上限随密钥位数：2048 位时 245 字节，与 CarWithin `easyConnBle() ? 117 : 245` 一致。

## 身份字段为什么照抄 CarWithin（含它自己的包名）

通用方言和 800MT‑X 在唤醒包、身份回包里报的是 CarWithin 自己的包名 `com.xmz28.carwithin`、版本号 7、指纹 `carwithin`。这些车的仪表看来不校验包名，所以 CarWithin 报自己的也能用。

MotoDeck 沿用 450RR 定下的规则：**首次实车前与 CarWithin 的收发字节保持一致**。等实车出图后，再单独测改成 MotoDeck 自己的包名和版本号，同样做法的还有 `identityBluetoothName`。这只是协议里的字符串，不会碰手机上安装的 CarWithin。

## 虚拟屏

按统一规则自动算（白皮书 13.5），尺寸 = 仪表分辨率，各车数值见各自的说明。竖屏仪表（赛科龙 RT150E、无极 SR150C、春风 800MT‑X）按手机布局，最短边约 360dp，高德为竖屏布局，这是预期行为。

## 尚未处理

- 全部未实车测试，热点方式和加入直连组的方式都没在 MotoDeck 上真机连过仪表。
- 仪表按键 / 触摸回传：CarWithin 也未实现。
- 连接页「显示附近全部设备」只在本次扫描有效，不像 CarWithin 那样存成全局开关。
