// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.m0;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/** 日志：同时写 logcat（tag MotoDeckM0）、App 私有文件和界面。 */
final class AppLog {
    static final String TAG = "MotoDeckM0";
    private static final List<Consumer<String>> listeners = new ArrayList<>();
    private static final StringBuilder buffer = new StringBuilder();
    private static File file;

    private AppLog() { }

    static synchronized void init(Context ctx) {
        if (file == null) file = new File(ctx.getFilesDir(), "m0.log");
    }

    static void i(String msg) {
        String line = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date()) + " " + msg;
        Log.i(TAG, msg);
        List<Consumer<String>> copy;
        synchronized (AppLog.class) {
            buffer.append(line).append('\n');
            if (buffer.length() > 60_000) buffer.delete(0, buffer.length() - 40_000);
            if (file != null) {
                try (FileWriter w = new FileWriter(file, true)) { w.write(line + "\n"); } catch (Exception ignored) { }
            }
            copy = new ArrayList<>(listeners);
        }
        for (Consumer<String> l : copy) l.accept(line);
    }

    static void e(String msg, Throwable t) {
        i(msg + "：" + t);
        Log.w(TAG, msg, t);
    }

    static synchronized String snapshot() { return buffer.toString(); }

    static synchronized void addListener(Consumer<String> l) { listeners.add(l); }

    static synchronized void removeListener(Consumer<String> l) { listeners.remove(l); }

    static synchronized void clear() { buffer.setLength(0); }
}
