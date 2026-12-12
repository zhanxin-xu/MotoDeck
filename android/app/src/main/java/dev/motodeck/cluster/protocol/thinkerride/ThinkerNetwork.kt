// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.thinkerride

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 连接页只传一个不打印内容的对象。车库只允许写入用户同意保存的密文。 */
class ThinkerNetwork private constructor(
    private val once: ThinkerHotspot?,
    internal val sealed: String?,
    internal val binding: String?,
) {
    internal fun resolve(): ThinkerHotspot? = once ?: runCatching {
        decrypt(checkNotNull(sealed), key(false))
    }.getOrNull()

    companion object {
        private const val ALIAS = "motodeck.thinkerride.wifi.v1"

        internal fun restore(encoded: String) = ThinkerNetwork(null, encoded, null)

        internal fun fromScan(info: ThinkerHotspot, remember: Boolean): ThinkerNetwork {
            require(info.ap)
            if (!remember) return ThinkerNetwork(info, null, null)
            val digest = MessageDigest.getInstance("SHA-256").digest(info.ssid.toByteArray())
            val id = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
            return ThinkerNetwork(null, encrypt(info, key(true)), id)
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

        internal fun encrypt(info: ThinkerHotspot, key: SecretKey): String {
            require(info.ap)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val name = info.ssid.toByteArray()
            val clear = byteArrayOf(name.size.toByte()) + name + info.password.toByteArray()
            return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(clear))
        }

        internal fun decrypt(encoded: String, key: SecretKey): ThinkerHotspot? {
            require(encoded.length in 40..180)
            val bytes = Base64.getDecoder().decode(encoded)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
            val clear = ByteBuffer.wrap(cipher.doFinal(bytes, 12, bytes.size - 12))
            val name = ByteArray(clear.get().toInt()).also { clear.get(it) }
            val pass = ByteArray(clear.remaining()).also { clear.get(it) }
            return ThinkerHotspot.create(name.decodeToString(), pass.decodeToString(), true)
        }
    }
}
