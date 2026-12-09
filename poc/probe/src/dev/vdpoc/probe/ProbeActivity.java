// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors

package dev.vdpoc.probe;

import android.app.Activity;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;

/** 普通 App 侧验证：LocalSocket→shell 守护进程、WRITE_SECURE_SETTINGS 切无线调试、mDNS 抓端口。 */
public class ProbeActivity extends Activity {
    static final String TAG = "VDPROBE";
    TextView tv;
    final StringBuilder sb = new StringBuilder();

    void log(String s) {
        Log.i(TAG, s);
        runOnUiThread(() -> { sb.append(s).append('\n'); tv.setText(sb); });
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        tv = new TextView(this);
        tv.setTextSize(13);
        setContentView(tv);
        new Thread(this::runAll).start();
    }

    void runAll() {
        log("uid=" + android.os.Process.myUid());
        // 1. LocalSocket -> shell daemon
        try {
            LocalSocket s = new LocalSocket();
            s.connect(new LocalSocketAddress("vdpoc_daemon"));
            new PrintWriter(s.getOutputStream(), true).println("stat");
            String r = new BufferedReader(new InputStreamReader(s.getInputStream())).readLine();
            s.close();
            log("SOCKET OK: " + r);
        } catch (Throwable t) {
            log("SOCKET FAIL: " + t);
        }
        // 2. adb_wifi_enabled toggle
        int orig = Settings.Global.getInt(getContentResolver(), "adb_wifi_enabled", -1);
        log("adb_wifi_enabled orig=" + orig);
        try {
            Settings.Global.putInt(getContentResolver(), "adb_wifi_enabled", 0);
            SystemClock.sleep(1500);
            log("after put 0 -> " + Settings.Global.getInt(getContentResolver(), "adb_wifi_enabled", -1));
            Settings.Global.putInt(getContentResolver(), "adb_wifi_enabled", 1);
            SystemClock.sleep(3000);
            log("after put 1 -> " + Settings.Global.getInt(getContentResolver(), "adb_wifi_enabled", -1));
        } catch (Throwable t) {
            log("SETTINGS FAIL: " + t);
        }
        // 3. mDNS _adb-tls-connect._tcp
        NsdManager nsd = getSystemService(NsdManager.class);
        long t0 = SystemClock.elapsedRealtime();
        NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String t, int e) { log("NSD start fail " + e); }
            @Override public void onStopDiscoveryFailed(String t, int e) { }
            @Override public void onDiscoveryStarted(String t) { log("NSD discovery started " + t); }
            @Override public void onDiscoveryStopped(String t) { log("NSD stopped"); }
            @Override public void onServiceLost(NsdServiceInfo i) { log("NSD lost " + i.getServiceName()); }
            @Override public void onServiceFound(NsdServiceInfo info) {
                log("NSD found " + info.getServiceName() + " after " + (SystemClock.elapsedRealtime() - t0) + "ms");
                nsd.resolveService(info, new NsdManager.ResolveListener() {
                    @Override public void onResolveFailed(NsdServiceInfo i, int e) { log("NSD resolve fail " + e); }
                    @Override public void onServiceResolved(NsdServiceInfo i) {
                        log("NSD RESOLVED " + i.getServiceName() + " host=" + i.getHost() + " port=" + i.getPort());
                    }
                });
            }
        };
        nsd.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, dl);
        SystemClock.sleep(15000);
        try { nsd.stopServiceDiscovery(dl); } catch (Throwable ignored) { }
        log("DONE");
    }
}
