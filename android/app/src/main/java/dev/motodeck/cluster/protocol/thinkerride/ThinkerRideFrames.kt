// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ThinkerRideProtocol.java（上游 4e2ebf2 + #271~#280），
// CarWithin 又移植自 MOTO-HUB ThinkerRideProtocol.kt（16b14b8）：
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors（AGPL-3.0）。
// 按思骑 3.7.1 的连接顺序和放行条件重写控制状态；蓝牙 JSON 按思骑 3.7.1 的行为封包（独立实现，未复制其代码）。
package dev.motodeck.cluster.protocol.thinkerride

import dev.motodeck.cluster.protocol.ClusterProtocol.VideoSize
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer

/**
 * ThinkerRide 的帧（**大端**，和 PXC 的小端相反）：
 * - 控制 JSON：`EE FD` + 4 字节长度 + UTF-8 JSON + `FF`；
 * - 心跳：`02 01 00 00 00 00`（6 字节，控制 / 镜像 / 视频三个通道共用）；
 * - 连接信息：278 字节，含版本查询、设备类型和 256 字节名称；
 * - 视频头：69 字节，第 1 字节起 `android`，第 65 字节起大端宽高；之后视频通道直接写 Annex-B。
 */
object ThinkerRideFrames {
    val KEEPALIVE = byteArrayOf(2, 1, 0, 0, 0, 0)
    private const val JSON = 0xEEFD
    private const val MAX_CONTROL_BODY = 65536

    fun controlJson(json: String): ByteArray {
        val body = json.toByteArray(Charsets.UTF_8)
        require(body.size <= MAX_CONTROL_BODY) { "ThinkerRide 控制长度异常" }
        return ByteBuffer.allocate(7 + body.size).putShort(JSON.toShort()).putInt(body.size).put(body).put(0xFF.toByte()).array()
    }

    const val ACTIVATION = """{"msg_id":27,"func":"TUC","act":"GET"}"""
    fun activationQuery() = controlJson(ACTIVATION)

    fun navigationMessage(query: Int) = """{"msg_id":27,"func":"INSIDENAVI","query":$query}"""
    fun navigationQuery(query: Int) = controlJson(navigationMessage(query))

    /** 仪表在 0x0201 之外回复的常规命令字（kind 1/2）。版本回复是命令 2，正文至少 256 字节。 */
    private val REGULAR = intArrayOf(1, 2, 4, 8, 9, 11, 13, 15, 18, 21)

    /**
     * 读一包控制报文。第 2 字节是线上的命令字，不是应用内部转发给业务层的事件编号。
     * 和思骑 3.7.1 一样，不认识的包、坏尾标和坏 JSON 只丢弃，不断开；只有长度字段异常时无法再对齐，才抛错。
     * 返回值表示这包是不是 `02 01` 心跳（仪表的心跳不需要回）。
     */
    @Throws(IOException::class)
    fun readControl(
        input: DataInputStream,
        onProduct: (Int) -> Unit = {},
        onVersion: (String) -> Unit = {},
        onActivation: (Boolean) -> Unit = {},
        onAddress: () -> Unit = {},
        onExit: () -> Unit = {},
        onRegular: () -> Unit = {},
        onFrame: (Int, Int) -> Unit = { _, _ -> },
    ): Boolean {
        val marker = input.readUnsignedShort()
        val length = input.readInt()
        if (length < 0 || length > MAX_CONTROL_BODY) throw IOException("ThinkerRide 控制长度异常")
        onFrame(marker, length)
        val kind = marker ushr 8
        val command = marker and 0xFF
        val body = ByteArray(length)
        input.readFully(body)
        if (marker == JSON) {
            if (input.readUnsignedByte() == 0xFF) json(body, onActivation)
            return false
        }
        if (marker == 0x0607) onExit()
        if (kind !in 1..2) return false
        if (command in REGULAR) onRegular()
        when {
            // 版本体是两段 128 字节的字符串（版本、固件），后面可能还有更多段；只取第一段，不记录原文
            command == 2 && length >= 256 -> {
                val value = String(body, 0, 128, Charsets.UTF_8).trim { it <= ' ' }
                if (value.isNotEmpty()) onVersion(value)
            }
            command == 0x0F && length == 4 -> onProduct(ByteBuffer.wrap(body).int)
            command == 0x12 && length >= 32 && body.take(32).any { it > 32 } -> onAddress()
        }
        return marker == 0x0201 && length == 0
    }

    /** 只有 msg_id 27 / TUC / SEND 带激活结果：tucs 为 1 且 tuc 有效才算激活，否则算未激活（不断开）。 */
    private fun json(body: ByteArray, onActivation: (Boolean) -> Unit) {
        val json = try {
            JSONTokener(String(body, Charsets.UTF_8)).nextValue() as? JSONObject ?: return
        } catch (_: JSONException) {
            return
        }
        if (json.optInt("msg_id") != 27 || json.optString("func") != "TUC" || json.optString("act") != "SEND") return
        val id = json.optString("tuc")
        onActivation(json.optInt("tucs") == 1 && id.length >= 16 && !id.equals("F", ignoreCase = true))
    }

