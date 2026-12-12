// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.garage

import android.content.Context
import dev.motodeck.cluster.link.ClusterDevice
import dev.motodeck.cluster.protocol.thinkerride.ThinkerNetwork
import dev.motodeck.cluster.vehicle.LinkSpec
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
    val thinkerFlags: Int? = null,
    val thinkerShape: Int? = null,
    val thinkerNetwork: ThinkerNetwork? = null,
    /**
     * 思骑：这台车确认过激活（仪表回复过，或用户确认已在思骑出行激活过）。思骑出行凭账号下的绑定记录放行，
     * MotoDeck 没有账号，记在这里；之后连接不等版本和激活结果。
     */
    val thinkerActivated: Boolean = false,
) {
    val model: VehicleProfile? get() = Vehicles.byId(modelId)?.withThinkerScreen(thinkerShape)?.withThinkerActivated(thinkerActivated)

    /** 旧绑定也能从仪表标识还原连接方式，车型仅决定初次推荐。 */
    val profile: VehicleProfile? get() = model?.let { m ->
        val link = (m.link as? LinkSpec.ThinkerRide)?.copy(wifiOnly = device.isHotspot, requestWifi = thinkerNetwork != null) ?: m.link
        m.copy(link = link, layoutDpi = layoutDpi ?: m.layoutDpi)
    }

    val device get() = ClusterDevice(deviceAddress, deviceName, thinkerFlags, thinkerNetwork)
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
        _vehicles.value = (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            SavedVehicle(
                id = o.getString("id"), name = o.getString("name"), modelId = Vehicles.currentId(o.getString("modelId")),
                thinkerShape = if (o.has("thinkerShape")) o.getInt("thinkerShape") else Vehicles.legacyShape(o.getString("modelId")),
                deviceAddress = o.getString("deviceAddress"), deviceName = o.getString("deviceName"),
                layoutDpi = if (o.has("layoutDpi")) o.getInt("layoutDpi") else null,
                lastConnected = o.optLong("lastConnected"),
                thinkerNetwork = o.optString("thinkerNetwork").takeIf { it.isNotEmpty() }?.let { ThinkerNetwork.restore(it) },
                thinkerFlags = o.optInt("thinkerFlags", -1).takeIf { it in 0..7 },
                thinkerActivated = o.optBoolean("thinkerActivated"),
            )
        }
        _currentId.value = prefs.getString("current", null)?.takeIf { id -> _vehicles.value.any { it.id == id } }
            ?: _vehicles.value.maxByOrNull { it.lastConnected }?.id
    }

    @Synchronized
    private fun save(list: List<SavedVehicle>, current: String?) {
        _vehicles.value = list
        _currentId.value = current
        val arr = JSONArray()
        for (v in list) arr.put(JSONObject().apply {
            put("id", v.id); put("name", v.name); put("modelId", v.modelId)
            put("deviceAddress", v.deviceAddress); put("deviceName", v.deviceName)
            v.layoutDpi?.let { put("layoutDpi", it) }
            put("lastConnected", v.lastConnected)
            v.thinkerNetwork?.sealed?.let { put("thinkerNetwork", it) }
            v.thinkerFlags?.let { put("thinkerFlags", it) }
            v.thinkerShape?.let { put("thinkerShape", it) }
            if (v.thinkerActivated) put("thinkerActivated", true)
        })
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("vehicles", arr.toString()).putString("current", current).apply()
    }

    fun byId(id: String?): SavedVehicle? = _vehicles.value.firstOrNull { it.id == id }

    fun byDevice(address: String): SavedVehicle? = _vehicles.value.firstOrNull { it.deviceAddress.equals(address, true) }

    /**
     * 添加车辆时第一次连接成功：新建并设为当前车辆。名称默认等于车型名，同车型已有时加序号。
     * 这块仪表已经属于另一台车时不新建，切到那台车（交互设计 4.7）；返回 true 表示是已有的车。
     */
    fun addOrSwitch(modelId: String, device: ClusterDevice, shape: Int? = null): Pair<SavedVehicle, Boolean> {
        byDevice(device.address)?.let { existing ->
            val v = existing.copy(thinkerShape = shape, thinkerFlags = device.thinkerFlags, thinkerNetwork = device.thinkerNetwork?.takeIf { it.sealed != null }, lastConnected = System.currentTimeMillis())
            save(_vehicles.value.map { if (it.id == v.id) v else it }, v.id)
            return v to true
        }
        val model = Vehicles.byId(modelId) ?: error("未知车型 $modelId")
        val same = _vehicles.value.count { it.modelId == modelId }
        val v = SavedVehicle(
            id = UUID.randomUUID().toString(),
            name = if (same == 0) model.title else "${model.title} ${same + 1}",
            modelId = modelId, deviceAddress = device.address, deviceName = device.name, thinkerFlags = device.thinkerFlags, thinkerNetwork = device.thinkerNetwork?.takeIf { it.sealed != null }, thinkerShape = shape,
            lastConnected = System.currentTimeMillis(),
        )
        save(_vehicles.value + v, v.id)
        return v to false
    }

    fun update(v: SavedVehicle) = save(_vehicles.value.map { if (it.id == v.id) v else it }, _currentId.value)

    fun touch(id: String) = byId(id)?.let { update(it.copy(lastConnected = System.currentTimeMillis())) }

    /** 重新绑定成功才替换仪表。 */
    fun rebind(id: String, device: ClusterDevice, shape: Int? = null) =
        byId(id)?.let { update(it.copy(deviceAddress = device.address, deviceName = device.name, thinkerFlags = device.thinkerFlags, thinkerNetwork = device.thinkerNetwork?.takeIf { it.sealed != null }, thinkerShape = shape, lastConnected = System.currentTimeMillis())) }

    fun select(id: String) = save(_vehicles.value, id)

    /** 思骑本次连接确认过激活时记下；已记过不重复写。 */
    fun markThinkerActivated(id: String) = byId(id)?.takeIf { !it.thinkerActivated }?.let { update(it.copy(thinkerActivated = true)) }

    /** 删除；删的是当前车辆时切到最近连接过的另一台，没有就为空。 */
    fun delete(id: String) {
        val rest = _vehicles.value.filterNot { it.id == id }
        val cur = if (_currentId.value == id) rest.maxByOrNull { it.lastConnected }?.id else _currentId.value
        save(rest, cur)
    }

    /** 上次在 B1 选过、还没连成功的车型（交互设计 4.7「接着添加」）。 */
    var lastPickedModel: String?
        get() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("lastPickedModel", null)?.let(Vehicles::currentId)
        set(v) { appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("lastPickedModel", v).apply() }
}
