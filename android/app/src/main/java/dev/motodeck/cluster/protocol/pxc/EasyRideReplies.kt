// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 「亿连骑行通用」回包里不依赖连接状态的部分，按亿连骑行 5.3.0 的行为写（只对照行为），抽成纯函数便于单元测试。
package dev.motodeck.cluster.protocol.pxc

import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.PublicKey
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher

/**
 * 「亿连骑行通用」每一处与 450RR（CarWithin 实测）做法不同的地方都可以单独切换，默认全按亿连骑行。
 * Debug 版可用 `EASYRIDE` 广播改（见 DebugCommandReceiver），用于实车逐项对照。
 */
data class EasyRideOptions(
    val encoder: Encoder = Encoder.ECHO,
    val switchFront: SwitchFront = SwitchFront.ON_CONNECT,
    val geometry: Geometry = Geometry.ROUND16,
    val replies: Replies = Replies.OFFICIAL,
    val identity: Identity = Identity.OFFICIAL,
    val capability: Capability = Capability.OFFICIAL,
    val serial: Serial = Serial.ONLINE_OK,
    /** P2C 空闲时每 7 次心跳里有一次换成命令 0 探测（亿连骑行如此）。 */
    val heartbeatProbe: Boolean = true,
    /** 媒体协商请求里带了签名 HUID 时校验，不符回 VerifyFail（亿连骑行如此；450RR 不校验）。 */
    val echoCheck: Boolean = true,
) {
    /** 媒体协商回的 encoder：照仪表要求（亿连骑行）/ 固定 3（450RR）。 */
    enum class Encoder { ECHO, FIXED_3 }

    /**
     * SWITCH_FRONT（`0x201d0`，请仪表切到投屏页）：
     * - ON_CONNECT（默认）：P2C 就绪后发一次。亿连骑行没有固定时机，而是在首次请求权限、开始镜像、
     *   切换页面、按键等事件里发；一次正常连接通常会经过其中几个，MotoDeck 没有这些事件，用连上发一次近似；
     * - FLAVOR3_ONLY：只在仪表报 flavor=3 时连上发（亿连骑行唯一固定在连接时发的情况）；
     * - KOVE_TWICE：媒体协商后、首帧后各一次（450RR）；NONE：不发。
     */
    enum class SwitchFront { ON_CONNECT, FLAVOR3_ONLY, KOVE_TWICE, NONE }

    /** 画面尺寸：各边就近取 16 的倍数（亿连骑行）/ 宽取偶数、高向上取偶数（450RR）。 */
    enum class Geometry { ROUND16, EVEN }

    /**
     * 其他请求怎么回：亿连骑行（注册过的回 cmd+1、不认识的回「不支持」、媒体通道版本 5002、扩展配置回显、
     * 唤醒 5 次 / 500 ms、仪表要才带 dateTime）/ 450RR（CarWithin 的回法和排除列表、版本 3、`{"state":0}`、
     * 唤醒 4 次 / 1200 ms、总带 dateTime）。
     */
    enum class Replies { OFFICIAL, KOVE }

    /** 身份回包的版本信息：亿连骑行 5.3.0（39、指纹、SDK 版本号、MotoDeck）/ 450RR（100、`1.0.0`、系统版本名、CarWithin）。 */
    enum class Identity { OFFICIAL, KOVE }

    /** 身份回包的能力字段：按仪表报的 supportFunction / supportFunctionEx 二选一（亿连骑行）/ 回显 supportFunction 加 Ex=0（450RR）。 */
    enum class Capability { OFFICIAL, KOVE }

    /** 授权结果：联网校验通过时的样子（errCode 0）/ 手机没网时的样子（errCode -100）。 */
    enum class Serial { ONLINE_OK, OFFLINE }

    fun describe(): String =
        "encoder=$encoder switchFront=$switchFront geometry=$geometry replies=$replies identity=$identity " +
            "capability=$capability serial=$serial probe=$heartbeatProbe echoCheck=$echoCheck"

    companion object {
        /** 450RR 实车跑通的那套（CarWithin），收发字节与 450RR 车型配置的 [PxcSession] 相同（EasyRideKoveParityTest）。 */
        val KOVE = EasyRideOptions(
            Encoder.FIXED_3, SwitchFront.KOVE_TWICE, Geometry.EVEN, Replies.KOVE, Identity.KOVE, Capability.KOVE,
            Serial.ONLINE_OK, heartbeatProbe = false, echoCheck = false,
        )
    }
}

