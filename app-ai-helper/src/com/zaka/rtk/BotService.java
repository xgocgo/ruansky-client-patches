package com.zaka.rtk;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 后台主循环。
 *
 * 与 1.0 的差异：
 *  - 多账号并行（原版一条线程串行，账号多时一轮拖几十分钟）；
 *  - 去重表按「账号+板块+帖子」记录，原版 markDone 写 `|手机号:pid|` 而 isDone 查 `|pid|`，永不命中；
 *  - 追评时把真实帖子标题喂给模型，原版传的是字符串 "帖子"+pid；
 *  - 停止是强制中断，不用等一轮跑完；
 *  - 通知栏显示当前并行账号数。
 */
public class BotService extends Service {

    private static final String CHANNEL_ID = "rkbot";
    private static final int NOTIF_ID = 1;

    private volatile boolean stop = true;
    private Thread supervisor;
    private ExecutorService pool;
    private NotificationManager nm;
    private final Random rnd = new Random();

    // 去重/监视表：内存 LinkedHashSet，落盘时序列化成 JSON 数组
    private final LinkedHashSet<String> doneSet = new LinkedHashSet<String>();
    private final LinkedHashSet<String> repliedSet = new LinkedHashSet<String>();
    private JSONArray watchList = new JSONArray();
    private static final int DONE_CAP = 3000;
    private static final int WATCH_CAP = 20;

