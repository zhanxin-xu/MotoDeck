# 车型适配说明

每款车一份说明，写明它的车辆配置用了哪些参数、为什么、来源和验证状态（白皮书 13.5 的原则 3）。车辆配置本身在 [`Vehicles.kt`](../../android/app/src/main/java/dev/motodeck/cluster/vehicle/Vehicles.kt)。

新增车型只填仪表分辨率，虚拟屏按统一规则自动得出（尺寸 = 仪表分辨率，dpi 自动算，见白皮书 13.5）；只有自动 dpi 不合适时才填 `layoutDpi`，并在说明里写原因。

| 车型 | 协议族 | 连接方式 | 状态 |
|---|---|---|---|
| [凯越 450RR 曼岛一代](kove-450rr-man-island-1.md) | PXC | 亿连蓝牙配网 + 手机建 Wi-Fi 直连组 | 已移植，待实车测试 |
