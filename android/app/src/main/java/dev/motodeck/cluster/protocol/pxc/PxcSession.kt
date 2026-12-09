// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：TailingConnection.java 的亿连（EasyConn）路径
// （上游 4e2ebf2 + #271~#280）。命令字、回包内容和时序逐项保留；原来按车型的
// profile.xxx() 判断改成 PxcVariant 参数，对应关系见 docs/vehicles/ 的适配说明。
package dev.motodeck.cluster.protocol.pxc

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import dev.motodeck.cluster.video.Avc
import org.json.JSONObject
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import javax.crypto.Cipher

/**
 * PXC 亿连（RV 投屏）分支的会话；连接骨架在 [PxcSessionBase]。时序（白皮书 13.5、适配说明）：
 * 1. 手机先在本机地址监听控制 / 媒体 / 拉帧三个端口，再连仪表的唤醒端口发 `0x70000010`；
 * 2. 仪表回连：控制端口两条（C2P 发 `0x10000`，P2C 发 `0x20000`）、媒体端口一条、拉帧端口一条；
 * 3. 控制通道上交换身份（`0x10010`）、授权（`0x103e0` → `0x201c0`）、时间同步（`0x10450`）；
 * 4. 媒体通道协商尺寸（`0x10`）并请求开流（`0x70`）；之后仪表在拉帧通道上每要一帧发一次 `0x72`。
 */
