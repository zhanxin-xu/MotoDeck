// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：EasyConnBleLink.kt（上游 4e2ebf2 + #271~#280，
// 含 #276 的建网轮询、Wi-Fi 直连组复用 / 清理与 BUSY 重试）。配网与建组流程逐项保留；
// 改动：交出 MotoDeck 的 ClusterRoute（不再依赖 CarWithin 的 Target / P2pController），
// 扫描时按车辆配置的蓝牙名前缀匹配，权限只保留 Android 13+ 的组合（MotoDeck minSdk 34）。
// 选特征、写入方式、重试、握手回应和 0x50 各状态的处理按亿连骑行 5.4.1（versionCode 42）的行为补充，
// 只对照行为，没有使用其代码。见 docs/vehicles/easyride.md。
package dev.motodeck.cluster.link

import android.Manifest
import dev.motodeck.cluster.vehicle.LinkSpec
import dev.motodeck.launch.WifiState
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.NetworkInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * 亿连仪表的蓝牙配网：握手后问仪表怎么建网（`0x50`），按它的回答三选一：
 * - 2：手机建 Wi‑Fi 直连组，把热点名和密码发给仪表（450RR 曼岛一代，KY055D46 / channel 21318）；
 * - 1：手机加入仪表给出的直连设备（[EasyConnP2pLink]）；
 * - 0：已在同一个局域网，用 mDNS 找仪表，找不到再按 2 处理。
 */
