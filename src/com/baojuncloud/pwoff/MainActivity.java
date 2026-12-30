package com.baojuncloud.pwoff;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateFormat;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Date;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 打开后启动守护服务，并显示当前行人警示状态和最近一次错误，方便在车机上直接确认是否生效。
 */
public class MainActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private TextView statusView;
    private TextView detailView;
    private volatile boolean alive = true;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (!alive) {
                return;
            }
            refresh();
            ui.postDelayed(this, 1500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        VehicleProperty.get().setContext(this);
        GuardService.start(this, "manual");
        Toast.makeText(this, "行人警示自动关闭：已启动", Toast.LENGTH_SHORT).show();
        setContentView(buildUi());
        refresh();
        ui.postDelayed(poll, 1500);
    }

    @Override
    protected void onDestroy() {
        alive = false;
        ui.removeCallbacksAndMessages(null);
        io.shutdownNow();
        super.onDestroy();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(20), dp(24), dp(20));

        TextView title = new TextView(this);
        title.setText("宝骏云朵 · 行人警示自动关闭");
        title.setTextSize(20);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setTextSize(18);
        statusView.setPadding(0, dp(12), 0, dp(8));
        root.addView(statusView);

        detailView = new TextView(this);
        detailView.setTextSize(12);
        detailView.setTextColor(Color.GRAY);
        detailView.setPadding(0, 0, 0, dp(12));
        root.addView(detailView);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);

        Button off = new Button(this);
        off.setText("立即关闭一次");
        off.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        final VehicleProperty vp = VehicleProperty.get();
                        final boolean ok = vp.write(false);
                        final String msg = ok ? "已发送关闭指令" : ("关闭失败：" + vp.lastError());
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                if (alive) {
                                    Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                                }
                            }
                        });
                    }
                });
            }
        });
        buttons.addView(off);

        Button refresh = new Button(this);
        refresh.setText("刷新状态");
        refresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refresh();
            }
        });
        buttons.addView(refresh);

        Button exit = new Button(this);
        exit.setText("退出");
        exit.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        buttons.addView(exit);

        root.addView(buttons, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return root;
    }

    private void refresh() {
        if (!alive) {
            return;
        }
        io.execute(new Runnable() {
            @Override
            public void run() {
                final VehicleProperty vp = VehicleProperty.get();
                final int state = vp.read();
                final String err = vp.lastError();

                final String stateText;
                switch (state) {
                    case VehicleProperty.ON:
                        stateText = "当前状态：开启";
                        break;
                    case VehicleProperty.OFF:
                        stateText = "当前状态：关闭";
                        break;
                    default:
                        stateText = "当前状态：读取失败（属性不可访问或不可用）";
                        break;
                }

                final long at = GuardService.sLastCheckAt;
                final String time = at > 0
                        ? DateFormat.format("HH:mm:ss", new Date(at)).toString()
                        : "—";

                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!alive) {
                            return;
                        }
                        statusView.setText(stateText + "　守护：" + (GuardService.sArmed ? "运行中" : "待机"));
                        detailView.setText("车辆属性：0x" + Integer.toHexString(VehicleProperty.PROP_PEDESTRIAN_WARNING)
                                + "（byte[]，1=开 / 2=关）"
                                + "\n守护服务：" + (GuardService.sArmed ? "运行中" : "待机")
                                + "　最近检测：" + time
                                + "\n最近错误：" + (err == null || err.isEmpty() ? "无" : err)
                                + "\n--- 诊断 ---\n" + vp.info()
                                + "\n（详细日志：adb logcat -s PwOff）");
                    }
                });
            }
        });
    }
}
