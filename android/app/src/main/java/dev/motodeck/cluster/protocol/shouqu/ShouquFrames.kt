// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ShouquConnection.java 的 readControl / writeControl / pushMediaReply /
// phoneInfo 与 10711 视区回包（上游 4e2ebf2；CarWithin 注明基于其 iOS v1.0.8 的 ShouquConnection / ShouquProtocol），
// 字节与校验规则逐项保留，只改成 Kotlin。
package dev.motodeck.cluster.protocol.shouqu

import dev.motodeck.cluster.protocol.pxc.PhoneInfo
import dev.motodeck.cluster.protocol.pxc.PxcFraming
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher

/**
 * 首驱的报文。控制帧和 PXC 一样是 `[command:4][size:4][tag:4][id:4][json]`（小端），配套帧直接用 [PxcFraming]。
 *
 * **SQ 控制格式**（只有 5 寸 H.264 拉帧用）：仪表发来的 tag 不校验；手机回的几种报文 tag 是抓包里的固定值，
 * 不是 `command ^ size`，并且其中几种的 id 固定填 0。
 */
object ShouquFrames {
    class Control(val command: Int, val id: Int, val body: String)

    /** 让首驱仪表认作「无界」App 的包名（握手请求和本机信息里都报这个）。 */
    const val PACKAGE = "com.skymotor.wujie"
    const val VIEW_OK = "{\"viewAreaConfig\":{\"state\":0}}"

    /** 4.3 / 5 寸 JPEG 拉帧一帧的上限；超过的帧仪表收不下，不发。 */
    const val MAX_JPEG_BYTES = 40 * 1024
    /** SQ H.264 一帧的上限。 */
    const val MAX_H264_BYTES = 200 * 1024

    /**
     * 投屏请求（发到仪表 10930）：`{"packageName":…,"phoneType":"iOS"}`。CarWithin Android 版是紧凑 JSON（70 字节），
     * iOS 抓包是带缩进的（81 字节）；这里跟 Android 版。
     */
    fun hello(): ByteArray = control(false, 0x70000010, 0, JSONObject().put("packageName", PACKAGE).put("phoneType", "iOS").toString())

    fun control(sq: Boolean, command: Int, id: Int, body: String?): ByteArray {
        val payload = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val size = 16 + payload.size
        var tag = command xor size
        var identifier = id
        if (sq) {
            tag = when (command) {
                0x10011 -> 0x10516
                0x10451 -> 0x104ce
                0x103e1 -> 0x103e0
                0x204c0 -> 0x204ef
                0x20490 -> 0x204b2
                0x20020 -> 0x2007c
                0x20210 -> 0x2023d
                0x201e0 -> 0x201c5
                0x200e0 -> 0x200c0
                else -> tag
            }
            if (command == 0x10011 || command == 0x10451 || command == 0x10001 || command == 0x70000020 ||
                command == 0x10041 || command == 0x20001
            ) identifier = 0
        }
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(size).putInt(tag).putInt(identifier).put(payload).array()
    }

    /**
     * 读一条控制帧。[allowIdle] 为真时第一个字节无限等（H.264 两种方式的控制通道可能长时间没有消息），
     * 之后恢复 15 秒读超时。
     */
    @Throws(IOException::class)
    fun readControl(socket: Socket, sq: Boolean, allowIdle: Boolean): Control {
        val input = socket.getInputStream()
        val header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        if (allowIdle) {
            socket.soTimeout = 0
            header.put(PxcFraming.exact(input, 1))
            socket.soTimeout = 15_000
        }
        header.put(PxcFraming.exact(input, header.remaining())).flip()
        return parseControl(header, input, sq)
    }

    @Throws(IOException::class)
    fun readControl(input: InputStream, sq: Boolean): Control =
        parseControl(ByteBuffer.wrap(PxcFraming.exact(input, 16)).order(ByteOrder.LITTLE_ENDIAN), input, sq)

    private fun parseControl(header: ByteBuffer, input: InputStream, sq: Boolean): Control {
        val command = header.int
        val size = header.int
        val tag = header.int
        val id = header.int
        if (size < 16 || size > 8192 || (!sq && tag != (command xor size))) throw IOException("首驱控制报文格式无效")
        return Control(command, id, String(PxcFraming.exact(input, size - 16), Charsets.UTF_8))
    }

