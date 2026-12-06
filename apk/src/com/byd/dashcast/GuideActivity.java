package com.byd.dashcast;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.method.ScrollingMovementMethod;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.byd.dashcast.adb.AdbBootstrap;
import com.byd.dashcast.adb.AdbClient;
import com.byd.dashcast.adb.AdbKeyStore;

/**
 * ADB 授权引导页。**只会在还没授权时出现一次**。
 *
 * 背景：投屏必须由 uid 2000 执行（普通应用 setLaunchDisplayId(2) 会被 AMS 拒绝，
 * 输入注入需要 INJECT_EVENTS），而拿到 uid 2000 的唯一合法途径是让 adbd 认我们。
 * 首次连接时车机会弹「允许 USB 调试吗」，用户点一次允许，我们的公钥就写进
 * /data/misc/adb/adb_keys —— 此后重启、重装都不丢，页面再也不会出现。
 *
 * 因此本页同时是"快速通道"：启动时先做一次极短的连通检查，
 *   - 已授权且代理已起  -> 立刻转到目标界面，肉眼看不到本页
 *   - 未授权 / 连不上    -> 才把引导内容显示出来
 *
 * 触发条件是**能力探测**而不是"首次运行"标记：万一授权真的丢了（车机恢复出厂、
 * 用户手动撤销），引导会自动回来，不会出现"标记说完成、实际连不上"的哑状态。
 */
public final class GuideActivity extends Activity {

    /** 快速通道：已就绪时跳到这里。 */
    private static final String EXTRA_NEXT = "com.byd.dashcast.extra.NEXT_ACTIVITY";
    /** 由调用方传入的已知失败状态名，避免引导页重复等待探测。 */
    public static final String EXTRA_INITIAL_STATE = "com.byd.dashcast.extra.INITIAL_STATE";

    private static final long FAST_PROBE_MS = 3000L;

    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextView status;
    private TextView detail;
    private Button authorize;
    private Button retry;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
        String initState = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_INITIAL_STATE);
        if (initState != null) {
            try {
                AdbClient.State s = AdbClient.State.valueOf(initState);
                if (s != AdbClient.State.READY) {
                    showGuideState(s);
                    return;
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        probeFast();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // ---- 快速通道 ----------------------------------------------------------

    private void probeFast() {
        setStatus(getString(R.string.guide_probing), "");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final AdbBootstrap.Result result =
                        AdbBootstrap.provision(GuideActivity.this, FAST_PROBE_MS, false);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        if (result.state == AdbClient.State.READY && result.isReady()) {
                            // 已就绪：不打扰用户，直接进目标界面。
                            goNext();
                            return;
                        }
                        showGuide(result);
                    }
                });
            }
        }, "dashcast-probe").start();
    }

    private void goNext() {
        Intent intent = getIntent();
        String next = intent == null ? null : intent.getStringExtra(EXTRA_NEXT);
        Intent target;
        if (next != null) {
            target = new Intent().setClassName(this, next);
        } else {
            target = new Intent(this, CastActivity.class);
        }
        target.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(target);
        finish();
    }

    // ---- 引导内容 ----------------------------------------------------------

    private void showGuide(AdbBootstrap.Result result) {
        showGuideState(result.state);
    }

    private void showGuideState(final AdbClient.State state) {
        switch (state) {
            case NEED_AUTHORIZATION:
                setStatus(getString(R.string.guide_need_auth_title),
                        getString(R.string.guide_need_auth_detail, AdbBootstrap.describe(this, state)));
                authorize.setEnabled(true);
                break;
            case UNREACHABLE:
                setStatus(getString(R.string.guide_unreachable_title),
                        getString(R.string.guide_unreachable_detail, AdbBootstrap.describe(this, state)));
                authorize.setEnabled(true);
                break;
            default:
                setStatus(getString(R.string.guide_failed_title),
                        getString(R.string.guide_failed_detail, AdbBootstrap.describe(this, state)));
                authorize.setEnabled(true);
                break;
        }
        loadFingerprintAsync();
    }

    private void loadFingerprintAsync() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final String fp = AdbKeyStore.loadOrCreate(GuideActivity.this).fingerprint();
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing() || isDestroyed()) {
                                return;
                            }
                            if (detail != null) {
                                String cur = detail.getText() == null ? "" : detail.getText().toString();
                                String fpLabel = getString(R.string.guide_fp_label);
                                if (!cur.contains(fpLabel)) {
                                    detail.setText(cur + "\n\n" + fpLabel + fp);
                                }
                            }
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        }, "dashcast-fp").start();
    }

    private void startAuthorize() {
        authorize.setEnabled(false);
        retry.setEnabled(false);
        setStatus(getString(R.string.guide_requesting_title),
                getString(R.string.guide_requesting_detail));
        new Thread(new Runnable() {
            @Override
            public void run() {
                final AdbBootstrap.Result result =
                        AdbBootstrap.provision(GuideActivity.this,
                                AdbBootstrap.TIMEOUT_GUIDED_MS, true);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        authorize.setEnabled(true);
                        retry.setEnabled(true);
                        if (result.state == AdbClient.State.READY && result.isReady()) {
                            setStatus(getString(R.string.guide_done_title),
                                    getString(R.string.guide_done_detail, result.message));
                            goNext();
                        } else if (result.state == AdbClient.State.READY) {
                            setStatus(getString(R.string.guide_not_ready_title), result.message);
                        } else {
                            showGuide(result);
                        }
                    }
                });
            }
        }, "dashcast-authorize").start();
    }

    // ---- 界面（用代码搭，避免为一个页面引入布局资源） ----------------------

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#101418"));
        int pad = dp(32);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText(R.string.guide_title);
        title.setTextColor(Color.WHITE);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f);
        root.addView(title);

        status = new TextView(this);
        status.setTextColor(Color.parseColor("#FFD54F"));
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sp.topMargin = dp(16);
        root.addView(status, sp);

        detail = new TextView(this);
        detail.setTextColor(Color.parseColor("#CFD8DC"));
        detail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        detail.setLineSpacing(0f, 1.35f);
        detail.setMovementMethod(new ScrollingMovementMethod());
        LinearLayout.LayoutParams dtp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        dtp.topMargin = dp(14);
        root.addView(detail, dtp);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.END);
        LinearLayout.LayoutParams bpRow = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bpRow.topMargin = dp(16);

        int btnPadH = dp(28);
        int btnPadV = dp(12);
        retry = new Button(this);
        retry.setText(R.string.guide_retry);
        retry.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        retry.setPadding(btnPadH, btnPadV, btnPadH, btnPadV);
        retry.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                probeFast();
            }
        });
        buttons.addView(retry);

        authorize = new Button(this);
        authorize.setText(R.string.guide_authorize);
        authorize.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        authorize.setPadding(btnPadH, btnPadV, btnPadH, btnPadV);
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ap.leftMargin = dp(16);
        authorize.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startAuthorize();
            }
        });
        buttons.addView(authorize, ap);

        root.addView(buttons, bpRow);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.parseColor("#101418"));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return scroll;
    }

    private void setStatus(String headline, String body) {
        if (status != null) {
            status.setText(headline);
        }
        if (detail != null) {
            detail.setText(body);
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
