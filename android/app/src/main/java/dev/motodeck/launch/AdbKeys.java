// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.launch;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.File;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Arrays;
import java.util.Date;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * adb 客户端 RSA 密钥。
 * adb 的 TLS 与配对需要可直接使用的 PrivateKey，Android Keystore 里不可导出的 RSA 密钥无法交给 Conscrypt，
 * 因此做法与 Shizuku 相同：RSA 私钥用 Android Keystore 中不可导出的 AES-256-GCM 密钥加密后存放在 App 私有目录。
 * 文件被拷离本机也无法解密。
 */
final class AdbKeys {
    private static final String WRAP_ALIAS = "motodeck_adbkey_wrap";
    private static final String FILE = "adbkey.enc";

    private AdbKeys() { }

    static KeyPair loadOrCreate(Context ctx) throws Exception {
        File f = new File(ctx.getFilesDir(), FILE);
        SecretKey wrap = wrapKey();
        if (f.exists()) {
            byte[] all = Files.readAllBytes(f.toPath());
            byte[] iv = Arrays.copyOfRange(all, 0, 12);
            byte[] ct = Arrays.copyOfRange(all, 12, all.length);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, wrap, new GCMParameterSpec(128, iv));
            byte[] pkcs8 = c.doFinal(ct);
            KeyFactory kf = KeyFactory.getInstance("RSA");
            RSAPrivateCrtKey priv = (RSAPrivateCrtKey) kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
            Arrays.fill(pkcs8, (byte) 0);
            PublicKey pub = kf.generatePublic(new RSAPublicKeySpec(priv.getModulus(), priv.getPublicExponent()));
            return new KeyPair(pub, priv);
        }
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair kp = g.generateKeyPair();
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, wrap);
        byte[] ct = c.doFinal(kp.getPrivate().getEncoded());
        byte[] iv = c.getIV();
        File tmp = new File(ctx.getFilesDir(), FILE + ".tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) {
            o.write(iv);
            o.write(ct);
            o.getFD().sync();
        }
        if (!tmp.renameTo(f)) throw new IllegalStateException("无法保存 adb 密钥");
        AppLog.i("已生成新的 adb 密钥（RSA-2048，Keystore AES-GCM 加密保存）");
        return kp;
    }

    private static SecretKey wrapKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(WRAP_ALIAS)) {
            KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            kg.init(new KeyGenParameterSpec.Builder(WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            kg.generateKey();
        }
        return (SecretKey) ks.getKey(WRAP_ALIAS, null);
    }

    /** adbd 只认公钥，证书内容无所谓；每次加载时现签一张自签证书即可。 */
    static X509Certificate selfSignedCert(KeyPair kp) throws Exception {
        long now = System.currentTimeMillis();
        X500Name name = new X500Name("CN=MotoDeck");
        X509v3CertificateBuilder b = new JcaX509v3CertificateBuilder(name, BigInteger.valueOf(now),
                new Date(now - 86_400_000L), new Date(now + 10L * 365 * 86_400_000L), name, kp.getPublic());
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(kp.getPrivate());
        return new JcaX509CertificateConverter().getCertificate(b.build(signer));
    }
}
