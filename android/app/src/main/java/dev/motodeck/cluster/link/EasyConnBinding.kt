// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.link

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 扫码得到的亿连仪表连法，随车辆保存，下次不用再扫。
 * Wi‑Fi 直连只存设备名和地址；热点的名称和密码用系统密钥库加密，用户不同意记住时只在这次连接里用。
 */
class EasyConnBinding private constructor(private val once: EasyConnQr?, private val stored: String?) {
    /** 要解密热点密码时会访问系统密钥库，不在主线程调。 */
    internal fun resolve(): EasyConnQr? = once ?: runCatching { decode(checkNotNull(stored)) { decrypt(it, key(false)) } }.getOrNull()

    internal val isHotspot get() = if (once != null) once is EasyConnQr.Hotspot else JSONObject(checkNotNull(stored)).optString(TYPE) == AP

    /** 能写进车库的内容；没同意记住的热点为 null。 */
    val persisted: String? get() = stored

    override fun equals(other: Any?) = other is EasyConnBinding && other.stored == stored && other.once === once
    override fun hashCode() = stored.hashCode()
    override fun toString() = if (isHotspot) "扫码热点" else "扫码直连"

    companion object {
        private const val ALIAS = "motodeck.easyconn.wifi.v1"
        private const val TYPE = "type"
        private const val P2P = "p2p"
        private const val AP = "ap"

        internal fun of(target: EasyConnQr.P2p) = EasyConnBinding(null, encode(target))

        /** [remember] 为真时用系统密钥库加密保存，会阻塞。 */
        internal fun of(target: EasyConnQr.Hotspot, remember: Boolean): EasyConnBinding =
            if (remember) EasyConnBinding(null, encode(target) { encrypt(it, key(true)) }) else EasyConnBinding(target, null)

        /** 读车库；内容不认得时返回 null。 */
        fun restore(text: String): EasyConnBinding? =
            text.takeIf { t -> runCatching { JSONObject(t).optString(TYPE) in setOf(P2P, AP) }.getOrDefault(false) }?.let { EasyConnBinding(null, it) }

        /** 扫码仪表在车库里的标识：同一个设备名 / 热点名总是同一块。 */
        internal fun device(target: EasyConnQr.P2p) =
            ClusterDevice("$P2P:${target.name}", target.name, easyConn = of(target))

        internal fun device(modelId: String, target: EasyConnQr.Hotspot, remember: Boolean): ClusterDevice {
            val digest = MessageDigest.getInstance("SHA-256").digest(target.ssid.toByteArray())
            val id = Base64.getUrlEncoder().withoutPadding().encodeToString(digest).take(16)
            return ClusterDevice.hotspot("$modelId:$id").copy(easyConn = of(target, remember))
        }

        internal fun encode(target: EasyConnQr.P2p): String =
            JSONObject().put(TYPE, P2P).put("name", target.name).putOpt("mac", target.mac).putOpt("ip", target.ip).toString()

        internal fun encode(target: EasyConnQr.Hotspot, seal: (ByteArray) -> String): String {
            val clear = JSONObject().put("ssid", target.ssid).put("pwd", target.password).putOpt("ip", target.ip)
            return JSONObject().put(TYPE, AP).put("data", seal(clear.toString().toByteArray())).toString()
        }

        internal fun decode(text: String, open: (String) -> ByteArray): EasyConnQr? {
            val json = JSONObject(text)
            fun JSONObject.text(key: String) = optString(key).takeIf { it.isNotEmpty() }
            return when (json.optString(TYPE)) {
                P2P -> json.text("name")?.let { EasyConnQr.P2p(it, json.text("mac"), json.text("ip")) }
                AP -> JSONObject(open(json.getString("data")).decodeToString()).let { EasyConnQr.Hotspot(it.getString("ssid"), it.optString("pwd"), it.text("ip")) }
                else -> null
            }
        }

        @Synchronized private fun key(create: Boolean): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            check(create)
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
        }

        internal fun encrypt(clear: ByteArray, key: SecretKey): String {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(clear))
        }

        internal fun decrypt(encoded: String, key: SecretKey): ByteArray {
            val bytes = Base64.getDecoder().decode(encoded)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
            return cipher.doFinal(bytes, 12, bytes.size - 12)
        }
    }
}
