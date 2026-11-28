package com.zaka.familyauto;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.text.method.ScrollingMovementMethod;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.List;

/**
 * 主界面。
 *
 * 与 9.0.2 的差异：通知权限申请、编辑内容在 onPause 落盘（不再被 onResume 覆盖）、
 * 日志自动滚到底、单一刷新循环（原来每按一次按钮多一条永久循环）、
 * 审核取值互换开关、单轮入族上限、客户端版本号可改、清缓存按钮。
 */
public class MainActivity extends Activity {

    private final Handler h = new Handler();
    private Prefs p;
    private boolean busy;
    private boolean looping;
    private String lastShown = "";

    private EditText etUser, etPass, etKeywords, etInterval, etMaxJoin, etVersion;
    private CheckBox cbPost, cbJoin, cbSwap;
    private TextView tvStatus, tvFamilies, tvLog;
    private ScrollView logBox;
    private Button btnLogin, btnScan, btnStart, btnStop, btnClear, btnWipe, btnCopy;

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            String log = p.log();
            String shown = log.length() == 0 ? "还没有记录" : log;
            if (!shown.equals(lastShown)) {
                lastShown = shown;
                tvLog.setText(shown);
                if (logBox != null) {
                    logBox.post(new Runnable() {
                        @Override
                        public void run() {
                            logBox.fullScroll(View.FOCUS_DOWN);
                        }
                    });
                }
            }
            if (AutoApproveService.running) {
                tvStatus.setText("自动审核中 · 间隔 " + p.interval() + " 秒");
            }
            h.postDelayed(this, 1500);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        p = Prefs.get(this);
        SsApi.initDevice(this, p);
        buildUi();
        fill();
        askNotificationPermission();
        startRefresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        showLoginState();
        startRefresh();
    }

    @Override
    protected void onPause() {
        super.onPause();
        saveInputs();              // 关键：先把正在编辑的内容落盘，再交给 fill 之外的逻辑
        stopRefresh();
    }

    @Override
    protected void onDestroy() {
        stopRefresh();
        super.onDestroy();
    }

    /** 只保留一条刷新循环，避免每按一次按钮就多一条。 */
    private void startRefresh() {
        if (looping) return;
        looping = true;
        h.post(refresh);
    }

    private void stopRefresh() {
        looping = false;
        h.removeCallbacks(refresh);
    }

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
    }

    // ---------------- UI ----------------

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private Button btn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(14);
        b.setAllCaps(false);
        return b;
    }

    private void addBtn(LinearLayout row, Button b) {
        LinearLayout.LayoutParams lp =
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = dp(4);
        row.addView(b, lp);
    }

    private EditText input(String hint, boolean password) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setTextSize(15);
        if (password) e.setInputType(0x81);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        e.setLayoutParams(lp);
        return e;
    }

    private TextView label(String text, String color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(12);
        t.setTextColor(Color.parseColor(color));
        t.setPadding(0, dp(10), 0, dp(2));
        return t;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setPadding(dp(16), dp(18), dp(16), dp(16));

        TextView title = new TextView(this);
        title.setText("家族自动审核 9.1");
        title.setTextSize(22);
        title.setTextColor(Color.BLACK);
        title.setGravity(android.view.Gravity.CENTER);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("全部家族自动识别 · 帖子默认通过 · 命中关键词不通过");
        sub.setTextSize(12);
        sub.setTextColor(Color.parseColor("#888888"));
        sub.setGravity(android.view.Gravity.CENTER);
        sub.setPadding(0, dp(4), 0, dp(10));
        root.addView(sub);

        etUser = input("软天空账号（手机号 / 账号）", false);
        root.addView(etUser);
        etPass = input("密码", true);
        root.addView(etPass);

        root.addView(label("拦截关键词（逗号或换行分隔，留空=全部通过）", "#666666"));
        etKeywords = new EditText(this);
        etKeywords.setHint("例如：广告, 加微信, 出售, 外挂");
        etKeywords.setTextSize(15);
        etKeywords.setMinLines(2);
        etKeywords.setMaxLines(4);
        etKeywords.setInputType(0x20001);
        etKeywords.setBackgroundColor(Color.parseColor("#F4F4F4"));
        etKeywords.setPadding(dp(8), dp(6), dp(8), dp(6));
        root.addView(etKeywords, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout row0 = new LinearLayout(this);
        row0.setOrientation(LinearLayout.HORIZONTAL);
        cbPost = new CheckBox(this);
        cbPost.setText("帖子审核");
        cbJoin = new CheckBox(this);
        cbJoin.setText("加入审核");
        row0.addView(cbPost);
        row0.addView(cbJoin);
        root.addView(row0);

        cbSwap = new CheckBox(this);
        cbSwap.setText("审核值互换（2↔3，发现通过/拒绝反了就勾）");
        cbSwap.setTextSize(12);
        root.addView(cbSwap);

        etInterval = input("检查间隔（秒，最小 20）", false);
        etInterval.setInputType(2);
        root.addView(etInterval);

        etMaxJoin = input("单轮最多通过多少条入族申请（默认 20）", false);
        etMaxJoin.setInputType(2);
        root.addView(etMaxJoin);

        etVersion = input("客户端版本号（默认 8740，服务端升级时改）", false);
        etVersion.setInputType(2);
        root.addView(etVersion);

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setPadding(0, dp(10), 0, 0);
        btnLogin = btn("登录");
        btnScan = btn("识别家族");
        addBtn(row1, btnLogin);
        addBtn(row1, btnScan);
        root.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setPadding(0, dp(6), 0, 0);
        btnStart = btn("开始自动审核");
        btnStop = btn("停止");
        addBtn(row2, btnStart);
        addBtn(row2, btnStop);
        root.addView(row2);

        btnWipe = btn("清家族缓存");
        LinearLayout.LayoutParams wipeLp = new LinearLayout.LayoutParams(-1, -2);
        wipeLp.topMargin = dp(6);
        root.addView(btnWipe, wipeLp);

        tvStatus = new TextView(this);
        tvStatus.setText("未登录");
        tvStatus.setTextSize(15);
        tvStatus.setTextColor(Color.parseColor("#333333"));
        tvStatus.setPadding(0, dp(10), 0, dp(2));
        root.addView(tvStatus);

        tvFamilies = new TextView(this);
        tvFamilies.setTextSize(12);
        tvFamilies.setTextColor(Color.parseColor("#666666"));
        tvFamilies.setPadding(0, 0, 0, dp(6));
        root.addView(tvFamilies);

        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        TextView logTitle = new TextView(this);
        logTitle.setText("运行记录");
        logTitle.setTextSize(15);
        logTitle.setTextColor(Color.parseColor("#666666"));
        logTitle.setSingleLine(true);
        row3.addView(logTitle, new LinearLayout.LayoutParams(0, -2, 1f));
        btnCopy = btn("复制");
        row3.addView(btnCopy);
        btnClear = btn("清空");
        row3.addView(btnClear);
        root.addView(row3);

        logBox = new ScrollView(this);
        logBox.setBackgroundColor(Color.parseColor("#F7F7F7"));
        logBox.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(200)));
        tvLog = new TextView(this);
        tvLog.setTextSize(12);
        tvLog.setTextColor(Color.parseColor("#333333"));
        tvLog.setPadding(dp(8), dp(8), dp(8), dp(8));
        tvLog.setText("还没有记录");
        tvLog.setTextIsSelectable(true);
        logBox.addView(tvLog);
        tvLog.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, android.view.MotionEvent e) {
                v.getParent().requestDisallowInterceptTouchEvent(true);
                return false;
            }
        });
        root.addView(logBox);

        TextView foot = new TextView(this);
        foot.setText("不改动官方客户端 · 掉线自动重登 · 只审核有权限的家族");
        foot.setTextSize(11);
        foot.setTextColor(Color.parseColor("#AAAAAA"));
        foot.setGravity(android.view.Gravity.CENTER);
        foot.setPadding(0, dp(10), 0, 0);
        root.addView(foot);

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);

        btnLogin.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doLogin();
            }
        });
        btnScan.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doScan();
            }
        });
        btnStart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startAuto();
            }
        });
        btnStop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopAuto();
            }
        });
        btnCopy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String text = p.log();
                if (text.length() == 0) {
                    Toast.makeText(MainActivity.this, "还没有记录", Toast.LENGTH_SHORT).show();
                    return;
                }
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                        getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("familyauto-log", text));
                Toast.makeText(MainActivity.this, "已复制", Toast.LENGTH_SHORT).show();
            }
        });
        btnClear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                p.clearLog();
                tvLog.setText("还没有记录");
            }
        });
        btnWipe.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                java.util.List<String> keys =
                        new java.util.ArrayList<String>(p.raw().getAll().keySet());
                android.content.SharedPreferences.Editor ed = p.raw().edit();
                for (String k : keys) {
                    if (k.startsWith("mid_") || k.startsWith("midat_")) ed.remove(k);
                }
                ed.apply();
                p.setInt("rk_param_level", 0);
                Toast.makeText(MainActivity.this, "家族缓存与参数档位已清", Toast.LENGTH_SHORT).show();
            }
        });
    }

    // ---------------- 配置 ----------------

    private void fill() {
        etUser.setText(p.user());
        etPass.setText(p.pass());
        etKeywords.setText(p.keywords());
        cbPost.setChecked(p.postOn());
        cbJoin.setChecked(p.joinOn());
        cbSwap.setChecked(p.swapState());
        etInterval.setText(String.valueOf(p.interval()));
        etMaxJoin.setText(String.valueOf(p.maxJoin()));
        etVersion.setText(p.version());
        showLoginState();
    }

    private void showLoginState() {
        if (!p.logged()) {
            tvStatus.setText("未登录");
        } else {
            tvStatus.setText("已登录 uid=" + p.uid() + " · 间隔 " + p.interval() + " 秒");
        }
    }

    private void saveInputs() {
        p.set("user", etUser.getText().toString().trim());
        p.set("pass", etPass.getText().toString().trim());
        p.set("keywords", etKeywords.getText().toString().trim());
        p.setFlag("post_on", cbPost.isChecked());
        p.setFlag("join_on", cbJoin.isChecked());
        p.setFlag("swap_state", cbSwap.isChecked());
        p.setInt("interval", Math.max(20, parseInt(etInterval.getText().toString(), 20)));
        p.setInt("max_join", Math.max(1, parseInt(etMaxJoin.getText().toString(), 20)));
        String v = etVersion.getText().toString().trim();
        p.set("version", v.length() == 0 ? "8740" : v);
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    // ---------------- 动作 ----------------

    private void doLogin() {
        if (busy) return;
        final String u = etUser.getText().toString().trim();
        final String pw = etPass.getText().toString().trim();
        if (u.length() == 0 || pw.length() == 0) {
            Toast.makeText(this, "账号密码都要填", Toast.LENGTH_SHORT).show();
            return;
        }
        saveInputs();
        busy = true;
        tvStatus.setText("登录中…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                String msg = "登录失败";
                boolean okLogin = false;
                try {
                    SsApi api = new SsApi(MainActivity.this);
                    JSONObject r = api.login(u, pw);
                    JSONObject data = r == null ? null : r.optJSONObject("data");
                    JSONObject src = data == null ? r : data;
                    String uid = src == null ? "" : SsApi.str(src, "uid");
                    String token = src == null ? "" : SsApi.str(src, "token");
                    if (r != null && SsApi.ok(r) && uid.length() > 0 && token.length() > 0) {
                        p.saveLogin(u, pw, uid, token);
                        api.setAuth(uid, token);
                        okLogin = true;
                        p.addLog("· 登录成功 uid=" + uid);
                        p.addLog("· 识别到 " + SsApi.parseFamilies(api.myFamily(), uid).size() + " 个家族");
                        msg = "登录成功";
                    } else {
                        p.addLog("✗ 登录失败：" + (r == null ? "无响应" : SsApi.errMsg(r)));
                    }
                } catch (Throwable t) {
                    p.addLog("✗ 登录异常：" + t);
                }
                final boolean okFinal = okLogin;
                final String msgFinal = msg;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        if (!okFinal) tvStatus.setText(p.logged() ? "已登录（本次登录失败）" : "未登录");
                        else {
                            showLoginState();
                            Toast.makeText(MainActivity.this, msgFinal, Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        }).start();
    }

    private void doScan() {
        if (busy) return;
        saveInputs();
        busy = true;
        tvStatus.setText("识别中…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                String status = "识别失败";
                StringBuilder body = new StringBuilder();
                try {
                    SsApi api = new SsApi(MainActivity.this);
                    JSONObject resp = api.myFamily();
                    if (SsApi.needLogin(resp)) {
                        // 用存着的账号自动重登一次
                        JSONObject r = api.login(p.user(), p.pass());
                        JSONObject data = r == null ? null : r.optJSONObject("data");
                        JSONObject src = data == null ? r : data;
                        if (r != null && SsApi.ok(r)) {
                            api.setAuth(SsApi.str(src, "uid"), SsApi.str(src, "token"));
                            p.saveLogin(p.user(), p.pass(),
                                    SsApi.str(src, "uid"), SsApi.str(src, "token"));
                            resp = api.myFamily();
                        }
                    }
                    List<SsApi.Fam> fams = SsApi.parseFamilies(resp, api.uid);
                    int perm = 0;
                    for (SsApi.Fam f : fams) {
                        if (f.canPost) perm++;
                        body.append(f.canPost ? "● " : "○ ")
                                .append(f.name.length() > 0 ? f.name : ("家族" + f.id))
                                .append("（").append(f.role).append("）\n");
                    }
                    if (!fams.isEmpty()) status = "识别到 " + fams.size() + " 个家族 · 有审核权限 " + perm + " 个";
                    else if (!SsApi.ok(resp)) status = "识别失败：" + SsApi.errMsg(resp);
                    else status = "没识别到家族";
                } catch (Throwable t) {
                    status = "识别异常：" + t;
                }
                final String statusFinal = status;
                final String bodyFinal = body.toString();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        busy = false;
                        tvStatus.setText(statusFinal);
                        tvFamilies.setText(bodyFinal);
                    }
                });
            }
        }).start();
    }

    private void startAuto() {
        saveInputs();
        if (!p.logged()) {
            Toast.makeText(this, "先登录账号", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!p.postOn() && !p.joinOn()) {
            Toast.makeText(this, "帖子审核和加入审核至少开一个", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Intent i = new Intent(this, AutoApproveService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
            tvStatus.setText("自动审核中 · 间隔 " + p.interval() + " 秒");
            Toast.makeText(this, "已开始", Toast.LENGTH_SHORT).show();
            startRefresh();
        } catch (Throwable t) {
            Toast.makeText(this, "启动失败：" + t, Toast.LENGTH_LONG).show();
        }
    }

    private void stopAuto() {
        saveInputs();
        AutoApproveService.stop(this);
        tvStatus.setText("已停止");
        Toast.makeText(this, "已停止", Toast.LENGTH_SHORT).show();
    }
}
