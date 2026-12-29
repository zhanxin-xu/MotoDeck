// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.garage

import android.content.Context
import dev.motodeck.cluster.link.ClusterDevice
import dev.motodeck.cluster.protocol.thinkerride.ThinkerNetwork
import dev.motodeck.cluster.link.ClusterLinks
import dev.motodeck.cluster.link.EasyConnBinding
import dev.motodeck.cluster.link.EasyConnQr
import dev.motodeck.cluster.vehicle.ScreenInsets
import dev.motodeck.cluster.vehicle.VehicleProfile
import dev.motodeck.cluster.vehicle.Vehicles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 用户保存的一台车 = 车型 + 绑定的仪表 + 这台车自己的设置（交互设计 7.1）。
 * 第一次连接成功时才创建，所以每台车都一定有绑定的仪表。
 */
data class SavedVehicle(
    val id: String,
    val name: String,
    val modelId: String,
    /** 仪表标识（见 [ClusterDevice]）：蓝牙地址、Wi‑Fi 直连设备地址，或热点方式的固定值；下次按它直连、不扫描（参照 CarWithin）。 */
    val deviceAddress: String,
    /** 仪表显示名，例如蓝牙名 KY12AB34、直连设备名 DIRECT-go-SDH-xxxx。 */
    val deviceName: String,
    /** 「显示大小」：手动 dpi，null 表示按仪表自动算。 */
    val layoutDpi: Int? = null,
    val lastConnected: Long = 0,
    /** 绑定仪表时连接层记下的补充信息，原样存回 [ClusterDevice]（目前只有思骑用：蓝牙广播标志、扫码保存的热点）。 */
    val thinkerFlags: Int? = null,
    val thinkerNetwork: ThinkerNetwork? = null,
    /** 「屏幕形状」编号（见 [VehicleProfile.screenShapes]），只对不报尺寸的仪表有意义；null 表示没选过，用车型默认尺寸。 */
    val screenShape: Int? = null,
    /** 建车时从选车型列表的哪个品牌入口进来（如「凯越」）；从「通用仪表」进来或旧车辆为 null。形状选择据此只列该品牌的已知车型。 */
    val catalogBrand: String? = null,
    /**
     * 这台车确认过仪表已激活（仪表回复过，或用户确认已在官方 App 激活过），之后连接不等激活结果。
     * 目前只有思骑需要：思骑出行凭账号下的绑定记录放行，MotoDeck 没有账号，记在这里。
     */
    val knownActivated: Boolean = false,
    /** 「显示区域」：四边各往里收多少，在主界面预览上调。 */
    val insets: ScreenInsets = ScreenInsets.NONE,
    /** 亿连骑行：扫码绑定的连法，原样存回 [ClusterDevice]。 */
    val easyConn: EasyConnBinding? = null,
) {
    val model: VehicleProfile? get() = Vehicles.byId(modelId)?.withScreenShape(screenShape)?.withKnownActivated(knownActivated)

    /** 旧绑定也能从仪表标识还原连接方式，车型仅决定初次推荐。 */
    val profile: VehicleProfile? get() = model?.let { m ->
        withDisplaySettings(m.copy(link = ClusterLinks.forBinding(m.link, device)))
    }

    /**
     * 套用这台车的「显示大小」和「显示区域」。连接页会自己重建车辆配置，也要经过这里，
     * 否则那次投屏会丢掉用户的显示设置；以后新增的显示设置只加在这一处。
     */
    fun withDisplaySettings(p: VehicleProfile): VehicleProfile = p.copy(layoutDpi = layoutDpi ?: p.layoutDpi, insets = insets)

    val device get() = ClusterDevice(deviceAddress, deviceName, thinkerFlags, thinkerNetwork, easyConn)

    /** 换成刚连上的仪表；只保存用户同意记住的热点（有密文的）。 */
    fun boundTo(device: ClusterDevice) = copy(
        deviceAddress = device.address, deviceName = device.name, thinkerFlags = device.thinkerFlags,
        thinkerNetwork = device.thinkerNetwork?.takeIf { it.sealed != null },
        easyConn = device.easyConn?.takeIf { it.persisted != null },
    )
}

/**
 * 车辆的保存格式（SharedPreferences 里的 JSON），读写都在这里，便于测试向后兼容。
 * 改名的字段读时回退旧键；过渡期写时也写旧键，装回 0.1.0-preview.12 及以前的版本不丢设置。
 */
