# 车型适配说明

每款车一份说明，写明它的车辆配置用了哪些参数、为什么、来源和验证状态（白皮书 13.5 的原则 3）。车辆配置本身在 [`Vehicles.kt`](../../android/app/src/main/java/dev/motodeck/cluster/vehicle/Vehicles.kt)。

新增车型只填仪表分辨率，虚拟屏按统一规则自动得出（尺寸 = 仪表分辨率，dpi 自动算，见白皮书 13.5）；只有自动 dpi 不合适时才填 `layoutDpi`，并在说明里写原因。

## 车辆配置里给界面用的字段

| 字段 | 在哪 | 用途 | 不填时 |
|---|---|---|---|
| `brand` / `model` / `title` | `VehicleProfile` | 选车型的品牌 → 车型两级列表、搜索、默认车名 | 必填 |
| `screenInch` | `VehicleProfile` | 选车型列表的副标题「5 寸 · …」 | 不显示寸数（不确定就不填，不要猜） |
| `clusterInput` | `VehicleProfile` | 仪表能不能操作虚拟屏（触摸 / 按键）；目前只记录，界面不区分 | `false` |
| `reconnect` | `VehicleProfile`（`RetrySpec`） | 画面推送断了、Wi‑Fi 直连还在时自动重新握手的退避和次数；握手成功后画面连续推了 10 秒以上再断，次数才清零 | 1/2/4/8 秒、最多 5 次 |
| `status` | `VehicleProfile` | 没实车验证过（`!= VERIFIED`）的车型在列表里标「实验」 | 必填 |
| `link.label` | 连接方式（`LinkSpec`） | 选车型列表副标题里的连接方式，如「蓝牙 + Wi‑Fi 直连」 | 由连接方式给出，同一种连接的车共用 |
| `link.prepareHint` | 连接方式（`LinkSpec`） | 连接页、仪表已断开时告诉用户在仪表上做什么 | 同上 |
| `layoutDpi` | `VehicleProfile` | 见上：自动 dpi 不合适时手动指定 | 自动算 |
| `screenShapes` | `VehicleProfile`（由协议族决定，数据在 `ScreenShapes.kt`） | 仪表不报尺寸时，连接前和车辆设置里的「屏幕形状」选项：编号、尺寸、名称、各形状的已知车型（品牌、车型、来源、可信度）。目前只有思骑 | null：协商时会报尺寸，不显示形状选择 |

用户保存的车辆（`garage/Garage.kt`）只存名称、车型 id、绑定的仪表（蓝牙地址或 Wi‑Fi 直连设备地址 + 名称；热点方式是按车型的固定值）、用户在「显示大小」里调的 dpi、选的屏幕形状编号（`screenShape`）、建车时的品牌入口（`catalogBrand`，「通用仪表」为空）、是否确认过仪表已激活（`knownActivated`）和「显示区域」四边各收多少（`insets`，百分比，默认不收）；其余都从车型配置读，车型配置更新后已保存的车跟着变。保存格式向后兼容，读写集中在 `SavedVehicleJson`，由 `SavedVehicleJsonTest` 检查。

亿连 Wi‑Fi 族（仪表自己开 Wi‑Fi 的亿连车型）共用的连接方式、协议方言和逐项来源见 [easyconn-family.md](easyconn-family.md)；
台铃 / 极核（PXC 厂商自家 App 分支）见 [pxc-vendor-family.md](pxc-vendor-family.md)；
思骑出行通用（ThinkerRide）见 [thinkerride-family.md](thinkerride-family.md)；
亿连骑行通用（按亿连骑行 5.3.0 的行为，不按车型分方言；凯越 450RR 曼岛一代、450R 24 款已并入）见 [easyride.md](easyride.md)；
乐骑机车通用（按乐骑机车 2.0.7 的行为，和凯越 TCP 同一套报文）见 [leqi.md](leqi.md)；
九号 4.3 / 5 / 7 寸见 [ninebot-family.md](ninebot-family.md)；
首驱 4.3 / 5 / 6.2 寸见 [shouqu-family.md](shouqu-family.md)；
凯越 625X / 摩托莫里尼 X-Cape 1200（Yunmo）见 [yunmo-family.md](yunmo-family.md)；
凯越 450RR 曼岛二代 / 800X 硬汉（凯越 TCP）见 [kove-tcp-family.md](kove-tcp-family.md)。

