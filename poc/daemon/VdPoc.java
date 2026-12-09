// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// Portions adapted from scrcpy (Apache-2.0):
//   Copyright (C) 2018 Genymobile
//   Copyright (C) 2018-2026 Romain Vimont
// The ActivityThread / system Context / FakeContext setup and the private
// DisplayManager(Context) constructor usage follow scrcpy server's
// Workarounds, FakeContext and DisplayManager. See THIRD_PARTY_NOTICES.md.

import android.annotation.SuppressLint;
import android.app.Application;
import android.app.Instrumentation;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Binder;
import android.os.Bundle;
import android.os.Parcel;
import android.view.Surface;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 独立技术验证：以 shell(UID 2000) 身份经 app_process 运行，
 * 创建受信任虚拟屏 → 外部 am start --display 启动任意 App → 注入触控 → 统计帧数/截图。
 * 用法：
 *   CLASSPATH=/data/local/tmp/vdpoc/vdpoc.dex app_process / VdPoc server [w] [h] [dpi] [flagsHex]
 *   CLASSPATH=/data/local/tmp/vdpoc/vdpoc.dex app_process / VdPoc client "tap 500 300"
 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi"})
public final class VdPoc {
    static final String DIR = "/data/local/tmp/vdpoc";
    static final String SOCKET = "vdpoc_daemon";
    static final String SHELL_PKG = "com.android.shell";

    static final int F_PUBLIC = 1, F_PRESENTATION = 1 << 1, F_OWN_CONTENT_ONLY = 1 << 3,
            F_SUPPORTS_TOUCH = 1 << 6, F_ROTATES_WITH_CONTENT = 1 << 7, F_DESTROY_CONTENT_ON_REMOVAL = 1 << 8,
            F_SHOULD_SHOW_SYSTEM_DECORATIONS = 1 << 9, F_TRUSTED = 1 << 10, F_OWN_DISPLAY_GROUP = 1 << 11,
            F_ALWAYS_UNLOCKED = 1 << 12, F_TOUCH_FEEDBACK_DISABLED = 1 << 13, F_OWN_FOCUS = 1 << 14,
            F_DEVICE_DISPLAY_GROUP = 1 << 15;

    static Object activityThread;
    static Class<?> atClass;
    static final AtomicLong frames = new AtomicLong();
    static final AtomicBoolean shotRequested = new AtomicBoolean();
    static volatile String lastShot = "";
    static volatile int displayId = -1;
    static int width, height;
    // 必须强引用，否则 Looper.loop() 后被 GC，BufferQueue abandoned
    static ImageReader sReader;
    static Image sHeld;
    static VirtualDisplay sVd;
    static DisplayManager sDm;

    static void log(String s) {
        String ts = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
        System.out.println(ts + " " + s);
        System.out.flush();
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "client".equals(args[0])) {
            client(args.length > 1 ? args[1] : "stat");
            return;
        }
        width = args.length > 1 ? Integer.parseInt(args[1]) : 1280;
        height = args.length > 2 ? Integer.parseInt(args[2]) : 720;
        int dpi = args.length > 3 ? Integer.parseInt(args[3]) : 240;
        int flags = args.length > 4 ? Integer.parseInt(args[4], 16)
                : (F_PUBLIC | F_PRESENTATION | F_OWN_CONTENT_ONLY | F_SUPPORTS_TOUCH | F_ROTATES_WITH_CONTENT
                | F_DESTROY_CONTENT_ON_REMOVAL | F_TRUSTED | F_OWN_DISPLAY_GROUP | F_ALWAYS_UNLOCKED
                | F_TOUCH_FEEDBACK_DISABLED | F_OWN_FOCUS | F_DEVICE_DISPLAY_GROUP);

        log("start pid=" + Process.myPid() + " uid=" + Process.myUid() + " sdk=" + android.os.Build.VERSION.SDK_INT
                + " size=" + width + "x" + height + "/" + dpi + " flags=0x" + Integer.toHexString(flags));
        new File(DIR).mkdirs();

        Looper.prepareMainLooper();
        workarounds();

        HandlerThread ht = new HandlerThread("frames");
        ht.start();
        Handler fh = new Handler(ht.getLooper());