@SuppressLint("MissingPermission")
class EasyConnBleLink(
    private val context: Context,
    private val device: ClusterDevice,
    private val phoneId: String,
    private val onStatus: (String, Boolean) -> Unit,
    private val onLog: (String) -> Unit,
    private val onRoute: (ClusterRoute) -> Unit,
    private val onFailed: (String) -> Unit,
) : ClusterLink {
    class Scanner(
        private val context: Context,
        /** 仪表广播这些服务之一也算认得；空表示只按蓝牙名认（乐骑）。 */
        private val services: Set<UUID>,
        private val matchesName: (String) -> Boolean,
        private val protocolName: String,
        private val binding: (ClusterDevice) -> ClusterDevice = { it },
        /** 仪表和很多别的设备都用的服务：列出来让用户选，不当作认得。 */
        private val genericServices: Set<UUID> = emptySet(),
    ) : ClusterScanner {
        constructor(context: Context, spec: LinkSpec.EasyConnBle) : this(
            context, EasyConnBleChannel.OWN_SERVICES,
            { name -> spec.namePrefixes.any { name.startsWith(it, ignoreCase = true) } ||
                spec.nameKeywords.any { name.contains(it, ignoreCase = true) } },
            "亿连", genericServices = EasyConnBleChannel.GENERIC_SERVICES,
        )

        private val main = Handler(Looper.getMainLooper())
        private val mutableState = MutableStateFlow(ScanState())
        override val state = mutableState.asStateFlow()
        private var scanner: BluetoothLeScanner? = null
        private var callback: ScanCallback? = null
        private var showAll = false
        private val timeout = Runnable { stop() }

        override fun start(showAll: Boolean) {
            stop()
            this.showAll = showAll
            mutableState.value = ScanState()
            if (!hasPermissions(context, scan = true)) {
                stop("请允许蓝牙与附近设备权限")
                return
            }
            try {
                val bleScanner = adapter(context)?.bluetoothLeScanner
                if (bleScanner == null) {
                    stop("请开启蓝牙后重新扫描仪表")
                    return
                }
                val candidate = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        val bleDevice = result.device ?: return
                        val name = (result.scanRecord?.deviceName ?: runCatching { bleDevice.name }.getOrNull()).orEmpty().trim()
                        val advertised = result.scanRecord?.serviceUuids.orEmpty().map(ParcelUuid::getUuid)
                        val known = advertised.any { it in services } || matchesName(name)
                        if (!known && (name.isEmpty() || !(showAll || advertised.any { it in genericServices }))) return
                        val found = binding(ClusterDevice(
                            bleDevice.address, name.ifEmpty { "$protocolName (${bleDevice.address.takeLast(5)})" },
                        ))
                        main.post {
                            if (callback !== this) return@post
                            val current = mutableState.value
                            if (current.devices.none { it.address == found.address }) {
                                mutableState.value = current.copy(
                                    devices = current.devices + found,
                                    unsure = if (known) current.unsure else current.unsure + found.address,
                                )
                            }
                        }
                    }

                    override fun onScanFailed(errorCode: Int) {
                        main.post { if (callback === this) stop("仪表蓝牙扫描失败（$errorCode）") }
                    }
                }
                scanner = bleScanner
                callback = candidate
                mutableState.value = ScanState(status = "正在扫描$protocolName 仪表蓝牙…", scanning = true)
                bleScanner.startScan(
                    null,
                    ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                    candidate,
                )
                main.postDelayed(timeout, 15_000)
            } catch (_: SecurityException) {
                stop("请允许蓝牙扫描权限")
            } catch (_: IllegalStateException) {
                stop("请开启蓝牙后重新扫描仪表")
            }
        }

        override fun stop() = stop(null)

        fun stop(status: String?) {
            main.removeCallbacks(timeout)
            callback?.let { cb -> runCatching { scanner?.stopScan(cb) } }
            callback = null
            scanner = null
            val current = mutableState.value
            if (status != null || current.scanning) {
                mutableState.value = current.copy(
                    scanning = false,
                    status = status ?: if (current.devices.isEmpty())
                        "未找到$protocolName 仪表蓝牙，请打开仪表「连接设置 → WIFI连接」页面后重试"
                    else "点击下方仪表蓝牙开始配网连接",
                )
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val assembler = EasyConnBleFrames.FrameAssembler()
    private val writeQueue = ArrayDeque<ByteArray>()
    private var gatt: BluetoothGatt? = null
    private var channel: EasyConnBleChannel? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var writeInFlight = false
    /** 亿连骑行要仪表确认每次写入；没有回应时改用不确认的写法再试一次。 */
    private var unconfirmedWrites = false
    private var connectRetries = 0
    /** 收到过仪表的握手回应。 */
    private var greeted = false
    private var wantsPhoneIp = false
    private var receivedChunks = 0
    private var receivedFrames = 0
    private var firstBytes = ""
    private var afterBond: (() -> Unit)? = null
    private var bondReceiverRegistered = false
    private var bondTried = false
    /** 仪表要手机加入它的直连设备时，由它接着连。 */
    private var child: ClusterLink? = null
    private var discovery: EasyConnDiscovery? = null
    private var requestedFrequency = 0
    private var closed = false
    private var routeDelivered = false
    private var deliveredRemoteIp: String? = null
    private var buildNetRetries = 0
    private var createGroupRetries = 0
    private var p2pStarted = false
    private var apInfoSent = false
    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var receiverRegistered = false
    private var p2pInterface: String? = null
    private var localIp: Inet4Address? = null

    private val connectTimeout = Runnable {
        fail("亿连蓝牙配网超时：请让仪表停在「WIFI连接」二维码页面后重试，仪表显示二维码时可以改用扫码连接")
    }
    private val writeTimeout = Runnable {
        val ch = channel
        if (!greeted && !unconfirmedWrites && ch != null && ch.confirmedWrite && ch.canWriteWithoutResponse) {
            // 上一次写入还占着系统的队列，只能重新连
            onLog("亿连 BLE：仪表不确认写入，改用不确认的写法重新连接")
            unconfirmedWrites = true
            reopen()
        } else fail("亿连仪表蓝牙写入超时")
    }
    private val noReplyTask = Runnable {
        onLog("亿连 BLE：握手没有回应（${receivedSummary()}），再发一次")
        if (channel?.canWriteWithoutResponse == true) unconfirmedWrites = true
        sendHandshake(retry = false)
    }
    private val giveUpTask = Runnable {
        onLog("亿连 BLE：握手仍没有回应（${receivedSummary()}）")
        fail("仪表没有回应蓝牙握手：请把仪表切到显示二维码的投屏页面，改用扫码连接")
    }
    private val createGroupTask = Runnable {
        if (!closed && !apInfoSent) createGroupInternal()
    }
    private val buildNetRetryTask = Runnable {
        if (!closed && !p2pStarted) {
            enqueueFrame(EasyConnBleFrames.buildNetRequestFrame())
        }
    }
    private val groupPollTask = object : Runnable {
        override fun run() {
            if (closed || apInfoSent) return
            queryGroupInfo()
            main.postDelayed(this, 400)
        }
    }

    private val noBuildNetTask = Runnable {
        fail("仪表回应了蓝牙握手，但不支持用蓝牙配网：请把仪表切到显示二维码的投屏页面，改用扫码连接")
    }

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val bonded = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
            if (closed || !bonded.address.equals(device.address, ignoreCase = true)) return
            when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                BluetoothDevice.BOND_BONDED -> afterBond?.let { afterBond = null; onLog("亿连 BLE：已和仪表蓝牙配对"); it() }
                BluetoothDevice.BOND_NONE -> if (afterBond != null) fail("没有和仪表蓝牙配对：请在系统提示里点「配对」后重试")
            }
        }
    }

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (closed) return
            if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION == intent.action) {
                @Suppress("DEPRECATION")
                val networkInfo = intent.getParcelableExtra<NetworkInfo>(WifiP2pManager.EXTRA_NETWORK_INFO)
                if (networkInfo != null && !networkInfo.isConnected) {
                    if (routeDelivered) {
                        fail("P2P 热点已断开")
                    }
                } else {
                    queryGroupInfo()
                }
            }
        }
    }

    override fun start() {
        main.post {
            if (closed) return@post
            if (!hasPermissions(context, scan = false)) {
                fail("请先授予蓝牙及附近 Wi-Fi 设备权限")
                return@post
            }
            val bluetooth = adapter(context)
            if (bluetooth?.isEnabled != true) {
                fail("请开启蓝牙后重试")
                return@post
            }
            onStatus("正在连接仪表蓝牙 ${device.name}…", true)
            onLog("亿连 BLE：开始连接 ${device.name} (${device.address})")
            main.postDelayed(connectTimeout, 40_000)
            open()
        }
    }

    private fun open() {
        if (closed) return
        try {
            gatt = adapter(context)?.getRemoteDevice(device.address)
                ?.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) fail("无法发起仪表蓝牙连接")
        } catch (e: RuntimeException) {
            fail("仪表蓝牙连接异常：${e.message}")
        }
    }

    private fun closeGatt() {
        val active = gatt
        gatt = null
        channel = null
        notifyChar = null
        writeChar = null
        writeInFlight = false
        writeQueue.clear()
        assembler.reset()
        for (task in listOf(writeTimeout, noReplyTask, giveUpTask, buildNetRetryTask)) main.removeCallbacks(task)
        if (active != null) {
            runCatching { active.disconnect() }
            runCatching { active.close() }
        }
    }

    private fun reopen() {
        closeGatt()
        main.postDelayed({ open() }, RECONNECT_DELAY_MS)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = onMain(g) {
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                when {
                    routeDelivered -> onLog("亿连 BLE：蓝牙通道已断开（status=$status），保持当前 Wi-Fi 投屏")
                    child != null || discovery != null -> {
                        onLog("亿连 BLE：蓝牙通道已断开（status=$status），继续连接仪表的网络")
                        closeGatt()
                    }
                    !greeted && afterBond == null && ++connectRetries <= MAX_CONNECT_RETRIES -> {
                        onLog("亿连 BLE：蓝牙断开（status=$status），重新连接（第 $connectRetries 次）")
                        reopen()
                    }
                    else -> fail("仪表蓝牙已断开（status=$status）")
                }
                return@onMain
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                onStatus("蓝牙已连接，正在发现服务…", true)
                onLog("亿连 BLE：GATT 已连接，发现服务")
                if (!g.discoverServices()) fail("无法发现仪表蓝牙服务")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = onMain(g) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("发现仪表蓝牙服务失败（$status）")
                return@onMain
            }
            onLog("亿连 BLE：仪表服务 ${describe(g)}")
            val chosen = EasyConnBleChannel.select(
                g.services.flatMap { s -> s.characteristics.map { EasyConnBleChannel.Characteristic(s.uuid, it.uuid, it.properties) } },
            )
            val notify = chosen?.let { g.getService(it.notify.service)?.getCharacteristic(it.notify.uuid) }
            val write = chosen?.let { g.getService(it.write.service)?.getCharacteristic(it.write.uuid) }
            if (chosen == null || notify == null || write == null) {
                fail("这个蓝牙设备没有亿连配网通道：请确认选的是仪表，或改用扫码连接")
                return@onMain
            }
            channel = chosen
            notifyChar = notify
            writeChar = write
            if (!chosen.confirmedWrite) unconfirmedWrites = true
            onLog("亿连 BLE：用 ${chosen.label} 通道${if (chosen.encoded) "（内容编码）" else ""}")
            enableNotifications(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = onMain(g) {
            if (descriptor.uuid != EasyConnBleFrames.CCCD_UUID) return@onMain
            if (status != BluetoothGatt.GATT_SUCCESS) {
                if (!bondFor(g, status) { enableNotifications(g) }) fail("启用仪表蓝牙通知失败（$status）")
                return@onMain
            }
            handshakeSoon(g)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            val copy = value.copyOf()
            onMain(g) { if (ch.uuid == notifyChar?.uuid) handleIncoming(copy) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) = onMain(g) {
            if (ch.uuid != writeChar?.uuid) return@onMain
            main.removeCallbacks(writeTimeout)
            writeInFlight = false
            if (status != BluetoothGatt.GATT_SUCCESS) {
                writeQueue.clear()
                when {
                    bondFor(g, status) { if (greeted) requestNet() else sendHandshake(retry = true) } -> {}
                    !greeted && !unconfirmedWrites && channel?.canWriteWithoutResponse == true -> {
                        onLog("亿连 BLE：写入失败（$status），改用不确认的写法")
                        unconfirmedWrites = true
                        sendHandshake(retry = true)
                    }
                    else -> fail("仪表蓝牙写入失败（$status）")
                }
                return@onMain
            }
            main.postDelayed({ if (!closed) pumpWrites() }, 15)
        }
    }

    /** 服务和特征的短编号加属性位，只用来判断该走哪种通道。 */
    private fun describe(g: BluetoothGatt) = g.services.joinToString("；") { s ->
        "${shortId(s.uuid)}[${s.characteristics.joinToString(" ") { "${shortId(it.uuid)}:${it.properties.toString(16)}" }}]"
    }

    private fun enableNotifications(g: BluetoothGatt) {
        val ch = notifyChar ?: return
        if (!g.setCharacteristicNotification(ch, true)) return fail("无法启用仪表蓝牙通知")
        val cccd = ch.getDescriptor(EasyConnBleFrames.CCCD_UUID)
        if (cccd == null) {
            onLog("亿连 BLE：仪表没有通知描述符，直接握手")
            return handshakeSoon(g)
        }
        val value = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        if (g.writeDescriptor(cccd, value) != BluetoothStatusCodes.SUCCESS) fail("无法启用仪表蓝牙通知")
    }

    /** 仪表要求加密（状态 5 / 15）时先配对，成功后做 [then]；不是这种情况、或已经配过一次时返回 false。 */
    private fun bondFor(g: BluetoothGatt, status: Int, then: () -> Unit): Boolean {
        if (status != BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION && status != BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION) return false
        if (bondTried) return false
        bondTried = true
        for (task in listOf(noReplyTask, giveUpTask)) main.removeCallbacks(task)
        if (g.device.bondState == BluetoothDevice.BOND_BONDED) {
            main.postDelayed({ if (!closed && gatt === g) then() }, 500)
            return true
        }
        onStatus("仪表要求蓝牙配对，请在系统提示里确认…", true)
        onLog("亿连 BLE：仪表要求配对（$status）")
        afterBond = { if (gatt === g) then() }
        if (!bondReceiverRegistered) {
            // 系统广播，来自蓝牙进程
            context.registerReceiver(bondReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), Context.RECEIVER_EXPORTED)
            bondReceiverRegistered = true
        }
        // 系统可能已经自己开始配对，这时 createBond 返回 false，等广播即可
        if (!g.device.createBond() && g.device.bondState != BluetoothDevice.BOND_BONDING) {
            afterBond = null
            return false
        }
        return true
    }

    private fun handshakeSoon(g: BluetoothGatt) {
        onStatus("正在与仪表蓝牙握手…", true)
        onLog("亿连 BLE：通知已启用，1 秒后握手 (0x30)")
        main.postDelayed({ if (!closed && gatt === g) sendHandshake(retry = true) }, HANDSHAKE_DELAY_MS)
    }

    private fun sendHandshake(retry: Boolean) {
        if (closed || greeted) return
        for (task in listOf(noReplyTask, giveUpTask)) main.removeCallbacks(task)
        if (retry) main.postDelayed(noReplyTask, NO_REPLY_MS) else main.postDelayed(giveUpTask, GIVE_UP_MS)
        enqueueFrame(EasyConnBleFrames.handshakeFrame(phoneId))
    }

    private fun receivedSummary() =
        if (receivedChunks == 0) "没收到任何数据" else "收到 $receivedChunks 段、$receivedFrames 个完整帧，开头 $firstBytes"

    private fun handleIncoming(chunk: ByteArray) {
        // 只记帧头三个字节：后面可能有仪表的编号和口令
        if (receivedChunks++ == 0) firstBytes = chunk.take(3).joinToString(" ") { "%02x".format(it) }
        for (raw in assembler.append(chunk)) {
            receivedFrames++
            val frame = if (channel?.encoded != true || raw.payload.isEmpty()) raw else {
                val clear = EasyConnBleCodec.decode(raw.payload)
                if (clear == null) onLog("亿连 BLE：帧 0x${raw.cmd.toString(16)} 解码失败，按原文处理")
                raw.copy(payload = clear ?: raw.payload)
            }
            handleFrame(frame)
            if (closed) return
        }
    }

    private fun handleFrame(frame: EasyConnBleFrames.Frame) {
        when (frame.cmd) {
            EasyConnBleFrames.CMD_HANDSHAKE_REQ, EasyConnBleFrames.CMD_HANDSHAKE_RESP, EasyConnBleFrames.CMD_HANDSHAKE_RESP_HUD -> onHello(frame)
            EasyConnBleFrames.CMD_BUILD_NET -> onBuildNet(frame)
            EasyConnBleFrames.CMD_CAR_NET_INFO -> {
                val ip = EasyConnBleFrames.parseCarIpv4(frame.payload)
                onLog("亿连 BLE：收到仪表网络信息 (0x53)${if (ip == null) "，里面没有可用的地址" else ""}")
                if (ip != null) deliverRoute(ip)
            }
            EasyConnBleFrames.CMD_SYNC_TIME -> {
                val now = System.currentTimeMillis()
                enqueueFrame(EasyConnBleFrames.syncTimeFrame(now, TimeZone.getDefault().getOffset(now)))
            }
            EasyConnBleFrames.CMD_QUERY_TIME ->
                enqueueFrame(EasyConnBleFrames.queryTimeFrame(SimpleDateFormat("dd.MM.yyyy HH:mm:ss:zzz", Locale.US).format(Date())))
            else -> onLog("亿连 BLE：收到帧 cmd=0x${frame.cmd.toString(16)} len=${frame.payload.size}")
        }
    }

    private fun onHello(frame: EasyConnBleFrames.Frame) {
        val hello = EasyConnBleFrames.parseHello(frame)
        val cmd = "0x${frame.cmd.toString(16)}"
        // 有的蓝牙模块会把手机发的内容原样弹回来，那不是仪表的回应
        if (hello == null && frame.cmd == EasyConnBleFrames.CMD_HANDSHAKE_REQ) return onLog("亿连 BLE：收到手机自己发的握手 ($cmd)，忽略")
        if (greeted) return onLog("亿连 BLE：又收到握手回应 ($cmd)，忽略")
        greeted = true
        for (task in listOf(noReplyTask, giveUpTask)) main.removeCallbacks(task)
        onLog("亿连 BLE：收到握手回应 ($cmd，${frame.payload.size} 字节，字段 ${EasyConnBleFrames.helloFields(frame)})，能力 ${hello?.functions ?: "未知"}，channel ${hello?.channel ?: "未知"}")
        if (frame.cmd == EasyConnBleFrames.CMD_HANDSHAKE_RESP_HUD)
            return fail("这块仪表的蓝牙只接收导航信息，不能用来投屏：请把仪表切到显示二维码的投屏页面，改用扫码连接")
        if (hello?.canBuildNet != true) {
            // 亿连骑行遇到没声明的仪表不会请求建网；试一次，没回应就早点告诉用户换扫码，不等到总超时
            onLog("亿连 BLE：仪表没有声明支持蓝牙配网，仍然试一次")
            main.postDelayed(noBuildNetTask, NO_BUILD_NET_MS)
        }
        wantsPhoneIp = hello?.wantsPhoneIp == true
        if (hello?.needsVerify == true) enqueueFrame(EasyConnBleFrames.verifyResultFrame())
        onStatus("蓝牙握手成功，正在请求建网…", true)
        requestNet()
    }

    private fun requestNet() {
        buildNetRetries = 0
        enqueueFrame(EasyConnBleFrames.buildNetRequestFrame())
    }

    private fun onBuildNet(frame: EasyConnBleFrames.Frame) {
        val net = EasyConnBleFrames.parseBuildNet(frame.payload)
        greeted = true
        for (task in listOf(noReplyTask, giveUpTask, noBuildNetTask)) main.removeCallbacks(task)
        // 已经按仪表的回答开始建网，之后重复的状态不再处理
        if (p2pStarted || child != null || discovery != null) return onLog("亿连 BLE：建网中又收到 0x50 status=${net?.status}，忽略")
        main.removeCallbacks(buildNetRetryTask)
        if (net?.status != EasyConnBleFrames.BUILD_STATUS_NOT_READY) onLog("亿连 BLE：建网响应 (0x50) status=${net?.status}")
        when (net?.status) {
            EasyConnBleFrames.BUILD_STATUS_NOT_READY -> {
                if (++buildNetRetries == 1 || buildNetRetries % 10 == 0) onLog("亿连 BLE：建网响应 (0x50) status=-1（第 $buildNetRetries 次）")
                main.postDelayed(buildNetRetryTask, 600)
            }
            EasyConnBleFrames.BUILD_STATUS_PHONE_P2P_GO -> startPhoneGroup(net.phoneApFrequency)
            EasyConnBleFrames.BUILD_STATUS_SAME_LAN -> findOnLan(net.phoneApFrequency)
            EasyConnBleFrames.BUILD_STATUS_JOIN_CLUSTER -> joinCluster(net.cluster)
            EasyConnBleFrames.BUILD_STATUS_DENIED -> fail("仪表拒绝了连接：请在仪表上允许手机连接后重试，或改用扫码连接")
            else -> fail("仪表返回未知建网状态（status=${net?.status}），请改用扫码连接")
        }
    }

    private fun startPhoneGroup(frequency: Int) {
        if (p2pStarted) return
        p2pStarted = true
        requestedFrequency = frequency
        if (frequency > 0) onLog("亿连 BLE：仪表指定热点频率 $frequency MHz")
        startP2pGroup()
    }

    /** 状态 1：加入仪表给出的直连设备。之后和扫码直连一样，蓝牙断开不影响。 */
    private fun joinCluster(net: EasyConnBleFrames.ClusterNet?) {
        if (net == null || !net.isP2p || (net.name.isEmpty() && net.mac.isEmpty()))
            return fail("仪表要求的连接方式（${net?.mode ?: "未说明"}）还不支持蓝牙配网，请改用扫码连接")
        main.removeCallbacks(connectTimeout)
        child = EasyConnP2pLink(
            context, EasyConnQr.P2p(net.name, net.mac.ifEmpty { null }, null),
            ClusterLink.Callbacks(
                onStatus = { onStatus(it, true) }, onLog = onLog, onFailed = ::fail,
                onRoute = { route -> if (!closed) { routeDelivered = true; onRoute(route) } },
            ),
        ).also { it.start() }
    }

    /** 状态 0：仪表说已在同一个局域网。找不到时退回手机建组（以前对状态 0 的做法）。 */
    private fun findOnLan(frequency: Int) {
        onStatus("正在当前网络里查找仪表…", true)
        val giveUp = Runnable {
            discovery?.close()
            discovery = null
            if (gatt == null) return@Runnable fail("没在当前网络里找到仪表，蓝牙也断开了：请重试，或改用扫码连接")
            onLog("亿连 BLE：当前网络里没找到仪表，改由手机建网")
            main.removeCallbacks(connectTimeout)
            main.postDelayed(connectTimeout, 40_000)
            startPhoneGroup(frequency)
        }
        main.removeCallbacks(connectTimeout)
        main.postDelayed(giveUp, LAN_TIMEOUT_MS)
        discovery = EasyConnDiscovery(context, null, onLog) { found ->
            val route = EasyConnDiscovery.route(context, found, device.name, ClusterRoute.Wake(attempts = 10, retryDelayMs = 1_000))
            if (closed || routeDelivered || discovery == null) return@EasyConnDiscovery
            if (route == null) return@EasyConnDiscovery onLog("亿连 BLE：找到仪表，但手机没有同一网段的地址")
            main.removeCallbacks(giveUp)
            routeDelivered = true
            discovery?.close()
            discovery = null
            onRoute(route)
        }.also { it.start() }
    }

    private fun startP2pGroup() {
        // 通知栏「重新连接」没有界面可弹窗，也可能连到一半 Wi‑Fi 被关：直接说明原因，不再反复请求建组
        if (!WifiState.isEnabled(context)) {
            fail(ClusterLinks.WIFI_OFF)
            return
        }
        onStatus("正在手机端创建 Wi-Fi Direct 热点…", true)
        val manager = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (manager == null) {
            fail("此设备不支持 Wi-Fi Direct")
            return
        }
        p2pManager = manager
        val channel = manager.initialize(context, Looper.getMainLooper()) {
            if (!closed) fail("P2P 系统通道已关闭")
        }
        if (channel == null) {
            fail("无法初始化 Wi-Fi Direct 通道")
            return
        }
        p2pChannel = channel
        val filter = IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(p2pReceiver, filter)
        }
        receiverRegistered = true
        createGroupRetries = 0

        manager.requestGroupInfo(channel) { existing ->
            if (closed) return@requestGroupInfo
            if (existing != null && canReuseGroup(existing)) {
                onLog("亿连 P2P：复用已有组主 (${existing.networkName})")
                onGroupUpdated(existing)
            } else {
                runCatching { manager.stopPeerDiscovery(channel, null) }
                runCatching { manager.cancelConnect(channel, null) }
                if (existing != null) {
                    onLog("亿连 P2P：清理旧 P2P 组 (${existing.networkName})")
                    manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() { scheduleCreateGroup(500) }
                        override fun onFailure(reason: Int) { scheduleCreateGroup(500) }
                    })
                } else {
                    createGroupInternal()
                }
            }
        }
    }

    private fun canReuseGroup(group: WifiP2pGroup): Boolean {
        if (!group.isGroupOwner) return false
        val ssid = group.networkName.orEmpty()
        val pwd = group.passphrase.orEmpty()
        val iface = group.`interface`.orEmpty()
        if (ssid.isEmpty() || pwd.isEmpty() || iface.isEmpty()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val freq = group.frequency
            if (requestedFrequency > 0) { if (freq != requestedFrequency) return false } else if (freq in 1..4999) return false
        }
        return findLocalIpv4(iface) != null
    }

    private fun scheduleCreateGroup(delayMs: Long) {
        if (closed || apInfoSent) return
        main.removeCallbacks(createGroupTask)
        main.postDelayed(createGroupTask, delayMs)
    }

    private fun retryIfBusy(reason: Int, label: String, onGiveUp: () -> Unit) {
        if (closed || apInfoSent) return
        if (reason == WifiP2pManager.BUSY && ++createGroupRetries <= 10) {
            if (createGroupRetries == 1 || createGroupRetries % 3 == 0) {
                onLog("亿连 P2P：${label}返回 BUSY (2)，稍后重试（第 $createGroupRetries 次）")
            }
            p2pManager?.let { mgr ->
                p2pChannel?.let { ch ->
                    runCatching { mgr.stopPeerDiscovery(ch, null) }
                    runCatching { mgr.cancelConnect(ch, null) }
                }
            }
            scheduleCreateGroup(700)
            return
        }
        onGiveUp()
    }

    private fun createGroupInternal() {
        val manager = p2pManager ?: return
        val channel = p2pChannel ?: return
        // 频率和频段只能设一个；仪表指定了频率就照它
        val frequency = requestedFrequency
        val label = if (frequency > 0) "$frequency MHz" else "5GHz"
        val ssid = "DIRECT-EC-${randomDigits(4)}"
        val config = runCatching {
            WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(randomPassphrase(12))
                .apply {
                    if (frequency > 0) setGroupOperatingFrequency(frequency)
                    else setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                }
                .build()
        }.getOrNull() ?: return createFallbackGroup()
        onLog("亿连 P2P：创建 $label 组主 $ssid")
        manager.createGroup(channel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (!closed) {
                    onLog("亿连 P2P：$label 组主创建请求成功，等待接口就绪")
                    main.post(groupPollTask)
                }
            }

            override fun onFailure(reason: Int) {
                retryIfBusy(reason, "创建 $label 组主") {
                    onLog("亿连 P2P：$label 组主失败（$reason），回退")
                    createFallbackGroup()
                }
            }
        })
    }

    /** 指定频率建不了就退回 5GHz，5GHz 也不行就用系统默认。 */
    private fun createFallbackGroup() {
        if (requestedFrequency > 0) {
            requestedFrequency = 0
            createGroupInternal()
        } else createDefaultGroup()
    }

    private fun createDefaultGroup() {
        val manager = p2pManager ?: return
        val channel = p2pChannel ?: return
        manager.createGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (!closed) {
                    onLog("亿连 P2P：默认组主创建请求成功，等待接口就绪")
                    main.post(groupPollTask)
                }
            }

            override fun onFailure(reason: Int) {
                retryIfBusy(reason, "创建默认组主") {
                    fail("创建 Wi-Fi Direct 热点失败（$reason），请关闭手机个人热点并打开 Wi-Fi 后重试")
                }
            }
        })
    }

    private fun queryGroupInfo() {
        val manager = p2pManager ?: return
        val channel = p2pChannel ?: return
        if (closed) return
        manager.requestGroupInfo(channel) { group ->
            if (closed || group == null) return@requestGroupInfo
            onGroupUpdated(group)
        }
    }

    private fun onGroupUpdated(group: WifiP2pGroup) {
        if (!group.isGroupOwner) return
        val ssid = group.networkName.orEmpty()
        val pwd = group.passphrase.orEmpty()
        val iface = group.`interface`.orEmpty()
        if (ssid.isEmpty() || pwd.isEmpty() || iface.isEmpty()) return

        val local = findLocalIpv4(iface) ?: return
        p2pInterface = iface
        localIp = local

        if (!apInfoSent) {
            apInfoSent = true
            main.removeCallbacks(groupPollTask)
            onLog("亿连 P2P：热点就绪 ssid=$ssid iface=$iface，通过蓝牙下发 (0x52)")
            onStatus("已建热点 $ssid，等待仪表连入…", true)
            enqueueFrame(EasyConnBleFrames.apInfoFrame(ssid, pwd, ip = if (wantsPhoneIp) local.hostAddress else null))
        }
    }

    private fun deliverRoute(remoteIpStr: String) {
        if (routeDelivered && deliveredRemoteIp == remoteIpStr) return
        val iface = p2pInterface
        val local = localIp ?: iface?.let(::findLocalIpv4)
        if (iface == null || local == null) {
            onLog("亿连 P2P：收到仪表 IP $remoteIpStr，但本地 P2P 接口尚未就绪，稍后重试")
            main.postDelayed({ if (!closed && !routeDelivered) deliverRoute(remoteIpStr) }, 300)
            return
        }
        val remote = parseNumericIpv4(remoteIpStr)
        if (remote == null) {
            fail("仪表返回的 IPv4 无效：$remoteIpStr")
            return
        }
        // Android 16 marks P2P Group Owner interfaces (p2p0) as LOCAL_NETWORK where
        // Network.bindSocket() fails with EPERM for unprivileged apps; kernel rule 20000
        // routes 192.168.49.0/24 directly via p2p0 when bound to localIp (192.168.49.1).
        val route = ClusterRoute(iface, local, remote, device.name, peerName = device.name)
        routeDelivered = true
        deliveredRemoteIp = remoteIpStr
        main.removeCallbacks(connectTimeout)
        onLog("亿连链路就绪：$iface")
        onRoute(route)
    }

    private fun findLocalIpv4(iface: String): Inet4Address? = runCatching {
        val ni = NetworkInterface.getByName(iface) ?: return@runCatching null
        Collections.list(ni.inetAddresses)
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress }
    }.getOrNull()

    private fun enqueueFrame(frame: ByteArray) {
        if (closed || gatt == null) return
        val bytes = if (channel?.encoded == true) EasyConnBleFrames.mapPayload(frame, EasyConnBleCodec::encode) else frame
        for (chunk in EasyConnBleFrames.chunks(bytes, 20)) {
            writeQueue.addLast(chunk)
        }
        pumpWrites()
    }

    private fun pumpWrites() {
        if (closed || writeInFlight) return
        val g = gatt ?: return
        val ch = writeChar ?: return
        val chunk = writeQueue.pollFirst() ?: return
        val writeType = if (unconfirmedWrites) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        writeInFlight = true
        val ok = try {
            g.writeCharacteristic(ch, chunk, writeType) == BluetoothStatusCodes.SUCCESS
        } catch (_: SecurityException) {
            false
        }
        if (!ok) {
            writeInFlight = false
            fail("无法写入仪表蓝牙数据")
            return
        }
        main.postDelayed(writeTimeout, 5_000)
    }

    private fun onMain(g: BluetoothGatt, action: () -> Unit) {
        main.post {
            if (closed || g !== gatt) return@post
            try {
                action()
            } catch (_: SecurityException) {
                fail("仪表蓝牙权限已撤销")
            }
        }
    }

    private fun fail(reason: String) {
        if (closed) return
        onLog("亿连 BLE 结束：$reason")
        cleanup()
        onFailed(reason)
    }

    override fun close() {
        if (Looper.myLooper() == Looper.getMainLooper()) cleanup()
        else main.post(::cleanup)
    }

    private fun cleanup() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        discovery?.close()
        discovery = null
        child?.close()
        child = null
        afterBond = null
        if (bondReceiverRegistered) {
            bondReceiverRegistered = false
            runCatching { context.unregisterReceiver(bondReceiver) }
        }
        if (receiverRegistered) {
            receiverRegistered = false
            runCatching { context.unregisterReceiver(p2pReceiver) }
        }
        closeGatt()
        val manager = p2pManager
        val channel = p2pChannel
        p2pManager = null
        p2pChannel = null
        if (manager != null && channel != null) {
            val closeChannel = {
                if (Build.VERSION.SDK_INT >= 27) {
                    runCatching { channel.close() }
                }
            }
            val started = runCatching {
                manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { closeChannel() }
                    override fun onFailure(reason: Int) { closeChannel() }
                })
            }.isSuccess
            if (!started) closeChannel()
        }
    }

    companion object {
        private const val MAX_CONNECT_RETRIES = 3
        private const val RECONNECT_DELAY_MS = 200L
        private const val HANDSHAKE_DELAY_MS = 1_000L
        private const val NO_REPLY_MS = 6_000L
        private const val GIVE_UP_MS = 12_000L
        private const val NO_BUILD_NET_MS = 10_000L
        private const val LAN_TIMEOUT_MS = 12_000L
        private val random = SecureRandom()

        private fun shortId(uuid: UUID) = uuid.toString().substring(4, 8)

        fun permissions(scan: Boolean): Array<String> = if (scan) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.NEARBY_WIFI_DEVICES)
        }

        fun hasPermissions(context: Context, scan: Boolean): Boolean =
            permissions(scan).all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

        private fun adapter(context: Context): BluetoothAdapter? =
            context.getSystemService(BluetoothManager::class.java)?.adapter

        private fun randomDigits(count: Int): String =
            buildString(count) { repeat(count) { append(random.nextInt(10)) } }

        private fun randomPassphrase(length: Int): String {
            val chars = "abcdefghijkmnpqrstuvwxyz23456789"
            return buildString(length) { repeat(length) { append(chars[random.nextInt(chars.length)]) } }
        }

        private fun parseNumericIpv4(ip: String): Inet4Address? {
            val parts = ip.trim().split('.')
            if (parts.size != 4) return null
            val bytes = ByteArray(4)
            for (i in 0 until 4) {
                val n = parts[i].toIntOrNull() ?: return null
                if (n !in 0..255) return null
                bytes[i] = n.toByte()
            }
            return runCatching { InetAddress.getByAddress(bytes) as? Inet4Address }.getOrNull()
        }
    }
}
