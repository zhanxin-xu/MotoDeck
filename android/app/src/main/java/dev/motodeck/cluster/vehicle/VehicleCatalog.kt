// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.vehicle

/** 选车型页的展示入口。品牌快捷入口只改变列表和搜索，绑定仍使用原配置的 ID。 */
internal data class VehicleEntry(
    val profile: VehicleProfile,
    val brand: String = profile.brand,
    val referenceModels: String? = null,
) {
    val title get() = "$brand ${profile.model}"

    /** 建车时记进车辆的品牌（[dev.motodeck.garage.SavedVehicle.catalogBrand]）；「通用仪表」不是车辆品牌，记为 null。 */
    val catalogBrand: String? get() = brand.takeIf { it != Vehicles.GENERIC_BRAND }
}

internal object VehicleCatalog {
    // 仅列出有配套或演示记录的车型，来源与版本限制见 docs/vehicles/thinkerride.md、docs/vehicles/easyride.md、docs/vehicles/leqi.md。
    private val shortcuts = listOf(
        VehicleEntry(Vehicles.THINKER_RIDE, "凯越", "525X（22 / 23 款）、321RR、450 Rally、510F / 510X（意大利版）、800X（海外版）"),
        VehicleEntry(Vehicles.THINKER_RIDE, "高金", "索尔 1000"),
        VehicleEntry(Vehicles.THINKER_RIDE, "力帆·派方", "引力"),
        VehicleEntry(Vehicles.THINKER_RIDE, "天鹰", "TT150"),
        VehicleEntry(Vehicles.THINKER_RIDE, "新世纪", "火牙 400"),
        VehicleEntry(Vehicles.THINKER_RIDE, "春风", "250NK（演示仪表，原厂配置待确认）"),
        // 扫码连 Wi‑Fi 的其他品牌仪表（如银钢）等有人实车试过再加
        VehicleEntry(Vehicles.EASYRIDE, "凯越", "450RR 曼岛一代、450RR 高性能版、450R 24 款（亿连仪表，蓝牙名 KY 开头）"),
        // 台荣是乐骑机车 App 所属公司（浙江乐骑机车）的自有品牌；乐骑仪表供货的其他品牌不一定用这个 App，不列
        VehicleEntry(Vehicles.LEQI, "台荣", "荣250 Max、荣250 Pro、荣250 Play（2025 款，7 寸触摸 TFT 仪表）"),
    )

    // 通用仪表排在品牌列表首位，各品牌内优先展示通用入口，其余车型保持原顺序。
    val byBrand = (Vehicles.all.map { VehicleEntry(it) } + shortcuts)
        .sortedByDescending { it.brand == Vehicles.THINKER_RIDE.brand }
        .groupBy { it.brand }
        .mapValues { (_, entries) -> entries.sortedByDescending { it.referenceModels != null } }

    private fun String.searchKey() = filterNot { it.isWhitespace() || it == '·' }.lowercase()

    fun search(query: String): List<VehicleEntry> {
        val key = query.searchKey()
        if (key.isEmpty()) return emptyList()
        return byBrand.values.flatten().filter { entry ->
            // 只搜「思骑」时保留原来的通用入口，搜品牌或具体车型时才展示对应快捷入口。
            val models = entry.referenceModels
            if (models == null) return@filter key in entry.title.searchKey()
            val names = models.searchKey()
            key in names || (entry.brand.split('·') + entry.brand).any { name ->
                val brand = name.searchKey()
                key in brand || (key.startsWith(brand) && key.removePrefix(brand).let {
                    it in names || it in entry.profile.model.searchKey()
                })
            }
        }
    }
}