/** 报给仪表的身份：亿连骑行 5.3.0。蓝牙名不报手机真实名字（隐私），固定为 MotoDeck。 */
object EasyRideIdentity {
    const val PACKAGE = "net.easyconn.carman.easyride"
    const val VERSION_CODE = 39
    const val FINGERPRINT = "V:5.3.0(39)-e9104f58158-ONLINE"
    const val BLUETOOTH_NAME = "MotoDeck"
}

object EasyRideReplies {
    /** 控制通道「不支持」回应。 */
    const val UNSUPPORTED = 0x80000010.toInt()
    /** 媒体通道：未授权（带 `VerifyFail`）、不支持。 */
    const val MEDIA_UN_AUTH = 32515
    const val MEDIA_UN_SUPPORT = 32514

    /** 仪表有身份交换时，回包里的 supportFunctionEx 要与这个掩码相与。 */
    const val SUPPORT_FUNCTION_EX_MASK = 0xFFBFFFDFL

    /**
     * 亿连骑行注册了处理的 C2P 请求（除身份、授权、时间同步单独处理外），都回 cmd+1、不带内容。
     * 这些请求里有的在亿连骑行会回数据（定位、天气、网络状态等），MotoDeck 不提供这些数据，只回空。
     */
    val REGISTERED_REQUESTS: Set<Int> = setOf(
        0x10020, 0x10030, 0x10040, 0x10050, 0x10060, 0x10200, 0x102b0, 0x10340, 0x10350, 0x10360, 0x10370, 0x10380,
        0x10390, 0x103b0, 0x103c0, 0x103d0, 0x103f0, 0x10400, 0x10410, 0x10420, 0x10430, 0x10440, 0x10460, 0x10470,
        0x10480, 0x10490, 0x104a0, 0x104c0, 0x104d0, 0x104e0, 0x104f0, 0x10500, 0x10600, 0x10610, 0x10620, 0x10630,
        0x10640, 0x10650, 0x10660, 0x10670, 0x10680, 0x10690, 0x106a0, 0x106b0, 0x106f0, 0x10700, 0x10710, 0x10720,
        0x10730, 0x10740, 0x10750, 0x10760, 0x10770, 0x10780, 0x10790, 0x107a0, 0x107b0, 0x107c0, 0x70000030,
    )

    /** 450RR 做法（CarWithin）回 cmd+1 的扩展通知；其余已知请求里不回的排除列表。 */
    val KOVE_EXTENDED_NOTIFICATIONS: Set<Int> = setOf(0x10040, 0x10430, 0x103b0, 0x104a0, 0x10630)
    val KOVE_UNANSWERED: Set<Int> = setOf(0x40010, 0x30020, 0x30030, 0x30040, 0x102b0, 0x10200, 0x10600)

