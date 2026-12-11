// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.launch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;

import dev.motodeck.launch.PairingProgress.Failure;
import dev.motodeck.launch.PairingProgress.Stage;
import dev.motodeck.ui.MainActivity;

import java.util.ArrayList;
import java.util.List;

/**
 * 配对：系统「使用配对码配对设备」弹窗必须一直开着，切走就会关闭，
 * 所以由前台服务在后台用 mDNS 找配对端口，并在通知里放一个输入框收配对码（与 Shizuku 的做法相同）。
 * 进度同步到 {@link PairingProgress}，配对页按阶段给出说明和卡住时的处理办法。
 */
public class PairingService extends Service {
    public static final String ACTION_START = "dev.motodeck.PAIR_START";
    public static final String ACTION_CODE = "dev.motodeck.PAIR_CODE";
    static final String ACTION_REPLY = "dev.motodeck.PAIR_REPLY";
    public static final String ACTION_STOP = "dev.motodeck.PAIR_STOP";
    private static final String CHANNEL = "pairing";
    public static final String KEY_CODE = "code";
    private static final int NOTIF_ID = 1;
    /** 找到配对端口前通知的说明：讲清楚这时还没有输入框是正常的。 */
    private static final String SEARCH_HINT = "到「无线调试」页面点「使用配对码配对设备」，弹窗保持打开。找到弹窗后，这里会出现「输入配对码」按钮";
    /** 找到后通知的说明。 */
    private static final String INPUT_HINT = "点下方「输入配对码」，填系统弹窗上的 6 位数字。看不到按钮就展开这条通知；还是没有，回到 MotoDeck 看办法";

    /**
     * 配对轮次：取消或服务结束就加一。后台的找弹窗、配对线程开始时记下轮次，更新进度和通知前核对，
     * 轮次变了说明这一轮已被取消（或已开始新一轮），不再出声。用静态变量：服务停掉后线程还拿着旧实例。
     */
    private static final Object ROUND_LOCK = new Object();
    private static int round;

