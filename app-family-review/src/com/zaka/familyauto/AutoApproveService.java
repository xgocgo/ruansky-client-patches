package com.zaka.familyauto;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 家族自动审核服务。
 *
 * 与 9.0.2 的差异：
 *  - 家族缓存随每次启动清零，换账号不再沿用上一份清单；
 *  - mid 缓存 24 小时过期、取不到就清掉，不会永久卡死；
 *  - 重登结果写回同一个实例，不会每个家族各登一次；
 *  - 审核取值可互换（服务端枚举方向与预期相反时勾上）；
 *  - 单轮入族通过数量有上限，不再把待审队列一口气全放；
 *  - 写接口遇「缺少必传参数」自动升档补设备字段；
 *  - 异常记完整消息，不再只有类名。
 */
public class AutoApproveService extends Service {

    private static final String CHANNEL = "auto_approve";
    private static final int NOTI_ID = 1001;

    public static volatile boolean running = false;

    private Prefs p;
    private SsApi api;
    private ScheduledExecutorService exec;
    private ScheduledFuture<?> task;

    private int postOk, postNo, joinOk, failCount;
    private long lastIdle;
    private final Set<String> skipLogged = new HashSet<String>();
    private List<SsApi.Fam> cachedFams;
    private long famFetchedAt;

    @Override
    public void onCreate() {
        super.onCreate();
        p = Prefs.get(this);
        createChannel();
        SsApi.initDevice(this, p);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            startForeground(NOTI_ID, noti("准备中"));
        } catch (Throwable t) {
            p.addLog("! 前台通知没起来（不影响运行）：" + t);
        }
        if (exec == null || exec.isShutdown()) {
            exec = Executors.newSingleThreadScheduledExecutor();
        }
        if (task != null) task.cancel(false);
        running = true;
        p.setFlag("auto_on", true);

        // 每次启动都重新认识家族与 mid，避免沿用上一次（或上一个账号）的缓存
        postOk = postNo = joinOk = failCount = 0;
        skipLogged.clear();
        cachedFams = null;
        famFetchedAt = 0;

