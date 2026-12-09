// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors

package dev.vdpoc.probe;

import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.util.concurrent.atomic.AtomicLong;

/** 接收 shell 守护进程通过显式广播送来的 Binder，并从普通 App 侧反向调用。 */
public class BinderReceiver extends BroadcastReceiver {
    static final String TAG = "VDPROBE";
    static IBinder daemon;
    static ImageReader reader; // 强引用
    static final AtomicLong frames = new AtomicLong();

    @Override public void onReceive(Context ctx, Intent intent) {
        Bundle b = intent.getBundleExtra("b");
        daemon = b == null ? null : b.getBinder("binder");
        String mode = intent.getStringExtra("mode");
        Log.i(TAG, "BINDER RECEIVED " + daemon + " mode=" + mode);
        if (daemon == null) return;
        ContentResolver cr = ctx.getApplicationContext().getContentResolver();
        new Thread(() -> {
            try {
                if ("usbtest".equals(mode)) usbTest(cr); else surfaceTest();
            } catch (Throwable t) {
                Log.i(TAG, "TEST FAIL " + t);
            }
        }).start();
    }

    static String stat() throws Exception {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken("vdpoc");
            daemon.transact(1, d, r, 0);
            r.readException();
            return r.readString();
        } finally { d.recycle(); r.recycle(); }
    }

    static void surfaceTest() throws Exception {
        Log.i(TAG, "STAT via binder: " + stat());
        HandlerThread ht = new HandlerThread("img");
        ht.start();
        reader = ImageReader.newInstance(1280, 720, PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(rd -> {
            Image im = rd.acquireLatestImage();
            if (im != null) { frames.incrementAndGet(); im.close(); }
        }, new Handler(ht.getLooper()));

        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        d.writeInterfaceToken("vdpoc");
        d.writeInt(1280); d.writeInt(720); d.writeInt(160);
        reader.getSurface().writeToParcel(d, 0);
        daemon.transact(2, d, r, 0);
        r.readException();
        int id = r.readInt();
        d.recycle(); r.recycle();
        Log.i(TAG, "APP-OWNED SURFACE -> daemon created display " + id);

        d = Parcel.obtain(); r = Parcel.obtain();
        d.writeInterfaceToken("vdpoc");
        d.writeInt(id);
        d.writeString("com.autonavi.minimap/com.autonavi.map.activity.SplashActivity");
        daemon.transact(3, d, r, 0);
        r.readException();
        Log.i(TAG, "START via binder: " + r.readString());
        d.recycle(); r.recycle();

        for (int i = 0; i < 6; i++) {
            SystemClock.sleep(2000);
            Log.i(TAG, "app-side frames=" + frames.get());
        }
    }

    static void usbTest(ContentResolver cr) throws Exception {
        Log.i(TAG, "USBTEST start, daemon alive=" + daemon.pingBinder() + " " + stat());
        Log.i(TAG, "adb_enabled=" + Settings.Global.getInt(cr, Settings.Global.ADB_ENABLED, -1) + " adb_wifi=" + Settings.Global.getInt(cr, "adb_wifi_enabled", -1));
        try {
            Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, 0);
            Log.i(TAG, "set adb_enabled=0 ok -> " + Settings.Global.getInt(cr, Settings.Global.ADB_ENABLED, -1));
            for (int i = 1; i <= 10; i++) {
                SystemClock.sleep(1000);
                boolean alive = daemon.pingBinder();
                String st = "";
                try { st = stat(); } catch (Throwable t) { st = "ERR " + t; }
                Log.i(TAG, "t+" + i + "s daemon alive=" + alive + " " + st);
            }
        } finally {
            Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, 1);
            SystemClock.sleep(1500);
            Log.i(TAG, "restored adb_enabled=" + Settings.Global.getInt(cr, Settings.Global.ADB_ENABLED, -1));
        }
        for (int i = 0; i < 5; i++) {
            SystemClock.sleep(1000);
            Log.i(TAG, "after restore daemon alive=" + daemon.pingBinder());
        }
    }
}
