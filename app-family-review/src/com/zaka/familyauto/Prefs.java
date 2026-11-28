package com.zaka.familyauto;

import android.content.Context;
import android.content.SharedPreferences;

/** 配置存储（SharedPreferences "family_auto"）。 */
public final class Prefs {

    private static final int LOG_LINES = 200;
    private final SharedPreferences sp;

    private Prefs(Context c) {
        this.sp = c.getApplicationContext().getSharedPreferences("family_auto", Context.MODE_PRIVATE);
    }

    public static Prefs get(Context c) {
        return new Prefs(c);
    }

    public SharedPreferences raw() {
        return sp;
    }

    // ---------- 基础 ----------

    public String str(String k) {
        return str(k, "");
    }

    public String str(String k, String def) {
        String v = sp.getString(k, def);
        return v == null ? def : v;
    }

    public void set(String k, String v) {
        sp.edit().putString(k, v).apply();
    }

    public int num(String k, int def) {
        return sp.getInt(k, def);
    }

    public void setInt(String k, int v) {
        sp.edit().putInt(k, v).apply();
    }

    public boolean flag(String k, boolean def) {
        return sp.getBoolean(k, def);
    }

    public void setFlag(String k, boolean v) {
        sp.edit().putBoolean(k, v).apply();
    }

    // ---------- 账号 ----------

    public String user() {
        return str("user");
    }

    public String pass() {
        return str("pass");
    }

    public String uid() {
        return str("uid", "0");
    }

    public String token() {
        return str("token");
    }

    public boolean logged() {
        return token().length() > 0 && !"0".equals(uid());
    }

    public void saveLogin(String u, String p, String uid, String token) {
        sp.edit().putString("user", u).putString("pass", p)
                .putString("uid", uid).putString("token", token).apply();
    }

    public void saveAuth(String uid, String token) {
        sp.edit().putString("uid", uid).putString("token", token).apply();
    }

    public void logout() {
        sp.edit().putString("token", "").putString("uid", "0").apply();
    }

    // ---------- 任务 ----------

    public String keywords() {
        return str("keywords");
    }

    /** 关键词：统一小写、去重、按逗号/分号/空白切分。 */
    public String[] keywordList() {
        String raw = keywords().trim();
        if (raw.length() == 0) return new String[0];
        String[] parts = raw.split("[,，;；\\n\\r\\s]+");
        java.util.List<String> out = new java.util.ArrayList<String>();
        for (String p : parts) {
            String k = p.trim().toLowerCase();
            if (k.length() > 0 && !out.contains(k)) out.add(k);
        }
        return out.toArray(new String[0]);
    }

    public boolean postOn() {
        return flag("post_on", true);
    }

    public boolean joinOn() {
        return flag("join_on", true);
    }

    public int interval() {
        return Math.max(20, num("interval", 20));
    }

    /** 单轮单家族最多处理多少条入族申请（原版无上限）。 */
    public int maxJoin() {
        int v = num("max_join", 20);
        return v <= 0 ? 20 : Math.min(v, 200);
    }

    /** 审核取值互换：2↔3。服务端枚举方向与日志相反时勾上。 */
    public boolean swapState() {
        return flag("swap_state", false);
    }

    /** 客户端版本号，服务端抬版本时可改。 */
    public String version() {
        String v = str("version", "8740").trim();
        return v.length() == 0 ? "8740" : v;
    }

    // ---------- 家族 mid 缓存 ----------

    public String midOf(String fid) {
        return str("mid_" + fid);
    }

    public long midAt(String fid) {
        return num("midat_" + fid, 0) * 1000L;
    }

    public void setMid(String fid, String mid) {
        sp.edit().putString("mid_" + fid, mid)
                .putInt("midat_" + fid, (int) (System.currentTimeMillis() / 1000L)).apply();
    }

    public void clearMid(String fid) {
        sp.edit().remove("mid_" + fid).remove("midat_" + fid).apply();
    }

    public boolean midStale(String fid) {
        long at = midAt(fid);
        return at > 0 && (System.currentTimeMillis() - at) > 24L * 3600L * 1000L;
    }

    // ---------- 日志 ----------

    public String log() {
        return str("log");
    }

    /** 保留最近 LOG_LINES 行。 */
    public void addLog(String msg) {
        if (msg == null) return;
        String old = str("log");
        String[] lines = old.length() == 0 ? new String[0] : old.split("\n");
        StringBuilder sb = new StringBuilder();
        int start = lines.length <= LOG_LINES ? 0 : lines.length - LOG_LINES;
        for (int i = start; i < lines.length; i++) {
            if (lines[i].length() > 0) sb.append(lines[i]).append('\n');
        }
        sb.append(msg);
        set("log", sb.toString());
    }

    public void clearLog() {
        set("log", "");
    }
}
