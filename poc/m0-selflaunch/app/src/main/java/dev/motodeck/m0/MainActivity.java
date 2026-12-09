// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.m0;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.function.Consumer;

/** M0 验证界面：配对、拉起、检查、停止，加一个日志区。 */
public class MainActivity extends Activity {
    private TextView logView;
    private ScrollView scroll;
    private final Consumer<String> listener = line -> runOnUiThread(() -> {
        logView.append(line + "\n");
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    });

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLog.init(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 48, 24, 24);
        root.setFitsSystemWindows(true);

        root.addView(button("① 配对（首次，打开系统配对码弹窗后点这里）", v -> {
            Intent i = new Intent(this, PairingService.class).setAction(PairingService.ACTION_START);
            startForegroundService(i);
            AppLog.i("已开始配对：请到「开发者选项 → 无线调试 → 使用配对码配对设备」，然后在通知里输入配对码");
        }));
        root.addView(button("② 启动守护进程", v -> work(() -> Launcher.launch(this))));
        root.addView(button("③ 检查状态", v -> work(this::check)));
        root.addView(button("④ 停止守护进程并恢复开关", v -> work(() -> Launcher.stop(this))));
        root.addView(button("清空日志", v -> { AppLog.clear(); logView.setText(""); }));

        scroll = new ScrollView(this);
        logView = new TextView(this);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextSize(11);
        logView.setTextIsSelectable(true);
        scroll.addView(logView);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        logView.setText(AppLog.snapshot());
        AppLog.addListener(listener);

        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        work(() -> {
            AppLog.i("App 启动。" + new DebugToggles(this).describe());
            Launcher.recoverOnStart(this);
        });
    }

    @Override protected void onDestroy() {
        AppLog.removeListener(listener);
        super.onDestroy();
    }

    private void check() {
        DebugToggles t = new DebugToggles(this);
        AppLog.i("---- 状态 ---- " + t.describe());
        if (!DaemonClient.isAlive()) {
            AppLog.i("守护进程：未连接（若刚重开 App，守护进程会在 2 秒内重发 Binder）");
            if (!DaemonClient.awaitBinder(3000)) return;
        }
        try {
            AppLog.i("守护进程：" + DaemonClient.hello(BuildInfo.VERSION_CODE));
        } catch (Exception e) {
            AppLog.e("守护进程调用失败", e);
        }
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private static void work(Runnable r) { new Thread(r, "m0-work").start(); }
}
