// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.launch;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 用 mDNS 找本机 adbd 的端口。
 * 局域网里别的手机也可能开着无线调试，所以这里只收集端口，调用方逐个用 127.0.0.1 去连：
 * 别人的端口在本机回环上连不上，自然被排除。
 */
final class AdbMdns {
    static final String CONNECT = "_adb-tls-connect._tcp";
    static final String PAIRING = "_adb-tls-pairing._tcp";

    private AdbMdns() { }

    /** 最多等 timeoutMs；找到第一个端口后再多等 1.5 秒收集其余的。 */
    static List<Integer> discoverPorts(Context ctx, String type, long timeoutMs) {
        NsdManager nsd = ctx.getSystemService(NsdManager.class);
        Set<Integer> ports = new LinkedHashSet<>();
        ExecutorService resolver = Executors.newSingleThreadExecutor();
        long[] lastFound = {0};

        NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String t, int e) { AppLog.i("mDNS 启动失败 " + t + " err=" + e); }
            @Override public void onStopDiscoveryFailed(String t, int e) { }
            @Override public void onDiscoveryStarted(String t) { }
            @Override public void onDiscoveryStopped(String t) { }
            @Override public void onServiceLost(NsdServiceInfo i) { }
            @Override public void onServiceFound(NsdServiceInfo info) {
                resolver.execute(() -> {
                    CountDownLatch done = new CountDownLatch(1);
                    //noinspection deprecation  resolveService 在 API 34 起标记过时但仍可用，M0 先求简单
                    nsd.resolveService(info, new NsdManager.ResolveListener() {
                        @Override public void onResolveFailed(NsdServiceInfo i, int e) { done.countDown(); }
                        @Override public void onServiceResolved(NsdServiceInfo i) {
                            synchronized (ports) {
                                if (ports.add(i.getPort())) {
                                    lastFound[0] = SystemClock.elapsedRealtime();
                                    AppLog.i("mDNS 发现 " + type + " " + i.getServiceName() + " → " + i.getHost() + ":" + i.getPort());
                                }
                            }
                            done.countDown();
                        }
                    });
                    try { done.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                });
            }
        };

        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, dl);
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        try {
            while (SystemClock.elapsedRealtime() < deadline) {
                synchronized (ports) {
                    if (!ports.isEmpty() && SystemClock.elapsedRealtime() - lastFound[0] > 1500) break;
                }
                SystemClock.sleep(100);
            }
        } finally {
            try { nsd.stopServiceDiscovery(dl); } catch (Exception ignored) { }
            resolver.shutdownNow();
        }
        synchronized (ports) { return new ArrayList<>(ports); }
    }
}