    @Override
    public void onCreate() {
        super.onCreate();
        Bus.init(this);
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        loadState();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            startForeground(NOTIF_ID, buildNotification("正在启动…"));
        } catch (Throwable t) {
            Bus.log("! 前台通知没起来（不影响运行）：" + t);
        }
        synchronized (this) {
            if (stop) {
                stop = false;
                Bus.running = true;
                supervisor = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        loop();
                    }
                }, "bot-loop");
                supervisor.start();
                Bus.log("== 任务启动 ==");
            }
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stop = true;
        Bus.running = false;
        if (pool != null) pool.shutdownNow();
        if (supervisor != null) supervisor.interrupt();
        saveState();
        Bus.log("== 任务停止 ==");
        super.onDestroy();
    }

    // ---------------- 主循环 ----------------

    private void loop() {
        while (!stop) {
            long t0 = System.currentTimeMillis();
            try {
                oneRound();
            } catch (Throwable t) {
                Bus.log("! 本轮出错：" + t);
            }
            int gap = Store.num(this, "gap", 60);
            if (gap < 15) gap = 15;
            long wait = gap * 1000L - (System.currentTimeMillis() - t0);
            if (wait < 1000L) wait = 1000L;
            notifyText("空闲，下轮 " + Math.max(1, wait / 1000) + " 秒后");
            sleepInterruptible(wait);
        }
        Bus.log("== 循环退出 ==");
    }

    private void oneRound() {
        JSONArray accounts = Store.accounts(this);
        if (accounts.length() == 0) {
            Bus.log("没有账号，先在界面里导入账号");
            return;
        }
        final DeepSeek ds = new DeepSeek(
                Store.str(this, "ds_key", ""),
                Store.str(this, "ds_base", "https://api.deepseek.com"),
                Store.str(this, "ds_model", "deepseek-chat"),
                Store.str(this, "ds_persona", DeepSeek.DEFAULT_PERSONA));

        final boolean autoComment = Store.bool(this, "auto_comment", true);
        final boolean autoReply = Store.bool(this, "auto_reply", true);

        int conc = Store.num(this, "conc", 3);
        if (conc < 1) conc = 1;
        if (conc > 8) conc = 8;
        conc = Math.min(conc, accounts.length());

        Bus.log("—— 本轮开始：账号 " + accounts.length() + " 个，并行 " + conc
                + " · 参数档位 " + paramLevel() + " · 发送结构 " + postMode()
                + (signAll() ? "(全量签名)" : ""));

        List<Future<?>> futures = new ArrayList<Future<?>>();
        pool = Executors.newFixedThreadPool(conc);
        try {
            for (int i = 0; i < accounts.length(); i++) {
                final JSONObject acc = accounts.optJSONObject(i);
                if (acc == null) continue;
                futures.add(pool.submit(new Runnable() {
                    @Override
                    public void run() {
                        runAccount(acc, ds, autoComment, autoReply);
                    }
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (Throwable t) {
                    if (stop) {
                        Bus.log("· 当前轮已中断");
                    } else {
                        Bus.log("! 账号任务异常退出：" + t);
                    }
                }
            }
        } finally {
            pool.shutdownNow();
            pool = null;
        }
        saveState();
        Bus.log("—— 本轮结束");
    }

    private void runAccount(JSONObject acc, DeepSeek ds, boolean autoComment, boolean autoReply) {
        String phone = acc.optString("phone", "");
        String pwd = acc.optString("pwd", "");
        if (phone.length() == 0) return;
        try {
            // 错开启动，别让所有账号同一秒打同一个接口
            sleepInterruptible(rnd.nextInt(4000) + 500L);
            if (stop) return;

            RkApi api = new RkApi(Store.deviceId(this), Store.deviceName());
            api.uid = acc.optString("uid", "");
            api.token = acc.optString("token", "");
            api.version = Store.str(this, "rk_version", "8740");

            if (!ensureLogin(api, phone, pwd)) return;
            if (stop) return;
            if (autoComment) doComment(api, phone, ds);
            if (stop) return;
            if (autoReply) doReplies(api, phone, ds);
        } catch (Throwable t) {
            if (!stop) Bus.log("[" + mask(phone) + "] 出错：" + t);
        }
    }

    /** 会话版本：+1 表示需要重新登录换 token（旧 token 缺 client_id 等标记）。 */
    private static final int AUTH_REV = 3;   // 3: 版本号抬到 8740，必须换新 token

    private boolean ensureLogin(RkApi api, String phone, String pwd) {
        boolean needFresh = Store.num(this, "auth_rev", 0) != AUTH_REV;
        if (!needFresh && api.uid != null && api.uid.length() > 0
                && api.token != null && api.token.length() > 0) {
            return true;
        }
        JSONObject r = api.login(phone, pwd);
        if (r == null) {
            Bus.log("[" + mask(phone) + "] 登录失败：网络不通或响应无法解析");
            return false;
        }
        if (r.optInt("code", -1) != 0) {
            Bus.log("[" + mask(phone) + "] 登录失败：" + r.optString("msg", "code=" + r.optInt("code")));
            return false;
        }
        Store.upsertAccount(this, phone, pwd, api.uid, api.token);
        Store.sp(this).edit().putInt("auth_rev", AUTH_REV).apply();
        Bus.log("[" + mask(phone) + "] 登录成功 uid=" + api.uid);
        return true;
    }

    private boolean relogin(RkApi api, String phone) {
        JSONObject acc = Store.findAccount(this, phone);
        if (acc == null) return false;
        String pwd = acc.optString("pwd", "");
        if (pwd.length() == 0) return false;
        api.uid = "";
        api.token = "";
        JSONObject r = api.login(phone, pwd);
        if (r == null || r.optInt("code", -1) != 0 || api.uid.length() == 0) return false;
        Store.upsertAccount(this, phone, pwd, api.uid, api.token);
        Bus.log("[" + mask(phone) + "] 已自动重新登录");
        return true;
    }

    // ---------------- 逛版评论 ----------------

    private void doComment(RkApi api, String phone, DeepSeek ds) {
        if (Store.str(this, "ds_key", "").trim().length() == 0) {
            Bus.log("没填 AI 的 API Key，跳过评论");
            return;
        }
        String mid = Store.str(this, "mid", "14");
        int perRound = Store.num(this, "per_round", 2);
        if (perRound < 1) perRound = 1;

        JSONObject r = api.posts(mid, 1, 12);
        if (r != null && r.optInt("code", -1) == 2001 && relogin(api, phone)) {
            r = api.posts(mid, 1, 12);
        }
        if (r == null) {
            Bus.log("[" + mask(phone) + "] 拿帖子失败：没响应");
            return;
        }
        if (r.optInt("code", -1) != 0) {
            Bus.log("[" + mask(phone) + "] 拿帖子失败：code=" + r.optInt("code", -1)
                    + " " + r.optString("msg", ""));
            return;
        }
        JSONArray list = r.optJSONArray("data");
        if (list == null || list.length() == 0) {
            Bus.log("[" + mask(phone) + "] 这个板块没有帖子");
            return;
        }

        int sent = 0;
        for (int i = 0; i < list.length() && !stop && sent < perRound; i++) {
            JSONObject post = list.optJSONObject(i);
            if (post == null) continue;
            String pid = post.optString("pid", "");
            if (pid.length() == 0) continue;
            if (doneSet.contains(doneKey(phone, mid, pid))) continue;

            String title = post.optString("title", "").trim();
            if (title.length() == 0) title = cut(post.optString("oldContent", ""), 30);
            if (title.length() == 0) continue;
            String author = post.optString("nickname", "楼主");
            String authorUid = post.optString("uid", "0");

            String ai = ds.genPostComment(title, author);
            if (ai == null) {
                Bus.log("[" + mask(phone) + "] AI 生成失败，跳过《" + cut(title, 16) + "》");
                continue;
            }
            String text = clean(ai);
            if (text.length() < 4) {
                Bus.log("[" + mask(phone) + "] AI 文本太短，跳过《" + cut(title, 16) + "》");
                continue;
            }

            JSONObject res = postComment(api, pid, mid, text, "0", "0", authorUid);
            if (res == null) {
                Bus.log("[" + mask(phone) + "] 评论失败：没响应");
                continue;
            }
            int code = res.optInt("code", -1);
            if (code == 2001 && relogin(api, phone)) {
                res = postComment(api, pid, mid, text, "0", "0", authorUid);
                code = res == null ? -1 : res.optInt("code", -1);
            }
            if (freqMsg(res)) {
                Bus.log("[" + mask(phone) + "] 服务端提示发布频繁，等 15 秒再试一次");
                sleepInterruptible(15000);
                if (stop) return;
                res = postComment(api, pid, mid, text, "0", "0", authorUid);
                code = res == null ? -1 : res.optInt("code", -1);
            }
            if (code != 0) {
                Bus.log("[" + mask(phone) + "] 评论被拒：" + (res == null ? "没响应"
                        : res.optString("msg", "code=" + code)));
                continue;
            }
            doneAdd(doneKey(phone, mid, pid));
            watch(phone, pid, mid, title);
            sent++;
            Bus.log("[" + mask(phone) + "] 评论成功《" + cut(title, 16) + "》：" + text);
            sleepInterruptible((rnd.nextInt(8) + 6) * 1000L);
        }
        if (sent == 0) Bus.log("[" + mask(phone) + "] 本轮没有可评论的新帖");
    }

    // ---------------- 有人回就追评 ----------------

    private void doReplies(RkApi api, String phone, DeepSeek ds) {
        if (Store.str(this, "ds_key", "").trim().length() == 0) return;
        JSONArray watches = new JSONArray();
        synchronized (watchList) {
            for (int i = 0; i < watchList.length(); i++) {
                JSONObject w = watchList.optJSONObject(i);
                if (w != null && phone.equals(w.optString("phone"))) watches.put(w);
            }
        }
        for (int w = 0; w < watches.length() && !stop; w++) {
            JSONObject item = watches.optJSONObject(w);
            if (item == null) continue;
            String pid = item.optString("pid", "");
            String mid = item.optString("mid", "14");
            String title = item.optString("title", "");
            if (pid.length() == 0) continue;

            JSONObject res;
            try {
                res = api.comments(pid, mid, 1, 30);
                if (res != null && res.optInt("code", -1) == 2001 && relogin(api, phone)) {
                    res = api.comments(pid, mid, 1, 30);
                }
            } catch (Throwable t) {
                Bus.log("[" + mask(phone) + "] 检查回复出错：" + t);
                continue;
            }
            if (res == null || res.optInt("code", -1) != 0) continue;
            JSONArray comments = pickArray(res);
            if (comments == null) continue;

            for (int c = 0; c < comments.length() && !stop; c++) {
                JSONObject cm = comments.optJSONObject(c);
                if (cm == null) continue;
                String cmtId = pick(cm, "cmtid", "cmt_id", "comment_id", "id", "cid");
                if (cmtId.length() == 0) continue;
                String authorUid = pick(cm, "uid");
                if (authorUid.length() == 0 || authorUid.equals(api.uid)) continue; // 跳过自己
                if (repliedSet.contains(replyKey(phone, pid, cmtId))) continue;

                String body = clean(pick(cm, "content", "text", "cmt_content"));
                if (body.length() == 0) continue;

                String ai = ds.genReply(title, body);
                if (ai == null) continue;
                String text = clean(ai);
                if (text.length() < 3) continue;

                String rootId = pick(cm, "root_cmt_id", "rootid", "root_id");
                JSONObject rr = postComment(api, pid, mid, text, rootId, cmtId, authorUid);
                if (freqMsg(rr)) {
                    Bus.log("[" + mask(phone) + "] 服务端提示发布频繁，等 15 秒再试一次");
                    sleepInterruptible(15000);
                    if (stop) return;
                    rr = postComment(api, pid, mid, text, rootId, cmtId, authorUid);
                }
                if (rr == null || rr.optInt("code", -1) != 0) {
                    Bus.log("[" + mask(phone) + "] 回复失败："
                            + (rr == null ? "没响应" : rr.optString("msg", "code=" + rr.optInt("code"))));
                    continue;
                }
                repliedAdd(replyKey(phone, pid, cmtId));
                Bus.log("[" + mask(phone) + "] 已回复 " + cut(body, 12) + " → " + text);
                sleepInterruptible((rnd.nextInt(6) + 6) * 1000L);
            }
        }
    }

    // ---------------- 写接口参数探测 ----------------

    private int paramLevel() {
        return Store.num(this, "rk_param_level", 0);
    }

    private boolean signAll() {
        return Store.bool(this, "rk_sign_all", false);
    }

    /** 写接口的请求结构（0=query+form，诊断命中后会改成别的）。 */
    private int postMode() {
        return Store.num(this, "rk_post_mode", 1);   // 1=body-only，对齐官方 Volley
    }

    private void saveProfile(int level, boolean all) {
        if (level == paramLevel() && all == signAll()) return;
        Store.sp(this).edit().putInt("rk_param_level", level)
                .putBoolean("rk_sign_all", all).apply();
        Bus.log("· 已记住可用参数档位 " + level + (all ? "（全量签名）" : ""));
    }

    /**
     * 发评论，遇「缺少必传参数」就逐档补设备字段并记住成功的那一档；
     * 档位用完再换全量签名重来。网络问题不折腾档位。
     */
    private JSONObject postComment(RkApi api, String pid, String mid, String text,
                                   String rootId, String replyId, String toUser) {
        int level = Math.min(paramLevel(), RkApi.MAX_EXTRA_LEVEL);
        boolean all = signAll();
        JSONObject last = null;
        boolean loggedMode = false;
        int guardMax = (RkApi.MAX_EXTRA_LEVEL + 1) * 2;
        for (int guard = 0; guard < guardMax; guard++) {
            String idv = Store.str(this, "rk_placeholder", "0");
            String root = rootId == null || rootId.length() == 0 || "0".equals(rootId) ? idv : rootId;
            String reply = replyId == null || replyId.length() == 0 || "0".equals(replyId) ? idv : replyId;
            String tou = toUser == null || toUser.length() == 0 ? idv : toUser;
            last = postMode() == 0
                    ? api.comment(pid, mid, text, root, reply, tou, level, all)
                    : api.commentVariant(pid, mid, text, postMode(), level, idv);
            if (last == null) return null;
            if (last.optInt("code", -1) == 0) {
                saveProfile(level, all);
                return last;
            }
            if (freqMsg(last)) return last;           // 发布频繁由上层等待重试
            boolean retryable = RkApi.missingParam(last)
                    || last.optInt("code", -1) == 400
                    || last.optString("msg", "").contains("密钥")
                    || last.optString("msg", "").contains("签名");
            if (!retryable) return last;
            if (level < RkApi.MAX_EXTRA_LEVEL) {
                level++;
            } else if (!all) {
                all = true;
                level = 0;
                if (!loggedMode) {
                    loggedMode = true;
                    Bus.log("· 换全量签名再试一遍");
                }
            } else {
                break;
            }
            sleepInterruptible(200);
            if (stop) break;
        }
        if (last != null) {
            String dump = cut(last.toString(), 300);
            Bus.log("· 服务端原话：" + dump);
            Bus.log("· 本次请求参数：" + RkApi.lastParamNames);
        }
        return last;
    }

    /** 服务端嫌发得太快。 */
    private static boolean freqMsg(JSONObject r) {
        if (r == null) return false;
        String m = r.optString("msg", "");
        return m.contains("频繁") || m.contains("太快") || m.contains("间隔") || m.contains("稍后");
    }

    // ---------------- 工具 ----------------

    private static JSONArray pickArray(JSONObject r) {
        Object data = r.opt("data");
        if (data instanceof JSONArray) return (JSONArray) data;
        if (data instanceof JSONObject) {
            JSONObject d = (JSONObject) data;
            String[] names = {"replyList", "comments", "items", "list", "top", "rows"};
            for (String n : names) {
                JSONArray a = d.optJSONArray(n);
                if (a != null) return a;
            }
        }
        return null;
    }

    private static String pick(JSONObject o, String... names) {
        for (String n : names) {
            String v = o.optString(n, "");
            if (v.length() > 0 && !"null".equals(v)) return v;
        }
        return "";
    }

    /** 去引号/换行，压成一行，最长 120 字。 */
    private static String clean(String s) {
        if (s == null) return "";
        String t = s.replace("\"", "").replace("“", "").replace("”", "")
                .replace("「", "").replace("」", "")
                .replace('\n', ' ').replace('\r', ' ').trim();
        while (t.contains("  ")) t = t.replace("  ", " ");
        if (t.contains("作为AI") || t.contains("作为一个AI") || t.contains("我是AI")) {
            return "";
        }
        if (t.length() > 120) t = t.substring(0, 120);
        return t;
    }

    private static String cut(String s, int n) {
        if (s == null) return "";
        String t = s.replace("\n", " ").trim();
        return t.length() > n ? t.substring(0, n) + "…" : t;
    }

    private static String mask(String phone) {
        if (phone != null && phone.length() >= 7) {
            return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
        }
        return "账号";
    }

    private static String doneKey(String phone, String mid, String pid) {
        return phone + "|" + mid + "|" + pid;
    }

    private static String replyKey(String phone, String pid, String cmtId) {
        return phone + "|" + pid + "|" + cmtId;
    }

    private void doneAdd(String key) {
        synchronized (doneSet) {
            doneSet.add(key);
            trim(doneSet, DONE_CAP);
        }
    }

    private void repliedAdd(String key) {
        synchronized (repliedSet) {
            repliedSet.add(key);
            trim(repliedSet, DONE_CAP);
        }
    }

    private static void trim(LinkedHashSet<String> set, int cap) {
        while (set.size() > cap) {
            Iterator<String> it = set.iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
    }

    private void watch(String phone, String pid, String mid, String title) {
        synchronized (watchList) {
            JSONArray out = new JSONArray();
            try {
                JSONObject me = new JSONObject();
                me.put("phone", phone);
                me.put("pid", pid);
                me.put("mid", mid);
                me.put("title", title == null ? "" : title);
                out.put(me);
            } catch (Throwable ignored) {
            }
            for (int i = 0; i < watchList.length() && out.length() < WATCH_CAP; i++) {
                JSONObject o = watchList.optJSONObject(i);
                if (o == null) continue;
                if (phone.equals(o.optString("phone")) && pid.equals(o.optString("pid"))) continue;
                out.put(o);
            }
            watchList = out;
        }
    }

    private void loadState() {
        doneSet.clear();
        repliedSet.clear();
        try {
            JSONArray a = new JSONArray(Store.str(this, "done_set", "[]"));
            for (int i = 0; i < a.length(); i++) doneSet.add(a.optString(i));
        } catch (Throwable ignored) {
        }
        try {
            JSONArray a = new JSONArray(Store.str(this, "replied_set", "[]"));
            for (int i = 0; i < a.length(); i++) repliedSet.add(a.optString(i));
        } catch (Throwable ignored) {
        }
        try {
            synchronized (watchList) {
                watchList = new JSONArray(Store.str(this, "watch_list", "[]"));
            }
        } catch (Throwable ignored) {
        }
    }

    private synchronized void saveState() {
        try {
            JSONArray a = new JSONArray();
            synchronized (doneSet) {
                for (String s : doneSet) a.put(s);
            }
            Store.sp(this).edit().putString("done_set", a.toString()).apply();
        } catch (Throwable ignored) {
        }
        try {
            JSONArray a = new JSONArray();
            synchronized (repliedSet) {
                for (String s : repliedSet) a.put(s);
            }
            Store.sp(this).edit().putString("replied_set", a.toString()).apply();
        } catch (Throwable ignored) {
        }
        try {
            synchronized (watchList) {
                Store.sp(this).edit().putString("watch_list", watchList.toString()).apply();
            }
        } catch (Throwable ignored) {
        }
    }

    private void sleepInterruptible(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (!stop && System.currentTimeMillis() < end) {
            try {
                Thread.sleep(Math.min(500L, Math.max(1L, end - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    // ---------------- 通知 ----------------

    private Notification buildNotification(String text) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "运行状态",
                    NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        int flags = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setContentTitle("软天空AI助手运行中")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .setContentIntent(pi);
        return b.build();
    }

    private void notifyText(String text) {
        try {
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
        } catch (Throwable ignored) {
        }
    }
}
