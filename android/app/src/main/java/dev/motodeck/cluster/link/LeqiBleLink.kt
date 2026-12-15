// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.net.InetAddresses
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.motodeck.cluster.protocol.leqi.LeqiFrames
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.UUID

/**
 * 乐骑机车（尔雅方案）的蓝牙配网，顺序、间隔和兜底照乐骑机车 2.0.7 的连接页（docs/vehicles/leqi.md）：
 * 连 GATT → 发现服务 → MTU 512 → 读 `aaa5` 设备标识 → 写手机类型 0 → 每 300ms 读 `aaa4` 连接方式
 * （-3 只有蓝牙、-4 手机建 5GHz 直连组、-1 或读不到手机开热点）→ 写 `aaa2` 热点名、`aaa3` 密码、`aaa4` "1"
 * → 每秒读 `aaa1` 拿仪表 IP；60 秒没拿到时直连组退到热点。
 * 投屏开始后蓝牙保持连接，断开不影响画面（乐骑机车会整体断开，这里不跟）。所有状态在主线程上。
 */
@SuppressLint("MissingPermission")
internal class LeqiBleLink(
    private val context: Context,
    private val device: ClusterDevice,
    private val callbacks: ClusterLink.Callbacks,
) : ClusterLink {
    private val main = Handler(Looper.getMainLooper())
    private val connectTimeout = Runnable { fail("连接仪表蓝牙超时，请确认仪表停留在手机互联页面") }
    private val addressTimeout = Runnable { onAddressTimeout() }
    private var gatt: BluetoothGatt? = null
    private var readResult: ((String?) -> Unit)? = null
    private var writeResult: ((Boolean) -> Unit)? = null
    private var pending: UUID? = null
    private var p2p: WifiP2pManager.Channel? = null
    /** 直连组是这次建的（结束时要移除）；沿用手机已有的组时为 false。 */
    private var ownGroup = false
    private var groupFailures = 0
    private var hotspotRequested = false
    private var hotspot: WifiManager.LocalOnlyHotspotReservation? = null
    private var closed = false
    private var began = false
    private var provisioning = false
    /** 每次配网加一；热点兜底后，上一轮还在排队的读 IP 就作废。 */
    private var provisionRound = 0
    private var viaGroup = false
    private var streamingRoute = false
    private var features = emptySet<String>()

    override fun start() {
        main.post {
            if (closed || gatt != null) return@post
            if (!BluetoothAdapter.checkBluetoothAddress(device.address)) {
                fail("这块仪表保存的不是蓝牙地址，请在车辆设置中重新绑定")
                return@post
            }
            guarded("打开蓝牙连接") {
                val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                if (adapter?.isEnabled != true) {
                    fail("请开启手机蓝牙")
                    return@guarded
                }
                callbacks.onStatus("正在连接仪表蓝牙…")
                main.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
                gatt = adapter.getRemoteDevice(device.address)
                    .connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                if (gatt == null) fail("无法发起仪表蓝牙连接")
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(link: BluetoothGatt, status: Int, state: Int) = dispatch(link) {
            if (status != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED) {
                if (streamingRoute) callbacks.onLog("乐骑：投屏中仪表蓝牙断开（$status），画面继续")
                else fail("仪表蓝牙断开（$status）")
            } else if (state == BluetoothProfile.STATE_CONNECTED) {
                if (!link.discoverServices()) fail("无法发现仪表蓝牙服务")
            }
        }

        override fun onServicesDiscovered(link: BluetoothGatt, status: Int) = dispatch(link) {
            if (status != BluetoothGatt.GATT_SUCCESS || link.getService(SERVICE) == null) {
                fail("仪表没有提供乐骑互联的 AAA0 蓝牙服务（$status）")
                return@dispatch
            }
            if (!link.requestMtu(MTU)) begin()
        }

        override fun onMtuChanged(link: BluetoothGatt, mtu: Int, status: Int) = dispatch(link) { begin() }

        override fun onCharacteristicRead(
            link: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int,
        ) = dispatch(link) {
            if (pending != characteristic.uuid || readResult == null) return@dispatch
            val completed = readResult
            pending = null
            readResult = null
            completed?.invoke(if (status == BluetoothGatt.GATT_SUCCESS) text(value) else null)
        }

        override fun onCharacteristicWrite(
            link: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int,
        ) = dispatch(link) {
            if (pending != characteristic.uuid || writeResult == null) return@dispatch
            val completed = writeResult
            pending = null
            writeResult = null
            completed?.invoke(status == BluetoothGatt.GATT_SUCCESS)
        }
    }

    private fun begin() {
        if (began) return
        began = true
        main.removeCallbacks(connectTimeout)
        val service = gatt?.getService(SERVICE)
        features = setOfNotNull(
            LeqiFrames.FEATURE_CONTROL.takeIf { service?.getCharacteristic(uuid(it)) != null },
            LeqiFrames.FEATURE_TCP_VIDEO.takeIf { service?.getCharacteristic(uuid(it)) != null },
        )
        callbacks.onLog("乐骑 BLE：仪表传输方式 ${LeqiFrames.Transport.of(features).label}")
        callbacks.onStatus("正在读取仪表信息…")
        if (device.name.uppercase().startsWith("ITE")) readIdentityTwice(0) else readIdentity(0)
    }

    /** 蓝牙名不以 ITE 开头：每秒读一次设备标识，读到为止，5 次读不到就放弃。 */
    private fun readIdentity(attempt: Int) {
        if (attempt >= IDENTITY_READS) {
            fail("读取仪表标识超时，请重启仪表后再试")
            return
        }
        later(1_000) {
            read(IDENTITY) { identity ->
                // 标识里可能带厂商激活码，不需要，也不写进日志
                if (identity != null) {
                    callbacks.onLog("乐骑 BLE：AAA5 设备标识已读取")
                    writePhoneType(0)
                } else {
                    readIdentity(attempt + 1)
                }
            }
        }
    }

    /** 蓝牙名以 ITE 开头：隔 500ms 读两次，不看结果。 */
    private fun readIdentityTwice(done: Int) {
        if (done >= 2) {
            writePhoneType(0)
            return
        }
        later(500) { read(IDENTITY) { readIdentityTwice(done + 1) } }
    }

    private fun writePhoneType(attempt: Int) {
        write(IDENTITY, byteArrayOf(0), attempt, required = false, onDone = { readMode(0) }) { writePhoneType(it) }
    }

    /** 每 300ms 读一次连接方式；读 3 次都不是认识的值就开热点。 */
    private fun readMode(attempt: Int) {
        later(300) {
            read(MODE) { mode ->
                callbacks.onLog("乐骑 BLE：AAA4 连接方式 ${mode?.toIntOrNull()?.toString() ?: "未返回"}")
                when (mode) {
                    "-3" -> fail("仪表当前只开了蓝牙连接，请在仪表上选择 Wi‑Fi 互联后重试")
                    "-4" -> startGroup()
                    "-1" -> startHotspot()
                    else -> if (attempt + 1 >= MODE_READS) startHotspot() else readMode(attempt + 1)
                }
            }
        }
    }

    private fun startGroup() {
        callbacks.onStatus("正在建立手机 Wi‑Fi 直连组…")
        val wifi = context.getSystemService(WifiManager::class.java)
        waitWifi(wifi, 0)
    }

    /** 乐骑机车会先打开 Wi‑Fi，再等直连可用最多 6 秒；普通 App 不能开 Wi‑Fi，这里只等。 */
    private fun waitWifi(wifi: WifiManager?, polls: Int) {
        if (wifi?.isWifiEnabled == true) {
            openGroup()
        } else if (polls < WIFI_POLLS) {
            if (polls == 0) callbacks.onStatus("请打开手机 Wi‑Fi…")
            later(300) { waitWifi(wifi, polls + 1) }
        } else {
            callbacks.onLog("乐骑：Wi‑Fi 未开启，改用手机本地热点")
            startHotspot()
        }
    }

    private fun openGroup() {
        val manager = context.getSystemService(WifiP2pManager::class.java)
        val channel = manager?.initialize(context, main.looper) {
            if (!closed && p2p != null) {
                p2p = null
                if (streamingRoute || (provisioning && viaGroup)) fail("Wi‑Fi 直连已断开")
                else guarded("切换到本地热点", ::startHotspot)
            }
        }
        if (manager == null || channel == null) {
            startHotspot()
            return
        }
        p2p = channel
        manager.requestGroupInfo(channel) { existing ->
            if (closed || p2p !== channel) return@requestGroupInfo
            guarded("建立 Wi‑Fi 直连组") {
                when {
                    existing == null -> later(200) { createGroup(manager, channel) }
                    existing.isGroupOwner -> {
                        // 和乐骑机车一样沿用手机已有的组；不是这次建的，结束时不移除
                        callbacks.onLog("乐骑：沿用手机已有的 Wi‑Fi 直连组")
                        useGroup(existing, 0, manager, channel)
                    }
                    else -> manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() { if (!closed && p2p === channel) later(200) { createGroup(manager, channel) } }
                        override fun onFailure(reason: Int) {
                            if (closed || p2p !== channel) return
                            callbacks.onLog("乐骑：无法退出手机已加入的直连组（$reason），改用本地热点")
                            releaseGroup { if (!closed) guarded("切换到本地热点", ::startHotspot) }
                        }
                    })
                }
            }
        }
    }

    private fun createGroup(manager: WifiP2pManager, channel: WifiP2pManager.Channel) {
        val config = WifiP2pConfig.Builder()
            .setNetworkName(groupName())
            .setPassphrase(passphrase())
            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
            .build()
        ownGroup = true
        manager.createGroup(channel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (!closed && p2p === channel) awaitGroup(manager, channel, 0)
            }

            override fun onFailure(reason: Int) {
                if (closed || p2p !== channel) return
                ownGroup = false
                if (++groupFailures < GROUP_ATTEMPTS) {
                    callbacks.onLog("乐骑：建直连组失败（$reason），第 $groupFailures 次，重试")
                    later(200) { createGroup(manager, channel) }
                } else {
                    callbacks.onLog("乐骑：建直连组失败 $groupFailures 次，改用本地热点")
                    releaseGroup { if (!closed) guarded("切换到本地热点", ::startHotspot) }
                }
            }
        })
    }

    private fun awaitGroup(manager: WifiP2pManager, channel: WifiP2pManager.Channel, attempts: Int) {
        manager.requestGroupInfo(channel) { group ->
            if (closed || p2p !== channel) return@requestGroupInfo
            useGroup(group, attempts, manager, channel)
        }
    }

    /** 组信息和本机直连口地址都齐了才发给仪表；最多等 8 秒，不齐就退到热点。 */
    private fun useGroup(group: WifiP2pGroup?, attempts: Int, manager: WifiP2pManager, channel: WifiP2pManager.Channel) {
        val ssid = group?.networkName
        val passphrase = group?.passphrase
        val iface = group?.`interface`
        val local = if (iface == null) null else localAddresses(iface).firstOrNull()
        if (group?.isGroupOwner == true && !ssid.isNullOrEmpty() && !passphrase.isNullOrEmpty() && local != null) {
            viaGroup = true
            guarded("发送 Wi‑Fi 直连参数") { provision(ssid, passphrase) { listOf(local) } }
        } else if (attempts < 16) {
            later(500) { awaitGroup(manager, channel, attempts + 1) }
        } else {
            releaseGroup { if (!closed) guarded("切换到本地热点", ::startHotspot) }
        }
    }

    private fun startHotspot() {
        if (closed || hotspotRequested) return
        hotspotRequested = true
        viaGroup = false
        callbacks.onStatus("正在开启手机本地热点…")
        val before = localAddresses().toSet()
        val wifi = context.getSystemService(WifiManager::class.java)
        if (wifi == null) {
            fail("手机无法建立本地热点")
            return
        }
        wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                if (closed) {
                    reservation.close()
                    return
                }
                hotspot = reservation
                val config = reservation.softApConfiguration
                val ssid = config.ssid
                val password = config.passphrase
                if (ssid.isNullOrEmpty() || password.isNullOrEmpty()) {
                    fail("手机没有提供可用于仪表配网的热点参数")
                    return
                }
                guarded("发送本地热点参数") {
                    provision(ssid, password) { localAddresses().filterNot { it in before } }
                }
            }

            override fun onFailed(reason: Int) = fail("无法开启本地热点（$reason）")
            override fun onStopped() = fail("手机本地热点已关闭")
        }, main)
    }

    /** 依次写热点名、密码、"1"（每项失败隔 100ms 重写），再每秒读一次仪表 IP。 */
    private fun provision(ssid: String, password: String, addresses: () -> List<LocalAddress>) {
        provisioning = true
        val round = ++provisionRound
        callbacks.onStatus("正在通过蓝牙发送配网参数…")
        fun step(id: UUID, value: ByteArray, next: () -> Unit) {
            fun attempt(n: Int) { write(id, value, n, onDone = next) { attempt(it) } }
            attempt(0)
        }
        step(SSID, ssid.encodeToByteArray()) {
            step(PASSWORD, password.encodeToByteArray()) {
                step(MODE, "1".encodeToByteArray()) {
                    callbacks.onStatus("等待仪表加入手机网络…")
                    main.removeCallbacks(addressTimeout)
                    main.postDelayed(addressTimeout, ADDRESS_TIMEOUT_MS)
                    awaitAddress(round, addresses)
                }
            }
        }
    }

    private fun awaitAddress(round: Int, addresses: () -> List<LocalAddress>) {
        later(1_000) {
            if (!provisioning || round != provisionRound) return@later
            read(IP) { reply ->
                if (!provisioning || round != provisionRound) return@read
                val remote = parseAddress(reply)
                val local = if (remote == null) null else addresses().singleOrNull { it.reaches(remote) }
                if (local != null && remote != null) {
                    streamingRoute = true
                    provisioning = false
                    main.removeCallbacks(addressTimeout)
                    callbacks.onLog("乐骑配网成功：${local.iface} → ${remote.hostAddress}")
                    callbacks.onRoute(
                        ClusterRoute(local.iface, local.address, remote, device.name, peerName = device.name, features = features),
                    )
                } else {
                    awaitAddress(round, addresses)
                }
            }
        }
    }

    /** 60 秒没读到仪表 IP：直连组退到热点（乐骑机车的做法），热点也不行就结束。 */
    private fun onAddressTimeout() {
        if (closed || streamingRoute) return
        provisioning = false
        if (viaGroup && !hotspotRequested) {
            callbacks.onLog("乐骑：仪表 60 秒内没有加入直连组，改用本地热点")
            releaseGroup { if (!closed) guarded("切换到本地热点", ::startHotspot) }
        } else {
            fail("仪表 60 秒内没有加入手机网络，请重启仪表后再试")
        }
    }

    private fun dispatch(link: BluetoothGatt, operation: () -> Unit) {
        main.post { if (!closed && gatt === link) guarded("处理蓝牙配网回复", operation) }
    }

    private fun characteristic(id: UUID) = gatt?.getService(SERVICE)?.getCharacteristic(id)

    private fun read(id: UUID, completed: (String?) -> Unit) {
        val link = gatt
        val ch = characteristic(id)
        if (link == null || ch == null || ch.properties and BluetoothGattCharacteristic.PROPERTY_READ == 0) {
            completed(null)
            return
        }
        pending = id
        readResult = completed
        if (!link.readCharacteristic(ch)) {
            pending = null
            readResult = null
            completed(null)
        }
    }

    /**
     * 写一个特征，和乐骑机车一样只看手机这边是否受理：仪表没有这个特征当作写成功；系统不受理时隔 100ms 重写，
     * 最多 [WRITE_ATTEMPTS] 次（乐骑机车不设上限），[required] 为 false 时重写不成也继续。仪表回的写入结果只记日志。
     */
    private fun write(id: UUID, value: ByteArray, attempt: Int, required: Boolean = true, onDone: () -> Unit, retry: (Int) -> Unit) {
        val link = gatt ?: return
        val ch = characteristic(id)
        if (ch == null || !canWrite(ch)) {
            onDone()
            return
        }
        val type = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        pending = id
        writeResult = { ok ->
            if (!ok) callbacks.onLog("乐骑 BLE：仪表回报写入 ${id.toString().substring(4, 8)} 未成功，继续")
            onDone()
        }
        if (link.writeCharacteristic(ch, value, type) == BluetoothStatusCodes.SUCCESS) return
        pending = null
        writeResult = null
        when {
            attempt + 1 < WRITE_ATTEMPTS -> later(100) { retry(attempt + 1) }
            required -> fail("仪表拒绝接收蓝牙配网参数")
            else -> {
                callbacks.onLog("乐骑 BLE：写入 ${id.toString().substring(4, 8)} 一直不被受理，跳过")
                onDone()
            }
        }
    }

    private fun later(delay: Long, action: () -> Unit) {
        main.postDelayed({ if (!closed) guarded("继续仪表配网", action) }, delay)
    }

    private fun guarded(operation: String, action: () -> Unit) {
        try {
            action()
        } catch (e: RuntimeException) {
            fail("$operation 失败（${e.javaClass.simpleName}）")
        }
    }

    private fun fail(message: String) {
        if (closed) return
        release()
        callbacks.onFailed(message)
    }

    override fun close() {
        if (Looper.myLooper() == main.looper) release() else main.post(::release)
    }

    private fun releaseGroup(after: () -> Unit = {}) {
        val channel = p2p ?: return after()
        p2p = null
        val manager = context.getSystemService(WifiP2pManager::class.java)
        if (ownGroup && manager != null) {
            ownGroup = false
            val done = object : WifiP2pManager.ActionListener {
                override fun onSuccess() { channel.close(); after() }
                override fun onFailure(reason: Int) { channel.close(); after() }
            }
            if (runCatching { manager.removeGroup(channel, done) }.isSuccess) return
        }
        ownGroup = false
        runCatching { channel.close() }
        after()
    }

    private fun release() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        gatt?.let { link ->
            runCatching { link.disconnect() }
            runCatching { link.close() }
        }
        gatt = null
        readResult = null
        writeResult = null
        runCatching { hotspot?.close() }
        hotspot = null
        releaseGroup()
    }

    private data class LocalAddress(val iface: String, val address: Inet4Address, val prefix: Int) {
        fun reaches(remote: Inet4Address): Boolean {
            if (address == remote || prefix !in 1..31) return false
            val mask = -1 shl (32 - prefix)
            fun Inet4Address.bits() = this.address.fold(0) { acc, part -> (acc shl 8) or (part.toInt() and 255) }
            return (address.bits() and mask) == (remote.bits() and mask)
        }
    }

    companion object {
        val SERVICE = uuid("aaa0")
        private val IP = uuid("aaa1")
        private val SSID = uuid("aaa2")
        private val PASSWORD = uuid("aaa3")
        private val MODE = uuid("aaa4")
        private val IDENTITY = uuid("aaa5")

        private const val MTU = 512
        /** 乐骑机车没有这一步的超时；这里给连接和发现服务一个上限。 */
        private const val CONNECT_TIMEOUT_MS = 30_000L
        private const val IDENTITY_READS = 5
        private const val MODE_READS = 3
        private const val WIFI_POLLS = 20
        private const val GROUP_ATTEMPTS = 3
        private const val WRITE_ATTEMPTS = 50
        private const val ADDRESS_TIMEOUT_MS = 60_000L

        /** 乐骑机车 2.0.7 认的仪表蓝牙名前缀（不分大小写），另有一份从服务器下发，拿不到。 */
        val NAME_PREFIXES = listOf("QJMT", "ITEY", "EY", "KTEY", "DTY", "EYB", "BXEY", "ITE")

        fun matchesName(name: String) = NAME_PREFIXES.any { name.uppercase().startsWith(it) }

        private val random = SecureRandom()

        /** 组名照乐骑机车：`DIRECT-<手机厂商>-<4 位数字>`；厂商名不合规时用 `DIRECT-MD-…`。 */
        fun groupName(manufacturer: String = Build.MANUFACTURER, digits: Int = random.nextInt(10_000)): String {
            val maker = manufacturer.filter { it.isLetterOrDigit() && it.code < 128 }.take(16)
            val head = if (maker.length >= 2) maker else "MD"
            return "DIRECT-$head-%04d".format(digits)
        }

        /** 乐骑机车用固定的 12345678；这里每次随机 8 位数字，长度和字符种类不变。 */
        fun passphrase(): String = (1..8).map { '0' + random.nextInt(10) }.joinToString("")

        /** `aaa1` 的回复：去掉 0 字节后，取开头的数字和点；"0.0.0.0"、"1"、"2" 和没有点的都不算。 */
        fun parseAddress(reply: String?): Inet4Address? {
            val numeric = reply?.takeWhile { it in '0'..'9' || it == '.' } ?: return null
            if (numeric == "0.0.0.0" || '.' !in numeric) return null
            val address = runCatching { InetAddresses.parseNumericAddress(numeric) as? Inet4Address }.getOrNull()
            return address?.takeUnless { it.isAnyLocalAddress || it.isLoopbackAddress || it.isMulticastAddress }
        }

        private fun text(value: ByteArray): String = value.takeWhile { it != 0.toByte() }.toByteArray().decodeToString().trim()

        private fun uuid(id: String) = UUID.fromString("0000$id-0000-1000-8000-00805f9b34fb")

        private fun canWrite(ch: BluetoothGattCharacteristic) = ch.properties and (
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
        ) != 0

        private fun localAddresses(iface: String? = null): List<LocalAddress> = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().flatMap { nic ->
                if (nic.isLoopback || !nic.isUp || (iface != null && nic.name != iface)) emptyList()
                else nic.interfaceAddresses.mapNotNull { entry ->
                    (entry.address as? Inet4Address)?.let { LocalAddress(nic.name, it, entry.networkPrefixLength.toInt()) }
                }
            }
        }.getOrDefault(emptyList())
    }
}