    private final List<Integer> pairingPorts = new ArrayList<>();
    /** 正在找弹窗的那一轮，-1 表示没在找。按轮次记：取消后旧线程还没退出时，新一轮也要能开始找。 */
    private volatile int discoveringRound = -1;
    private volatile boolean paired;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        endRound();
        super.onDestroy();
    }

    private static int currentRound() {
        synchronized (ROUND_LOCK) { return round; }
    }

    /** 结束当前这一轮：之后旧线程的结果一律不再更新进度、不再发通知。 */
    private void endRound() {
        synchronized (ROUND_LOCK) {
            round++;
            PairingProgress.set(Stage.IDLE);
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
    }

    /** 这一轮还没被取消时才执行 post（更新进度、发通知），返回是否执行了。核对和执行在同一把锁里，不会和取消交错。 */
    private static boolean publish(int r, Runnable post) {
        synchronized (ROUND_LOCK) {
            if (r != round) return false;
            post.run();
            return true;
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        AppLog.init(this);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "配对", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("输入无线调试配对码");
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            AppLog.i("配对已取消");
            endRound();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_CODE.equals(action)) {
            // 配对页的兜底输入框（小窗 / 分屏时用）和 debug 版 DebugCommandReceiver：直接给配对码
            String code = intent.getStringExtra(KEY_CODE);
            if (code != null) onCode(code);
            return START_NOT_STICKY;
        }
        if (ACTION_REPLY.equals(action)) {
            Bundle in = RemoteInput.getResultsFromIntent(intent);
            CharSequence code = in == null ? null : in.getCharSequence(KEY_CODE);
            if (code != null) onCode(code.toString());
            return START_NOT_STICKY;
        }
        startForeground(NOTIF_ID, waiting("正在找系统的配对弹窗…", SEARCH_HINT),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        paired = false;
        synchronized (pairingPorts) { pairingPorts.clear(); }
        // 重新开始也算新的一轮：上一轮还在跑的查找、配对不再更新进度和通知
        int r;
        synchronized (ROUND_LOCK) { r = ++round; }
        startDiscovery(r, null);
        return START_NOT_STICKY;
    }

    /** @param note 重新寻找的原因（如上次连不上弹窗），显示在配对页上；首次寻找为 null。 */
    private void startDiscovery(int r, String note) {
        if (!publish(r, () -> PairingProgress.set(Stage.SEARCHING, note))) return;
        if (discoveringRound == r) return;
        discoveringRound = r;
        new Thread(() -> {
            long deadline = SystemClock.elapsedRealtime() + 5 * 60_000L;
            try {
                while (!paired && currentRound() == r && SystemClock.elapsedRealtime() < deadline) {
                    List<Integer> ports = AdbMdns.discoverPorts(this, AdbMdns.PAIRING, 15_000);
                    if (!ports.isEmpty()) {
                        publish(r, () -> {
                            synchronized (pairingPorts) { pairingPorts.clear(); pairingPorts.addAll(ports); }
                            AppLog.i("找到配对端口 " + ports + "，等待在通知里输入配对码");
                            PairingProgress.set(Stage.FOUND);
                            notifyInput("已找到配对弹窗，请输入配对码", INPUT_HINT);
                        });
                        return;
                    }
                }
                if (!paired) publish(r, () -> {
                    AppLog.i("5 分钟内未找到配对端口，已停止");
                    PairingProgress.set(Stage.NOT_FOUND);
                    notifyText("没找到系统的配对弹窗", "已停止寻找。回到 MotoDeck 查看处理办法，再点「重新开始」");
                });
            } finally {
                if (discoveringRound == r) discoveringRound = -1;
            }
        }, "pair-mdns").start();
    }

    private void onCode(String input) {
        String code = PairingProgress.normalizeCode(input);
        if (code == null) {
            AppLog.i("配对码格式不对（不是 6 位数字），未尝试配对");
            String msg = "配对码是 6 位数字，请对照系统弹窗重新输入";
            PairingProgress.set(Stage.FAILED, msg);
            notifyInput("请重新输入配对码", msg);
            return;
        }
        // 收到配对码就开始新的一轮：还在跑的找弹窗线程（以及上一次还没结束的配对）作废，不会再把「正在配对」
        // 改回「已找到」、重新弹输入通知（小窗里还没找到弹窗就提交配对码时会这样）。配对线程自己需要时再重新找
        int r;
        synchronized (ROUND_LOCK) {
            r = ++round;
            PairingProgress.set(Stage.PAIRING);
            notifyText("正在配对…", "配对码 " + code);
        }
        new Thread(() -> {
            List<Integer> ports;
            synchronized (pairingPorts) { ports = new ArrayList<>(pairingPorts); }
            if (ports.isEmpty()) ports = AdbMdns.discoverPorts(this, AdbMdns.PAIRING, 8_000);
            Attempt a = tryPorts(r, ports, code);
            if (a.ok || currentRound() != r) return;
            if (!ports.isEmpty() && !a.codeRejected && PairingProgress.classify(a.last) == Failure.DIALOG_CLOSED) {
                // 记下的端口全连不上：弹窗被重新打开过（新弹窗换了端口和配对码），用户输的多半是新弹窗上的码。
                // 马上找一次现在的端口，用同一个配对码再试，不用用户重输（以前要失败一两次才对上）
                List<Integer> fresh = AdbMdns.discoverPorts(this, AdbMdns.PAIRING, 8_000);
                fresh.removeAll(ports);
                if (!fresh.isEmpty() && currentRound() == r) {
                    AppLog.i("记下的配对端口 " + ports + " 已关闭，改用新端口 " + fresh + " 重试");
                    synchronized (pairingPorts) { pairingPorts.clear(); pairingPorts.addAll(fresh); }
                    ports = fresh;
                    a = tryPorts(r, ports, code);
                    if (a.ok) return;
                }
            }
            boolean refused = a.codeRejected;
            Exception last = a.last;
            // 任何一个端口明确拒绝了配对码，就按配对码不对处理；否则看异常
            Failure f = ports.isEmpty() ? Failure.DIALOG_CLOSED
                    : refused ? Failure.WRONG_CODE : PairingProgress.classify(last);
            String msg = PairingProgress.failureMessage(f);
            AppLog.i("配对失败：" + f);
            if (f == Failure.DIALOG_CLOSED) {
                // 弹窗关了：端口作废，重新找新弹窗
                synchronized (pairingPorts) { pairingPorts.clear(); }
                if (publish(r, () -> notifyText("正在找系统的配对弹窗…", msg))) startDiscovery(r, msg);
            } else {
                // 弹窗还开着：留在输入状态，直接重输（以前这里会立刻重新搜索，失败提示马上被「已找到」盖掉）
                publish(r, () -> {
                    PairingProgress.set(Stage.FAILED, msg);
                    notifyInput("配对没成功，请重新输入", msg);
                });
            }
        }, "pair").start();
    }

    /** 一轮配对尝试的结果。 */
    private static final class Attempt {
        boolean ok;
        /** 有端口明确拒绝了配对码（配对码不对）。 */
        boolean codeRejected;
        Exception last;
    }

    /**
     * 依次在这些端口上配对；成功时收尾（通知、停服务）并返回 ok。这一轮已被取消就不再试下一个端口；
     * 取消前已经配上的仍记为配对成功（系统里确实配上了），只是不再发通知。
     */
    private Attempt tryPorts(int r, List<Integer> ports, String code) {
        Attempt a = new Attempt();
        for (int port : ports) {
            if (currentRound() != r) return a;
            try {
                AppLog.i("尝试配对 127.0.0.1:" + port);
                boolean ok = MotoAdbManager.get(this).pair("127.0.0.1", port, code);
                if (ok) {
                    paired = true;
                    a.ok = true;
                    Pairing.onPairingSucceeded(this);
                    AppLog.i("✅ 配对成功（端口 " + port + "）。系统「已配对的设备」里应出现 MotoDeck");
                    if (!publish(r, () -> {
                        PairingProgress.set(Stage.IDLE);
                        notifyText("配对成功，点此返回", "回到 MotoDeck 会自动启动后台服务");
                    })) return a;
                    SystemClock.sleep(4000);
                    // 这 4 秒里用户可能已经取消（服务已停）或开始了新一轮，那就不要再停服务
                    if (publish(r, () -> stopForeground(STOP_FOREGROUND_REMOVE))) stopSelf();
                    return a;
                }
                AppLog.i("配对返回失败（端口 " + port + "）");
                a.codeRejected = true;
            } catch (Exception e) {
                a.last = e;
                AppLog.e("配对异常（端口 " + port + "）", e);
            }
        }
        return a;
    }

    /** 每条配对通知都带「取消」：常驻通知，以前找弹窗时和超时后没有按钮，用户关不掉。 */
    private Notification.Builder base(String title, String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(dev.motodeck.R.drawable.ic_stat_motodeck)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setOnlyAlertOnce(false)
                .setOngoing(true)
                .addAction(cancelAction());
    }

    private Notification.Action cancelAction() {
        PendingIntent stop = PendingIntent.getService(this, 2,
                new Intent(this, PairingService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, "取消", stop).build();
    }

    private Notification waiting(String title, String text) { return base(title, text).build(); }

    private void notifyText(String title, String text) {
        getSystemService(NotificationManager.class).notify(NOTIF_ID, base(title, text).build());
    }

    private void notifyInput(String title, String text) {
        RemoteInput ri = new RemoteInput.Builder(KEY_CODE).setLabel("6 位配对码").build();
        // RemoteInput 需要可变 PendingIntent；目标是本 App 的显式组件
        PendingIntent reply = PendingIntent.getService(this, 1,
                new Intent(this, PairingService.class).setAction(ACTION_REPLY),
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Action act = new Notification.Action.Builder(null, "输入配对码", reply)
                .addRemoteInput(ri).build();
        // 「输入配对码」放在「取消」前面（base 已加「取消」）
        Notification.Builder b = base(title, text);
        b.setActions(act, cancelAction());
        getSystemService(NotificationManager.class).notify(NOTIF_ID, b.build());
    }
}