| 车型 | 协议族 | 连接方式 | 状态 |
|---|---|---|---|
| [凯越 450RR 曼岛一代（亿连仪表）](kove-450rr-man-island-1.md) | PXC | 亿连蓝牙配网 + 手机建 Wi-Fi 直连组 | 实车测试通过（2026-12-09）；2026-12-13 起并入[亿连骑行通用](easyride.md)，不再单列 |
| [凯越 450R 24 款（亿连仪表）](kove-450r-2024.md) | PXC（与 450RR 曼岛一代相同） | 亿连蓝牙配网 + 手机建 Wi-Fi 直连组 | 实车验证通过（车友，2026-12-09，450RR 做法）；2026-12-13 起并入[亿连骑行通用](easyride.md)，不再单列 |
| [本田 NS150LA（新大洲本田）](honda-ns150la.md) | PXC（SUNDIRO_HONDA_LA） | 仪表 Wi‑Fi：Wi‑Fi 直连 / 热点 | 已移植，待实车测试 |
| [本田 NWG150](honda-nwg150.md) | PXC（SUNDIRO_HONDA_LA） | 仪表 Wi‑Fi：Wi‑Fi 直连 / 热点 | 已移植，待实车测试 |
| [本田 NS150GX（25 款）](honda-ns150gx-2025.md) | PXC（SUNDIRO_HONDA_GX） | 仪表 Wi‑Fi：Wi‑Fi 直连 / 热点 | 已移植，待实车测试 |
| [本田 NS125LA（TFT 仪表）](honda-ns125la.md) | PXC（EASYRIDE_TFT） | 仪表 Wi‑Fi：Wi‑Fi 直连 / 热点 | 已移植，待实车测试 |
| [赛科龙 RT150E](zongshen-rt150e.md) | PXC（EASYRIDE_TFT） | 仪表 Wi‑Fi：Wi‑Fi 直连 / 热点 | 已移植，待实车测试 |
| [春风 5 寸仪表车型](cfmoto-5in.md) | PXC（GENERIC） | 仪表 Wi‑Fi：Wi‑Fi 直连 / 热点 | 已移植，待实车测试 |
| [春风 6.2 寸仪表车型](cfmoto-6-2in.md) | PXC（GENERIC） | 仪表 Wi‑Fi：Wi‑Fi 直连 / 热点 | 已移植，待实车测试 |
| [春风 700MT-ADV](cfmoto-700mt-adv.md) | PXC（GENERIC） | 仪表 Wi‑Fi：Wi‑Fi 直连 / 热点 | 已移植，待实车测试 |
| [春风 800MT](cfmoto-800mt.md) | PXC（GENERIC） | 仪表 Wi‑Fi：Wi‑Fi 直连 / 热点 | 已移植，待实车测试 |
| [春风 675SRR](cfmoto-675srr.md) | PXC（GENERIC） | 仪表 Wi‑Fi：Wi‑Fi 直连 / 热点 | 已移植，待实车测试 |
| [春风 500SR](cfmoto-500sr.md) | PXC（GENERIC） | 仪表 Wi‑Fi：Wi‑Fi 直连 / 热点 | 已移植，待实车测试 |
| [春风 800MT-X](cfmoto-800mt-x.md) | PXC（CFMOTO_MTX） | 仪表 Wi‑Fi：Wi‑Fi 直连 / 热点 | 已移植，待实车测试 |
| [贝纳利 TRK 502 / 702 / 702X](benelli-trk.md) | PXC（GENERIC） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [贝纳利 552X（24 款）](benelli-552x-2024.md) | PXC（GENERIC） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [无极 DS800X](voge-ds800x.md) | PXC（GENERIC） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [无极 SR150C](voge-sr150c.md) | PXC（GENERIC） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [升仕 368E](zontes-368e.md) | PXC（GENERIC） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [升仕 368G](zontes-368g.md) | PXC（GENERIC） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [升仕 703RR](zontes-703rr.md) | PXC（GENERIC） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [升仕 150D](zontes-150d.md) | PXC（ZONTES_150D） | 仪表 Wi‑Fi：Wi‑Fi 直连 / 热点 | 已移植，待实车测试 |
| [钱江 SRT550](qj-srt550.md) | PXC（GENERIC） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [凯越 450RR 高性能版](kove-450rr-hp.md) | PXC | 同亿连骑行通用 | 2026-12-30 起并入[亿连骑行通用](easyride.md)，车友反馈已连上，细节待确认 |
| [台铃 4.3 寸仪表车型](tailing-4-3in.md) | PXC 厂商分支（TAILING_DASH，JPEG） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [极核 6.2 寸仪表车型](zeeho-6-2in.md) | PXC 厂商分支（ZEEHO_LEGACY） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [极核 AE5i Pro](zeeho-ae5i-pro.md) | PXC 厂商分支（ZEEHO_FIXED） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [极核 SE+](zeeho-se-plus.md) | PXC 厂商分支（ZEEHO_SE_PLUS） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [极核 AE2 Pro](zeeho-ae2-pro.md) | PXC 厂商分支（ZEEHO_AE2） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [极核 AE4i Pro+](zeeho-ae4i-pro-plus.md) | PXC 厂商分支（ZEEHO_FIXED） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [极核 AE3 / AE3i](zeeho-ae3.md) | PXC 厂商分支（ZEEHO_FIXED） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [极核 AE6 系列](zeeho-ae6.md) | PXC 厂商分支（ZEEHO_FIXED） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [钱江 赛 450 / 骁 650](qj-sai450-xiao650.md) | PXC 厂商分支（ZEEHO_SE_PLUS） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [思骑出行通用](thinkerride.md) | 思骑 ThinkerRide | 仪表 Wi‑Fi，蓝牙辅助可选 | 实验，待实车测试 |
| [亿连骑行通用](easyride.md) | PXC（按亿连骑行 5.3.0） | 扫仪表二维码（仪表热点或 Wi‑Fi 直连），或亿连蓝牙配网 | 实验；450RR 曼岛一代实车投屏正常（[记录](../validation/easyride-450rr.md)），其他仪表待测 |
| [乐骑机车通用](leqi.md)（品牌入口：台荣荣250 2025 款） | 尔雅（与凯越 TCP 同一套报文，按乐骑机车 2.0.7） | 蓝牙配网 + 手机建 Wi‑Fi 直连组或本地热点；视频 TCP / UDP 按仪表蓝牙特征 | 实验，只跑过单元测试和假仪表，待实车测试 |
| [九号 4.3 寸仪表车型](ninebot-4-3in.md) | 九号 UDP（JPEG_RTP） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [九号 5 寸仪表车型](ninebot-5in.md) | 九号 UDP（H264_RTP） | 仪表 Wi‑Fi：Wi‑Fi 直连 | 已移植，待实车测试 |
| [九号 7 寸仪表车型](ninebot-7in.md) | 九号 UDP（H264_KCP） | 仪表 Wi‑Fi：Wi‑Fi 直连（不自动连） | 已移植，待实车测试 |
| [首驱 4.3 寸仪表车型](shouqu-4-3in.md) | 首驱（JPEG 拉帧） | 仪表 Wi‑Fi：直连 / 热点 | 已移植，待实车测试 |
| [首驱 5 寸仪表车型（H.264）](shouqu-5in.md) | 首驱（SQ H.264 拉帧） | 仪表 Wi‑Fi：直连 / 热点 | 已移植，待实车测试 |
| [首驱 5 寸仪表车型（JPEG）](shouqu-5in-jpeg.md) | 首驱（JPEG 拉帧） | 仪表 Wi‑Fi：直连 / 热点 | 已移植，待实车测试 |
| [首驱 6.2 寸仪表车型](shouqu-6-2in.md) | 首驱（H.264 推流） | 仪表 Wi‑Fi：直连 / 热点 | 已移植，待实车测试 |
| [凯越 625X](kove-625x.md) | Yunmo（TCP / JPEG） | 仪表 Wi‑Fi：Wi‑Fi 直连 / 热点 | 已移植，待实车测试 |
| [摩托莫里尼 X-Cape 1200](morini-x-cape-1200.md) | Yunmo（TCP / JPEG） | 仪表 Wi‑Fi：Wi‑Fi 直连 / 热点 | 已移植，待实车测试 |
| [凯越 450RR 曼岛二代](kove-450rr-man-island-2.md) | 凯越 TCP（逐 NAL，H.264 Main） | 仪表 Wi‑Fi：热点 / Wi‑Fi 直连 | [已验证（用户反馈）](../validation/kove-450rr-man-island-2-owner.md) |
| [凯越 800X 硬汉](kove-800x-hard.md) | 凯越 TCP（整帧，H.264 Main） | 仪表 Wi‑Fi：热点 / Wi‑Fi 直连 | 已移植，待实车测试 |
