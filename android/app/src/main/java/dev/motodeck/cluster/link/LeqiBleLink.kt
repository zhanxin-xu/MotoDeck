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
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.UUID

/**
 * 乐骑机车（尔雅方案）的蓝牙配网，顺序、间隔和兜底照乐骑机车 2.0.7 的连接页（docs/vehicles/leqi.md）：
 * 连 GATT → 发现服务 → 请求 MTU 512（不等结果）→ 读 `aaa5` 设备标识 → 写手机类型 0 → 每 300ms 读 `aaa4` 连接方式
 * （-3 只有蓝牙、-4 手机建 5GHz 直连组、-1 手机开热点，第 4 次还没读到就开热点）→ 写 `aaa2` 热点名、`aaa3` 密码、
 * `aaa4` "1" → 每秒读 `aaa1` 拿仪表 IP；60 秒没拿到就（重新）开热点再发一遍。
 * 写特征只看手机这边是否受理，不受理隔 100ms 再写，不设上限。仪表回 OK 之后蓝牙断开不影响投屏。所有状态在主线程上。
 *
 * **有意照搬、不要「改进」的地方**（本档的目标是和乐骑机车行为一致，差别只限平台做不到的，见 docs/vehicles/leqi.md）：
 * - 直连组密码固定 `12345678`、组名带原始厂商名：乐骑机车就这样建组，仪表端可能按它认；不换成随机密码。
 * - 连接 GATT、写特征、等直连可用、60 秒重开热点都不设超时或次数上限：乐骑机车没有，用户随时可以停止投屏。
 * - 结束时不移除 Wi‑Fi 直连组：乐骑机车不移除，下次连接直接沿用。
 * - 不要求仪表 IP 和手机在同一网段、读回的内容不去空白：乐骑机车不检查。
 * 乐骑机车会崩溃或卡住的地方（标识不足 12 位、IP 不合法）改成报错结束。
 */