internal object SavedVehicleJson {
    fun read(o: JSONObject): SavedVehicle = SavedVehicle(
        id = o.getString("id"), name = o.getString("name"), modelId = Vehicles.currentId(o.getString("modelId")),
        deviceAddress = o.getString("deviceAddress"), deviceName = o.getString("deviceName"),
        layoutDpi = if (o.has("layoutDpi")) o.getInt("layoutDpi") else null,
        lastConnected = o.optLong("lastConnected"),
        thinkerNetwork = o.optString("thinkerNetwork").takeIf { it.isNotEmpty() }?.let { ThinkerNetwork.restore(it) },
        thinkerFlags = o.optInt("thinkerFlags", -1).takeIf { it in 0..7 },
        screenShape = when {
            o.has("screenShape") -> o.getInt("screenShape")
            o.has("thinkerShape") -> o.getInt("thinkerShape")
            else -> Vehicles.legacyShape(o.getString("modelId"))
        },
        catalogBrand = o.optString("catalogBrand").takeIf { it.isNotEmpty() },
        knownActivated = o.optBoolean("knownActivated") || o.optBoolean("thinkerActivated"),
        insets = readInsets(o.optJSONObject("insets")),
        easyConn = o.optString("easyConn").takeIf { it.isNotEmpty() }?.let(EasyConnBinding::restore),
    ).let { v -> if (o.getString("modelId") == Vehicles.KOVE_450RR_HP_ID) wifiDirectToEasyConn(v) else v }

    /** 450RR 高性能版以前记的是 Wi‑Fi 直连设备，并入亿连骑行通用后不能当成蓝牙地址，改成扫码直连的绑定，照旧按设备名直连。 */
    private fun wifiDirectToEasyConn(v: SavedVehicle): SavedVehicle =
        if (v.deviceName.isBlank()) v else v.boundTo(EasyConnBinding.device(EasyConnQr.P2p(v.deviceName, v.deviceAddress, null)))

    /** 逐边读，缺的按 0；超出范围的收回到允许的最大值。 */
    private fun readInsets(o: JSONObject?): ScreenInsets = ScreenInsets.Edge.entries.fold(ScreenInsets.NONE) { acc, edge ->
        acc.with(edge, o?.optInt(edge.name.lowercase()) ?: 0)
    }

    fun write(v: SavedVehicle): JSONObject = JSONObject().apply {
        put("id", v.id); put("name", v.name); put("modelId", v.modelId)
        put("deviceAddress", v.deviceAddress); put("deviceName", v.deviceName)
        v.layoutDpi?.let { put("layoutDpi", it) }
        put("lastConnected", v.lastConnected)
        v.thinkerNetwork?.sealed?.let { put("thinkerNetwork", it) }
        v.thinkerFlags?.let { put("thinkerFlags", it) }
        v.easyConn?.persisted?.let { put("easyConn", it) }
        v.screenShape?.let { put("screenShape", it); put("thinkerShape", it) }
        v.catalogBrand?.let { put("catalogBrand", it) }
        if (v.knownActivated) { put("knownActivated", true); put("thinkerActivated", true) }
        if (v.insets != ScreenInsets.NONE) {
            put("insets", JSONObject().apply { ScreenInsets.Edge.entries.forEach { put(it.name.lowercase(), v.insets[it]) } })
        }
    }
}

/** 我的车辆（交互设计 7.2）。存在 SharedPreferences 里，量很小。 */
object Garage {
    private const val PREFS = "garage"
    private lateinit var appContext: Context

    private val _vehicles = MutableStateFlow<List<SavedVehicle>>(emptyList())
    val vehicles: StateFlow<List<SavedVehicle>> = _vehicles.asStateFlow()
    private val _currentId = MutableStateFlow<String?>(null)
    val currentId: StateFlow<String?> = _currentId.asStateFlow()

    val current: SavedVehicle? get() = _vehicles.value.firstOrNull { it.id == _currentId.value }