        ImageReader reader = sReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 4);
        reader.setOnImageAvailableListener(r -> {
            Image img = r.acquireLatestImage();
            if (img == null) return;
            frames.incrementAndGet();
            synchronized (VdPoc.class) {
                if (sHeld != null) sHeld.close();
                sHeld = img; // 持有最新一帧，静止画面也能截图
                if (shotRequested.compareAndSet(true, false)) {
                    try { saveShot(img); } catch (Throwable t) { log("shot err " + t); }
                }
            }
        }, fh);

        Constructor<DisplayManager> ctor = DisplayManager.class.getDeclaredConstructor(Context.class);
        ctor.setAccessible(true);
        sCtx = new FakeContext(systemContext());
        DisplayManager dm = sDm = ctor.newInstance(sCtx);
        VirtualDisplay vd;
        try {
            vd = dm.createVirtualDisplay("vdpoc", width, height, dpi, reader.getSurface(), flags);
        } catch (Throwable t) {
            log("createVirtualDisplay FAILED: " + t);
            t.printStackTrace(System.out);
            System.exit(2);
            return;
        }
        sVd = vd;
        displayId = vd.getDisplay().getDisplayId();
        log("VIRTUAL DISPLAY OK id=" + displayId + " flags(display)=0x" + Integer.toHexString(vd.getDisplay().getFlags()));
        try (FileOutputStream fo = new FileOutputStream(DIR + "/display_id")) {
            fo.write(String.valueOf(displayId).getBytes());
        }

        try {
            IBinder wmBinder = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "window");
            Object wm = Class.forName("android.view.IWindowManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, wmBinder);
            wm.getClass().getMethod("setDisplayImePolicy", int.class, int.class).invoke(wm, displayId, 0 /* LOCAL */);
            log("setDisplayImePolicy(LOCAL) OK");
        } catch (Throwable t) {
            log("setDisplayImePolicy FAILED: " + rootCause(t));
        }

        Thread stats = new Thread(() -> {
            long prev = 0;
            while (true) {
                SystemClock.sleep(5000);
                long now = frames.get();
                log("stat frames=" + now + " (+" + (now - prev) + "/5s)");
                prev = now;
            }
        }, "stats");
        stats.setDaemon(true);
        stats.start();

        Thread srv = new Thread(VdPoc::serve, "socket");
        srv.setDaemon(true);
        srv.start();

        Looper.loop();
    }

    // ---------------- command channel ----------------
    static void serve() {
        try {
            LocalServerSocket ss = new LocalServerSocket(SOCKET);
            log("LocalServerSocket @" + SOCKET + " listening");
            while (true) {
                LocalSocket s = ss.accept();
                try {
                    log("socket peer uid=" + s.getPeerCredentials().getUid() + " pid=" + s.getPeerCredentials().getPid());
                    BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream()));
                    PrintWriter pw = new PrintWriter(s.getOutputStream(), true);
                    String line = br.readLine();
                    pw.println(handle(line == null ? "" : line.trim()));
                } catch (Throwable t) {
                    log("socket err " + t);
                } finally {
                    try { s.close(); } catch (Throwable ignored) { }
                }
            }
        } catch (Throwable t) {
            log("serve FAILED " + t);
        }
    }

    static String handle(String cmd) throws Exception {
        log("cmd: " + cmd);
        String[] p = cmd.split("\\s+");
        switch (p[0]) {
            case "stat":
                return "display=" + displayId + " frames=" + frames.get() + " pid=" + Process.myPid();
            case "shot": {
                lastShot = "";
                synchronized (VdPoc.class) {
                    if (sHeld != null) { saveShot(sHeld); return lastShot; }
                }
                shotRequested.set(true);
                long deadline = SystemClock.uptimeMillis() + 8000;
                while (lastShot.isEmpty() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50);
                return lastShot.isEmpty() ? "shot pending (no new frame in 8s, frames=" + frames.get() + ")" : lastShot;
            }
            case "tap":
                return tap(Float.parseFloat(p[1]), Float.parseFloat(p[2]));
            case "swipe":
                return swipe(Float.parseFloat(p[1]), Float.parseFloat(p[2]), Float.parseFloat(p[3]), Float.parseFloat(p[4]),
                        p.length > 5 ? Integer.parseInt(p[5]) : 300);
            case "sendbinder":
                return sendBinder(p.length > 1 ? p[1] : "");
            case "quit":
                new Thread(() -> { SystemClock.sleep(200); System.exit(0); }).start();
                return "bye";
            default:
                return "unknown";
        }
    }


    // ---------------- Binder bridge (untrusted_app 无法 connectto shell 的 unix socket，改用 Binder) ----------------
    static final java.util.List<VirtualDisplay> clientVds = new java.util.ArrayList<>();
    static Context sCtx;

    static final class Bridge extends Binder {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            int uid = Binder.getCallingUid();
            try {
                switch (code) {
                    case 1: // STAT
                        data.enforceInterface("vdpoc");
                        reply.writeNoException();
                        reply.writeString("display=" + displayId + " frames=" + frames.get() + " pid=" + Process.myPid() + " uid=" + Process.myUid() + " caller=" + uid);
                        return true;
                    case 2: { // CREATE_VD on client-provided Surface
                        data.enforceInterface("vdpoc");
                        int w = data.readInt(), h = data.readInt(), dpi = data.readInt();
                        Surface surf = Surface.CREATOR.createFromParcel(data);
                        int fl = F_PUBLIC | F_PRESENTATION | F_OWN_CONTENT_ONLY | F_SUPPORTS_TOUCH | F_DESTROY_CONTENT_ON_REMOVAL
                                | F_TRUSTED | F_OWN_DISPLAY_GROUP | F_ALWAYS_UNLOCKED | F_TOUCH_FEEDBACK_DISABLED | F_OWN_FOCUS | F_DEVICE_DISPLAY_GROUP;
                        VirtualDisplay v = sDm.createVirtualDisplay("vdpoc-client", w, h, dpi, surf, fl);
                        synchronized (clientVds) { clientVds.add(v); }
                        int id = v.getDisplay().getDisplayId();
                        log("binder CREATE_VD from uid=" + uid + " -> display " + id);
                        reply.writeNoException();
                        reply.writeInt(id);
                        return true;
                    }
                    case 3: { // START component on display
                        data.enforceInterface("vdpoc");
                        int id = data.readInt();
                        String comp = data.readString();
                        java.lang.Process pr = Runtime.getRuntime().exec(new String[]{"am", "start", "--display", String.valueOf(id), "-f", "0x10000000", "-n", comp});
                        String out = new BufferedReader(new InputStreamReader(pr.getInputStream())).readLine();
                        pr.waitFor();
                        log("binder START " + comp + " on " + id + " from uid=" + uid + ": " + out);
                        reply.writeNoException();
                        reply.writeString(out);
                        return true;
                    }
                }
            } catch (Throwable t) {
                log("binder err " + t);
                reply.writeException(t instanceof RuntimeException ? (RuntimeException) t : new IllegalStateException(t.toString()));
                return true;
            }
            try { return super.onTransact(code, data, reply, flags); } catch (Exception e) { return false; }
        }
    }

    static final Bridge sBridge = new Bridge();

    static String sendBinder(String mode) {
        try {
            Intent i = new Intent("dev.vdpoc.probe.BINDER");
            i.setComponent(new ComponentName("dev.vdpoc.probe", "dev.vdpoc.probe.BinderReceiver"));
            i.addFlags(0x01000000 /* FLAG_RECEIVER_INCLUDE_BACKGROUND */ | Intent.FLAG_RECEIVER_FOREGROUND);
            Bundle b = new Bundle();
            b.putBinder("binder", sBridge);
            i.putExtra("b", b);
            i.putExtra("mode", mode);
            sCtx.sendBroadcast(i);
            log("binder broadcast sent mode=" + mode);
            return "sent";
        } catch (Throwable t) {
            log("sendBinder FAILED " + t);
            t.printStackTrace(System.out);
            return "fail " + t;
        }
    }

    // ---------------- input injection (reflection, no `input` binary) ----------------
    static Object inputManager;
    static Method injectMethod;
    static Method setDisplayIdMethod;

    static void initInput() throws Exception {
        if (injectMethod != null) return;
        try {
            Class<?> c = Class.forName("android.hardware.input.InputManagerGlobal");
            inputManager = c.getMethod("getInstance").invoke(null);
        } catch (ClassNotFoundException e) {
            inputManager = Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null);
        }
        injectMethod = inputManager.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
        setDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
    }

    static boolean inject(long downTime, int action, float x, float y) throws Exception {
        MotionEvent ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0);
        ev.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        setDisplayIdMethod.invoke(ev, displayId);
        boolean ok = (boolean) injectMethod.invoke(inputManager, ev, 0 /* ASYNC */);
        ev.recycle();
        return ok;
    }

    static String tap(float x, float y) throws Exception {
        initInput();
        long t = SystemClock.uptimeMillis();
        boolean a = inject(t, MotionEvent.ACTION_DOWN, x, y);
        SystemClock.sleep(40);
        boolean b = inject(t, MotionEvent.ACTION_UP, x, y);
        return "tap " + x + "," + y + " down=" + a + " up=" + b;
    }

    static String swipe(float x1, float y1, float x2, float y2, int ms) throws Exception {
        initInput();
        long t = SystemClock.uptimeMillis();
        boolean ok = inject(t, MotionEvent.ACTION_DOWN, x1, y1);
        int steps = Math.max(5, ms / 16);
        for (int i = 1; i <= steps; i++) {
            float f = i / (float) steps;
            SystemClock.sleep(ms / steps);
            ok &= inject(t, MotionEvent.ACTION_MOVE, x1 + (x2 - x1) * f, y1 + (y2 - y1) * f);
        }
        ok &= inject(t, MotionEvent.ACTION_UP, x2, y2);
        return "swipe ok=" + ok;
    }

    // ---------------- screenshot ----------------
    static void saveShot(Image img) throws Exception {
        Image.Plane pl = img.getPlanes()[0];
        ByteBuffer buf = pl.getBuffer();
        int rowPx = pl.getRowStride() / pl.getPixelStride();
        Bitmap bmp = Bitmap.createBitmap(rowPx, img.getHeight(), Bitmap.Config.ARGB_8888);
        bmp.copyPixelsFromBuffer(buf);
        Bitmap crop = Bitmap.createBitmap(bmp, 0, 0, img.getWidth(), img.getHeight());
        String path = DIR + "/shot_" + System.currentTimeMillis() + ".png";
        try (OutputStream os = new FileOutputStream(path)) {
            crop.compress(Bitmap.CompressFormat.PNG, 100, os);
        }
        lastShot = path;
        log("shot saved " + path);
    }

    // ---------------- client ----------------
    static void client(String cmd) throws Exception {
        LocalSocket s = new LocalSocket();
        s.connect(new LocalSocketAddress(SOCKET));
        PrintWriter pw = new PrintWriter(s.getOutputStream(), true);
        pw.println(cmd);
        BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream()));
        System.out.println(br.readLine());
        s.close();
    }

    // ---------------- scrcpy-style workarounds ----------------
    static void workarounds() throws Exception {
        atClass = Class.forName("android.app.ActivityThread");
        Constructor<?> c = atClass.getDeclaredConstructor();
        c.setAccessible(true);
        activityThread = c.newInstance();
        setField(atClass, null, "sCurrentActivityThread", activityThread);
        Field sys = atClass.getDeclaredField("mSystemThread");
        sys.setAccessible(true);
        sys.setBoolean(activityThread, true);
        try {
            Class<?> cc = Class.forName("android.app.ConfigurationController");
            Class<?> ati = Class.forName("android.app.ActivityThreadInternal");
            Constructor<?> ccc = cc.getDeclaredConstructor(ati);
            ccc.setAccessible(true);
            setField(atClass, activityThread, "mConfigurationController", ccc.newInstance(activityThread));
        } catch (Throwable t) {
            log("fillConfigurationController: " + t);
        }
        try {
            Class<?> abd = Class.forName("android.app.ActivityThread$AppBindData");
            Constructor<?> ac = abd.getDeclaredConstructor();
            ac.setAccessible(true);
            Object data = ac.newInstance();
            ApplicationInfo ai = new ApplicationInfo();
            ai.packageName = SHELL_PKG;
            setField(abd, data, "appInfo", ai);
            setField(atClass, activityThread, "mBoundApplication", data);
        } catch (Throwable t) {
            log("fillAppInfo: " + t);
        }
        try {
            Application app = Instrumentation.newApplication(Application.class, new FakeContext(systemContext()));
            setField(atClass, activityThread, "mInitialApplication", app);
        } catch (Throwable t) {
            log("fillAppContext: " + t);
        }
    }

    static Context systemContext() throws Exception {
        Method m = atClass.getDeclaredMethod("getSystemContext");
        return (Context) m.invoke(activityThread);
    }

    static void setField(Class<?> c, Object o, String name, Object v) throws Exception {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        f.set(o, v);
    }

    static Throwable rootCause(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return t;
    }

    static final class FakeContext extends ContextWrapper {
        FakeContext(Context base) { super(base); }
        @Override public String getPackageName() { return SHELL_PKG; }
        @Override public String getOpPackageName() { return SHELL_PKG; }
        @Override public AttributionSource getAttributionSource() {
            return new AttributionSource.Builder(Process.SHELL_UID).setPackageName(SHELL_PKG).build();
        }
        @SuppressWarnings("unused") public int getDeviceId() { return 0; }
        @Override public Context getApplicationContext() { return this; }
    }
}
