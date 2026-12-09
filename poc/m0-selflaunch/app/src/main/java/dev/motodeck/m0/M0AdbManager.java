// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.m0;

import android.content.Context;
import android.os.Build;

import androidx.annotation.NonNull;

import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.util.concurrent.TimeUnit;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;

/** libadb-android 的连接管理器：提供本 App 的 adb 密钥与设备名。 */
final class M0AdbManager extends AbsAdbConnectionManager {
    private static M0AdbManager instance;

    private final PrivateKey privateKey;
    private final Certificate certificate;

    static synchronized M0AdbManager get(Context ctx) throws Exception {
        if (instance == null) instance = new M0AdbManager(ctx.getApplicationContext());
        return instance;
    }

    /** 每次自连用一个新连接，避免上次断开后状态残留。 */
    static synchronized void reset() {
        if (instance != null) {
            try { instance.close(); } catch (Exception ignored) { }
            instance = null;
        }
    }

    private M0AdbManager(Context ctx) throws Exception {
        setApi(Build.VERSION.SDK_INT);
        setTimeout(10, TimeUnit.SECONDS);
        setThrowOnUnauthorised(true);
        KeyPair kp = AdbKeys.loadOrCreate(ctx);
        privateKey = kp.getPrivate();
        certificate = AdbKeys.selfSignedCert(kp);
    }

    @NonNull @Override protected PrivateKey getPrivateKey() { return privateKey; }

    @NonNull @Override protected Certificate getCertificate() { return certificate; }

    /** 显示在系统「无线调试 → 已配对的设备」里。 */
    @NonNull @Override protected String getDeviceName() { return "MotoDeck-M0"; }
}
