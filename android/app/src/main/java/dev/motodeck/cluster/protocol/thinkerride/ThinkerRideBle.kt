// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ThinkerRideBle.kt（上游 4e2ebf2 + #271~#280），
// CarWithin 又移植自 MOTO-HUB ThinkerRideBleLink.kt（16b14b8）：
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors（AGPL-3.0）。
// 复用 GATT、JSON 命令与写入节奏，按广播选择系统配对时机；改动：实现 [ThinkerRideSession.Signal] 和 MotoDeck 的扫描器接口，
// 没有移植没有车型启用的 ByteCat 分帧（只走原始分块）。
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
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * ThinkerRide 的蓝牙半边：连仪表 GATT（MTU 185），订阅通知后发配对信息查询、语言、时间并每 5 秒心跳；
 * 满足广播指定的配对条件后通知仪表开始镜像，400ms 后算就绪。
 * 只能用一次：每次握手新建一个。所有 GATT 操作、回调、定时器都在主线程 looper 上串行。
 */
@SuppressLint("MissingPermission")
class ThinkerRideBle(
    private val context: Context,
    private val address: String,
    private val flags: Int? = null,
    private val log: (String) -> Unit = {},
) : ThinkerRideSession.Signal {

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

    private class Write(val bytes: ByteArray, val completed: (() -> Unit)?)

    private val handler = Handler(Looper.getMainLooper())
    private val ended = CountDownLatch(1)
    private val pending = ArrayDeque<Write>()
    private val assembler = ThinkerRideFrames.JsonStream()
    private var link: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var writing: Write? = null
    private var pacing = false
    private var awaitingMtu = false
    private var maxWrite = 20
    private var confirmed = false
    private val noBond = flags != null && flags and ThinkerPairing.NO_BOND != 0
    private val connectFirst = flags != null && flags and ThinkerPairing.CONNECT_FIRST != 0
    private var stopping = false
    private var ready: (() -> Unit)? = null
    private var failed: ((String) -> Unit)? = null
    private val pairingTimeout = Runnable { fail("仪表蓝牙配对未确认，请在仪表上确认并重试") }
    private val writeTimeout = Runnable { fail("仪表蓝牙写入超时") }
    private val mtuTimeout = Runnable { if (awaitingMtu) fail("仪表蓝牙 MTU 协商超时") }
    private val pumpAfterPacing = Runnable { pacing = false; pump() }
    private val heartbeat = object : Runnable {
        override fun run() {
            if (stopping || ended.count == 0L) return
            enqueue("""{"msg_id":25,"msg_type":24,"msg_source":2,"status":1}""")
            if (ended.count != 0L) handler.postDelayed(this, 5_000)
        }
    }

    override fun start(ready: () -> Unit, failed: (String) -> Unit) {
        handler.post {
            if (ended.count == 0L) return@post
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
                if (stopping || ended.count == 0L) return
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

    private fun negotiate(gatt: BluetoothGatt) {
        awaitingMtu = gatt.requestMtu(185)
        if (awaitingMtu) handler.postDelayed(mtuTimeout, 8_000) else discover(gatt)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) = current(gatt) {
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                fail("仪表蓝牙连接已断开（$status）")
            } else if (newState == BluetoothProfile.STATE_CONNECTED && !stopping) {
                if (connectFirst && !noBond) bond(gatt.device) { negotiate(gatt) }
                else negotiate(gatt)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = current(gatt) {
            if (!awaitingMtu || stopping) return@current
            awaitingMtu = false
            handler.removeCallbacks(mtuTimeout)
            if (status == BluetoothGatt.GATT_SUCCESS) maxWrite = (mtu - 3).coerceIn(20, 512)
            discover(gatt)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = current(gatt) {
            if (stopping) return@current
            val service = gatt.getService(if (noBond) NO_BOND_SERVICE else SERVICE)
            if (status != BluetoothGatt.GATT_SUCCESS || service == null) return@current fail("未找到仪表投屏蓝牙服务")
            val write = service.getCharacteristic(WRITE)
            val notify = service.getCharacteristic(NOTIFY)
            val descriptor = notify?.getDescriptor(CCCD)
            if (write == null || notify == null || descriptor == null ||
                write.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE == 0
            ) return@current fail("仪表蓝牙通道不完整")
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
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val query = flags == null || flags and ThinkerPairing.PAIR_INFO != 0
            if (query) enqueue("""{"msg_id":27,"func":"PAIR","act":"get_pairinfo"}""")
            enqueue("""{"msg_id":13}""")
            enqueue("""{"msg_id":25,"msg_type":18,"msg_source":2,"language":2}""")
            enqueue("""{"msg_id":11,"time":"$time","tag":-1}""")
            handler.post(heartbeat)
            if (query) log("ThinkerRide 蓝牙：已订阅通知，已查询配对信息")
            if (!query || (flags != null && !noBond && gatt.device.bondState == BluetoothDevice.BOND_BONDED)) beginMirror()
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid == NOTIFY) received(gatt, value.copyOf())
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = current(gatt) {
            val sent = writing ?: return@current
            if (characteristic.uuid != WRITE) return@current
            handler.removeCallbacks(writeTimeout)
            writing = null
            if (status != BluetoothGatt.GATT_SUCCESS) return@current fail("仪表蓝牙写入失败（$status）")
            if (ended.count != 0L) {
                pacing = true
                handler.postDelayed(pumpAfterPacing, 150)
            }
            sent.completed?.invoke()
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

    private fun received(gatt: BluetoothGatt, value: ByteArray) = current(gatt) {
        if (stopping || confirmed) return@current
        for (message in assembler.append(value)) {
            if (!ThinkerPairing.accepted(message)) continue
            if (flags != null && !noBond && gatt.device.bondState != BluetoothDevice.BOND_BONDED) continue
            beginMirror()
            break
        }
    }

    private fun beginMirror() {
        if (confirmed || stopping || ended.count == 0L) return
        confirmed = true
        handler.removeCallbacks(pairingTimeout)
        log("ThinkerRide 蓝牙：已就绪，通知开始镜像")
        mirror(true) {
            if (!stopping) handler.postDelayed({ if (!stopping) ready?.invoke() }, 400)
        }
    }

    private fun mirror(active: Boolean, completed: (() -> Unit)? = null) {
        val status = if (active) 1 else 0
        enqueue("""{"msg_id":25,"msg_type":23,"msg_source":2,"status":$status}""")
        enqueue("""{"msg_id":25,"msg_type":21,"msg_source":2,"status":$status}""", completed)
    }

    private fun enqueue(json: String, completed: (() -> Unit)? = null) {
        if (ended.count == 0L) return
        val packets = ThinkerRideFrames.rawChunks(json.toByteArray(Charsets.UTF_8), maxWrite)
        packets.forEachIndexed { index, packet -> pending.addLast(Write(packet, completed.takeIf { index == packets.lastIndex })) }
        pump()
    }

    private fun pump() {
        if (pacing || writing != null || pending.isEmpty()) return
        val gatt = link ?: return
        val characteristic = writeCharacteristic ?: return
        val packet = pending.removeFirst()
        try {
            val accepted = gatt.writeCharacteristic(characteristic, packet.bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) ==
                BluetoothStatusCodes.SUCCESS
            if (accepted) {
                writing = packet
                handler.postDelayed(writeTimeout, 3_000)
            } else fail("仪表蓝牙写入失败")
        } catch (_: SecurityException) {
            fail("仪表蓝牙连接权限已撤销")
        }
    }

    override fun close() {
        handler.post {
            if (stopping || ended.count == 0L) return@post
            stopping = true
            handler.removeCallbacks(heartbeat)
            handler.removeCallbacks(pairingTimeout)
            // 先把正在发的命令分块发完，再发停止镜像
            if (confirmed && link != null) {
                mirror(false) { handler.postDelayed(::finish, 150) }
                if (ended.count != 0L) handler.postDelayed(::finish, 2_500)
            } else finish()
        }
    }

    override fun awaitClosed() {
        try { ended.await(3, TimeUnit.SECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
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
        pending.clear()
        writing = null
        if (ended.count != 0L) log("ThinkerRide 蓝牙：已断开")
        ended.countDown()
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
