// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ThinkerRideBle.kt（上游 4e2ebf2 + #271~#280），
// CarWithin 又移植自 MOTO-HUB ThinkerRideBleLink.kt（16b14b8）：
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors（AGPL-3.0）。
// 复用 GATT 与 JSON 命令，按广播选择系统配对时机；改动：蓝牙由连接层管理，与投屏握手分开；
// 写入改为思骑 3.7.1 的 104 字节封包、包序与重发、写入节奏和版本查询超时（按行为独立实现）。
package dev.motodeck.cluster.protocol.thinkerride

import android.Manifest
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
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import dev.motodeck.cluster.link.ClusterDevice
import dev.motodeck.cluster.link.ClusterScanner
import dev.motodeck.cluster.link.ScanState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 仅处理选定仪表的配对、通知及信息同步。录像与后视镜设置不属于投屏协议。
 * GATT 操作、回调和定时器都在主线程串行执行。
 */
@SuppressLint("MissingPermission")
class ThinkerRideBle(
    private val context: Context,
    private val address: String,
    private val flags: Int? = null,
    private val log: (String) -> Unit = {},
) {

    /** 连接页用：按 ThinkerRide 服务 UUID 扫描仪表蓝牙。 */
    class Scanner(private val context: Context) : ClusterScanner {
        private val main = Handler(Looper.getMainLooper())
        private val mutableState = MutableStateFlow(ScanState())
        override val state = mutableState.asStateFlow()
        private var scanner: BluetoothLeScanner? = null
        private var callback: ScanCallback? = null
        private val timeout = Runnable { stop() }

        override fun start(showAll: Boolean) {
            stop()
            mutableState.value = ScanState()
            if (!hasPermissions(context)) {
                stop("请允许仪表蓝牙扫描权限")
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
                        val device = result.device ?: return
                        val name = (result.scanRecord?.deviceName ?: runCatching { device.name }.getOrNull())?.trim()
                        if (showAll && name.isNullOrEmpty()) return
                        val services = result.scanRecord?.serviceUuids.orEmpty()
                        val noBond = ParcelUuid(NO_BOND_SERVICE) in services
                        if (!noBond && ParcelUuid(SERVICE) !in services) return
                        val flags = ThinkerPairing.flags(result.scanRecord?.bytes ?: byteArrayOf(), noBond)
                        val found = ClusterDevice(device.address, name?.ifEmpty { null } ?: "ThinkerRide", flags)
                        main.post {
                            if (callback !== this) return@post
                            val current = mutableState.value
                            if (current.devices.none { it.address == found.address }) {
                                mutableState.value = current.copy(devices = current.devices + found)
                            }
                        }
                    }

                    override fun onScanFailed(errorCode: Int) {
                        main.post { if (callback === this) stop("仪表蓝牙扫描失败（$errorCode）") }
                    }
                }
                scanner = bleScanner
                callback = candidate
                mutableState.value = ScanState(status = "正在扫描仪表蓝牙…", scanning = true)
                // 只列出广播思骑仪表服务的设备
                val filters = listOf(SERVICE, NO_BOND_SERVICE).map { ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build() }
                bleScanner.startScan(filters, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), candidate)
                main.postDelayed(timeout, 15_000)
            } catch (_: SecurityException) {
                stop("请允许仪表蓝牙扫描权限")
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
                    status = status ?: if (current.devices.isEmpty()) "未找到仪表蓝牙，请打开仪表互联页面后重试" else "请选择自己的仪表蓝牙",
                )
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var ended = false
    /** 本连接发过和待发的包（未写包序），下标就是包序；仪表可以要求从某个包序起重发。 */
    private val queue = ThinkerBlePacketQueue()
    private var lastActivationQuery = 0L
    private val assembler = ThinkerRideFrames.JsonStream()
    private var link: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var writing = false
    private var pacing = false
    private var awaitingMtu = false
    private var mtuRequest = 247
    private var confirmed = false
    private val handshake = ThinkerBleHandshake(flags)
    private val noBond = flags != null && flags and ThinkerPairing.NO_BOND != 0
    private val connectFirst = flags != null && flags and ThinkerPairing.CONNECT_FIRST != 0
    private var stopping = false
    private var ready: (() -> Unit)? = null
    private var failed: ((String) -> Unit)? = null
    private val pairingTimeout = Runnable { fail("仪表蓝牙配对未确认，请在仪表上确认并重试") }
    // 和思骑 3.7.1 一样，写入回调 3 秒没来就当写完，继续发下一包，不断开
    private val writeTimeout = Runnable {
        log("ThinkerRide 蓝牙：写入 3 秒未确认，继续")
        writing = false
        pump()
    }
    // 和思骑一样，MTU 回调 3.5 秒不来就断开重连（默认 MTU 写不下 104 字节的包）
    private val mtuTimeout = Runnable {
        if (!awaitingMtu) return@Runnable
        awaitingMtu = false
        retryable = !confirmed
        fail("仪表蓝牙 MTU 协商超时")
    }
    private val activationQuery = Runnable { if (!stopping) enqueue(ThinkerRideFrames.ACTIVATION) }
    private val pumpAfterPacing = Runnable { pacing = false; pump() }
    private val versionTimeout = Runnable {
        if (!handshake.versionReceived) fail("仪表蓝牙 10 秒内没有回复版本，请重新连接")
    }
    var retryable = false
        private set

    fun start(ready: () -> Unit, failed: (String) -> Unit) {
        handler.post {
            if (ended) return@post
            this.ready = ready
            this.failed = failed
            if (!hasPermissions(context, scan = false)) return@post fail("请允许仪表蓝牙连接权限")
            try {
                val bluetooth = adapter(context)
                if (bluetooth?.isEnabled != true) return@post fail("请开启蓝牙后重新连接仪表")
                val device = bluetooth.getRemoteDevice(address)
                handler.postDelayed(pairingTimeout, 35_000)
                if (flags != null && !connectFirst && !noBond) bond(device) { connect(device) }
                else connect(device)
            } catch (_: RuntimeException) {
                fail("仪表蓝牙连接失败，请重新扫描并选择仪表")
            }
        }
    }

    private fun connect(device: BluetoothDevice) {
        link = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        if (link == null) fail("仪表蓝牙连接失败") else log("ThinkerRide 蓝牙：连接仪表 GATT")
    }

    /** 配对弹窗由系统管理。仅在用户点选仪表后发起，停止或超时会移除轮询。 */
    private fun bond(device: BluetoothDevice, next: () -> Unit) {
        if (device.bondState == BluetoothDevice.BOND_BONDED) return next()
        if (device.bondState == BluetoothDevice.BOND_NONE && !device.createBond()) {
            return fail("无法发起系统蓝牙配对，请在系统蓝牙设置中配对后重试")
        }
        log("ThinkerRide 蓝牙：等待系统配对")
        val check = object : Runnable {
            override fun run() {
                if (stopping || ended) return
                try {
                    when (device.bondState) {
                        BluetoothDevice.BOND_BONDED -> next()
                        BluetoothDevice.BOND_BONDING -> handler.postDelayed(this, 300)
                        else -> fail("蓝牙配对未完成，请在手机和仪表上确认")
                    }
                } catch (_: RuntimeException) { fail("读取仪表蓝牙配对状态失败") }
            }
        }
        handler.postDelayed(check, 500)
    }

    /** 每个包 104 字节，MTU 至少要 107。请求失败时和思骑一样按九成递减重试，最低 23。 */
    private fun negotiate(gatt: BluetoothGatt) {
        while (mtuRequest >= 23) {
            if (gatt.requestMtu(mtuRequest)) {
                awaitingMtu = true
                handler.postDelayed(mtuTimeout, 3_500)
                return
            }
            mtuRequest -= mtuRequest / 10
        }
        log("ThinkerRide 蓝牙：无法协商 MTU，按默认 MTU 继续")
        subscribed(gatt)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) = current(gatt) {
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                retryable = !confirmed && status != BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION
                fail("仪表蓝牙连接已断开（$status）")
            } else if (newState == BluetoothProfile.STATE_CONNECTED && !stopping) {
                if (connectFirst && !noBond) bond(gatt.device) { discover(gatt) }
                else discover(gatt)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = current(gatt) {
            if (!awaitingMtu || stopping) return@current
            // 思骑每次 MTU 回调都请求高优先级连接，握手阶段消息多时更快
            gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            awaitingMtu = false
            handler.removeCallbacks(mtuTimeout)
            if (status != BluetoothGatt.GATT_SUCCESS) {
                mtuRequest -= mtuRequest / 10
                return@current negotiate(gatt)
            }
            if (mtu < ThinkerRideFrames.BLE_PACKET + 3) log("ThinkerRide 蓝牙：MTU 只有 $mtu，104 字节的包可能写不完整")
            subscribed(gatt)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = current(gatt) {
            if (stopping) return@current
            val service = gatt.getService(if (noBond) NO_BOND_SERVICE else SERVICE)
            if (status != BluetoothGatt.GATT_SUCCESS || service == null) return@current fail("未找到仪表投屏蓝牙服务")
            val write = service.getCharacteristic(WRITE)
            val notify = service.getCharacteristic(NOTIFY)
            val descriptor = notify?.getDescriptor(CCCD)
            // 和思骑一样不检查写特征的属性，一律按无响应写入
            if (write == null || notify == null || descriptor == null) return@current fail("仪表蓝牙通道不完整")
            val value = when {
                notify.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                notify.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                else -> return@current fail("仪表蓝牙通知不可用")
            }
            writeCharacteristic = write
            if (!gatt.setCharacteristicNotification(notify, true) ||
                gatt.writeDescriptor(descriptor, value) != BluetoothStatusCodes.SUCCESS
            ) fail("无法订阅仪表蓝牙通知")
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = current(gatt) {
            if (stopping || descriptor.uuid != CCCD) return@current
            if (status != BluetoothGatt.GATT_SUCCESS) return@current fail("无法订阅仪表蓝牙通知（$status）")
            negotiate(gatt)
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid == NOTIFY) received(gatt, value.copyOf())
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = current(gatt) {
            if (!writing || characteristic.uuid != WRITE) return@current
            handler.removeCallbacks(writeTimeout)
            writing = false
            // 和思骑一样，单包写失败只记录，不断开；仪表缺包时会按包序要求重发
            if (status != BluetoothGatt.GATT_SUCCESS) log("ThinkerRide 蓝牙：写入失败（$status）")
            if (!ended) {
                pacing = true
                handler.postDelayed(pumpAfterPacing, 1)
            }
        }
    }

    private fun current(gatt: BluetoothGatt, action: () -> Unit) {
        handler.post {
            if (gatt !== link) return@post
            try { action() } catch (_: SecurityException) { fail("仪表蓝牙连接权限已撤销") }
        }
    }

    private fun discover(gatt: BluetoothGatt) {
        if (!gatt.discoverServices()) fail("无法发现仪表投屏蓝牙服务")
    }

    // 和思骑一样：广播要求配对确认时，订阅后 1 秒起每秒查配对信息，直到仪表回 send_pairinfo，已配对、已就绪也不停
    private val pairPoll = object : Runnable {
        override fun run() {
            if (handshake.pairInfoReceived || stopping || ended) return
            enqueue(ThinkerBleHandshake.PAIR_QUERY)
            handler.postDelayed(this, 1000)
        }
    }

    private fun subscribed(gatt: BluetoothGatt) {
        if (handshake.needsPairInfo) handler.postDelayed(pairPoll, 1000)
        if (handshake.ready(gatt.device.bondState == BluetoothDevice.BOND_BONDED)) paired()
    }

    private fun received(gatt: BluetoothGatt, value: ByteArray) = current(gatt) {
        if (stopping) return@current
        for (message in assembler.append(value)) {
            handshake.observe(message)
            if (message.optInt("msg_id") == 27 && message.optString("func") == "TUC" && message.optString("act") == "SEND") {
                log("ThinkerRide 蓝牙：仪表回复激活状态 tucs=${message.opt("tucs")}")
            }
            ThinkerBleHandshake.resendFrom(message)?.let { resend(it) }
            ThinkerBleHandshake.lossAt(message)?.let { dropLost(it) }
            ThinkerBleHandshake.timeReply(message, now())?.let { enqueue(it) }
            if (!confirmed && handshake.ready(gatt.device.bondState == BluetoothDevice.BOND_BONDED, message)) paired()
            if (!confirmed || handshake.versionReceived) continue
            val sync = handshake.onVersion(message, now())
            if (sync.isEmpty()) continue
            handler.removeCallbacks(versionPoll)
            handler.removeCallbacks(versionTimeout)
            log("ThinkerRide 蓝牙：已收到仪表版本，同步时间和连接信息")
            for (command in sync) enqueue(command)
            handler.postDelayed({ if (!stopping) enqueue(ThinkerBleHandshake.CONNECT_MODE) }, 1_500)
            // 思骑收到版本后，还没有激活结果就 500 ms 后查一次
            if (!handshake.activationKnown) queryActivation()
        }
    }

    private fun paired() {
        if (confirmed || stopping || ended) return
        confirmed = true
        handler.removeCallbacks(pairingTimeout)
        // 旧版绑定没存广播标志，仪表可能从不回 send_pairinfo：只有这种情况就绪后停查
        if (flags == null) handler.removeCallbacks(pairPoll)
        log("ThinkerRide 蓝牙：配对完成")
        ready?.invoke()
        // 和思骑一样：每 500 ms 查一次版本，同时查一次激活状态；10 秒内没有版本就断开
        handler.postDelayed(versionPoll, 500)
        queryActivation()
        handler.postDelayed(versionTimeout, 10_000)
    }

    private val versionPoll = object : Runnable {
        override fun run() {
            if (handshake.versionReceived || stopping || ended) return
            enqueue(ThinkerBleHandshake.VERSION_QUERY)
            handler.postDelayed(this, 500)
        }
    }

    private fun now() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

    private fun queryActivation() {
        lastActivationQuery = android.os.SystemClock.elapsedRealtime()
        handler.removeCallbacks(activationQuery)
        handler.postDelayed(activationQuery, 500)
    }

    private fun enqueue(json: String) {
        if (ended) return
        queue.add(json)
        // 和思骑一样：每次发送都看一眼，版本要求激活而还没结果时，至少隔 2 秒再查激活
        if (handshake.needsActivation && android.os.SystemClock.elapsedRealtime() - lastActivationQuery > 2_000) queryActivation()
        pump()
    }

    private fun dropLost(lost: Int) {
        if (!queue.dropLost(lost)) return
        log("ThinkerRide 蓝牙：仪表报告第 $lost 包丢失，从下一条消息起以包序 0 重新发送")
        pump()
    }

    private fun resend(from: Int) {
        log("ThinkerRide 蓝牙：仪表要求从第 $from 包重发")
        queue.resend(from)
        pump()
    }

    private fun pump() {
        if (pacing || writing || !queue.pending) return
        val gatt = link ?: return
        val characteristic = writeCharacteristic ?: return
        val packet = queue.peek() ?: return
        try {
            val accepted = gatt.writeCharacteristic(characteristic, packet, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) ==
                BluetoothStatusCodes.SUCCESS
            if (accepted) {
                queue.advance()
                writing = true
                handler.postDelayed(writeTimeout, 3_000)
            } else {
                // 和思骑一样，系统忙时 1 秒后重试同一包
                pacing = true
                handler.postDelayed(pumpAfterPacing, 1_000)
            }
        } catch (_: SecurityException) {
            fail("仪表蓝牙连接权限已撤销")
        }
    }

    fun close() {
        handler.post {
            if (stopping || ended) return@post
            stopping = true
            finish()
        }
    }

    private fun fail(message: String) {
        val report = failed.takeUnless { stopping }
        finish()
        report?.invoke(message)
    }

    private fun finish() {
        handler.removeCallbacksAndMessages(null)
        link?.let { gatt ->
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
        link = null
        ready = null
        failed = null
        queue.resend(0)
        writing = false
        if (!ended) log("ThinkerRide 蓝牙：已断开")
        ended = true
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("0000e0ff-3c17-d293-8e48-14fe2e4da212")
        val NO_BOND_SERVICE: UUID = UUID.fromString("0000e0ff-3c17-d293-8e48-14fe2e4da213")
        private val WRITE = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
        private val NOTIFY = UUID.fromString("0000ffe2-0000-1000-8000-00805f9b34fb")
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        fun permissions(scan: Boolean = true): Array<String> =
            if (scan) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            else arrayOf(Manifest.permission.BLUETOOTH_CONNECT)

        fun hasPermissions(context: Context, scan: Boolean = true): Boolean =
            permissions(scan).all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

        private fun adapter(context: Context): BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter
    }
}
