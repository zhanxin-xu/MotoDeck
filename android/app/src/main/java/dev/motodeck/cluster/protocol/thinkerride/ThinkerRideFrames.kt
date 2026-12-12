// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ThinkerRideProtocol.java（上游 4e2ebf2 + #271~#280），
// CarWithin 又移植自 MOTO-HUB ThinkerRideProtocol.kt（16b14b8）：
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors（AGPL-3.0）。
// 按思骑 3.7.1 连接顺序主动查询固件和产品形态，无账号时发送空连接名称；没有移植没有车型启用的 ByteCat 蓝牙分帧。
package dev.motodeck.cluster.protocol.thinkerride

import dev.motodeck.cluster.protocol.ClusterProtocol.VideoSize
import org.json.JSONArray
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

    class Inactive : IOException("仪表互联尚未激活，请先用官方 App 完成激活")

    /** 第 2 字节是线上的命令字，不是应用内部转发给业务层的事件编号。 */
    @Throws(IOException::class)
    fun readControl(
        input: DataInputStream,
        onScreen: (Int) -> Unit = {},
        onProduct: (Int) -> Unit = {},
        onVersion: (String) -> Unit = {},
        onActivated: () -> Unit = {},
        onAddress: () -> Unit = {},
        onExit: () -> Unit = {},
        onRegular: () -> Unit = {},
        onFrame: (Int, Int) -> Unit = { _, _ -> },
    ): Boolean {
        val marker = input.readUnsignedShort()
        val length = input.readInt()
        if (length < 0 || length > MAX_CONTROL_BODY) throw IOException("ThinkerRide 控制长度异常")
        onFrame(marker, length)
        if (marker == 0x0201 && length == 0) return true
        val kind = marker ushr 8
        val command = marker and 0xFF
        if (marker != JSON && kind !in 1..2 && kind != 6) throw IOException("ThinkerRide 未知控制帧")
        val version = kind in 1..2 && command == 1 && length > 0
        val product = kind in 1..2 && command == 0x0F && length == 4
        val body = ByteArray(length)
        input.readFully(body)
        // 版本体包含设备标识，不记录原文。产品形态和屏幕类型不是同一个字段。
        if (kind in 1..2 && command in intArrayOf(1, 2, 4, 8, 9, 11, 13, 15, 18, 21)) onRegular()
        if (marker == 0x0607) onExit()
        if (version) {
            val value = String(body, 0, minOf(length, 128), Charsets.UTF_8).trim { it <= ' ' }
            // 短包不足以判定为旧固件，但出现明确的激活标记时仍须等待激活。
            if (value.isNotEmpty() && (length >= 256 || "_TUC=" in value)) onVersion(value)
        }
        if (kind in 1..2 && command == 0x12 && length >= 32 && body.take(32).any { it > 32 }) onAddress()
        if (product) onProduct(ByteBuffer.wrap(body).int)
        if (marker == JSON) {
            if (input.readUnsignedByte() != 0xFF) throw IOException("ThinkerRide 控制尾标记异常")
            try {
                when (val json = JSONTokener(String(body, Charsets.UTF_8)).nextValue()) {
                    is JSONObject -> {
                        // 首版也处理不带 msg_id / act 的明确拒绝。简化的成功回复不能代替完整激活确认。
                        val active = json.opt("tucs")
                        if (json.optString("func") == "TUC" &&
                            (active == false || active == "0" || (active is Number && active.toInt() != 1))) {
                            throw Inactive()
                        }
                        if (json.optInt("msg_id") == 27 && json.optString("func") == "TUC" &&
                            json.optString("act") == "SEND") {
                            val id = json.optString("tuc")
                            if (json.optInt("tucs") != 1 || id.length < 16 || id.equals("F", ignoreCase = true)) {
                                throw Inactive()
                            }
                            onActivated()
                        }
                        // 个别固件可能主动上报，未证实所有仪表都带此字段。
                        if (json.has("screenShape")) onScreen(json.optInt("screenShape", -1))
                    }
                    is JSONArray -> {}
                    else -> throw IOException("ThinkerRide 控制 JSON 无效")
                }
            } catch (e: JSONException) {
                throw IOException("ThinkerRide 控制 JSON 无效", e)
            }
        }
        return false
    }

    /** Wi‑Fi 路径先发版本查询、设备类型、连接名称，不等待仪表先说话。 */
    fun wifiIntroduction(): ByteArray = ByteBuffer.allocate(278).apply {
        put(versionQuery())
        putShort(0x0117).putInt(4).putInt(2)
        putShort(0x010C).putInt(256) // 无账号，名称字段保持 256 个零字节
    }.array()

    /**
     * 保留 22 款 525X 首版纯 Wi‑Fi 的 290 字节握手。名称命令 0x0112、CarWithin 和末尾两次查询
     * 与通用 [wifiIntroduction] 不同。合并报文前请核对 compatibilityHandshakeMatchesFirstWifiBuildAndRunsOnlyOnce。
     */
    fun compatibilityHandshake(): ByteArray = ByteBuffer.allocate(290).apply {
        put(versionQuery())
        putShort(0x0117).putInt(4).putInt(2)
        putShort(0x0112).putInt(256)
        put("CarWithin".toByteArray(Charsets.US_ASCII).copyOf(256))
        put(productQuery())
        put(addressQuery())
    }.array()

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

    /** 蓝牙 JSON 按 [maxWrite] 原样切块（可能切开多字节字符，仪表端按字节流重组）。 */
    fun rawChunks(json: ByteArray, maxWrite: Int): List<ByteArray> {
        require(maxWrite > 0) { "无效的 BLE 写入长度" }
        return (json.indices step maxWrite).map { json.copyOfRange(it, minOf(json.size, it + maxWrite)) }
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

/** 每次 17818 接入建立一份状态。地址只记是否收到，不持久化原文。 */
internal class ThinkerControlState(private var lastVersionQuery: Long = System.nanoTime()) {
    private var versionSeen = false
    private var addressSeen = false
    private var firstTick = true
    private var productSince: Long? = null
    var hasProduct = false
        private set
    val awaitingActivation get() = versionSeen && !legacy && !activated
    @Volatile var compatibilitySent = false
        private set
    @set:Synchronized var activated = false
    var legacy = false
        private set
    val ready get() = activated || legacy || (compatibilitySent && !versionSeen)

    @Synchronized fun product(value: Int, now: Long = System.nanoTime()) {
        hasProduct = value > 0
        if (value != 3) productSince = null
        else if (productSince == null) productSince = now
    }

    /**
     * 22 款凯越 525X 两次回连都报形态 3，此后未见版本识别或视频接入。若仍等版本才发导航查询，
     * 这类仪表可能一直等不到查询。形态 3 只限制尝试范围，不代表车型、屏幕尺寸或已激活。
     * 未接入视频时每条控制连接只补发一次。迟到的激活要求仍由 [version] 处理。
     * 删除或合并前请先在受影响仪表上验证替代流程，见 docs/validation/kove-525x-2022-thinkerride.md。
     */
    @Synchronized fun tryCompatibility(now: Long = System.nanoTime(), send: (ByteArray) -> Unit): Boolean {
        val since = productSince ?: return false
        if (versionSeen || ready || compatibilitySent || now - since < 2_000_000_000L) return false
        send(ThinkerRideFrames.compatibilityHandshake() + ThinkerRideFrames.navigationQuery(2) +
            ThinkerRideFrames.navigationQuery(1))
        compatibilitySent = true
        return true
    }

    @Synchronized fun compatibilityStatus() = when {
        activated -> "已确认激活，不补发"
        awaitingActivation -> "等待激活确认，不补发"
        versionSeen -> "已识别版本，不补发"
        compatibilitySent -> "已补发一次，等待视频"
        productSince == null -> "尚未收到形态 3"
        else -> "收到形态 3，检查等待时间"
    }

    @Synchronized fun version(value: String): List<ByteArray> {
        if (value.isBlank()) return emptyList()
        val tagged = "_TUC=" in value
        if (versionSeen) {
            // 延迟补齐的激活标记优先于之前不带标记的版本，不能再退回无标记分支。
            if (!tagged || !legacy) return emptyList()
            legacy = false
            return if (activated) emptyList() else listOf(ThinkerRideFrames.activationQuery())
        }
        versionSeen = true
        legacy = !tagged
        if (compatibilitySent) return if (ready) emptyList() else listOf(ThinkerRideFrames.activationQuery())
        return listOf(
            ThinkerRideFrames.productQuery(), ThinkerRideFrames.addressQuery(),
            ThinkerRideFrames.navigationQuery(2), ThinkerRideFrames.navigationQuery(1),
        )
    }

    /** 收到常规消息时补查尚未收到的版本，100 ms 内去重。 */
    @Synchronized fun regular(now: Long = System.nanoTime()): Boolean {
        if (versionSeen || compatibilitySent || now - lastVersionQuery < 100_000_000L) return false
        lastVersionQuery = now
        return true
    }

    @Synchronized fun addressReceived(): Boolean {
        if (addressSeen) return false
        addressSeen = true
        return true
    }

    @Synchronized fun missingAddress() = !addressSeen && !compatibilitySent

    @Synchronized fun tick(): List<ByteArray> = buildList {
        if (compatibilitySent) {
            if (!ready) add(ThinkerRideFrames.activationQuery())
            return@buildList
        }
        if (!versionSeen) add(ThinkerRideFrames.versionQuery())
        if (!addressSeen) add(ThinkerRideFrames.addressQuery())
        if (versionSeen && addressSeen) add(ThinkerRideFrames.KEEPALIVE)
        if (!firstTick && versionSeen && !ready) add(ThinkerRideFrames.activationQuery())
        firstTick = false
    }
}