    /** 10711 握手（0x10）的回包内容：`[1:4][仪表发来的前 4 字节][1:4]`。 */
    fun viewHandshake(payload: ByteArray): ByteArray {
        if (payload.size < 4) throw IOException("首驱媒体通道缺少握手字段")
        return ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(1).put(payload, 0, 4).putInt(1).array()
    }

    /** 拉帧回包：没有新帧回 4 个 0，否则 `[长度:4][帧]`。 */
    fun imageResponse(frame: ByteArray?): ByteArray {
        if (frame == null) return ByteArray(4)
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(frame.size).array() + frame
    }

    /**
     * 6.2 寸推流：10921 上仪表报媒体配置（16），手机回 `[编码器:4][宽:2][高:2][1 字节]`。
     * 宽取偶、高向上取偶；宽必须是 [width]，高必须在 [heights] 内。
     */
    @Throws(IOException::class)
    fun pushMediaReply(payload: ByteArray, width: Int, heights: IntRange): ByteArray {
        if (payload.size < 4) throw IOException("首驱 H.264 媒体配置过短")
        val input = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val w = (input.short.toInt() and 0xFFFF) and 1.inv()
        val h = ((input.short.toInt() and 0xFFFF) + 1) and 1.inv()
        if (w != width || h !in heights) throw IOException("首驱推流媒体尺寸无效：${w}×$h")
        val encoder = if (payload.size >= 12) input.getInt(8) else 0
        return ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN).putInt(if (encoder == 0) 2 else encoder)
            .putShort(w.toShort()).putShort(h.toShort()).put(if (payload.size >= 30) payload[29] else 0).array()
    }

    /** [pushMediaReply] 回包里的高。 */
    fun replyHeight(reply: ByteArray): Int = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN).getShort(6).toInt() and 0xFFFF

    /** 0x10450 对时的回包（固定按东八区报）。 */
    fun timeReply(now: Long): String {
        val format = SimpleDateFormat("dd.MM.yyyy HH:mm:ss:SSS", Locale.ROOT)
        format.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        return JSONObject().put("currentTimeZone", "Asia/Shanghai").put("dateTime", format.format(now))
            .put("time", now).put("currentTime", now + 28_800_000).toString()
    }

    /** 0x10011 本机信息：带本机公钥和用私钥加密的仪表 HUID（仪表据此认手机）。 */
    fun phoneInfo(peer: String, keys: KeyPair, phoneId: String, phone: PhoneInfo, now: Long): JSONObject {
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        rsa.init(Cipher.ENCRYPT_MODE, keys.private)
        return JSONObject().put("bluetoothAddress", "").put("pxcVersion", "1.0.2").put("bluetoothName", phone.model)
            .put("supportFunctionEx", 0).put("phoneBrand", phone.brand).put("currentHUTime", now)
            .put("phoneUUID", phoneId).put("supportH264IFrame", true).put("token", 0).put("versionCode", 204)
            .put("pubkey", base64(keys.public.encoded)).put("phoneOs", "Android").put("package", PACKAGE)
            .put("supportFunction", 128).put("phoneModel", phone.model)
            .put("encryptedHUID", base64(rsa.doFinal(peer.toByteArray(Charsets.UTF_8))))
            .put("phoneOsVersion", phone.osRelease).put("mirrorRequestReconnect", true)
    }

    /**
     * 4.3 寸 10711 握手里的身份回显：第 32~375 字节是 Base64 的 RSA 块，用本机公钥解开应等于仪表 HUID。
     * @return 解出的字符串
     */
    @Throws(Exception::class)
    fun echoedIdentity(payload: ByteArray, keys: KeyPair): String {
        if (payload.size < 376) throw IOException("首驱媒体通道缺少身份")
        val echo = Base64.getMimeDecoder().decode(payload.copyOfRange(32, 376))
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        rsa.init(Cipher.DECRYPT_MODE, keys.public)
        return String(rsa.doFinal(echo), Charsets.UTF_8)
    }

    fun base64(value: ByteArray): String = Base64.getEncoder().encodeToString(value)

    fun isWholeJpeg(b: ByteArray) = b.size >= 4 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() &&
        b[b.size - 2] == 0xFF.toByte() && b[b.size - 1] == 0xD9.toByte()
}
