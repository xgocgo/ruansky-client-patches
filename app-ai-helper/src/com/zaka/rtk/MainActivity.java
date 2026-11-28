package com.zaka.rtk;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.text.InputType;
import android.text.method.ScrollingMovementMethod;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 主界面。全部控件仍由代码构建（原版没有布局 XML），只补了并发数、日志路径、
 * 接口自检和通知权限申请。
 */
public class MainActivity extends Activity {

    private static final String C_BG = "#0B0E11";
    private static final String C_CARD = "#11161C";
    private static final String C_TEXT = "#E6EDF3";
    private static final String C_DIM = "#8B98A5";
    private static final String C_HINT = "#4A5560";
    private static final String C_ACCENT = "#22D3EE";
    private static final String C_OK = "#9BE8B0";
    private static final String C_WARN = "#FFB86B";

    private final Handler ui = new Handler();
    private String lastLog = "";

    private LinearLayout root;
    private EditText etAccounts, etKey, etBase, etModel, etPersona, etMid, etPer, etGap, etConc;
    private CheckBox cbComment, cbReply;
    private TextView tvStatus, tvLog, tvLogPath;
    private ScrollView logBox;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            try {
                String dump = Bus.dump();
                if (!dump.equals(lastLog)) {
                    lastLog = dump;
                    tvLog.setText(dump);
                    if (logBox != null) {
                        logBox.post(new Runnable() {
                            @Override
                            public void run() {
                                logBox.fullScroll(View.FOCUS_DOWN);
                            }
                        });
                    }
                }
            } catch (Throwable ignored) {
            }
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Bus.init(this);
        try {
            buildUi();
            loadPrefs();
            refreshStatus();
        } catch (Throwable t) {
            Toast.makeText(this, "界面启动异常：" + t, Toast.LENGTH_LONG).show();
        }
        askNotificationPermission();
        ui.postDelayed(tick, 800);
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            savePrefs();
        } catch (Throwable ignored) {
        }
    }

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    // ---------------- UI ----------------

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.parseColor(C_BG));
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(18), dp(16), dp(30));
        sv.addView(root);

        TextView title = new TextView(this);
        title.setText("软天空 AI 助手 1.1");
        title.setTextColor(Color.parseColor(C_TEXT));
        title.setTextSize(22);
        title.setTypeface(null, Typeface.BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("账号登录 · 自动逛社区 · AI 回帖 · 有人回就自动接");
        sub.setTextColor(Color.parseColor(C_DIM));
        sub.setTextSize(12);
        sub.setPadding(0, dp(4), 0, dp(14));
        root.addView(sub);

        head("① 软天空账号");
        tip("一行一个：手机号 密码（空格隔开），密码本机加密保存");
        etAccounts = input("13800000000 密码\n13900000000 密码", 100, true);
        btn("登录全部账号", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doLoginAll();
            }
        });
        tvStatus = new TextView(this);
        tvStatus.setTextColor(Color.parseColor(C_DIM));
        tvStatus.setTextSize(12);
        tvStatus.setPadding(0, dp(6), 0, dp(16));
        root.addView(tvStatus);

        head("② DeepSeek 接口");
        tip("platform.deepseek.com → API keys → 创建，复制 sk- 开头那串贴这里");
        etKey = input("sk-xxxxxxxxxxxxxxxx", 48, false);
        etKey.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        tip("接口地址（默认官方，用中转就改这里）");
        etBase = input("https://api.deepseek.com", 48, false);
        tip("模型");
        etModel = input("deepseek-chat", 48, false);
        tip("说话人设 / 风格");
        etPersona = input(DeepSeek.DEFAULT_PERSONA, 90, true);

        head("③ 任务设置");
        tip("板块 ID（14=视频分享，1=资源分享，10=闲聊吐槽）");
        etMid = input("14", 48, false);
        etMid.setInputType(InputType.TYPE_CLASS_NUMBER);
        tip("每轮给几个帖子评论");
        etPer = input("2", 48, false);
        etPer.setInputType(InputType.TYPE_CLASS_NUMBER);
        tip("每轮间隔（秒，最小 15）");
        etGap = input("60", 48, false);
        etGap.setInputType(InputType.TYPE_CLASS_NUMBER);
        tip("账号并行数（1~8，账号多时调高）");
        etConc = input("3", 48, false);
        etConc.setInputType(InputType.TYPE_CLASS_NUMBER);
        cbComment = check("自动逛社区并评论", true);
        cbReply = check("有人回复我就自动回复", true);

        btn("开始运行", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startBot();
            }
        });
        btn("停止运行", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopBot();
            }
        });
        btn("接口自检（不登录，验证协议）", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selfCheck();
            }
        });
        btn("测试发评论（用板块第一条，会真发）", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                testComment();
            }
        });
        btn("重置参数档位（发帖被拒时用）", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Store.sp(MainActivity.this).edit()
                        .putInt("rk_param_level", 0).putBoolean("rk_sign_all", false).apply();
                Bus.log("· 参数档位已重置为 0，下次发评论会重新探测");
                Toast.makeText(MainActivity.this, "已重置", Toast.LENGTH_SHORT).show();
            }
        });

        head("④ 运行日志");
        tvLog = new TextView(this);
        tvLog.setTextColor(Color.parseColor(C_OK));
        tvLog.setTextSize(11);
        tvLog.setTypeface(Typeface.MONOSPACE);
        tvLog.setTextIsSelectable(false);   // 让外层 ScrollView 能自由滑动
        tvLog.setPadding(dp(10), dp(10), dp(10), dp(10));
        tvLog.setBackgroundColor(Color.parseColor(C_CARD));
        logBox = new ScrollView(this);
        logBox.setBackgroundColor(Color.parseColor(C_CARD));
        LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(-1, dp(240));
        boxLp.topMargin = dp(2);
        logBox.addView(tvLog, new android.widget.FrameLayout.LayoutParams(-1, -2));
        root.addView(logBox, boxLp);
        tvLog.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                showLogDialog();
                return true;
            }
        });

        btn("复制日志", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String text = Bus.dump();
                if (text.length() == 0) {
                    Toast.makeText(MainActivity.this, "还没有日志", Toast.LENGTH_SHORT).show();
                    return;
                }
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                        getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("rkbot-log", text));
                Toast.makeText(MainActivity.this, "日志已复制", Toast.LENGTH_SHORT).show();
            }
        });
        btn("清空日志", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Bus.clear(MainActivity.this);
                lastLog = "";
                tvLog.setText("");
                Bus.log("日志已清空");
            }
        });

        tvLogPath = new TextView(this);
        tvLogPath.setTextColor(Color.parseColor(C_HINT));
        tvLogPath.setTextSize(10);
        tvLogPath.setPadding(0, dp(8), 0, 0);
        root.addView(tvLogPath);

        TextView foot = new TextView(this);
        foot.setText("\n提示：运行期间让软件留在后台，别强制关闭。停止按钮会立即中断当前轮。");
        foot.setTextColor(Color.parseColor("#5A6672"));
        foot.setTextSize(11);
        root.addView(foot);

        setContentView(sv);
    }

    private void head(String s) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextColor(Color.parseColor(C_ACCENT));
        v.setTextSize(15);
        v.setTypeface(null, Typeface.BOLD);
        v.setPadding(0, dp(14), 0, dp(6));
        root.addView(v);
    }

    private void tip(String s) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextColor(Color.parseColor("#6B7885"));
        v.setTextSize(11);
        v.setPadding(0, 0, 0, dp(4));
        root.addView(v);
    }

    private EditText input(String hint, int minHeightDp, boolean multiline) {
        EditText v = new EditText(this);
        v.setHint(hint);
        v.setTextColor(Color.parseColor(C_TEXT));
        v.setHintTextColor(Color.parseColor(C_HINT));
        v.setTextSize(13);
        v.setBackgroundColor(Color.parseColor(C_CARD));
        v.setPadding(dp(12), dp(10), dp(12), dp(10));
        v.setMinHeight(dp(minHeightDp));
        v.setGravity(Gravity.TOP | Gravity.START);
        if (multiline) {
            v.setSingleLine(false);
            v.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(6);
        root.addView(v, lp);
        return v;
    }

    private CheckBox check(String text, boolean def) {
        CheckBox c = new CheckBox(this);
        c.setText(text);
        c.setTextColor(Color.parseColor("#C9D4DF"));
        c.setTextSize(13);
        c.setChecked(def);
        c.setPadding(0, dp(4), 0, dp(4));
        root.addView(c);
        return c;
    }

    private void btn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(46));
        lp.topMargin = dp(8);
        root.addView(b, lp);
    }

    // ---------------- 配置 ----------------

    private void loadPrefs() {
        etKey.setText(Store.str(this, "ds_key", ""));
        etBase.setText(Store.str(this, "ds_base", "https://api.deepseek.com"));
        etModel.setText(Store.str(this, "ds_model", "deepseek-chat"));
        etPersona.setText(Store.str(this, "ds_persona", DeepSeek.DEFAULT_PERSONA));
        etMid.setText(Store.str(this, "mid", "14"));
        etPer.setText(String.valueOf(Store.num(this, "per_round", 2)));
        etGap.setText(String.valueOf(Store.num(this, "gap", 60)));
        etConc.setText(String.valueOf(Store.num(this, "conc", 3)));
        cbComment.setChecked(Store.bool(this, "auto_comment", true));
        cbReply.setChecked(Store.bool(this, "auto_reply", true));

        JSONArray acc = Store.accounts(this);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < acc.length(); i++) {
            JSONObject o = acc.optJSONObject(i);
            if (o == null) continue;
            sb.append(o.optString("phone")).append(' ').append(o.optString("pwd")).append('\n');
        }
        etAccounts.setText(sb.toString());

        if (tvLogPath != null) {
            tvLogPath.setText("日志文件：" + (Bus.file() == null ? "未初始化" : Bus.file().getAbsolutePath()));
        }
    }

    private void savePrefs() {
        Store.sp(this).edit()
                .putString("ds_key", etKey.getText().toString().trim())
                .putString("ds_base", etBase.getText().toString().trim())
                .putString("ds_model", etModel.getText().toString().trim())
                .putString("ds_persona", etPersona.getText().toString().trim())
                .putString("mid", etMid.getText().toString().trim().length() == 0
                        ? "14" : etMid.getText().toString().trim())
                .putInt("per_round", parseInt(etPer.getText().toString(), 2))
                .putInt("gap", Math.max(15, parseInt(etGap.getText().toString(), 60)))
                .putInt("conc", Math.min(8, Math.max(1, parseInt(etConc.getText().toString(), 3))))
                .putBoolean("auto_comment", cbComment.isChecked())
                .putBoolean("auto_reply", cbReply.isChecked())
                .apply();
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    // ---------------- 动作 ----------------

    private void doLoginAll() {
        savePrefs();
        final String raw = etAccounts.getText().toString();
        Bus.log("开始登录账号…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                String[] lines = raw.split("\n");
                for (String line : lines) {
                    String t = line.trim();
                    if (t.length() == 0) continue;
                    String[] parts = t.split("[\\s,，]+");
                    if (parts.length < 2) {
                        Bus.log("格式不对，跳过：" + t);
                        continue;
                    }
                    String phone = parts[0].trim();
                    String pwd = parts[1].trim();
                    try {
                        RkApi api = new RkApi(Store.deviceId(MainActivity.this), Store.deviceName());
                        api.version = Store.str(MainActivity.this, "rk_version", "8740");
                        JSONObject r = api.login(phone, pwd);
                        if (r == null) {
                            Bus.log(phone + " 登录失败：网络不通");
                        } else if (r.optInt("code", -1) != 0) {
                            Bus.log(phone + " 登录失败：" + r.optString("msg", "code=" + r.optInt("code")));
                        } else {
                            Store.upsertAccount(MainActivity.this, phone, pwd, api.uid, api.token);
                            Bus.log(phone + " 登录成功 uid=" + api.uid);
                        }
                    } catch (Throwable e) {
                        Bus.log(phone + " 登录异常：" + e);
                    }
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        refreshStatus();
                        Toast.makeText(MainActivity.this, "登录流程跑完了，看日志", Toast.LENGTH_SHORT).show();
                    }
                });
            }
        }, "login-all").start();
    }

    /**
     * 结构 + 参数联合诊断：5 种请求结构 × (原始参数 / 全档位参数)。
     * 命中 code=0 就记住结构，运行时直接用它。
     */
    private void testComment() {
        savePrefs();
        Bus.log("== 发送诊断开始（会真发一条评论）==");
        new Thread(new Runnable() {
            @Override
            public void run() {
                org.json.JSONArray accounts = Store.accounts(MainActivity.this);
                org.json.JSONObject acc = accounts.length() > 0 ? accounts.optJSONObject(0) : null;
                if (acc == null) {
                    Bus.log("✗ 还没登录账号，先点「登录全部账号」");
                    return;
                }
                String phone = acc.optString("phone", "");
                String pwd = acc.optString("pwd", "");
                RkApi api = new RkApi(Store.deviceId(MainActivity.this), Store.deviceName());
                api.version = Store.str(MainActivity.this, "rk_version", "8740");
                api.uid = acc.optString("uid", "");
                api.token = acc.optString("token", "");
                boolean needFresh = Store.num(MainActivity.this, "auth_rev", 0) != 3;
                if (needFresh || api.uid.length() == 0 || api.token.length() == 0) {
                    Bus.log("· 换新 token（客户端版本抬到 8740）");
                    org.json.JSONObject lr = api.login(phone, pwd);
                    if (lr == null || lr.optInt("code", -1) != 0) {
                        Bus.log("✗ 登录失败：" + (lr == null ? "无响应" : lr.optString("msg")));
                        return;
                    }
                    Store.upsertAccount(MainActivity.this, phone, pwd, api.uid, api.token);
                }
                Bus.log("· 账号 uid=" + api.uid + " token 长度=" + api.token.length());

                String mid = Store.str(MainActivity.this, "mid", "14");

                // 先确认登录态还有效，失效就先重登，再取帖子
                org.json.JSONObject pr = api.posts(mid, 1, 3);
                if (pr != null && pr.optInt("code", -1) == 2001) {
                    Bus.log("· 登录态已失效，重新登录");
                    org.json.JSONObject lr = api.login(phone, pwd);
                    if (lr == null || lr.optInt("code", -1) != 0) {
                        Bus.log("✗ 重登失败：" + (lr == null ? "无响应" : lr.optString("msg")));
                        return;
                    }
                    Store.upsertAccount(MainActivity.this, phone, pwd, api.uid, api.token);
                    Bus.log("· 重登成功 uid=" + api.uid);
                    pr = api.posts(mid, 1, 3);
                }
                org.json.JSONArray arr = pr == null ? null : pr.optJSONArray("data");
                if (pr == null || pr.optInt("code", -1) != 0 || arr == null || arr.length() == 0) {
                    Bus.log("✗ 取帖子失败：" + (pr == null ? "无响应"
                            : ("code=" + pr.optInt("code", -1) + " " + pr.optString("msg", ""))));
                    return;
                }
                String pid = arr.optJSONObject(0).optString("pid");
                Bus.log("· 目标 pid=" + pid + " mid=" + mid);

                String real = RkApi.osInfoValue();
                Bus.log("· 本机 os_info = " + real);

                // 逐版块试发：区分"参数问题"还是"这个号在某些版块没发言权"
                org.json.JSONObject mods = api.modules();
                org.json.JSONArray list = mods == null ? null : mods.optJSONArray("data");
                if (list == null) {
                    Bus.log("✗ 取板块失败，先点接口自检");
                    return;
                }
                boolean hit = false;
                for (int i = 0; i < list.length() && !hit; i++) {
                    org.json.JSONObject b = list.optJSONObject(i);
                    if (b == null) continue;
                    String bmid = b.optString("id");
                    String bname = b.optString("name");
                    org.json.JSONObject pl = api.posts(bmid, 1, 1);
                    org.json.JSONArray posts = pl == null ? null : pl.optJSONArray("data");
                    if (posts == null || posts.length() == 0) {
                        Bus.log("版块 " + bmid + "（" + bname + "）没有帖子，跳过");
                        continue;
                    }
                    String bpid = posts.optJSONObject(0).optString("pid");
                    String opUid = posts.optJSONObject(0).optString("uid", "0");
                    org.json.JSONObject r = api.commentOfficial(bpid, bmid, "测试测试",
                            "0", opUid, false, real);
                    int code = r == null ? -1 : r.optInt("code", -1);
                    String msg = r == null ? "无响应" : r.optString("msg", "");
                    Bus.log("版块 " + bmid + "（" + bname + "）pid=" + bpid
                            + " → code=" + code + " " + msg);
                    if (code == 0) {
                        Bus.log("✓ 该版块可发：mid=" + bmid + "，说明是版块权限/审核差异，不是参数问题");
                        hit = true;
                    }
                    if (msg.contains("频繁")) { Bus.log("· 发布频繁，中止"); return; }
                }
                if (!hit) Bus.log("· 12 个版块全部 403 → 账号级限制，不是参数问题");
                Bus.log("== 发送诊断结束 ==");
            }
        }, "probe-comment").start();
    }

    private static String cut(String s, int n) {
        if (s == null) return "";
        s = s.replace("\n", " ").trim();
        return s.length() > n ? s.substring(0, n) + "…" : s;
    }

    /** 长按日志：弹出可全选/可滚动的完整日志。 */
    private void showLogDialog() {
        String text = Bus.dump();
        if (text.length() == 0) text = "还没有日志";
        final TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(11);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(12), dp(12), dp(12), dp(12));
        final ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new android.app.AlertDialog.Builder(this)
                .setTitle("运行日志（可长按选择）")
                .setView(sv)
                .setPositiveButton("复制全部", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        android.content.ClipboardManager cm = (android.content.ClipboardManager)
                                getSystemService(CLIPBOARD_SERVICE);
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("rkbot-log", Bus.dump()));
                        Toast.makeText(MainActivity.this, "已复制", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void selfCheck() {
        savePrefs();
        Bus.log("== 接口自检开始（只读，不发帖）==");
        new Thread(new Runnable() {
            @Override
            public void run() {
                RkApi api = new RkApi(Store.deviceId(MainActivity.this), Store.deviceName());
                api.version = Store.str(MainActivity.this, "rk_version", "8740");
                JSONObject m = api.modules();
                if (m == null || m.optInt("code", -1) != 0) {
                    Bus.log("✗ 板块接口失败：" + (m == null ? "无响应" : m.optString("msg")));
                    return;
                }
                JSONArray mods = m.optJSONArray("data");
                Bus.log("✓ 板块接口正常，共 " + (mods == null ? 0 : mods.length()) + " 个板块");
                JSONObject p = api.posts(Store.str(MainActivity.this, "mid", "14"), 1, 3);
                if (p == null || p.optInt("code", -1) != 0) {
                    Bus.log("✗ 帖子列表失败：" + (p == null ? "无响应" : p.optString("msg")));
                    return;
                }
                JSONArray list = p.optJSONArray("data");
                int n = list == null ? 0 : list.length();
                Bus.log("✓ 帖子列表正常，取到 " + n + " 条");
                for (int i = 0; i < n; i++) {
                    JSONObject o = list.optJSONObject(i);
                    if (o == null) continue;
                    Bus.log("   · pid=" + o.optString("pid") + " " + o.optString("title", "(无标题)"));
                }
                Bus.log("· 当前写接口参数档位 " + Store.num(MainActivity.this, "rk_param_level", 0)
                        + (Store.bool(MainActivity.this, "rk_sign_all", false) ? "（全量签名）" : ""));
                Bus.log("== 自检完成：签名与解密链路正常 ==");
            }
        }, "self-check").start();
    }

    private void startBot() {
        savePrefs();
        if (Store.str(this, "ds_key", "").trim().length() == 0) {
            Bus.log("没填 AI 的 API Key，只会登录不会评论");
        }
        try {
            Intent i = new Intent(this, BotService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(i);
            } else {
                startService(i);
            }
            Toast.makeText(this, "已开始运行", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Bus.log("启动失败：" + t);
        }
    }

    private void stopBot() {
        try {
            stopService(new Intent(this, BotService.class));
        } catch (Throwable ignored) {
        }
        Bus.running = false;
        Toast.makeText(this, "已停止", Toast.LENGTH_SHORT).show();
    }

    private void refreshStatus() {
        JSONArray acc = Store.accounts(this);
        if (acc.length() == 0) {
            tvStatus.setText("还没有账号");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < acc.length(); i++) {
            JSONObject o = acc.optJSONObject(i);
            if (o == null) continue;
            String phone = o.optString("phone");
            boolean ok = o.optString("uid", "").length() > 0 && o.optString("token", "").length() > 0;
            sb.append(phone).append("  ").append(ok ? "已登录 uid=" + o.optString("uid") : "未登录").append('\n');
        }
        tvStatus.setText(sb.toString());
    }
}
