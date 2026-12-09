// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：TailingConnection.java 的非 EasyConn 路径——handle()、
// auxiliary()、phoneInfo()、zeehoKeepalive()、send()、sendAvc()、finishMedia()，以及 MirrorSession.runTailing()
// 的拉帧方式（上游 4e2ebf2 + #271~#280）。命令字、回包内容、id 和时序逐项保留；原来按车型的
// profile.xxx() 判断改成 PxcVendorVariant 参数，对应关系见 docs/vehicles/pxc-vendor-family.md。
package dev.motodeck.cluster.protocol.pxc

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import dev.motodeck.cluster.protocol.pxc.PxcVendorVariant.PullFormat
import dev.motodeck.cluster.protocol.pxc.PxcVendorVariant.ReverseGreeting
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.io.PushbackInputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher

/**
 * PXC 厂商自家 App 分支（台铃 / 极核）的会话；连接骨架在 [PxcSessionBase]。
 * 握手：控制通道交换身份 `0x10010`、时间同步 `0x10450`，P2C 建好后按 [PxcVendorVariant.reverseGreeting] 打招呼；
 * 媒体通道 `0x10` 协商尺寸（核对仪表回显的签名 HUID）、`0x70` 开流；之后仪表每要一帧发一次请求。
 *
 * @param configured 车型配置的画面尺寸：[MediaSize.Fixed] 时回包和编码都用它。
 */
