// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ThinkerRideBle.kt（上游 4e2ebf2 + #271~#280），
// CarWithin 又移植自 MOTO-HUB ThinkerRideBleLink.kt（16b14b8）：
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors（AGPL-3.0）。
// 复用 GATT、JSON 命令与写入节奏，按广播选择系统配对时机；改动：蓝牙由连接层管理，与投屏握手分开，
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

    private class Write(val bytes: ByteArray)

    private val handler = Handler(Looper.getMainLooper())
    private var ended = false
    private val pending = ArrayDeque<Write>()
    private val assembler = ThinkerRideFrames.JsonStream()
    private var link: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var writing: Write? = null
    private var pacing = false
    private var awaitingMtu = false
    private var maxWrite = 20
    private var confirmed = false
    private val handshake = ThinkerBleHandshake(flags)
    private val noBond = flags != null && flags and ThinkerPairing.NO_BOND != 0
    private val connectFirst = flags != null && flags and ThinkerPairing.CONNECT_FIRST != 0
    private var stopping = false
    private var ready: (() -> Unit)? = null
    private var failed: ((String) -> Unit)? = null
    private val pairingTimeout = Runnable { fail("仪表蓝牙配对未确认，请在仪表上确认并重试") }
    private val writeTimeout = Runnable { fail("仪表蓝牙写入超时") }
    private val mtuTimeout = Runnable { if (awaitingMtu) fail("仪表蓝牙 MTU 协商超时") }
    private val pumpAfterPacing = Runnable { pacing = false; pump() }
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

    private fun negotiate(gatt: BluetoothGatt) {
        awaitingMtu = gatt.requestMtu(247)
        if (awaitingMtu) handler.postDelayed(mtuTimeout, 3_500) else subscribed(gatt)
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
            awaitingMtu = false
            handler.removeCallbacks(mtuTimeout)
            if (status == BluetoothGatt.GATT_SUCCESS) maxWrite = (mtu - 3).coerceIn(20, 512)
            subscribed(gatt)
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
            negotiate(gatt)
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid == NOTIFY) received(gatt, value.copyOf())
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = current(gatt) {
            if (writing == null) return@current
            if (characteristic.uuid != WRITE) return@current
            handler.removeCallbacks(writeTimeout)
            writing = null
            if (status != BluetoothGatt.GATT_SUCCESS) return@current fail("仪表蓝牙写入失败（$status）")
            if (!ended) {
                pacing = true
                handler.postDelayed(pumpAfterPacing, 150)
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

    private val pairPoll = object : Runnable {
        override fun run() {
            if (confirmed || stopping || ended) return
            enqueue(ThinkerBleHandshake.PAIR_QUERY)
            handler.postDelayed(this, 1000)
        }
    }

    private fun subscribed(gatt: BluetoothGatt) {
        if (handshake.ready(gatt.device.bondState == BluetoothDevice.BOND_BONDED)) paired()
        else handler.postDelayed(pairPoll, 1000)
    }

    private fun received(gatt: BluetoothGatt, value: ByteArray) = current(gatt) {
        if (stopping) return@current
        for (message in assembler.append(value)) {
            if (!confirmed && handshake.ready(gatt.device.bondState == BluetoothDevice.BOND_BONDED, message)) paired()
            if (!confirmed || handshake.versionReceived) continue
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            for (command in handshake.onVersion(message, time)) enqueue(command)
        }
    }

    private fun paired() {
        if (confirmed || stopping || ended) return
        confirmed = true
        handler.removeCallbacks(pairingTimeout)
        handler.removeCallbacks(pairPoll)
        log("ThinkerRide 蓝牙：配对完成")
        ready?.invoke()
        handler.postDelayed({
            if (!handshake.versionReceived) enqueue(ThinkerBleHandshake.VERSION_QUERY)
            if (!stopping && !ended) enqueue(ThinkerRideFrames.ACTIVATION)
        }, 500)
    }

    private fun enqueue(json: String) {
        if (ended) return
        val packets = ThinkerRideFrames.rawChunks(json.toByteArray(Charsets.UTF_8), maxWrite)
        packets.forEach { pending.addLast(Write(it)) }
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
        pending.clear()
        writing = null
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
