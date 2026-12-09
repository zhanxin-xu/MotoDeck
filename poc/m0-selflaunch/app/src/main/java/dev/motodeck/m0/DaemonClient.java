// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.m0;

import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;

import dev.motodeck.m0.daemon.DaemonMain;

/** App 侧持有守护进程的 Binder。 */
final class DaemonClient {
    private static final Object lock = new Object();
    private static IBinder binder;

    private DaemonClient() { }

    static void onBinder(IBinder b) {
        synchronized (lock) {
            if (binder == b) return;
            binder = b;
            lock.notifyAll();
        }
        try {
            b.linkToDeath(() -> {
                synchronized (lock) { if (binder == b) binder = null; }
                AppLog.i("⚠️ 守护进程已退出（binderDied）");
            }, 0);
        } catch (RemoteException e) {
            synchronized (lock) { if (binder == b) binder = null; }
        }
        AppLog.i("收到守护进程 Binder");
    }

    static boolean awaitBinder(long ms) {
        long deadline = SystemClock.elapsedRealtime() + ms;
        synchronized (lock) {
            while (!alive(binder)) {
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0) return false;
                try { lock.wait(left); } catch (InterruptedException e) { return false; }
            }
            return true;
        }
    }

    static boolean isAlive() {
        synchronized (lock) { return alive(binder); }
    }

    private static boolean alive(IBinder b) { return b != null && b.pingBinder(); }

    static String hello(int appVersion) throws RemoteException {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DaemonMain.DESCRIPTOR);
            d.writeInt(appVersion);
            current().transact(DaemonMain.TX_HELLO, d, r, 0);
            r.readException();
            return r.readString();
        } finally { d.recycle(); r.recycle(); }
    }

    static void shutdown() throws RemoteException {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DaemonMain.DESCRIPTOR);
            current().transact(DaemonMain.TX_SHUTDOWN, d, r, 0);
            r.readException();
        } finally { d.recycle(); r.recycle(); }
    }

    private static IBinder current() throws RemoteException {
        synchronized (lock) {
            if (binder == null) throw new RemoteException("没有守护进程 Binder");
            return binder;
        }
    }
}
