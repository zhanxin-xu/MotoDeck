# 车型适配说明

每款车一份说明，写明它的车辆配置用了哪些参数、为什么、来源和验证状态（白皮书 13.5 的原则 3）。车辆配置本身在 [`Vehicles.kt`](../../android/app/src/main/java/dev/motodeck/cluster/vehicle/Vehicles.kt)。

新增车型只填仪表分辨率，虚拟屏按统一规则自动得出（尺寸 = 仪表分辨率，dpi 自动算，见白皮书 13.5）；只有自动 dpi 不合适时才填 `layoutDpi`，并在说明里写原因。

## 车辆配置里给界面用的字段

| 字段 | 在哪 | 用途 | 不填时 |
|---|---|---|---|
| `brand` / `model` / `title` | `VehicleProfile` | 选车型的品牌 → 车型两级列表、搜索、默认车名 | 必填 |
| `screenInch` | `VehicleProfile` | 选车型列表的副标题「5 寸 · …」 | 不显示寸数（不确定就不填，不要猜） |
| `clusterInput` | `VehicleProfile` | 仪表能不能操作虚拟屏（触摸 / 按键）；目前只记录，界面不区分 | `false` |
| `reconnect` | `VehicleProfile`（`RetrySpec`） | 画面推送断了、Wi‑Fi 直连还在时自动重新握手的退避和次数 | 1/2/4/8 秒、最多 5 次 |
| `status` | `VehicleProfile` | 没实车验证过（`!= VERIFIED`）的车型在列表里标「实验」 | 必填 |
| `link.label` | 连接方式（`LinkSpec`） | 选车型列表副标题里的连接方式，如「蓝牙 + Wi‑Fi 直连」 | 由连接方式给出，同一种连接的车共用 |
| `link.prepareHint` | 连接方式（`LinkSpec`） | 连接页、仪表已断开时告诉用户在仪表上做什么 | 同上 |
| `layoutDpi` | `VehicleProfile` | 见上：自动 dpi 不合适时手动指定 | 自动算 |

用户保存的车辆（`garage/Garage.kt`）只存名称、车型 id、绑定的仪表（蓝牙地址 + 名称）和用户在「显示大小」里调的 dpi；其余都从车型配置读，车型配置更新后已保存的车跟着变。

| 车型 | 协议族 | 连接方式 | 状态 |
|---|---|---|---|
| [凯越 450RR 曼岛一代](kove-450rr-man-island-1.md) | PXC | 亿连蓝牙配网 + 手机建 Wi-Fi 直连组 | 已移植，待实车测试 |
