package com.baojuncloud.pwoff;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

/**
 * 宝骏云朵（EQ100）版：车机开机 / 休眠唤醒后自动关闭行人警示（低速提示音）。
 *
 * 与原版（五菱星光）不同的地方只有“怎么读写开关”：
 *   星光走 com.sgmw.vehiclesettings 导出的 AIDL；
 *   云朵走 CarPropertyManager 的厂商属性 0x21705074（byte[]，1 = 开，2 = 关），
 *   具体见 {@link VehicleProperty}。
 *
 * 守护逻辑与原版一致：
 *   - 开机 / 休眠唤醒（uptime 与 elapsedRealtime 出现时间差）/ 长时间熄屏后亮屏后进入“守护”
 *   - 每 2 秒读一次状态，读到“开”就发关闭指令（3 秒重发一次）
 *   - 关闭后稳定保持 60 秒就退出守护，之后手动再打开不再干预
 *   - 唤醒后 20 分钟内一直没读到“开”也退出守护
 */
public class GuardService extends Service {
    static final String TAG = "PwOff";

    private static final long POLL_ARMED_MS = 2_000;
    private static final long POLL_IDLE_MS = 10_000;
    private static final long RESEND_MS = 3_000;
    private static final long SETTLE_MS = 60_000;
    private static final long ARM_TIMEOUT_MS = 20 * 60_000;
    private static final long SLEEP_GAP_MS = 5_000;
    private static final long SCREEN_OFF_REARM_MS = 60_000;

    private static final String CHANNEL_ID = "guard";
    private static final String EXTRA_REASON = "reason";

    // 给 MainActivity 诊断界面读取的状态快照（同进程）
    static volatile boolean sArmed;
    static volatile String sState = "未检测";
    static volatile String sLastError = "";
    static volatile long sLastCheckAt;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final VehicleProperty property = VehicleProperty.get();

    private boolean armed;
    private long armedAt;
    private long offSince = -1;
    private long lastSendAt = -RESEND_MS;
    private int sends;

    private long lastTickUptime = -1;
    private long lastTickElapsed = -1;
    private long screenOffAt = -1;

    static void start(Context context, String reason) {
        Intent i = new Intent(context, GuardService.class).putExtra(EXTRA_REASON, reason);
        context.startForegroundService(i);
    }

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            long now = SystemClock.elapsedRealtime();
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                screenOffAt = now;
            } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                if (screenOffAt >= 0 && now - screenOffAt >= SCREEN_OFF_REARM_MS) {
                    arm("screen on after " + (now - screenOffAt) / 1000 + "s off");
                }
                screenOffAt = -1;
            }
        }
    };

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            handler.removeCallbacks(this);
            long up = SystemClock.uptimeMillis();
            long el = SystemClock.elapsedRealtime();
            if (lastTickElapsed >= 0) {
                long slept = (el - lastTickElapsed) - (up - lastTickUptime);
                if (slept > SLEEP_GAP_MS) {
                    arm("resumed after " + slept / 1000 + "s sleep");
                }
            }
            lastTickUptime = up;
            lastTickElapsed = el;

            if (armed) {
                check(el);
            }
            handler.postDelayed(this, armed ? POLL_ARMED_MS : POLL_IDLE_MS);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        property.setContext(this);
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "后台守护", NotificationManager.IMPORTANCE_MIN);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screenReceiver, f);

        handler.post(tick);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_silent_mode)
                .setContentTitle("行人警示自动关闭")
                .setContentText("开机/唤醒后自动关闭行人警示")
                .setOngoing(true)
                .build();
        startForeground(1, n);

        String reason = intent != null ? intent.getStringExtra(EXTRA_REASON) : null;
        arm(reason != null ? reason : "restart");
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        unregisterReceiver(screenReceiver);
        sArmed = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void arm(String reason) {
        Log.i(TAG, "armed: " + reason);
        armed = true;
        armedAt = SystemClock.elapsedRealtime();
        offSince = -1;
        lastSendAt = -RESEND_MS;
        sends = 0;
        sArmed = true;
        handler.post(tick);
    }

    private void disarm(String reason) {
        Log.i(TAG, "disarmed: " + reason);
        armed = false;
        sArmed = false;
    }

    private void check(long now) {
        if (!property.ensureReady()) {
            sState = "车机服务未连接";
            sLastError = property.lastError();
            sLastCheckAt = System.currentTimeMillis();
            if (now - armedAt >= ARM_TIMEOUT_MS) {
                disarm("car service unavailable for " + ARM_TIMEOUT_MS / 60_000 + " min");
            }
            return;
        }

        int status = property.read();
        sLastCheckAt = System.currentTimeMillis();

        if (status == VehicleProperty.ON) {
            sState = "开启";
            offSince = -1;
            if (now - lastSendAt >= RESEND_MS) {
                sends++;
                Log.i(TAG, "pedestrian warning is ON, sending OFF (attempt " + sends + ")");
                boolean ok = property.write(false);
                sLastError = property.lastError();
                if (!ok) {
                    sState = "开启（关闭指令失败）";
                }
                lastSendAt = now;
            }
        } else if (status == VehicleProperty.OFF) {
            sState = "关闭";
            sLastError = property.lastError();
            if (sends > 0) {
                if (offSince < 0) {
                    offSince = now;
                    Log.i(TAG, "pedestrian warning is OFF");
                } else if (now - offSince >= SETTLE_MS) {
                    disarm("stayed off for " + SETTLE_MS / 1000 + "s");
                }
            } else if (now - armedAt >= ARM_TIMEOUT_MS) {
                disarm("already off for " + ARM_TIMEOUT_MS / 60_000 + " min without intervention");
            }
        } else {
            // 读不到状态（常见原因是缺少 car 权限）。仍然尝试发一次关闭指令，
            // 如果只是“读受限、写允许”，这一次也能生效；失败原因会留在日志里。
            sState = "读取失败";
            sLastError = property.lastError();
            if (sends == 0 && now - lastSendAt >= RESEND_MS) {
                sends++;
                Log.i(TAG, "status unreadable, trying OFF anyway (attempt " + sends + ")");
                property.write(false);
                sLastError = property.lastError();
                lastSendAt = now;
            }
            if (now - armedAt >= ARM_TIMEOUT_MS) {
                disarm("status unavailable for " + ARM_TIMEOUT_MS / 60_000 + " min (" + property.lastError() + ")");
            }
        }
    }
}