@SuppressLint("MissingPermission")
internal class LeqiBleLink(
    private val context: Context,
    private val device: ClusterDevice,
    private val callbacks: ClusterLink.Callbacks,
) : ClusterLink {
    private val main = Handler(Looper.getMainLooper())
    /** 系统热点回调专用（同在主线程）：释放时清 [main] 的延迟任务，不能连带删掉系统排进来的热点回调。 */
    private val hotspotEvents = Handler(Looper.getMainLooper())
    private val addressTimeout = Runnable { onAddressTimeout() }
    private var gatt: BluetoothGatt? = null
    private var readResult: ((String) -> Unit)? = null
    private var pending: UUID? = null
    private var p2p: WifiP2pManager.Channel? = null
    /** 直连组拿到组信息后只发一次配网参数。 */
    private var groupUnsent = false
    private var groupFailures = 0
    private var hotspot: WifiManager.LocalOnlyHotspotReservation? = null
    private var hotspotFailures = 0
    /** 每次申请热点加一；旧申请迟到的回调据此丢弃（开着的就关掉）。 */
    private var hotspotRequest = 0
    /** 正在关旧热点或等系统回调；这期间不再重复申请（同一进程重复申请系统会抛异常）。 */
    private var hotspotOpening = false
    private var closed = false
    private var began = false
    private var identityRead = false
    private var modeDecided = false
    /** 每次配网加一；重新开热点后，上一轮还在排队的读 IP 就作废。 */
    private var provisionRound = 0
    /** 已读到仪表 IP、交出连接：不再读 IP，也不再因 60 秒没读到而重开热点。 */
    private var routed = false
    /** 仪表已回 OK：此后蓝牙断开不结束连接（乐骑机车也一样）。 */
    private var streaming = false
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
                gatt = adapter.getRemoteDevice(device.address)
                    .connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                if (gatt == null) fail("无法发起仪表蓝牙连接")
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(link: BluetoothGatt, status: Int, state: Int) = dispatch(link) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> if (!link.discoverServices()) lose("无法发现仪表蓝牙服务")
                BluetoothProfile.STATE_DISCONNECTED -> if (streaming) {
                    callbacks.onLog("乐骑：投屏中仪表蓝牙断开（$status），画面继续")
                    runCatching { link.close() }
                    gatt = null
                } else {
                    // 乐骑机车：仪表回 OK 之前蓝牙断开（含没连上），全部释放后从头重连
                    lose("仪表蓝牙断开（$status）")
                }
            }
        }

        override fun onServicesDiscovered(link: BluetoothGatt, status: Int) = dispatch(link) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("无法发现仪表蓝牙服务（$status）")
                return@dispatch
            }
            link.requestMtu(MTU)
            begin()
        }

        override fun onCharacteristicRead(
            link: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int,
        ) = dispatch(link) {
            if (pending != characteristic.uuid || readResult == null) return@dispatch
            val completed = readResult
            pending = null
            readResult = null
            // 和乐骑机车一样不看读取状态，只看读回的内容
            completed?.invoke(text(value))
        }
    }

    private fun begin() {
        if (began) return
        began = true
        val service = gatt?.getService(SERVICE)
        if (service == null) {
            fail("仪表没有提供乐骑互联的 AAA0 蓝牙服务")
            return
        }
        features = setOfNotNull(
            LeqiFrames.FEATURE_CONTROL.takeIf { service.getCharacteristic(uuid(it)) != null },
            LeqiFrames.FEATURE_TCP_VIDEO.takeIf { service.getCharacteristic(uuid(it)) != null },
        )
        callbacks.onLog("乐骑 BLE：仪表传输方式 ${LeqiFrames.Transport.of(features).label}")
        callbacks.onStatus("正在读取仪表信息…")
        if (device.name.uppercase().startsWith("ITE")) readIdentityTwice(0) else readIdentity(0)
    }

    /** 蓝牙名不以 ITE 开头：每秒读一次设备标识，读到为止；第 6 次读出去还没读到就放弃。 */
    private fun readIdentity(count: Int) {
        later(1_000) {
            if (identityRead) return@later
            read(IDENTITY) { identity ->
                if (identityRead) return@read
                identityRead = true
                // 标识是 12 位 MAC（后面可能带厂商激活码，不需要，也不写进日志）；乐骑机车遇到更短的会出错
                if (identity.length < 12) fail("仪表标识格式不对，请重启仪表后再试")
                else {
                    callbacks.onLog("乐骑 BLE：AAA5 设备标识已读取")
                    writePhoneType()
                }
            }
            if (identityRead) return@later
            if (count > 4) fail("读取仪表标识超时，请重启仪表后再试") else readIdentity(count + 1)
        }
    }

    /** 蓝牙名以 ITE 开头：隔 500ms 读两次，不看结果。 */
    private fun readIdentityTwice(done: Int) {
        if (done >= 2) {
            writePhoneType()
            return
        }
        later(500) {
            read(IDENTITY) {}
            readIdentityTwice(done + 1)
        }
    }

    private fun writePhoneType() = write(IDENTITY, byteArrayOf(0)) { readMode(0) }

    /**
     * 每 300ms 读一次连接方式。-3 只有蓝牙，-4 手机建直连组，-1 手机开热点，其他值接着读；
     * 第 4 次读出去时还没定下来就开热点。
     */
    private fun readMode(count: Int) {
        later(300) {
            if (modeDecided) return@later
            read(MODE) { mode ->
                if (modeDecided) return@read
                callbacks.onLog("乐骑 BLE：AAA4 连接方式 ${mode.toIntOrNull()?.toString() ?: "无法识别"}")
                when (mode) {
                    "-3" -> { modeDecided = true; fail("仪表当前只开了蓝牙连接，请在仪表上选择 Wi‑Fi 互联后重试") }
                    "-4" -> { modeDecided = true; onGroupMode() }
                    "-1" -> { modeDecided = true; startHotspot() }
                }
            }
            if (modeDecided) return@later
            if (count > 2) {
                modeDecided = true
                callbacks.onLog("乐骑 BLE：连接方式读不到，改用手机热点")
                startHotspot()
            } else {
                readMode(count + 1)
            }
        }
    }

    /** 仪表要直连组：手机热点开着时请用户先关；Wi‑Fi 关着时试着打开，打不开就改用手机热点。 */
    private fun onGroupMode() {
        if (wifiApEnabled()) {
            fail("请手动关闭手机热点后再试")
            return
        }
        val wifi = context.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val wifiOn = wifi != null && (wifi.isWifiEnabled || runCatching { wifi.setWifiEnabled(true) }.getOrDefault(false))
        if (!wifiOn) {
            callbacks.onLog("乐骑：手机 Wi‑Fi 没开、也打不开，改用手机热点")
            startHotspot()
            return
        }
        callbacks.onStatus("正在建立手机 Wi‑Fi 直连组…")
        val manager = context.getSystemService(WifiP2pManager::class.java)
        val channel = manager?.initialize(context, main.looper) {
            p2p = null
            // 配网中系统直连服务断了就再也等不到回调：从头重连；已交出连接时由视频口决定
            if (!closed && !routed) lose("Wi‑Fi 直连通道断开") else if (!closed) callbacks.onLog("乐骑：Wi‑Fi 直连通道断开")
        }
        if (manager == null || channel == null) {
            fail("手机不支持 Wi‑Fi 直连")
            return
        }
        p2p = channel
        groupFailures = 0
        groupUnsent = true
        awaitP2p(manager, channel)
    }

    /** 等 Wi‑Fi 直连可用（每 300ms 看一次，不设上限），再查手机现有的组。 */
    private fun awaitP2p(manager: WifiP2pManager, channel: WifiP2pManager.Channel) {
        manager.requestP2pState(channel) { state ->
            if (closed || p2p !== channel) return@requestP2pState
            if (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED) requestGroup(manager, channel)
            else later(300) { awaitP2p(manager, channel) }
        }
    }

    private fun requestGroup(manager: WifiP2pManager, channel: WifiP2pManager.Channel) {
        manager.requestGroupInfo(channel) { group ->
            if (closed || p2p !== channel) return@requestGroupInfo
            guarded("建立 Wi‑Fi 直连组") { onGroupInfo(group, manager, channel) }
        }
    }

    /** 没有组就建；手机是组主就沿用；手机加入了别人的组就先退出再建，退不出就再查一次。 */
    private fun onGroupInfo(group: WifiP2pGroup?, manager: WifiP2pManager, channel: WifiP2pManager.Channel) {
        when {
            group == null -> later(200) { createGroup(manager, channel) }
            group.isGroupOwner -> if (groupUnsent) {
                groupUnsent = false
                callbacks.onLog("乐骑：Wi‑Fi 直连组已就绪")
                provision(group.networkName.orEmpty(), group.passphrase.orEmpty())
            }
            else -> manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { if (!closed && p2p === channel) later(200) { createGroup(manager, channel) } }
                override fun onFailure(reason: Int) { if (!closed && p2p === channel) requestGroup(manager, channel) }
            })
        }
    }

    /** 组名 `DIRECT-<手机厂商>-<4 位数字>`、密码 12345678、5GHz；第 3 次建组失败改用手机热点。 */
    private fun createGroup(manager: WifiP2pManager, channel: WifiP2pManager.Channel) {
        val config = WifiP2pConfig.Builder()
            .setNetworkName(groupName())
            .setPassphrase(PASSPHRASE)
            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
            .build()
        manager.createGroup(channel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (!closed && p2p === channel) requestGroup(manager, channel)
            }

            override fun onFailure(reason: Int) {
                if (closed || p2p !== channel) return
                callbacks.onLog("乐骑：建直连组失败（$reason），第 ${++groupFailures} 次")
                if (groupFailures > 2) {
                    runCatching { manager.removeGroup(channel, null) }
                    later(500) { startHotspot() }
                } else {
                    requestGroup(manager, channel)
                }
            }
        })
    }

    /** 开手机本地热点；这次连接已经开着一个时先关掉、等 2 秒。失败隔 1 秒重开，连续 5 次后放弃。 */
    private fun startHotspot(retry: Boolean = false) {
        if (closed) return
        // 上一轮配网（写参数、读 IP、60 秒计时）到此作废，免得在新热点起来前读到旧 IP
        provisionRound++
        main.removeCallbacks(addressTimeout)
        if (hotspotOpening) return
        hotspotOpening = true
        if (!retry) hotspotFailures = 0
        callbacks.onStatus("正在开启手机本地热点…")
        val open = hotspot ?: return openHotspot()
        hotspot = null
        runCatching { open.close() }
        later(2_000) { openHotspot() }
    }

    private fun openHotspot() {
        val wifi = context.getSystemService(WifiManager::class.java)
        if (wifi == null) {
            fail("手机无法建立本地热点")
            return
        }
        val request = ++hotspotRequest
        val callback = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                if (closed || request != hotspotRequest) {
                    reservation.close()
                    return
                }
                hotspotOpening = false
                hotspot = reservation
                hotspotFailures = 0
                val config = reservation.softApConfiguration
                guarded("发送本地热点参数") { provision(config.ssid.orEmpty(), config.passphrase.orEmpty()) }
            }

            override fun onFailed(reason: Int) {
                if (closed || request != hotspotRequest) return
                hotspotOpening = false
                callbacks.onLog("乐骑：本地热点开启失败（$reason）")
                if (hotspotFailures > 4) {
                    fail("连接异常，请开关 Wi‑Fi 后再试")
                } else {
                    hotspotFailures++
                    later(1_000) { startHotspot(retry = true) }
                }
            }

            override fun onStopped() {
                if (closed || request != hotspotRequest) return
                runCatching { hotspot?.close() }
                hotspot = null
                // 已交出连接后热点没了，视频口随之断开，乐骑机车也会因此从头重连
                if (routed) lose("手机本地热点已关闭")
                else startHotspot(retry = true)
            }
        }
        try {
            wifi.startLocalOnlyHotspot(callback, hotspotEvents)
        } catch (e: RuntimeException) {
            hotspotOpening = false
            fail("手机无法建立本地热点（${e.javaClass.simpleName}）")
        }
    }

    /** 依次写热点名、密码、"1"，再每秒读一次仪表 IP；60 秒没读到就重新开热点。 */
    private fun provision(ssid: String, password: String) {
        val round = ++provisionRound
        callbacks.onStatus("正在通过蓝牙发送配网参数…")
        write(SSID, ssid.encodeToByteArray(), round) {
            write(PASSWORD, password.encodeToByteArray(), round) {
                write(MODE, "1".encodeToByteArray(), round) {
                    callbacks.onStatus("等待仪表加入手机网络…")
                    main.removeCallbacks(addressTimeout)
                    main.postDelayed(addressTimeout, ADDRESS_TIMEOUT_MS)
                    awaitAddress(round)
                }
            }
        }
    }

    private fun awaitAddress(round: Int) {
        later(1_000) {
            if (routed || round != provisionRound) return@later
            read(IP) { reply ->
                if (routed || round != provisionRound) return@read
                val ip = ipText(reply) ?: return@read
                val remote = runCatching { InetAddresses.parseNumericAddress(ip) as? Inet4Address }.getOrNull()
                if (remote == null) {
                    fail("仪表回的 IP 地址无法识别")
                    return@read
                }
                routed = true
                main.removeCallbacks(addressTimeout)
                val local = localAddresses().let { all -> all.firstOrNull { it.reaches(remote) } ?: all.firstOrNull() }
                callbacks.onLog("乐骑配网成功：${local?.iface ?: "?"} → ${remote.hostAddress}")
                callbacks.onRoute(
                    ClusterRoute(
                        local?.iface ?: "", local?.address ?: ANY, remote, device.name,
                        peerName = device.name, features = features,
                    ),
                )
            }
            awaitAddress(round)
        }
    }

    /** 60 秒没读到仪表 IP：重新开手机热点、再发一遍配网参数（乐骑机车的做法）。 */
    private fun onAddressTimeout() {
        if (closed || routed) return
        callbacks.onLog("乐骑：仪表 60 秒内没有报 IP，重新开手机热点")
        startHotspot()
    }

    private fun dispatch(link: BluetoothGatt, operation: () -> Unit) {
        main.post { if (!closed && gatt === link) guarded("处理蓝牙配网回复", operation) }
    }

    /** 读一个特征；仪表没有这个特征或系统不受理时什么也不做（不回调），由调用方按节奏再读。 */
    private fun read(id: UUID, completed: (String) -> Unit) {
        val link = gatt ?: return
        val service = link.getService(SERVICE)
        if (service == null) {
            fail("仪表没有提供乐骑互联的 AAA0 蓝牙服务")
            return
        }
        val ch = service.getCharacteristic(id) ?: return
        // 回调经主线程转发，受理后再登记不会错过
        if (!link.readCharacteristic(ch)) return
        pending = id
        readResult = completed
    }

    /**
     * 写一个特征，只看手机这边是否受理（不等仪表回写入结果）：受理了或仪表没有这个特征就继续；
     * 不受理隔 100ms 再写，不设上限。
     */
    private fun write(id: UUID, value: ByteArray, round: Int? = null, next: () -> Unit) {
        // 配网参数的写入属于某一轮；热点重开后旧一轮的重写直接停下
        if (round != null && round != provisionRound) return
        val link = gatt ?: return
        val service = link.getService(SERVICE)
        if (service == null) {
            fail("仪表没有提供乐骑互联的 AAA0 蓝牙服务")
            return
        }
        val ch = service.getCharacteristic(id)
        if (ch == null || link.writeCharacteristic(ch, value, ch.writeType) == BluetoothStatusCodes.SUCCESS) {
            next()
        } else {
            later(100) { write(id, value, round, next) }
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

    private fun lose(message: String) {
        if (closed) return
        release()
        callbacks.onLost?.invoke(message) ?: callbacks.onFailed(message)
    }

    override fun onStreaming() {
        main.post { streaming = true }
    }

    override fun close() {
        if (Looper.myLooper() == main.looper) release() else main.post(::release)
    }

    /** 关蓝牙和热点；Wi‑Fi 直连组和乐骑机车一样不移除，只关掉 MotoDeck 的直连通道。 */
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
        runCatching { hotspot?.close() }
        hotspot = null
        p2p?.let { runCatching { it.close() } }
        p2p = null
    }

    /** 手机热点是否开着（隐藏接口，读不到时当作没开）。 */
    private fun wifiApEnabled(): Boolean = runCatching {
        val wifi = context.getSystemService(WifiManager::class.java) ?: return false
        wifi.javaClass.getMethod("isWifiApEnabled").invoke(wifi) as Boolean
    }.getOrDefault(false)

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
        private const val ADDRESS_TIMEOUT_MS = 60_000L
        /** 固定密码，有意照搬乐骑机车（见类注释），不是疏漏。 */
        private const val PASSPHRASE = "12345678"
        private val ANY = InetAddress.getByAddress(ByteArray(4)) as Inet4Address

        /** 乐骑机车 2.0.7 认的仪表蓝牙名前缀（不分大小写），另有一份从服务器下发，拿不到。 */
        val NAME_PREFIXES = listOf("QJMT", "ITEY", "EY", "KTEY", "DTY", "EYB", "BXEY", "ITE")

        fun matchesName(name: String) = NAME_PREFIXES.any { name.uppercase().startsWith(it) }

        /** 组名照乐骑机车：`DIRECT-<手机厂商>-<当前毫秒数除以 10000 的余数，4 位>`。 */
        fun groupName(manufacturer: String = Build.MANUFACTURER, millis: Long = System.currentTimeMillis()): String =
            "DIRECT-$manufacturer-%04d".format(millis % 10_000)

        /**
         * `aaa1` 的回复（已截到第一个 0 字节）：等于 "0.0.0.0"、"1"、"2" 或没有点的不算；
         * 算数的取开头连续的数字和点。
         */
        fun ipText(reply: String): String? {
            if (reply == "0.0.0.0" || reply == "1" || reply == "2" || '.' !in reply) return null
            return reply.takeWhile { it in '0'..'9' || it == '.' }
        }

        /** 读回的内容截到第一个 0 字节。 */
        private fun text(value: ByteArray): String = value.takeWhile { it != 0.toByte() }.toByteArray().decodeToString()

        private fun uuid(id: String) = UUID.fromString("0000$id-0000-1000-8000-00805f9b34fb")

        private fun localAddresses(): List<LocalAddress> = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().flatMap { nic ->
                if (nic.isLoopback || !nic.isUp) emptyList()
                else nic.interfaceAddresses.mapNotNull { entry ->
                    (entry.address as? Inet4Address)?.let { LocalAddress(nic.name, it, entry.networkPrefixLength.toInt()) }
                }
            }
        }.getOrDefault(emptyList())
    }
}