class PxcVendorSession(
    route: ClusterRoute,
    private val variant: PxcVendorVariant,
    private val configured: ClusterProtocol.VideoSize,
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
    @Volatile private var signedIdentity: ByteArray? = null
    @Volatile private var mediaWidth = 0
    @Volatile private var mediaHeight = 0
    private var framesSent = 0

    override fun start(): ClusterProtocol.VideoSize {
        identity = identityStore.load(variant.identityKeyBits)
        listen()
        wake(
            phoneType = "Android", packageName = variant.hostPackage,
            attempts = 1, retryDelayMs = 0, allowInstrumentTag = variant.instrumentTagsFrames,
        )
        awaitReady {
            identified.count == 0L && videoArrived.count == 0L && mediaStarted.count == 0L &&
                (!variant.extendedControl || reverseControl != null)
        }
        log("PXC：会话已就绪，等待仪表逐帧拉取（${mediaWidth}×$mediaHeight，${variant.pull}）")
        return ClusterProtocol.VideoSize(mediaWidth, mediaHeight)
    }

    // ---------------- 控制通道（C2P / P2C 共用一个端口） ----------------

    override fun onControl(socket: Socket) {
        val input = PushbackInputStream(socket.getInputStream())
        while (!closed) {
            if (variant.extendedControl && reverseControl != null) {
                socket.soTimeout = 0
                val first = input.read()
                if (first < 0) throw EOFException("仪表控制连接已关闭")
                socket.soTimeout = 5000
                input.unread(first)
            }
            val m = PxcFraming.read(input, variant.instrumentTagsFrames)
            val cmd = m.command
            var response: String? = null
            var reply = true
            when (cmd) {
                0x10000, 0x20000, 0x10740, 0x10040, 0x70000000 -> {}
                0x103b0 -> when {
                    variant.ackExtensionNotices -> { sendControl(socket, cmd + 1, m.id, null); reply = false }
                    !variant.extendedControl -> throw IOException("未支持的仪表扩展通知 0x103b0")
                }
                0x103a0, 0x10470, 0x104a0, 0x10020 -> {
                    if (variant.ackExtensionNotices) sendControl(socket, cmd + 1, m.id, null)
                    else if (!variant.extendedControl) throw IOException("未支持的仪表扩展通知 0x" + Integer.toHexString(cmd))
                    reply = false
                }
                0x10690, 0x10780, 0x103e0 ->
                    if (!variant.acceptCapabilityMessages) throw IOException("意外的 PXC 能力消息 0x" + Integer.toHexString(cmd))
                0x0, 0x20591, 0x70000001 -> reply = false
                0x10010 -> response = onIdentity(m)
                0x10450 -> {
                    val now = System.currentTimeMillis()
                    val zone = TimeZone.getDefault()
                    response = JSONObject().put("time", now).put("currentTime", now + zone.getOffset(now))
                        .put("currentTimeZone", zone.id).toString()
                }
                0x80000010.toInt() -> reply = false
                // 这些是仪表对我们请求的回应，不是请求
                0x20021, 0x20031, 0x204c1, 0x20051, 0x205a1 -> reply = false
                else -> {
                    if (!variant.extendedControl) throw IOException("未支持的 PXC 协商命令 0x" + Integer.toHexString(cmd))
                    log("PXC：未处理的控制通知 0x" + Integer.toHexString(cmd) + "（${m.payload.size}B）")
                    reply = false
                }
            }
            if (reply) sendControl(socket, cmd + 1, if (variant.extendedControl) m.id else 0, response)
            if (cmd == 0x20000) onReverseControl(socket)
        }
    }

    private fun onReverseControl(socket: Socket) {
        when (variant.reverseGreeting) {
            ReverseGreeting.DASHBOARD -> {
                sendControl(socket, 0x20490, 0, "{\"status\":0}")
                sendControl(socket, 0x20020, 0, display(phone, 2))
                // 整屏镜像用 SAME 模式，仪表自带导航界面退到后台
                sendControl(socket, 0x20030, 0, display(phone, 1))
                sendControl(socket, 0x20050, 0, null)
                sendControl(socket, 0x205a0, 0, "{\"isMaskVisible\":false}")
                log("PXC → P2C 已发显示参数，每 2 秒重发 0x20030")
                // 反向通道只收回应、不收仪表心跳；按实测抓包持续发显示参数保持活跃
                threads.execute {
                    try {
                        while (!closed && !socket.isClosed) {
                            Thread.sleep(2000)
                            sendControl(socket, 0x20030, 0, display(phone, 1))
                        }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    } catch (e: Exception) {
                        fail(e)
                    }
                }
            }
            ReverseGreeting.MIRROR_CONTROL, ReverseGreeting.MIRROR_CONTROL_FULL -> {
                synchronized(this) {
                    if (reverseControl != null) return
                    reverseControl = socket
                }
                val full = variant.reverseGreeting == ReverseGreeting.MIRROR_CONTROL_FULL
                if (full) {
                    sendControl(socket, 0x204c0, 1, "{\"state\":0,\"msg\":\"\"}")
                    sendControl(socket, 0x20020, 2, display(phone, 2))
                    sendControl(socket, 0x20030, 3, display(phone, 1))
                    sendControl(socket, 0x20050, 4, null)
                    sendControl(socket, 0x205a0, 5, "{\"isMaskVisible\":false}")
                }
                sendControl(socket, 0x20590, if (full) 6 else 0, "{\"control\":1}")
                log("PXC → P2C 已接管控制（0x20590）")
                threads.execute { mirrorKeepalive(socket, full) }
            }
        }
    }

    private fun mirrorKeepalive(socket: Socket, numbered: Boolean) {
        try {
            var id = 7
            while (!closed && !socket.isClosed) {
                Thread.sleep(if (numbered) 2000 else 1000)
                if (!closed) sendControl(socket, 0x70000000, if (numbered) id++ else 0, null)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: IOException) {
            fail(e)
        }
    }

    /** 核对仪表身份，签 HUID，返回身份回包。 */
    private fun onIdentity(m: PxcFraming.Message): String {
        val info = json(m)
        val name = info.optString("HUName")
        if (!variant.huName.accepts(route.peerName, name) ||
            (variant.requireScreenMirroring && !info.optBoolean("supportScreenMirroring"))
        ) throw IOException("仪表身份或投屏能力与所选车型不一致（HUName=$name）")
        val huid = info.optString("HUID")
        if (huid.isEmpty()) throw IOException("仪表未提供会话身份")
        val bytes = huid.toByteArray(Charsets.UTF_8)
        if (bytes.size > (if (variant.identityKeyBits >= 2048) 245 else 117)) throw IOException("仪表身份长度异常")
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        rsa.init(Cipher.ENCRYPT_MODE, identity.keys.private)
        val signed = rsa.doFinal(bytes)
        signedIdentity = signed
        val j = JSONObject().put("pxcVersion", "1.0.2").put("phoneUUID", identity.phoneId)
            .put("phoneBrand", phone.brand).put("phoneModel", phone.model)
            .put("phoneOsVersion", phone.sdkInt.toString()).put("phoneOs", "Android")
            .put("package", variant.hostPackage).put("versionCode", variant.identityVersionCode).put("token", 0)
            .put("pubkey", Base64.getEncoder().encodeToString(identity.keys.public.encoded))
            .put("encryptedHUID", Base64.getEncoder().encodeToString(signed))
            .put("bluetoothName", "").put("supportH264IFrame", variant.supportH264IFrame)
        variant.supportFunction?.let { j.put("supportFunction", it) }
        if (variant.mirrorRequestReconnect) j.put("mirrorRequestReconnect", true)
        variant.supportFunctionEx?.let { j.put("supportFunctionEx", it) }
        instrumentIdentity = huid
        identified.countDown()
        log("PXC：仪表身份已核对：$name")
        return j.toString()
    }

    // ---------------- 媒体通道 ----------------

    override fun onMedia(socket: Socket) {
        val input = socket.getInputStream()
        val out = socket.getOutputStream()
        var configuredOnce = false
        socket.soTimeout = 0
        while (!closed) {
            val request = PxcFraming.readAuxiliary(input)
            val token = request.token
            when (request.command) {
                16 -> {
                    val (width, height) = mediaConfig(request.payload)
                    val reply = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(variant.mediaEncoder).putShort(width.toShort()).putShort(height.toShort()).array()
                    out.write(PxcFraming.auxiliary(17, token, reply)); out.flush()
                    configuredOnce = true
                    log("PXC：媒体协商 ${width}×$height encoder=${variant.mediaEncoder}，身份回显核对通过")
                }
                112 -> {
                    if (!configuredOnce) throw IOException("仪表在媒体协商前请求开流")
                    out.write(PxcFraming.auxiliary(113, token, null)); out.flush()
                    mediaStarted.countDown()
                    log("PXC：收到 0x70 开流请求")
                }
                64 -> { out.write(PxcFraming.auxiliary(65, token, null)); out.flush() }
                48 -> {
                    val body = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(5002).putInt(1).array()
                    out.write(PxcFraming.auxiliary(49, token, body)); out.flush()
                }
                // 只实现抓包里的逐帧拉取方式
                96 -> { out.write(PxcFraming.auxiliary(97, token, "{\"supportFunction\":0}".toByteArray(Charsets.UTF_8))); out.flush() }
                32 -> {} // 仪表的触摸命令：不执行
                else -> {
                    out.write(PxcFraming.auxiliary(32514, token, null)); out.flush()
                    log("PXC：媒体通道暂不支持 0x" + Integer.toHexString(request.command))
                }
            }
        }
    }

    /** 媒体协商：核对尺寸和身份回显，返回编码尺寸。 */
    private fun mediaConfig(payload: ByteArray): Pair<Int, Int> {
        if (payload.size < 32) throw IOException("媒体配置过短")
        val dimensions = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).int
        val reportedWidth = dimensions and 0xFFFF
        val reportedHeight = dimensions ushr 16
        val configuredSize = configured.width to configured.height
        if (!variant.mediaSize.accepts(reportedWidth, reportedHeight, configuredSize)) throw IOException("仪表媒体参数与配置不符：${reportedWidth}×$reportedHeight")
        if (!identified.await(5, TimeUnit.SECONDS)) throw IOException("媒体配置早于有效仪表身份")
        val echoed = try {
            Base64.getMimeDecoder().decode(payload.copyOfRange(32, payload.size))
        } catch (e: IllegalArgumentException) {
            throw IOException("媒体身份回显格式无效", e)
        }
        if (!MessageDigest.isEqual(echoed, signedIdentity)) throw IOException("媒体身份回显不匹配")
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        rsa.init(Cipher.DECRYPT_MODE, identity.keys.public)
        if (instrumentIdentity != String(rsa.doFinal(echoed), Charsets.UTF_8)) throw IOException("媒体身份校验失败")
        val (width, height) = variant.mediaSize.encodeSize(reportedWidth, reportedHeight, configuredSize)
        synchronized(this) {
            if (mediaStarted.count == 0L && (width != mediaWidth || height != mediaHeight))
                throw IOException("仪表在开流后改变了画面尺寸")
            mediaWidth = width
            mediaHeight = height
        }
        return width to height
    }

    // ---------------- 拉帧通道 ----------------

    override fun sendFrame(frame: ByteArray) {
        check()
        val s = video ?: throw IOException("拉帧通道未连接")
        s.soTimeout = 5000
        val input = s.getInputStream()
        val out = s.getOutputStream()
        when (variant.pull) {
            PullFormat.JPEG -> {
                if (!isWholeJpeg(frame)) throw IOException("JPEG 帧不完整")
                val request = PxcFraming.readAuxiliary(input)
                if (request.command != 114 || request.payload.isNotEmpty()) throw IOException("仪表拉帧请求格式不符")
            }
            PullFormat.H264 -> {
                if (!PxcFraming.exact(input, 8).contentEquals(H264_FRAME_REQUEST)) throw IOException("仪表拉帧请求格式不符")
                if (framesSent == 0) out.write(ByteArray(8))
            }
        }
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(frame.size).array())
        out.write(frame)
        out.flush()
        framesSent++
        if (framesSent <= 3 || framesSent % 300 == 0) log("PXC：第 $framesSent 帧已发送（${frame.size} 字节）")
    }

    override fun close() {
        // 正常停止时交还控制；出错断开（fail）时 closed 已为真，不再发
        val p2c = reverseControl
        if (!closed && variant.releaseControlOnClose && p2c != null) {
            try { sendControl(p2c, 0x20590, 0, "{\"control\":0}") } catch (_: IOException) {}
        }
        super.close()
    }

    companion object {
        /** 配套帧 `0x72`、长度 0、token 0。 */
        private val H264_FRAME_REQUEST = byteArrayOf(114, 0, 0, 0, 0, 0, 0, 0)

        fun isWholeJpeg(b: ByteArray) = b.size >= 4 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() &&
            b[b.size - 2] == 0xFF.toByte() && b[b.size - 1] == 0xD9.toByte()
    }
}