    /** 身份回包（`0x10011`）。450RR 做法的字段顺序与 [PxcSession] 相同。 */
    fun identity(
        reported: JSONObject,
        phone: PhoneInfo,
        phoneId: String,
        publicKey: String,
        encryptedHuid: String,
        options: EasyRideOptions,
    ): JSONObject {
        val official = options.identity == EasyRideOptions.Identity.OFFICIAL
        val reply = JSONObject().put("pxcVersion", "1.0.2").put("phoneUUID", phoneId)
            .put("phoneBrand", phone.brand).put("phoneModel", phone.model)
        if (official) {
            reply.put("phoneOsVersion", if (phone.sdkInt > 0) phone.sdkInt.toString() else phone.osRelease).put("phoneOs", "Android")
        } else {
            reply.put("phoneOs", "Android").put("phoneOsVersion", phone.osRelease)
        }
        reply.put("package", EasyRideIdentity.PACKAGE)
            .put("versionCode", if (official) EasyRideIdentity.VERSION_CODE else 100).put("token", 0)
            .put("pubkey", publicKey).put("encryptedHUID", encryptedHuid)
            .put("bluetoothName", if (official) EasyRideIdentity.BLUETOOTH_NAME else "CarWithin").put("supportH264IFrame", true)
        val koveCapability = options.capability == EasyRideOptions.Capability.KOVE
        when {
            koveCapability -> reply.put("supportFunction", reported.optInt("supportFunction"))
            reported.has("supportFunctionEx") ->
                reply.put("supportFunctionEx", SUPPORT_FUNCTION_EX_MASK and reported.optLong("supportFunctionEx"))
            else -> reply.put("supportFunction", reported.optLong("supportFunction", 0))
        }
        reply.put("appVersionFingerPrint", if (official) EasyRideIdentity.FINGERPRINT else "1.0.0")
        if (koveCapability) reply.put("supportFunctionEx", 0)
        return reply
    }

    /** 时间同步回包（`0x10451`）：仪表报 supportSyncCorrectTime 为真才带 dateTime（[always] 为 450RR 做法），渠道 21312/21313 用冒号分隔日期。 */
    fun time(
        info: JSONObject?,
        now: Long = System.currentTimeMillis(),
        zone: TimeZone = TimeZone.getDefault(),
        always: Boolean = false,
    ): JSONObject {
        val reply = JSONObject().put("time", now).put("currentTime", now + zone.getOffset(now)).put("currentTimeZone", zone.id)
        if (always || info?.optBoolean("supportSyncCorrectTime") == true) {
            val colon = !always && info?.optString("channel") in setOf("21312", "21313")
            val format = SimpleDateFormat(if (colon) "dd:MM:yyyy HH:mm:ss:SSS" else "dd.MM.yyyy HH:mm:ss:SSS", Locale.ROOT)
            format.timeZone = zone
            reply.put("dateTime", format.format(Date(now)))
        }
        return reply
    }

    /** 授权结果（P2C `0x201c0`）。MotoDeck 不连亿连服务器，按联网校验通过或手机没网两种样子回。 */
    fun serialResult(sn: String, mode: EasyRideOptions.Serial): JSONObject = when (mode) {
        EasyRideOptions.Serial.ONLINE_OK -> JSONObject().put("isOk", true).put("errCode", 0).put("errMsg", "")
            .put("id", sn).put("client_set", "")
        EasyRideOptions.Serial.OFFLINE -> JSONObject().put("isOk", true).put("errCode", -100)
            .put("errMsg", "Network Not Available").put("id", sn)
    }