        int gap = p.interval();
        p.addLog("· 自动审核已启动 · 间隔 " + gap + " 秒 · 帖子审核" + (p.postOn() ? "开" : "关")
                + " · 加入审核" + (p.joinOn() ? "开" : "关"));
        task = exec.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                try {
                    tick();
                } catch (Throwable t) {
                    failCount++;
                    p.addLog("✗ 巡检异常（已继续下一轮）：" + t);
                }
            }
        }, 0, gap, TimeUnit.SECONDS);
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (task != null) task.cancel(true);
        if (exec != null) exec.shutdownNow();
        p.setFlag("auto_on", false);
        p.addLog("· 自动审核已停止");
        super.onDestroy();
    }

    static void stop(android.content.Context c) {
        c.stopService(new Intent(c, AutoApproveService.class));
        Prefs.get(c).setFlag("auto_on", false);
    }

    // ---------------- 主流程 ----------------

    private synchronized void tick() {
        if (!running) return;
        api = new SsApi(this);

        if (!p.logged() && !relogin()) {
            p.addLog("✗ 未登录：请回 App 填写账号密码后点登录");
            updateNoti("未登录");
            return;
        }

        boolean needFetch = cachedFams == null
                || (System.currentTimeMillis() - famFetchedAt) >= 300000L;
        if (needFetch) {
            JSONObject resp = api.myFamily();
            if (SsApi.needLogin(resp)) {
                if (!relogin()) {
                    p.addLog("✗ 登录已失效，自动登录失败：" + SsApi.errMsg(resp));
                    updateNoti("登录已失效");
                    return;
                }
                resp = api.myFamily();
            }
            if (!SsApi.ok(resp)) {
                p.addLog("✗ 取家族列表失败：" + SsApi.errMsg(resp));
                updateNoti("取家族列表失败");
                return;
            }
            cachedFams = SsApi.parseFamilies(resp, api.uid);
            famFetchedAt = System.currentTimeMillis();
        }

        if (cachedFams.isEmpty()) {
            long now = System.currentTimeMillis();
            if (now - lastIdle > 300000L) {
                lastIdle = now;
                p.addLog("· 账号未加入任何家族，或服务端没返回家族");
            }
            updateNoti("没有可审核的家族");
            return;
        }

        int withPerm = 0;
        int processed = 0;
        for (SsApi.Fam fam : cachedFams) {
            if (!running) break;
            String label = fam.name.length() > 0 ? fam.name : ("家族" + fam.id);
            if (!fam.canPost) {
                if (skipLogged.add(fam.id)) {
                    p.addLog("· " + label + "（" + fam.role + "）无审核权限，跳过");
                }
                continue;
            }
            withPerm++;

            String mid = midFor(fam, label);
            if (p.postOn()) processed += doPosts(fam, label, mid);
            if (p.joinOn() && fam.canJoin) doJoins(fam, label);
            sleep(800);
        }

        String summary = "巡检 " + cachedFams.size() + " 个家族/" + withPerm + " 个有权限 · 帖子过"
                + postOk + " 拒" + postNo + " · 加入过" + joinOk + " · 失败" + failCount;
        if (processed > 0) p.addLog("· " + summary);
        updateNoti(summary);
    }

    /** 取家族板块 mid：缓存 24 小时，取不到就清掉下次重试。 */
    private String midFor(SsApi.Fam fam, String label) {
        String mid = p.midOf(fam.id);
        if (mid.length() > 0 && !p.midStale(fam.id)) return mid;
        JSONObject resp = api.homePage(fam.id);
        if (SsApi.needLogin(resp) && relogin()) resp = api.homePage(fam.id);
        String fresh = SsApi.parseMid(resp);
        if (fresh.length() == 0) {
            p.clearMid(fam.id);
            p.addLog("· " + label + " 没取到 mid：" + SsApi.errMsg(resp));
            return mid; // 还有旧值就先用着
        }
        p.setMid(fam.id, fresh);
        return fresh;
    }

    /** 帖子审核：命中关键词拒绝，其余通过。返回处理条数。 */
    private int doPosts(SsApi.Fam fam, String label, String mid) {
        if (mid == null || mid.length() == 0) return 0;
        JSONObject resp = api.postCheckList(fam.id, mid, 1);
        if (SsApi.needLogin(resp) && relogin()) resp = api.postCheckList(fam.id, mid, 1);
        if (!SsApi.ok(resp)) {
            p.addLog("✗ " + label + " 帖子列表失败：" + SsApi.errMsg(resp));
            return 0;
        }
        List<JSONObject> posts = SsApi.parsePosts(resp);
        if (posts.isEmpty()) return 0;

        p.addLog("· " + label + " 待审帖子 " + posts.size() + " 条");
        String[] keywords = p.keywordList();
        boolean swap = p.swapState();
        int limit = Math.min(posts.size(), 30);
        int done = 0;

        for (int i = 0; i < limit; i++) {
            if (!running) break;
            try {
                JSONObject post = posts.get(i);
                String pid = SsApi.postId(post);
                if (pid.length() == 0) continue;
                String hit = matchKeyword(SsApi.postText(post), keywords);
                boolean pass = hit == null;
                if (swap) pass = !pass;
                // 服务端枚举：3=通过，2=不通过（开源实现 settings.toml 里写死确认）
                String state3 = pass ? "3" : "2";

                JSONObject r = api.postCheckOperate(fam.id, pid, state3, "",
                        p.num("rk_param_level", 0));
                if (SsApi.needLogin(r) && relogin()) {
                    r = api.postCheckOperate(fam.id, pid, state3, "", p.num("rk_param_level", 0));
                }
                rememberLevel(r);
                if (!SsApi.ok(r)) {
                    failCount++;
                    p.addLog("✗ " + label + " 帖子#" + pid + " 提交失败：" + SsApi.errMsg(r));
                } else {
                    done++;
                    if (pass) {
                        postOk++;
                        p.addLog("✓ " + label + " 帖子#" + pid + " 已通过" + (hit == null ? "" : "（命中「" + hit + "」但已互换）"));
                    } else {
                        postNo++;
                        p.addLog("✗ " + label + " 帖子#" + pid + " 不通过（关键词：" + (hit == null ? "互换模式" : hit) + "）");
                    }
                }
                sleep(700);
            } catch (Throwable t) {
                failCount++;
                p.addLog("✗ " + label + " 帖子审核异常：" + t);
            }
        }
        return done;
    }

    /** 入族申请：单轮上限，避免把整个待审队列一次放完。 */
    private void doJoins(SsApi.Fam fam, String label) {
        JSONObject resp;
        try {
            resp = api.joinList(fam.id, 1, 1);
        } catch (Throwable t) {
            p.addLog("✗ " + label + " 加入审核异常：" + t);
            return;
        }
        if (SsApi.needLogin(resp) && relogin()) resp = api.joinList(fam.id, 1, 1);
        if (!SsApi.ok(resp)) {
            p.addLog("✗ " + label + " 申请列表失败：" + SsApi.errMsg(resp));
            return;
        }
        List<JSONObject> applies = new ArrayList<JSONObject>();
        SsApi.collectApplies(resp.opt("data"), applies);
        if (applies.isEmpty()) return;

        int cap = p.maxJoin();
        int handled = 0;
        for (JSONObject apply : applies) {
            if (!running || handled >= cap) break;
            String id = SsApi.str(apply, "id");
            if (id.length() == 0) id = SsApi.str(apply, "apply_id");
            if (id.length() == 0) continue;
            String who = SsApi.str(apply, "nickname");
            if (who.length() == 0) who = "用户" + SsApi.str(apply, "uid");
            String applyUid = SsApi.str(apply, "uid");
            if (applyUid.length() > 0 && applyUid.equals(api.uid)) continue; // 别审自己

            JSONObject r = api.joinResult(fam.id, id, 3, p.num("rk_param_level", 0));
            if (SsApi.needLogin(r) && relogin()) {
                r = api.joinResult(fam.id, id, 3, p.num("rk_param_level", 0));
            }
            rememberLevel(r);
            if (!SsApi.ok(r)) {
                failCount++;
                p.addLog("✗ " + label + " 通过失败：" + who + " · " + SsApi.errMsg(r));
            } else {
                joinOk++;
                handled++;
                p.addLog("✓ " + label + " 已通过加入：" + who);
            }
            sleep(700);
        }
        if (applies.size() > cap) {
            p.addLog("· " + label + " 还有 " + (applies.size() - cap) + " 条申请留到下一轮");
        }
    }

    /** 「缺少必传参数」时把升档结果记下来，后续直接用。 */
    private void rememberLevel(JSONObject resp) {
        if (resp == null) return;
        if (SsApi.ok(resp)) return;
        if (!SsApi.missingParam(resp)) return;
        int lv = Math.min(p.num("rk_param_level", 0) + 1, SsApi.MAX_EXTRA);
        p.setInt("rk_param_level", lv);
        p.addLog("· 服务端要求更多参数，档位升到 " + lv);
    }

    private boolean relogin() {
        String user = p.user();
        String pass = p.pass();
        if (user.length() == 0 || pass.length() == 0) return false;
        if (api == null) api = new SsApi(this);
        JSONObject r = api.login(user, pass);
        if (!SsApi.ok(r)) {
            p.addLog("✗ 自动登录失败：" + SsApi.errMsg(r));
            return false;
        }
        JSONObject data = r.optJSONObject("data");
        if (data != null) r = data;
        String uid = SsApi.str(r, "uid");
        String token = SsApi.str(r, "token");
        if (uid.length() == 0 || token.length() == 0) {
            p.addLog("✗ 登录返回缺少凭证");
            return false;
        }
        p.saveLogin(user, pass, uid, token);
        api.setAuth(uid, token);
        p.addLog("· 已重新登录：" + uid);
        return true;
    }

    private String matchKeyword(String text, String[] keywords) {
        if (text == null || keywords == null || keywords.length == 0) return null;
        String lower = text.toLowerCase();
        for (String k : keywords) {
            if (k.length() > 0 && lower.contains(k)) return k;
        }
        return null;
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------- 通知 ----------------

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL, "家族自动审核",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification noti(String text) {
        Intent open = new Intent(this, MainActivity.class);
        int flags = Build.VERSION.SDK_INT >= 23
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setContentTitle("家族自动审核").setContentText(text)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(pi).setOngoing(true);
        return b.build();
    }

    private void updateNoti(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(NOTI_ID, noti(text));
        } catch (Throwable ignored) {
        }
    }
}
