// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 按亿连骑行 5.4.1（versionCode 42）的行为写：只对照选特征的顺序、写入方式和编码结果，没有使用其代码。
// 逐项对照见 docs/vehicles/easyride.md。
package dev.motodeck.cluster.link

import java.io.ByteArrayOutputStream
import java.util.UUID

/** 亿连仪表的蓝牙通道：收通知的特征、写数据的特征，以及内容是否要编码。 */
internal data class EasyConnBleChannel(val notify: Characteristic, val write: Characteristic, val encoded: Boolean, val label: String) {
    /** 从系统的服务列表里抄出来的一个特征，便于单独测试选择规则。 */
    data class Characteristic(val service: UUID, val uuid: UUID, val properties: Int) {
        fun has(property: Int) = properties and property != 0
    }

    /** 亿连骑行默认要仪表确认每次写入；特征只支持不确认的写法时才不要。 */
    val confirmedWrite get() = write.has(WRITE)
    val canWriteWithoutResponse get() = write.has(WRITE_NO_RESPONSE)

    companion object {
        // 与 BluetoothGattCharacteristic 的 PROPERTY_* 相同
        const val WRITE_NO_RESPONSE = 0x04
        const val WRITE = 0x08
        const val NOTIFY = 0x10
        const val INDICATE = 0x20

        private fun short(id: String): UUID = UUID.fromString("0000$id-0000-1000-8000-00805f9b34fb")
        private fun easyConn(id: String): UUID = UUID.fromString("0000$id-d6d8-c7ec-bdf0-eab1bfc6bcbc")

        /** 亿连自己的服务。 */
        val OWN_SERVICES: Set<UUID> = setOf(easyConn("b360"), short("6967"))
        /** 亿连骑行也认、但很多别的蓝牙设备同样在用的服务：列出来，不自动连。 */
        val GENERIC_SERVICES: Set<UUID> = setOf(short("fff0"), short("2902"))
        private val SERVICES = OWN_SERVICES + GENERIC_SERVICES
        private val SHARED = setOf(short("fff0"), short("6967"), short("2902"))
        private val B362 = easyConn("b362")
        private val B363 = easyConn("b363")
        private val B364 = easyConn("b364")

        /**
         * 亿连骑行的顺序：`b364` 一个特征收发（内容要编码）→ `b364` 收、`b363` 写 → `b362` 一个特征收发。
         * 都不符合时放宽一次：任何服务里的 `b362`，能通知（含指示）、能写（含不确认）就用。
         */
        fun select(all: List<Characteristic>): EasyConnBleChannel? {
            val services = all.filter { it.service in SERVICES }.groupBy { it.service }.values
            for (chars in services) chars.firstOrNull { it.uuid == B364 && it.has(NOTIFY) && it.has(WRITE) }
                ?.let { return EasyConnBleChannel(it, it, encoded = true, label = "b364") }
            for (chars in services) {
                val notify = chars.firstOrNull { (it.uuid == B364 || it.uuid in SHARED) && it.has(NOTIFY) } ?: continue
                val write = chars.firstOrNull { (it.uuid == B363 || it.uuid in SHARED) && it.has(WRITE) } ?: continue
                return EasyConnBleChannel(notify, write, encoded = false, label = "b364/b363")
            }
            for (chars in services) chars.firstOrNull { (it.uuid == B362 || it.uuid in SHARED) && it.has(NOTIFY) && it.has(WRITE) }
                ?.let { return EasyConnBleChannel(it, it, encoded = false, label = "b362") }
            return all.firstOrNull { it.uuid == B362 && it.has(NOTIFY or INDICATE) && it.has(WRITE or WRITE_NO_RESPONSE) }
                ?.let { EasyConnBleChannel(it, it, encoded = false, label = "b362") }
        }
    }
}

/** `b364` 通道的内容编码：字母表打乱的 Base64，每 3 字节一组的第 1 个字节先异或 0x66。帧头、长度和校验不编码。 */
internal object EasyConnBleCodec {
    private const val ALPHABET = "mLV6J0=uApH7gDztwaKlZ5/UQXqjfPShRoGiBnYy9cb2FC81E3kd4vMeO+sITxNr"
    private const val PAD = 'W'
    private const val MASK = 0x66

    fun encode(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream((data.size + 2) / 3 * 4)
        for (start in data.indices step 3) {
            val count = minOf(3, data.size - start)
            fun byte(i: Int) = if (i < count) data[start + i].toInt() and 0xFF else 0
            val bits = ((byte(0) xor MASK) shl 16) or (byte(1) shl 8) or byte(2)
            for (i in 0..3) out.write((if (i <= count) ALPHABET[(bits shr (18 - 6 * i)) and 63] else PAD).code)
        }
        return out.toByteArray()
    }

    /** 内容不合法时返回 null。 */
    fun decode(text: ByteArray): ByteArray? {
        if (text.size % 4 != 0) return null
        val out = ByteArrayOutputStream(text.size / 4 * 3)
        for (start in text.indices step 4) {
            val group = CharArray(4) { (text[start + it].toInt() and 0xFF).toChar() }
            val count = if (group[2] == PAD) 1 else if (group[3] == PAD) 2 else 3
            var bits = 0
            for (i in 0..3) {
                val value = if (i <= count) ALPHABET.indexOf(group[i]) else 0
                if (value < 0) return null
                bits = (bits shl 6) or value
            }
            for (i in 0 until count) out.write((bits shr (16 - 8 * i)) xor (if (i == 0) MASK else 0))
        }
        return out.toByteArray()
    }
}