    /**
     * 媒体协商（`0x10`）回包：encoder、宽高，仪表请求第 30 字节非 0 时再带上这一字节（共 9 字节，否则 8 字节）。
     * 请求：小端宽、高（各 2 字节），帧率（4），想要的 encoder（4，0 视为 1），……第 30 字节是扩展协议标记。
     */
    fun mediaConfig(payload: ByteArray, options: EasyRideOptions): ByteArray {
        if (payload.size < 4) throw IOException("媒体配置过短")
        val data = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val width = data.short.toInt() and 0xFFFF
        val height = data.short.toInt() and 0xFFFF
        val (w, h) = when (options.geometry) {
            EasyRideOptions.Geometry.ROUND16 -> round16(width, height)
            EasyRideOptions.Geometry.EVEN -> {
                if (width !in 240..1920 || height !in 240..1080) throw IOException("仪表报的画面尺寸无效：${width}×$height")
                (width and 1.inv()) to ((height + 1) and 1.inv())
            }
        }
        val wanted = if (payload.size >= 12) data.getInt(8) else 0
        val encoder = when (options.encoder) {
            EasyRideOptions.Encoder.FIXED_3 -> 3
            EasyRideOptions.Encoder.ECHO -> when (if (wanted == 0) 1 else wanted) { 1 -> 1; 2 -> 2; 4 -> 4; else -> 0 }
        }
        val extend = if (payload.size >= 30) payload[29] else 0
        val reply = ByteBuffer.allocate(if (extend.toInt() != 0) 9 else 8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(encoder).putShort(w.toShort()).putShort(h.toShort())
        if (extend.toInt() != 0) reply.put(extend)
        return reply.array()
    }

    /**
     * 亿连骑行的尺寸算法：各边余数大于 8 进到下一个 16 的倍数，否则舍去；面积超过 1920×1080 时按原宽高比
     * 每次缩 16 直到放得下（亿连骑行的上限还看手机屏幕和编码质量，MotoDeck 统一按 1920×1080）。
     */
    fun round16(width: Int, height: Int): Pair<Int, Int> {
        if (width < 16 || height < 16 || width > 4096 || height > 4096) throw IOException("仪表报的画面尺寸无效：${width}×$height")
        fun near(v: Int) = (if (v - (v and 15.inv()) > 8) v + 15 else v) and 15.inv()
        var w = near(width)
        var h = near(height)
        val ratio = w.toDouble() / h
        while (w.toLong() * h > MAX_AREA) {
            if (w > h) { w -= 16; h = (w / ratio).toInt() and 15.inv() }
            else { h -= 16; w = (h * ratio).toInt() and 15.inv() }
        }
        return w to h
    }

    private const val MAX_AREA = 1920L * 1080L

    /**
     * 媒体协商请求第 32 字节起若带了 Base64 的签名 HUID，要能用手机公钥解开且等于仪表报的 HUID。
     * 没带（只有 32 字节或后面全是 0）时照常放行，与亿连骑行一致。
     */
    fun identityEchoMatches(payload: ByteArray, publicKey: PublicKey, huid: String?): Boolean {
        var end = payload.size
        while (end > 32 && payload[end - 1].toInt() == 0) end--
        if (end <= 32) return true
        return try {
            val signed = Base64.getDecoder().decode(payload.copyOfRange(32, end))
            val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, publicKey) }
            huid != null && String(rsa.doFinal(signed), Charsets.UTF_8) == huid
        } catch (e: Exception) {
            false
        }
    }

    /** 扩展配置（`0x60`）：回显仪表的 supportFunction，带了可视区域配置时附 `{"state":0}`；supportFunction 第 0 位表示帧后带时间戳。 */
    fun configExtend(payload: ByteArray): Pair<ByteArray, Boolean> {
        val request = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull()
        val supportFunction = request?.optInt("supportFunction") ?: 0
        val reply = JSONObject()
        if (request?.optJSONObject("viewAreaConfig") != null) reply.put("viewAreaConfig", JSONObject().put("state", 0))
        reply.put("supportFunction", supportFunction)
        return reply.toString().toByteArray(Charsets.UTF_8) to (supportFunction and 1 == 1)
    }

    /** 日志里记下仪表报的关键字段，没车可测的车型只能靠它排查。 */
    fun summary(info: JSONObject): String = REPORTED_FIELDS.filter { info.has(it) }
        .joinToString("，") { "$it=${info.opt(it)}" }.ifEmpty { "未报能力字段" }

    fun capabilitySummary(reply: JSONObject): String = listOf("supportFunction", "supportFunctionEx")
        .filter { reply.has(it) }.joinToString("，") { "$it=${reply.opt(it)}" }

    fun mediaSummary(payload: ByteArray): String {
        if (payload.size < 4) return "${payload.size}B"
        val data = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val width = data.getShort(0).toInt() and 0xFFFF
        val height = data.getShort(2).toInt() and 0xFFFF
        val wanted = if (payload.size >= 12) data.getInt(8) else -1
        val extend = if (payload.size >= 30) payload[29].toInt() else -1
        return "仪表要 ${width}×$height encoder=$wanted 扩展=$extend 回显=${if (payload.size > 32) "有" else "无"}"
    }

    private val REPORTED_FIELDS = listOf(
        "channel", "flavor", "carBrand", "carModel", "supportFunction", "supportFunctionEx", "supportSyncCorrectTime",
        "transportType", "socketTimeoutPeriodWifi", "productType", "screenType", "enableDPI", "dpi",
    )
}
