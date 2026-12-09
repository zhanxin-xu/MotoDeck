// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：TailingConnection.loadIdentity()（上游 4e2ebf2 + #271~#280）。
package dev.motodeck.cluster.protocol.pxc

import android.content.Context
import java.io.IOException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.UUID

/** 本机在 PXC 里的身份：签 HUID 的 RSA 密钥对 + phoneUUID，首次生成后长期保存。 */
class PxcIdentity(val keys: KeyPair, val phoneId: String)

/** 抽出来便于 JVM 单元测试注入。 */
fun interface PxcIdentityStore {
    fun load(keyBits: Int): PxcIdentity
}

/**
 * 存在 App 私有 SharedPreferences 里，按密钥位数各存一份。
 * [name] 区分协议族：首驱和 CarWithin 一样用自己的一份（`shouqu_identity`），不和 PXC 共用。
 */
class PrefsPxcIdentityStore(context: Context, private val name: String = "pxc_identity") : PxcIdentityStore {
    private val app = context.applicationContext

    override fun load(keyBits: Int): PxcIdentity = synchronized(PrefsPxcIdentityStore::class.java) {
        val prefs = app.getSharedPreferences("${name}_$keyBits", Context.MODE_PRIVATE)
        val pub = prefs.getString("public", null)
        val priv = prefs.getString("private", null)
        val keys = if (pub != null && priv != null) {
            val f = KeyFactory.getInstance("RSA")
            KeyPair(
                f.generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(pub))),
                f.generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(priv))),
            )
        } else {
            KeyPairGenerator.getInstance("RSA").apply { initialize(keyBits) }.generateKeyPair()
        }
        val phoneId = prefs.getString("phone_id", null) ?: UUID.randomUUID().toString()
        val saved = prefs.edit()
            .putString("public", Base64.getEncoder().encodeToString(keys.public.encoded))
            .putString("private", Base64.getEncoder().encodeToString(keys.private.encoded))
            .putString("phone_id", phoneId)
            .commit()
        if (!saved) throw IOException("无法保存本机 PXC 身份")
        PxcIdentity(keys, phoneId)
    }
}

/** 身份回包和显示参数里要报给仪表的手机信息。 */
data class PhoneInfo(
    val brand: String,
    val model: String,
    val osRelease: String,
    /** 当前方向下的真实屏幕尺寸（`Display.getRealSize`）。 */
    val screenWidth: Int,
    val screenHeight: Int,
    /** `Build.VERSION.SDK_INT`：厂商 App 分支的身份回包报的是它，不是版本名。 */
    val sdkInt: Int = 0,
    /** `Display.getRotation()`（0~3）：显示参数 mode 1 里报。 */
    val rotation: Int = 0,
)
