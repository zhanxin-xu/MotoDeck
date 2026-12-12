// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 按亿连骑行 5.3.0（net.easyconn.carman.easyride，versionCode 39）的行为写的 PXC 会话：
// 只对照收发行为（命令字、字段、时序），没有使用其代码。监听、唤醒和帧格式复用 PxcSessionBase / PxcFraming。
// 逐项对照见 docs/vehicles/easyride.md。
package dev.motodeck.cluster.protocol.pxc

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import dev.motodeck.cluster.video.Avc
import org.json.JSONObject
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CountDownLatch
import javax.crypto.Cipher

/**
 * 「亿连骑行通用」的 PXC 会话。与 [PxcSession] 的区别：不按车型写死方言，回包按仪表自己报的字段走，
 * 和亿连骑行一致；[EasyRideOptions] 里每一项都能切回 450RR（CarWithin 实测）做法，用于实车逐项对照。
 */
class EasyRideSession(
    route: ClusterRoute,
    private val options: EasyRideOptions,
    private val identityStore: PxcIdentityStore,
    private val phone: PhoneInfo,
    log: (String) -> Unit,
    ports: Ports = DEFAULT_PORTS,
    readyTimeoutMs: Long = 20_000,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
) : PxcSessionBase(route, ports, log, readyTimeoutMs) {
    private val identified = CountDownLatch(1)
    private val mediaStarted = CountDownLatch(1)

    private lateinit var identity: PxcIdentity
    @Volatile private var info: JSONObject? = null
    @Volatile private var reverseControl: Socket? = null
    @Volatile private var mediaWidth = 0
    @Volatile private var mediaHeight = 0
    /** 仪表在扩展配置（`0x60`）里要了带时间戳的帧。 */
    @Volatile private var movieMode = false
    private var pendingSerialResult: String? = null
    private var switchFrontPending = false
    private var framesSent = 0
    private val loggedOnce = HashSet<String>()
    /** 其他请求按 450RR（CarWithin 实测）的回法。 */
    private val kove = options.replies == EasyRideOptions.Replies.KOVE

    override fun start(): ClusterProtocol.VideoSize {
        log("亿连骑行：本次做法 ${options.describe()}")
        identity = identityStore.load(1024)
        listen()
        wake(
            phoneType = "Android", packageName = EasyRideIdentity.PACKAGE,
            attempts = if (kove) 4 else 5, retryDelayMs = if (kove) 1200 else 500, allowInstrumentTag = true,
            giveUpWaking = { !kove && identified.count == 0L },
        )
        awaitReady { identified.count == 0L && videoArrived.count == 0L && mediaStarted.count == 0L }
        log("亿连骑行：会话已就绪，等待仪表逐帧拉取（${mediaWidth}×$mediaHeight）")
        return ClusterProtocol.VideoSize(mediaWidth, mediaHeight)
    }

    override fun onMedia(socket: Socket) = media(socket)

    override fun onControl(socket: Socket) = control(socket)

    private fun once(key: String, message: () -> String) {
        if (synchronized(loggedOnce) { loggedOnce.add(key) }) log(message())
    }

    // ---------------- 控制通道 ----------------

    private fun control(socket: Socket) {
        socket.soTimeout = 0
        while (!closed) {
            val request = PxcFraming.read(socket.getInputStream(), true)
            val command = request.command
            when {
                command == 0x20000 -> {
                    sendControl(socket, 0x20001, request.id, null)
                    onReverseControlReady(socket)
                }
                command == 0x10010 -> onIdentity(socket, request)
                command == 0x103e0 -> onSerialCheck(socket, request)
                command == 0x10450 ->
                    sendControl(socket, 0x10451, request.id, EasyRideReplies.time(info, always = kove).toString())
                // 仪表对手机请求的回应：心跳回应、探测命令换来的「不支持」
                command == 0x70000001 -> once("p2c-beat") { "亿连骑行：P2C 收到首条心跳回应" }
                command == EasyRideReplies.UNSUPPORTED -> once("p2c-probe") { "亿连骑行：P2C 探测得到「不支持」回应（正常）" }
                (command and 1) != 0 || (command and 0xff000000.toInt()) == 0x80000000.toInt() ->
                    log("亿连骑行：丢弃仪表的奇数命令 0x" + Integer.toHexString(command))
                kove -> koveRequest(socket, request)
                command == 0x10000 || command == 0x70000000 || command in EasyRideReplies.REGISTERED_REQUESTS -> {
                    logRequest(request)
                    sendControl(socket, command + 1, request.id, null)
                }
                else -> {
                    log("亿连骑行：不认识的请求 0x" + Integer.toHexString(command) + "（${request.payload.size}B），回「不支持」")
                    sendControl(socket, EasyRideReplies.UNSUPPORTED, request.id, null)
                }
            }
        }
    }

    private fun logRequest(request: PxcFraming.Message) {
        val command = request.command
        if (command == 0x70000000) once("c2p-beat") { "亿连骑行：收到首条心跳 0x70000000" }
        else once("cmd-$command") { "亿连骑行：控制通道收到 0x" + Integer.toHexString(command) + "（${request.payload.size}B）" }
    }

    /** 450RR 做法：除排除列表和 0x60xxxxxx 外都回 cmd+1（CarWithin 实测），与 450RR 车型配置的 [PxcSession] 相同。 */
    private fun koveRequest(socket: Socket, request: PxcFraming.Message) {
        val command = request.command
        logRequest(request)
        val silent = command in EasyRideReplies.KOVE_UNANSWERED || (command and 0xff000000.toInt()) == 0x60000000
        if (!silent) sendControl(socket, command + 1, request.id, null)
    }

    private fun onReverseControlReady(socket: Socket) {
        val serialResult: String?
        val startKeepalive: Boolean
        val sendSwitch: Boolean
        synchronized(this) {
            startKeepalive = reverseControl == null
            reverseControl = socket
            serialResult = pendingSerialResult
            pendingSerialResult = null
            sendSwitch = switchFrontPending
            switchFrontPending = false
        }
        log("亿连骑行：P2C 通道就绪（0x20000）")
        // 连上后报一次手机状态：前台、非整屏镜像（mode 2，竖屏尺寸、旋转 0）
        sendControl(socket, 0x20020, 0, display(phone, 2))
        log("亿连骑行 → 已发 0x20020 前台状态（mode 2）")
        if (serialResult != null) {
            sendControl(socket, 0x201c0, 0, serialResult)
            log("亿连骑行 → P2C 已补发 0x201c0 授权结果")
        }
        val flavor = info?.optInt("flavor", -1) ?: -1
        val onConnect = startKeepalive && when (options.switchFront) {
            EasyRideOptions.SwitchFront.ON_CONNECT -> true
            EasyRideOptions.SwitchFront.FLAVOR3_ONLY -> flavor == 3
            else -> false
        }
        if (sendSwitch || onConnect) {
            sendControl(socket, 0x201d0, 0, null)
            log("亿连骑行 → 已发 0x201d0 SWITCH_FRONT（${if (sendSwitch) "补发" else "连上后"}）")
        }
        if (startKeepalive) threads.execute { reverseKeepalive(socket) }
    }

    private fun onIdentity(socket: Socket, request: PxcFraming.Message) {
        val reported = json(request)
        val huid = reported.optString("HUID", reported.optString("huid"))
        if (huid.isEmpty() || huid.toByteArray(Charsets.UTF_8).size > 117) throw IOException("仪表身份无效")
        val previous = info?.optString("HUID", info?.optString("huid"))
        if (previous != null && previous != huid) throw IOException("仪表身份改变")
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        rsa.init(Cipher.ENCRYPT_MODE, identity.keys.private)
        val signed = rsa.doFinal(huid.toByteArray(Charsets.UTF_8))
        val reply = EasyRideReplies.identity(
            reported, phone, identity.phoneId,
            Base64.getEncoder().encodeToString(identity.keys.public.encoded),
            Base64.getEncoder().encodeToString(signed), options,
        )
        sendControl(socket, 0x10011, request.id, reply.toString())
        info = reported
        identified.countDown()
        log("亿连骑行：仪表已识别 $huid；" + EasyRideReplies.summary(reported))
        log("亿连骑行 → 身份回包能力字段：" + EasyRideReplies.capabilitySummary(reply))
    }

    private fun onSerialCheck(socket: Socket, request: PxcFraming.Message) {
        if (identified.count != 0L) throw IOException("仪表未完成身份交换就请求授权")
        sendControl(socket, 0x103e1, request.id, null)
        val sn = json(request).optString("sn").takeUnless { it == "null" }.orEmpty()
        val status = EasyRideReplies.serialResult(sn, options.serial).toString()
        val p2c: Socket?
        synchronized(this) {
            p2c = reverseControl
            if (p2c == null) pendingSerialResult = status
        }
        if (p2c != null) {
            sendControl(p2c, 0x201c0, 0, status)
            log("亿连骑行 → P2C 已发 0x201c0 授权结果")
        } else {
            log("亿连骑行：已回 0x103e1，等 P2C 就绪后补发 0x201c0")
        }
    }

    /** P2C 空闲每 2 秒发一次：第 1、8、15…次发命令 0 探测（仪表回「不支持」），其余发心跳 `0x70000000`。 */
    private fun reverseKeepalive(socket: Socket) {
        try {
            var tick = 0
            while (!closed && !socket.isClosed) {
                Thread.sleep(2000)
                if (closed || socket.isClosed) break
                val probe = options.heartbeatProbe && tick % 7 == 0
                sendControl(socket, if (probe) 0 else 0x70000000, 0, null)
                tick++
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: IOException) {
            if (!closed) log("亿连骑行：P2C 心跳发送失败：${e.message}")
            fail(e)
        }
    }

    // ---------------- 媒体通道 ----------------

    private fun media(socket: Socket) {
        socket.soTimeout = 0
        while (!closed) {
            val request = PxcFraming.readAuxiliary(socket.getInputStream())
            var replyCommand = request.command + 1
            val response: ByteArray = when (request.command) {
                16 -> {
                    movieMode = false
                    if (options.echoCheck &&
                        !EasyRideReplies.identityEchoMatches(request.payload, identity.keys.public, info?.optString("HUID", info?.optString("huid")))
                    ) {
                        log("亿连骑行：媒体协商里的身份回显不符，回 VerifyFail")
                        replyCommand = EasyRideReplies.MEDIA_UN_AUTH
                        "VerifyFail".toByteArray(Charsets.UTF_8)
                    } else {
                        val reply = EasyRideReplies.mediaConfig(request.payload, options)
                        val size = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN)
                        val width = size.getShort(4).toInt() and 0xFFFF
                        val height = size.getShort(6).toInt() and 0xFFFF
                        synchronized(this) {
                            if (mediaWidth != 0 && (width != mediaWidth || height != mediaHeight)) throw IOException("仪表在会话中改变了画面尺寸")
                            mediaWidth = width
                            mediaHeight = height
                        }
                        log("亿连骑行：媒体协商 " + EasyRideReplies.mediaSummary(request.payload) +
                            " → ${width}×$height encoder=${size.getInt(0)}（回包 ${reply.size}B）")
                        reply
                    }
                }
                48 -> ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(if (kove) 3 else 5002).putInt(1).array()
                64 -> {
                    once("media-beat") { "亿连骑行：收到首条媒体心跳 0x40" }
                    ByteArray(0)
                }
                96 -> if (kove) "{\"state\":0}".toByteArray(Charsets.UTF_8) else {
                    val (reply, movie) = EasyRideReplies.configExtend(request.payload)
                    movieMode = movie
                    log("亿连骑行：扩展配置 0x60 → ${String(reply, Charsets.UTF_8)}" + if (movie) "（帧后带时间戳）" else "")
                    reply
                }
                112 -> {
                    if (mediaWidth == 0) throw IOException("仪表在媒体协商前请求开流")
                    log("亿连骑行：收到 0x70 开流请求")
                    ByteArray(0)
                }
                else -> {
                    log("亿连骑行：媒体通道不支持的命令 0x" + Integer.toHexString(request.command) + "（${request.payload.size}B）")
                    if (kove) continue
                    replyCommand = EasyRideReplies.MEDIA_UN_SUPPORT
                    ByteArray(0)
                }
            }
            socket.getOutputStream().write(PxcFraming.auxiliary(replyCommand, request.token, response))
            if (request.command == 16 && replyCommand == 17 && options.switchFront == EasyRideOptions.SwitchFront.KOVE_TWICE) {
                val p2c: Socket?
                synchronized(this) {
                    p2c = reverseControl
                    if (p2c == null) switchFrontPending = true
                }
                if (p2c != null) {
                    sendControl(p2c, 0x201d0, 0, null)
                    log("亿连骑行 → 媒体协商后已发 0x201d0 SWITCH_FRONT")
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
        val movie = movieMode
        val out = s.getOutputStream()
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(frame.size + if (movie) 8 else 0).array())
        out.write(frame)
        if (movie) out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(clockMs()).array())
        out.flush()
        framesSent++
        if (framesSent == 1) {
            val head = frame.take(12).joinToString(" ") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xff) }
            log("亿连骑行：第 1 帧已发送（${frame.size} 字节，头=[$head]）")
        } else if (framesSent <= 3 || framesSent % 300 == 0) {
            log("亿连骑行：第 $framesSent 帧已发送（${frame.size} 字节）")
        }
        if (framesSent == 1 && options.switchFront == EasyRideOptions.SwitchFront.KOVE_TWICE) {
            reverseControl?.let { p2c ->
                try {
                    sendControl(p2c, 0x201d0, 0, null)
                    log("亿连骑行 → 首帧后已发 0x201d0 SWITCH_FRONT")
                } catch (_: IOException) {
                }
            }
        }
    }

    companion object {
        val DEFAULT_PORTS = Ports(wake = 10930, control = 10922, media = 10921, video = 10920)

        /** Debug 版实车对照用：非空时下一次连接用它代替车型里的做法（DebugCommandReceiver 的 `EASYRIDE`）。 */
        @Volatile var debugOverride: EasyRideOptions? = null
    }
}