class PxcSession(
    route: ClusterRoute,
    private val variant: PxcVariant,
    private val identityStore: PxcIdentityStore,
    private val phone: PhoneInfo,
    log: (String) -> Unit,
    readyTimeoutMs: Long = 20_000,
) : PxcSessionBase(
    route, Ports(variant.wakePort, variant.controlPort, variant.mediaPort, variant.videoPort), log, readyTimeoutMs,
) {
    private val identified = CountDownLatch(1)
    private val mediaStarted = CountDownLatch(1)

    private lateinit var identity: PxcIdentity
    @Volatile private var reverseControl: Socket? = null
    @Volatile private var instrumentIdentity: String? = null
    /** 本次身份交换签出的 HUID，[PxcVariant.verifyMediaIdentityEcho] 时媒体协商要回显它。 */
    @Volatile private var signedIdentity: ByteArray? = null
    @Volatile private var mediaWidth = 0
    @Volatile private var mediaHeight = 0
    private var switchFrontPending = false
    private var pendingSerialResult: String? = null
    private var framesSent = 0
    private var loggedHeartbeat = false
    private var loggedReverseHeartbeatAck = false
    private var loggedMediaHeartbeat = false
    private var logged10040 = false

    override fun start(): ClusterProtocol.VideoSize {
        identity = identityStore.load(variant.identityKeyBits)
        listen()
        wake(
            phoneType = variant.wakePhoneType, packageName = variant.hostPackage,
            attempts = variant.wakeAttempts, retryDelayMs = variant.wakeRetryDelayMs, allowInstrumentTag = true,
            giveUpWaking = { variant.wakeOptionalOnceIdentified && identified.count == 0L },
        )
        awaitReady { identified.count == 0L && videoArrived.count == 0L && mediaStarted.count == 0L }
        log("PXC：会话已就绪，等待仪表逐帧拉取（${mediaWidth}×$mediaHeight）")
        return ClusterProtocol.VideoSize(mediaWidth, mediaHeight)
    }

    override fun onMedia(socket: Socket) = media(socket)

    override fun onControl(socket: Socket) = control(socket)

    // ---------------- 控制通道（C2P / P2C 共用一个端口） ----------------

    private fun control(socket: Socket) {
        socket.soTimeout = 0
        var keepaliveStarted = false
        while (!closed) {
            val request = PxcFraming.read(socket.getInputStream(), true)
            val command = request.command
            if (variant.controlKeepaliveMs > 0 && !keepaliveStarted && (command == 0x10000 || command == 0x20000)) {
                keepaliveStarted = true
                threads.execute { controlKeepalive(socket) }
            }
            var response: String? = null
            when (command) {
                0x10000, 0x10690 -> log("PXC：控制通道收到 0x" + Integer.toHexString(command))
                0x70000000 -> if (!loggedHeartbeat) { loggedHeartbeat = true; log("PXC：收到首条心跳 0x70000000") }
                0x70000001 -> {
                    if (!loggedReverseHeartbeatAck) { loggedReverseHeartbeatAck = true; log("PXC：P2C 收到首条心跳回应") }
                    continue
                }
                0x20000 -> {
                    sendControl(socket, command + 1, request.id, null)
                    onReverseControlReady(socket)
                    continue
                }
                0x10040, 0x10430, 0x103b0, 0x104a0, 0x10630 -> {
                    if (!variant.replyExtendedNotifications) continue
                    if (command != 0x10040) log("PXC：控制通道收到 0x" + Integer.toHexString(command))
                    else if (!logged10040) { logged10040 = true; log("PXC：收到 0x10040") }
                }
                0x10600 -> {
                    if (!variant.replyBinaryTimeSync) continue
                    sendControlBytes(socket, command + 1, request.id, PxcReplies.binaryTimeSync(request.payload))
                    continue
                }
                0x10200 -> if (!variant.ackNotification10200) continue
                0x10450 -> {
                    if (!variant.timeSyncWithDateTime) continue
                    log("PXC：收到时间同步 0x10450")
                    val now = System.currentTimeMillis()
                    val zone = TimeZone.getDefault()
                    val date = SimpleDateFormat("dd.MM.yyyy HH:mm:ss:SSS", Locale.ROOT).apply { timeZone = zone }
                    response = JSONObject().put("time", now).put("currentTime", now + zone.getOffset(now))
                        .put("currentTimeZone", zone.id).put("dateTime", date.format(Date(now))).toString()
                }
                0x10010 -> {
                    onIdentity(socket, request)
                    continue
                }
                0x103e0 -> {
                    onSerialCheck(socket, request)
                    continue
                }
                else -> {
                    log("PXC：控制通道其他命令 0x" + Integer.toHexString(command) + "（${request.payload.size}B）")
                    val high = command and 0xff000000.toInt()
                    if (!variant.replyUnknownRequests || (command and 1) != 0 ||
                        high == 0x80000000.toInt() || high == 0x60000000 ||
                        command in UNANSWERED_REQUESTS
                    ) continue
                }
            }
            sendControl(socket, command + 1, request.id, response)
        }
    }

    private fun onReverseControlReady(socket: Socket) {
        val sendSwitch: Boolean
        val serialResult: String?
        val startKeepalive: Boolean
        synchronized(this) {
            startKeepalive = variant.reverseKeepaliveMs > 0 && reverseControl == null
            reverseControl = socket
            sendSwitch = switchFrontPending
            switchFrontPending = false
            serialResult = pendingSerialResult
            pendingSerialResult = null
        }
        log("PXC：P2C 通道就绪（0x20000）")
        if (variant.sendDisplayOnReverseReady) {
            if (variant.announceDisplayMode) sendControl(socket, 0x202d0, 4, null)
            sendControl(socket, 0x20020, if (variant.announceDisplayMode) 8 else 0, display(phone, 2))
            log(if (variant.announceDisplayMode) "PXC → 已发 0x202d0 + 0x20020 显示参数" else "PXC → 已发 0x20020 显示参数")
        }
        if (serialResult != null) {
            sendControl(socket, 0x201c0, 0, serialResult)
            log("PXC → P2C 已补发 0x201c0 授权通过")
        }
        if (sendSwitch) {
            sendControl(socket, 0x201d0, 0, null)
            log("PXC → 已补发 0x201d0 SWITCH_FRONT")
        }
        if (startKeepalive) threads.execute { reverseKeepalive(socket) }
    }

    private fun onIdentity(socket: Socket, request: PxcFraming.Message) {
        val info = json(request)
        val huid = info.optString("HUID", info.optString("huid"))
        val maxBytes = if (variant.identityKeyBits >= 2048) 245 else 117
        if (huid.isEmpty() || huid.toByteArray(Charsets.UTF_8).size > maxBytes) throw IOException("仪表身份无效")
        if (instrumentIdentity != null && instrumentIdentity != huid) throw IOException("仪表身份改变")
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        rsa.init(Cipher.ENCRYPT_MODE, identity.keys.private)
        val signed = rsa.doFinal(huid.toByteArray(Charsets.UTF_8))
        signedIdentity = signed
        val reply = JSONObject().put("pxcVersion", "1.0.2").put("phoneUUID", identity.phoneId)
            .put("phoneBrand", phone.brand).put("phoneModel", phone.model).put("phoneOs", "Android")
            .put("phoneOsVersion", phone.osRelease).put("package", variant.hostPackage)
            .put("versionCode", variant.identityVersionCode).put("token", 0)
            .put("pubkey", Base64.getEncoder().encodeToString(identity.keys.public.encoded))
            .put("encryptedHUID", Base64.getEncoder().encodeToString(signed))
            .put("bluetoothName", variant.identityBluetoothName).put("supportH264IFrame", true)
            .put("supportFunction", if (variant.echoSupportFunction) info.optInt("supportFunction") else variant.supportFunctionValue)
            .put("appVersionFingerPrint", variant.identityFingerprint)
        variant.supportFunctionEx?.let { reply.put("supportFunctionEx", it) }
        variant.supportSyncCorrectTime?.let { reply.put("supportSyncCorrectTime", it) }
        sendControl(socket, request.command + 1, request.id, reply.toString())
        instrumentIdentity = huid
        identified.countDown()
        log("PXC：仪表已识别 $huid")
    }

    private fun onSerialCheck(socket: Socket, request: PxcFraming.Message) {
        if (identified.count != 0L) throw IOException("仪表未完成身份交换就请求授权")
        if (variant.ackSerialCheck) sendControl(socket, request.command + 1, request.id, null)
        val sn = json(request).optString("sn")
        val status = JSONObject().put("isOk", true).put("errCode", 0).put("errMsg", "")
            .put("id", sn).put("client_set", variant.serialClientSet).toString()
        if (variant.serialResultOverReverseControl) {
            val p2c: Socket?
            synchronized(this) {
                p2c = reverseControl
                if (p2c == null) pendingSerialResult = status
            }
            if (p2c != null) {
                sendControl(p2c, 0x201c0, 0, status)
                log("PXC：P2C 已发 0x201c0（sn=$sn）")
            } else {
                log("PXC：已回 0x103e0，等 P2C 就绪后补发 0x201c0")
            }
        } else {
            sendControl(socket, 0x201c0, 0, status)
            log(if (variant.ackSerialCheck) "PXC：已回 0x103e1 + 0x201c0" else "PXC：已发 0x201c0（不回 0x103e1）")
        }
    }

    private fun reverseKeepalive(socket: Socket) {
        try {
            while (!closed && !socket.isClosed) {
                Thread.sleep(variant.reverseKeepaliveMs)
                if (!closed && !socket.isClosed) sendControl(socket, 0x70000000, 0, null)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: IOException) {
            if (!closed) log("PXC：P2C 心跳发送失败：${e.message}")
            fail(e)
        }
    }

    /** 每条控制连接各自的主动心跳，id 从 1 递增（[PxcVariant.controlKeepaliveMs]）。 */
    private fun controlKeepalive(socket: Socket) {
        try {
            var id = 1
            while (!closed && !socket.isClosed) {
                Thread.sleep(variant.controlKeepaliveMs)
                if (!closed && !socket.isClosed) sendControl(socket, 0x70000000, id++, null)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: IOException) {
            if (!closed && !socket.isClosed) fail(e)
        }
    }

    // ---------------- 媒体通道 ----------------

    private fun media(socket: Socket) {
        socket.soTimeout = 0
        while (!closed) {
            val request = PxcFraming.readAuxiliary(socket.getInputStream())
            val response: ByteArray = when (request.command) {
                16 -> {
                    if (variant.verifyMediaIdentityEcho) PxcReplies.checkIdentityEcho(request.payload, signedIdentity)
                    val reply = PxcReplies.mediaConfig(request.payload, variant.mediaReplyEncoder, variant.mediaReplyLength, variant.mediaGeometry)
                    val size = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN)
                    val width = size.getShort(4).toInt() and 0xFFFF
                    val height = size.getShort(6).toInt() and 0xFFFF
                    synchronized(this) {
                        if (mediaWidth != 0 && (width != mediaWidth || height != mediaHeight)) throw IOException("仪表在会话中改变了画面尺寸")
                        mediaWidth = width
                        mediaHeight = height
                    }
                    log("PXC：媒体协商 ${width}×$height encoder=${size.getInt(0)}（回包 ${reply.size}B）")
                    reply
                }
                48 -> byteArrayOf(3, 0, 0, 0, 1, 0, 0, 0)
                64 -> {
                    if (!loggedMediaHeartbeat) { loggedMediaHeartbeat = true; log("PXC：收到首条媒体心跳 0x40") }
                    ByteArray(0)
                }
                96 -> "{\"state\":0}".toByteArray(Charsets.UTF_8)
                112 -> {
                    if (mediaWidth == 0) throw IOException("仪表在媒体协商前请求开流")
                    log("PXC：收到 0x70 开流请求")
                    ByteArray(0)
                }
                else -> {
                    log("PXC：媒体通道其他命令 0x" + Integer.toHexString(request.command) + "（${request.payload.size}B）")
                    continue
                }
            }
            socket.getOutputStream().write(PxcFraming.auxiliary(request.command + 1, request.token, response))
            if (request.command == 16 && variant.switchFrontAfterMediaConfig) {
                val p2c: Socket?
                synchronized(this) {
                    p2c = reverseControl
                    if (p2c == null) switchFrontPending = true
                }
                if (p2c != null) {
                    sendControl(p2c, 0x201d0, 0, null)
                    log("PXC → 已发 0x201d0 SWITCH_FRONT")
                }
            }
            if (request.command == 112) mediaStarted.countDown()
        }
    }

    // ---------------- 拉帧通道 ----------------

    override fun sendFrame(annexB: ByteArray) {
        check()
        val s = video ?: throw IOException("拉帧通道未连接")
        s.soTimeout = 5000
        var frame = annexB
        if (frame.size < 5 || frame.size > 8 * 1024 * 1024 || Avc.startLength(frame, 0) == 0) throw IOException("H.264 帧格式无效")
        if (Avc.startLength(frame, 0) == 3) frame = byteArrayOf(0) + frame
        val request = PxcFraming.readAuxiliary(s.getInputStream())
        if (request.command != 114 || request.payload.isNotEmpty()) throw IOException("仪表拉帧请求格式不符")
        val out = s.getOutputStream()
        if (framesSent == 0 && variant.firstFramePrefixBytes > 0) out.write(ByteArray(variant.firstFramePrefixBytes))
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(frame.size).array())
        out.write(frame)
        out.flush()
        framesSent++
        if (framesSent == 1) {
            val head = frame.take(12).joinToString(" ") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xff) }
            log("PXC：第 1 帧已发送（${frame.size} 字节，头=[$head]）")
        } else if (framesSent <= 3 || framesSent % 300 == 0) {
            log("PXC：第 $framesSent 帧已发送（${frame.size} 字节）")
        }
        if (framesSent == 1 && variant.switchFrontAfterFirstFrame) {
            reverseControl?.let { p2c ->
                try {
                    sendControl(p2c, 0x201d0, 0, null)
                    log("PXC → 首帧后已发 0x201d0 SWITCH_FRONT")
                } catch (_: IOException) {
                }
            }
        }
    }

    companion object {
        /** 亿连仪表发来但不应回 `cmd+1` 的请求（CarWithin 实测排除列表）。 */
        private val UNANSWERED_REQUESTS = setOf(0x40010, 0x30020, 0x30030, 0x30040, 0x102b0)
    }
}