    /**
     * 连接名称。思骑出行填账号昵称或手机号（要登录后才投屏，所以仪表实际收到的总是非空的）。
     * MotoDeck 没有账号，固定填这个名字，不冒充手机号。仪表是否显示、是否要求非空，实车未验证。
     */
    const val CONNECT_NAME = "MotoDeck"

    /** Wi‑Fi 路径先发版本查询、设备类型、连接名称，不等待仪表先说话。和思骑一样每个包单独写。 */
    fun wifiIntroductionPackets(): List<ByteArray> = listOf(
        versionQuery(),
        ByteBuffer.allocate(10).putShort(0x0117).putInt(4).putInt(2).array(),
        ByteBuffer.allocate(262).putShort(0x010C).putInt(256).put(CONNECT_NAME.toByteArray(Charsets.UTF_8).copyOf(256)).array(),
    )

    /** [wifiIntroductionPackets] 依次写出后的 278 字节。 */
    fun wifiIntroduction(): ByteArray = wifiIntroductionPackets().reduce { a, b -> a + b }

    /** 只读本端发送的包头。控制包可以合并写入，JSON 包另有一字节尾标。 */
    internal fun commandSummary(bytes: ByteArray): String {
        val input = ByteBuffer.wrap(bytes)
        val commands = mutableListOf<String>()
        while (input.remaining() >= 6) {
            val marker = input.short.toInt() and 0xffff
            val length = input.int
            val tail = if (marker == JSON) 1 else 0
            if (length < 0 || length > input.remaining() - tail) break
            commands += "0x${marker.toString(16).padStart(4, '0')}/$length"
            input.position(input.position() + length + tail)
        }
        return commands.joinToString(" ")
    }

    fun versionQuery() = byteArrayOf(1, 1, 0, 0, 0, 0)

    fun endNavigation() = byteArrayOf(3, 13, 0, 0, 0, 0)

    fun addressQuery() = byteArrayOf(1, 17, 0, 0, 0, 0)

    /** 思骑按手机物理内存选择每像素码率。 */
    fun bitrate(width: Int, height: Int, ramBytes: Long): Int {
        val gib = ramBytes.toFloat() / 1_073_741_824f
        return width * height * when {
            gib < 6 -> 1
            gib <= 8 -> 2
            else -> 3
        }
    }

    fun productQuery(): ByteArray = byteArrayOf(1, 14, 0, 0, 0, 0)

    /** 仅接受编码器中已知的尺寸，未知值由调用方使用车型配置。 */
    fun screenSize(shape: Int): VideoSize? = when (shape) {
        0 -> VideoSize(1280, 640)
        1 -> VideoSize(480, 800)
        2 -> VideoSize(800, 800)
        3 -> VideoSize(800, 640)
        4 -> VideoSize(640, 1284)
        6 -> VideoSize(600, 1024)
        7 -> VideoSize(1024, 600)
        8 -> VideoSize(800, 480)
        else -> null
    }

    /** 思骑在编码输出端丢弃过短或尾部大段补零的 IDR。 */
    fun blankIdr(bytes: ByteArray): Boolean {
        if (bytes.size < 300) return true
        var zeros = 0
        for (i in bytes.size - 100 until bytes.size) if (bytes[i].toInt() == 0) zeros++
        return zeros > 80
    }

    fun videoHeader(width: Int, height: Int): ByteArray {
        val header = ByteBuffer.allocate(69)
        header.position(1)
        header.put("android".toByteArray(Charsets.US_ASCII)) // ThinkerRide 线上标识
        header.position(65)
        header.putShort(width.toShort()).putShort(height.toShort())
        return header.array()
    }

    /** 蓝牙每个写入包固定 104 字节：`FE` + 2 字节大端包序 + 最多 100 字节正文 + `FF`，其余补零。 */
    const val BLE_PACKET = 104
    private const val BLE_PAYLOAD = 100

    /**
     * 蓝牙 JSON 的正文：UTF-8 JSON 后接两个校验字节和一个 0。校验和是 JSON 全部字节加一个 0 的
     * 字节和（按 8 位截断），高、低半字节各或上 0x80。
     */
    fun blePayload(json: String): ByteArray {
        val text = json.toByteArray(Charsets.UTF_8)
        var sum = 0
        for (b in text) sum += b
        val check = sum and 0xFF
        return text + byteArrayOf((0x80 or (check ushr 4)).toByte(), (0x80 or (check and 0x0F)).toByte(), 0)
    }