    fun init(ctx: Context) {
        appContext = ctx.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString("vehicles", "[]")) }.getOrDefault(JSONArray())
        _vehicles.value = (0 until arr.length()).map { i -> SavedVehicleJson.read(arr.getJSONObject(i)) }
        _currentId.value = prefs.getString("current", null)?.takeIf { id -> _vehicles.value.any { it.id == id } }
            ?: _vehicles.value.maxByOrNull { it.lastConnected }?.id
    }

    @Synchronized
    private fun save(list: List<SavedVehicle>, current: String?) {
        _vehicles.value = list
        _currentId.value = current
        val arr = JSONArray()
        for (v in list) arr.put(SavedVehicleJson.write(v))
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("vehicles", arr.toString()).putString("current", current).apply()
    }

    fun byId(id: String?): SavedVehicle? = _vehicles.value.firstOrNull { it.id == id }

    fun byDevice(address: String): SavedVehicle? = _vehicles.value.firstOrNull { it.deviceAddress.equals(address, true) }

    /**
     * 添加车辆时第一次连接成功：新建并设为当前车辆。名称默认等于车型名，同车型已有时加序号。
     * 这块仪表已经属于另一台车时不新建，切到那台车（交互设计 4.7）；返回 true 表示是已有的车。
     * [catalogBrand] 是选车型时的品牌入口（见 [SavedVehicle.catalogBrand]）。
     */
    fun addOrSwitch(modelId: String, device: ClusterDevice, shape: Int? = null, catalogBrand: String? = null): Pair<SavedVehicle, Boolean> {
        byDevice(device.address)?.let { existing ->
            val v = existing.copy(
                thinkerFlags = device.thinkerFlags, thinkerNetwork = device.thinkerNetwork?.takeIf { it.sealed != null }, easyConn = device.easyConn?.takeIf { it.persisted != null }, screenShape = shape, catalogBrand = catalogBrand ?: existing.catalogBrand, lastConnected = System.currentTimeMillis(),
            )
            save(_vehicles.value.map { if (it.id == v.id) v else it }, v.id)
            return v to true
        }
        val model = Vehicles.byId(modelId) ?: error("未知车型 $modelId")
        val same = _vehicles.value.count { it.modelId == modelId }
        val v = SavedVehicle(
            id = UUID.randomUUID().toString(),
            name = if (same == 0) model.title else "${model.title} ${same + 1}",
            modelId = modelId, deviceAddress = device.address, deviceName = device.name,
            screenShape = shape, catalogBrand = catalogBrand, lastConnected = System.currentTimeMillis(),
        ).boundTo(device)
        save(_vehicles.value + v, v.id)
        return v to false
    }

    fun update(v: SavedVehicle) = save(_vehicles.value.map { if (it.id == v.id) v else it }, _currentId.value)

    fun touch(id: String) = byId(id)?.let { update(it.copy(lastConnected = System.currentTimeMillis())) }

    /** 重新绑定成功才替换仪表。 */
    fun rebind(id: String, device: ClusterDevice, shape: Int? = null) =
        byId(id)?.let { update(it.boundTo(device).copy(screenShape = shape, lastConnected = System.currentTimeMillis())) }

    fun select(id: String) = save(_vehicles.value, id)

    /** 本次连接确认过仪表已激活时记下；已记过不重复写。 */
    fun markActivated(id: String) = byId(id)?.takeIf { !it.knownActivated }?.let { update(it.copy(knownActivated = true)) }

    /** 删除；删的是当前车辆时切到最近连接过的另一台，没有就为空。 */
    fun delete(id: String) {
        val rest = _vehicles.value.filterNot { it.id == id }
        val cur = if (_currentId.value == id) rest.maxByOrNull { it.lastConnected }?.id else _currentId.value
        save(rest, cur)
    }

    /** 上次在 B1 选过、还没连成功的车型（交互设计 4.7「接着添加」）。 */
    val lastPickedModel: String?
        get() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("lastPickedModel", null)?.let(Vehicles::currentId)

    /** 上次选车型时的品牌入口（见 [SavedVehicle.catalogBrand]），「接着添加」时沿用。 */
    val lastPickedBrand: String?
        get() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("lastPickedBrand", null)

    fun rememberPick(modelId: String, catalogBrand: String?) {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("lastPickedModel", modelId).putString("lastPickedBrand", catalogBrand).apply()
    }

    /** 添加成功后不再提示「接着添加」。 */
    fun forgetPick() {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("lastPickedModel").remove("lastPickedBrand").apply()
    }
}