    /** 把一条 JSON 切成若干 104 字节的包，包序先填 0，发送时由 [stampSequence] 写入。 */
    fun blePackets(json: String): List<ByteArray> {
        val payload = blePayload(json)
        return (payload.indices step BLE_PAYLOAD).map { offset ->
            val size = minOf(BLE_PAYLOAD, payload.size - offset)
            ByteArray(BLE_PACKET).also {
                it[0] = 0xFE.toByte()
                payload.copyInto(it, 3, offset, offset + size)
                it[size + 3] = 0xFF.toByte()
            }
        }
    }

    /** 包序是这条蓝牙连接上已缓存包的下标，从 0 开始；仪表可以按包序要求重发。 */
    fun stampSequence(packet: ByteArray, sequence: Int): ByteArray = packet.copyOf().also {
        it[1] = (sequence ushr 8).toByte()
        it[2] = sequence.toByte()
    }

    /** 把跨通知边界的 UTF-8 JSON 对象重新拼起来。 */
    class JsonStream {
        private val pending = ByteArrayOutputStream()
        private var depth = 0
        private var quoted = false
        private var escaped = false

        fun append(fragment: ByteArray): List<JSONObject> {
            val messages = ArrayList<JSONObject>()
            for (value in fragment) {
                if (depth == 0 && value != '{'.code.toByte()) continue
                if (pending.size() == MAX_OBJECT_BYTES) {
                    pending.reset(); depth = 0; quoted = false; escaped = false
                    if (value != '{'.code.toByte()) continue
                }
                pending.write(value.toInt())
                when {
                    escaped -> escaped = false
                    quoted && value == '\\'.code.toByte() -> escaped = true
                    value == '"'.code.toByte() -> quoted = !quoted
                    !quoted && value == '{'.code.toByte() -> depth++
                    !quoted && value == '}'.code.toByte() && --depth == 0 -> {
                        // 坏掉的一条不影响后面的
                        try { messages.add(JSONObject(String(pending.toByteArray(), Charsets.UTF_8))) } catch (_: JSONException) {}
                        pending.reset()
                    }
                }
            }
            return messages
        }

        private companion object { const val MAX_OBJECT_BYTES = 8192 }
    }
}

/**
 * 每次 17818 接入建立一份状态。地址只记是否收到，不持久化原文。
 * 放行条件与思骑 3.7.1 相同：收到激活结果时以它为准；没有激活结果时，版本不带 `_TUC=` 才放行。
 * 思骑还会放行「当前 Wi‑Fi 是以前激活过的仪表」，MotoDeck 不保存激活记录，所以每次连接都要看版本。
 */
internal class ThinkerControlState(private var lastVersionQuery: Long = System.nanoTime()) {
    private var versionSeen = false
    private var tagged = false
    private var addressSeen = false
    @set:Synchronized var activation: Boolean? = null

    val ready @Synchronized get() = activation ?: (versionSeen && !tagged)
    val refused @Synchronized get() = activation == false
    val awaitingActivation @Synchronized get() = versionSeen && tagged && activation == null
    val hasVersion @Synchronized get() = versionSeen

    /** 只处理第一次版本：之后查产品形态、地址，再查导航状态。 */
    @Synchronized fun version(value: String): List<ByteArray> {
        if (versionSeen || value.isBlank()) return emptyList()
        versionSeen = true
        tagged = "_TUC=" in value
        return listOf(
            ThinkerRideFrames.productQuery(), ThinkerRideFrames.addressQuery(),
            ThinkerRideFrames.navigationQuery(2), ThinkerRideFrames.navigationQuery(1),
        )
    }

    /** 收到常规消息时补查尚未收到的版本，100 ms 内去重。 */
    @Synchronized fun regular(now: Long = System.nanoTime()): Boolean {
        if (versionSeen || now - lastVersionQuery < 100_000_000L) return false
        lastVersionQuery = now
        return true
    }

    /** 收到地址：版本还没到就再查版本；第一次收到地址且已有版本时查产品形态。 */
    @Synchronized fun address(): List<ByteArray> = buildList {
        if (!versionSeen) add(ThinkerRideFrames.versionQuery())
        if (addressSeen) return@buildList
        addressSeen = true
        if (versionSeen) add(ThinkerRideFrames.productQuery())
    }

    @Synchronized fun missingAddress() = !addressSeen

    /** 每 2 秒：缺什么查什么，版本和地址都有了就发心跳；版本要求激活而还没结果时再查激活。 */
    @Synchronized fun tick(): List<ByteArray> = buildList {
        if (!versionSeen) add(ThinkerRideFrames.versionQuery())
        if (!addressSeen) add(ThinkerRideFrames.addressQuery())
        if (versionSeen && addressSeen) add(ThinkerRideFrames.KEEPALIVE)
        if (awaitingActivation) add(ThinkerRideFrames.activationQuery())
    }
}
