package com.zaka.familyauto;

import android.content.Context;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 软天空家族协议。
 *
 * 与 9.0.2 的差异：
 *  - 写接口带参数升级：被拒「缺少必传参数」时逐档补 os_info/device_id/platform 等；
 *  - unwrap 只对真正的密文串解密，避免把 data 对象当密文；
 *  - 登录态可热更新（setAuth），重登结果能传回去，不再每家族各登一次；
 *  - 每个方法都返回结构化结果，异常原因写进 msg 而不仅是类名。
 */
public class SsApi {

    static final String SECRET = "P.8CGq@Wr~Vs]!4!";
    private static final String HOST1 = "http://rtkapi.ruansky.net";
    private static final String HOST2 = "https://rtkapi2.ruansky.net";

    public static final int MAX_EXTRA = 3;

    public String uid;
    public String token;
    private final String deviceId;
    private final String deviceName;
    private final String apiLevel;
    private final String version;

    public SsApi(Context c) {
        Prefs p = Prefs.get(c);
        this.uid = p.uid();
        this.token = p.token();
        this.deviceId = p.str("device_id");
        this.deviceName = p.str("device_name");
        this.apiLevel = p.str("api_level", "29");
        this.version = p.version();
    }

    public void setAuth(String uid, String token) {
        this.uid = uid;
        this.token = token;
    }

    // ---------------- 基础 ----------------

    static String md5(String s) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                String h = Integer.toHexString(b & 0xff);
                if (h.length() == 1) sb.append('0');
                sb.append(h);
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    static String enc(String s) {
        if (s == null) return "";
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    /** 签名：剔除 key / msg3 / "$*$" 前缀后排序，md5(SECRET & sorted)。 */
    static String sign(List<String[]> kvs) {
        List<String> items = new ArrayList<String>();
        for (String[] kv : kvs) {
            String k = kv[0] == null ? "" : kv[0];
            if (k.startsWith("$*$") || "key".equals(k) || "msg3".equals(k)) continue;
            items.add(k + "=" + (kv[1] == null ? "" : kv[1]));
        }
        Collections.sort(items);
        StringBuilder sb = new StringBuilder(SECRET);
        for (String it : items) sb.append('&').append(it);
        return md5(sb.toString());
    }

    static String[] kv(String k, String v) {
        return new String[]{k, v == null ? "" : v};
    }

    static int code(JSONObject o) {
        if (o == null) return -1;
        Object v = o.opt("code");
        if (v == null) return -1;
        if (v instanceof Number) return ((Number) v).intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception e) {
            return -1;
        }
    }

    static boolean ok(JSONObject o) {
        int c = code(o);
        return c == 0 || c == 200;
    }

    static boolean needLogin(JSONObject o) {
        return code(o) == 2001;
    }

    /** 服务端说参数不全 —— 值得升档重试。 */
    static boolean missingParam(JSONObject o) {
        if (o == null) return false;
        String m = o.optString("msg", "");
        return m.contains("必传") || m.contains("缺少") || m.contains("参数");
    }

    static String errMsg(JSONObject o) {
        if (o == null) return "无响应";
        String m = o.optString("msg", "");
        if (m.length() == 0) m = o.optString("message", "");
        if (m.length() == 0) m = "code=" + o.opt("code");
        return m;
    }

    static JSONObject err(String msg) {
        try {
            return new JSONObject().put("code", -1).put("msg", msg);
        } catch (Exception e) {
            return null;
        }
    }

    static String str(JSONObject o, String k) {
        if (o == null || !o.has(k) || o.isNull(k)) return "";
        Object v = o.opt(k);
        if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (d == Math.floor(d)) return String.valueOf((long) d);
        }
        return String.valueOf(v);
    }

    // ---------------- 加解密 ----------------

    static String aesDecrypt(String data, String ivB64) {
        try {
            byte[] key = SECRET.getBytes("UTF-8");
            byte[] iv = key;
            if (ivB64 != null && ivB64.length() > 0) {
                byte[] raw = Base64.decode(ivB64, Base64.DEFAULT);
                if (raw.length >= 16) iv = raw;
            }
            Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            byte[] pt = c.doFinal(Base64.decode(data, Base64.DEFAULT));
            int n = pt.length;
            while (n > 0 && pt[n - 1] == 0) n--;
            return new String(pt, 0, n, "UTF-8");
        } catch (Exception e) {
            throw new RuntimeException("解密失败:" + e);
        }
    }

    /** 只有 data 是字符串且带 iv/validation 标记时才当密文解。 */
    static JSONObject unwrap(JSONObject resp) {
        if (resp == null) return err("无响应");
        Object data = resp.opt("data");
        boolean encrypted = (data instanceof String)
                && ((String) data).length() > 0
                && (resp.has("iv") || resp.has("validation") || !resp.has("code"));
        if (!encrypted) return resp;
        try {
            String plain = aesDecrypt((String) data, resp.optString("iv", ""));
            if (plain.trim().length() == 0) return resp;
            return new JSONObject(plain);
        } catch (Exception e) {
            return err("响应解密失败：" + e.getMessage());
        }
    }

    // ---------------- 传输 ----------------

    private static String readAll(InputStream in) {
        try {
            if (in == null) return "";
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static JSONObject parse(HttpURLConnection conn) {
        try {
            int http = conn.getResponseCode();
            String body = readAll(http >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (body.trim().length() == 0) return err("服务器返回空内容(HTTP " + http + ")");
            try {
                return new JSONObject(body);
            } catch (Exception e) {
                return err("返回格式异常(HTTP " + http + ")");
            }
        } catch (Exception e) {
            return err("网络异常：" + e);
        } finally {
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    private List<String[]> base() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(kv("channel", "rtk"));
        l.add(kv("version", version));
        l.add(kv("api_level", apiLevel));
        l.add(kv("phone_model", deviceName));
        return l;
    }

    /** 写接口的设备指纹档位。 */
    private List<String[]> extras(int level) {
        List<String[]> l = new ArrayList<String[]>();
        l.add(kv("os_info", "android_" + apiLevel));   // 原版每次写操作都带，保留
        if (level >= 1) l.add(kv("device_id", deviceId));
        if (level >= 2) l.add(kv("platform", "android"));
        if (level >= 3) l.add(kv("client", "android"));
        return l;
    }

    private static String q(List<String[]> l) {
        StringBuilder sb = new StringBuilder();
        for (String[] kv : l) {
            sb.append(kv[0]).append('=').append(enc(kv[1])).append('&');
        }
        return sb.toString();
    }

    private JSONObject get(String path, List<String[]> auth, List<String[]> extra) {
        try {
            List<String[]> signed = new ArrayList<String[]>(base());
            signed.addAll(auth);
            String sig = sign(signed);
            StringBuilder url = new StringBuilder(HOST2).append('/').append(path).append('?');
            if (extra != null) url.append(q(extra));
            url.append(q(signed));
            url.append("key=").append(sig);
            HttpURLConnection conn = (HttpURLConnection) new URL(url.toString()).openConnection();
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(25000);
            conn.setRequestProperty("User-Agent", "okhttp/3.12.0");
            return parse(conn);
        } catch (Exception e) {
            return err("网络异常：" + e);
        }
    }

    private JSONObject post(String path, List<String[]> signed, List<String[]> body, int level) {
        try {
            List<String[]> all = new ArrayList<String[]>(body == null ? signed : body);
            all.addAll(extras(level));
            String sig = sign(signed);
            StringBuilder form = new StringBuilder(q(all));
            form.append("key=").append(sig);
            byte[] payload = form.toString().getBytes("UTF-8");
            HttpURLConnection conn =
                    (HttpURLConnection) new URL(HOST2 + "/" + path).openConnection();
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(25000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("User-Agent", "okhttp/3.12.0");
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            conn.setFixedLengthStreamingMode(payload.length);
            OutputStream os = conn.getOutputStream();
            try {
                os.write(payload);
                os.flush();
            } finally {
                os.close();
            }
            return parse(conn);
        } catch (Exception e) {
            return err("网络异常：" + e);
        }
    }

    /** 写接口统一带升档重试。 */
    private JSONObject postRetry(String path, List<String[]> signed, List<String[]> body, int startLevel) {
        int level = Math.max(0, Math.min(startLevel, MAX_EXTRA));
        JSONObject last = null;
        for (int i = 0; i <= MAX_EXTRA; i++) {
            last = unwrap(post(path, signed, body, level));
            if (last == null) return err("无响应");
            if (!missingParam(last)) return last;
            if (level >= MAX_EXTRA) break;
            level++;
        }
        return last;
    }

    // ---------------- 端点 ----------------

    public JSONObject login(String user, String pwd) {
        List<String[]> auth = new ArrayList<String[]>();
        auth.add(kv("uname", user));
        auth.add(kv("upsw", md5(pwd)));
        auth.add(kv("device_id", deviceId));
        auth.add(kv("device_name", deviceName));
        List<String[]> extra = new ArrayList<String[]>();
        extra.add(kv("os_info", "android_" + apiLevel));
        try {
            String signedAll = sign(join(base(), auth));
            StringBuilder url = new StringBuilder(HOST1).append("/member/loginVerify?");
            url.append(q(extra)).append(q(join(base(), auth)));
            url.append("key=").append(signedAll);
            HttpURLConnection conn = (HttpURLConnection) new URL(url.toString()).openConnection();
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(25000);
            conn.setRequestProperty("User-Agent", "okhttp/3.12.0");
            return unwrap(parse(conn));
        } catch (Exception e) {
            return err("网络异常：" + e);
        }
    }

    private static List<String[]> join(List<String[]> a, List<String[]> b) {
        List<String[]> out = new ArrayList<String[]>(a);
        out.addAll(b);
        return out;
    }

    public JSONObject myFamily() {
        List<String[]> auth = new ArrayList<String[]>();
        auth.add(kv("uid", uid));
        auth.add(kv("token", token));
        List<String[]> extra = new ArrayList<String[]>();
        extra.add(kv("os_info", "android_" + apiLevel));
        extra.add(kv("page", "1"));
        return unwrap(get("family/my-family", auth, extra));
    }

    public JSONObject homePage(String fid) {
        List<String[]> auth = new ArrayList<String[]>();
        auth.add(kv("uid", uid));
        auth.add(kv("family_id", fid));
        auth.add(kv("token", token));
        List<String[]> extra = new ArrayList<String[]>();
        extra.add(kv("os_info", "android_" + apiLevel));
        return unwrap(get("family/home-page", auth, extra));
    }

    public JSONObject joinList(String fid, int page, int status) {
        List<String[]> auth = new ArrayList<String[]>();
        auth.add(kv("uid", uid));
        auth.add(kv("token", token));
        auth.add(kv("family_id", fid));
        List<String[]> extra = new ArrayList<String[]>();
        extra.add(kv("page", String.valueOf(page)));
        extra.add(kv("status", String.valueOf(status)));
        extra.add(kv("os_info", "android_" + apiLevel));
        return unwrap(get("family/join/user-list", auth, extra));
    }

    public JSONObject joinResult(String fid, String id, int status, int level) {
        List<String[]> signed = new ArrayList<String[]>();
        signed.add(kv("uid", uid));
        signed.add(kv("api_level", apiLevel));
        signed.add(kv("family_id", fid));
        signed.add(kv("channel", "rtk"));
        signed.add(kv("version", version));
        signed.add(kv("phone_model", deviceName));
        signed.add(kv("token", token));
        signed.add(kv("id", id));
        signed.add(kv("status", String.valueOf(status)));
        List<String[]> body = new ArrayList<String[]>(signed);
        body.add(kv("msg", ""));
        return postRetry("family/join/user-result", signed, body, level);
    }

    public JSONObject postCheckList(String fid, String mid, int page) {
        List<String[]> auth = new ArrayList<String[]>();
        auth.add(kv("uid", uid));
        auth.add(kv("token", token));
        auth.add(kv("family_id", fid));
        auth.add(kv("state3", "1"));
        auth.add(kv("mid", mid));
        List<String[]> extra = new ArrayList<String[]>();
        extra.add(kv("page", String.valueOf(page)));
        extra.add(kv("limit", "50"));
        extra.add(kv("os_info", "android_" + apiLevel));
        return unwrap(get("family/bbs/check/list", auth, extra));
    }

    public JSONObject postCheckOperate(String fid, String pid, String state3, String msg3, int level) {
        List<String[]> signed = new ArrayList<String[]>();
        signed.add(kv("uid", uid));
        signed.add(kv("api_level", apiLevel));
        signed.add(kv("family_id", fid));
        signed.add(kv("channel", "rtk"));
        signed.add(kv("version", version));
        signed.add(kv("phone_model", deviceName));
        signed.add(kv("token", token));
        signed.add(kv("state3", state3));
        signed.add(kv("pid", pid));
        List<String[]> body = new ArrayList<String[]>(signed);
        body.add(kv("msg3", msg3 == null ? "" : msg3));
        return postRetry("family/bbs/check/operate", signed, body, level);
    }

    // ---------------- 解析 ----------------

    public static class Fam {
        public String id = "";
        public String name = "";
        public String leaderId = "";
        public String role = "普通成员";
        public boolean canPost = false;
        public boolean canJoin = false;
        public final List<String> roles = new ArrayList<String>();
    }

    static String parseMid(JSONObject resp) {
        if (resp == null) return "";
        JSONObject data = resp.optJSONObject("data");
        if (data == null) return "";
        JSONObject module = data.optJSONObject("module_list");
        if (module == null) return "";
        return str(module, "id");
    }

    static List<JSONObject> parsePosts(JSONObject resp) {
        List<JSONObject> out = new ArrayList<JSONObject>();
        if (resp == null) return out;
        JSONArray arr = resp.optJSONArray("data");
        if (arr == null) {
            JSONObject data = resp.optJSONObject("data");
            if (data != null) arr = data.optJSONArray("list");
        }
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) out.add(o);
        }
        return out;
    }

    static List<Fam> parseFamilies(JSONObject resp, String myUid) {
        List<Fam> out = new ArrayList<Fam>();
        if (resp == null) return out;
        JSONArray arr = resp.optJSONArray("data");
        if (arr == null) {
            JSONObject data = resp.optJSONObject("data");
            if (data != null) arr = data.optJSONArray("list");
        }
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Fam f = new Fam();
            f.id = str(o, "family_id");
            if (f.id.length() == 0) f.id = str(o, "id");
            f.name = str(o, "family_name");
            JSONObject leader = o.optJSONObject("leader");
            if (leader != null) f.leaderId = str(leader, "id");
            JSONArray roles = o.optJSONArray("my_role");
            if (roles != null) {
                for (int j = 0; j < roles.length(); j++) {
                    JSONObject r = roles.optJSONObject(j);
                    if (r == null) continue;
                    String txt = str(r, "txt");
                    if (txt.length() > 0) f.roles.add(txt);
                }
            }
            boolean isLeader = myUid != null && myUid.length() > 0 && myUid.equals(f.leaderId);
            boolean vice = false;
            boolean mod = false;
            for (String r : f.roles) {
                if (r.contains("副族长")) vice = true;
                else if (r.contains("版主") || r.contains("UP审核")) mod = true;
            }
            if (isLeader) f.role = "族长";
            else if (vice) f.role = "副族长";
            else if (mod) f.role = "版主";
            else f.role = "普通成员";
            f.canPost = !"普通成员".equals(f.role);
            f.canJoin = "族长".equals(f.role) || "副族长".equals(f.role);
            if (f.id.length() > 0) out.add(f);
        }
        return out;
    }

    static String postId(JSONObject o) {
        String id = str(o, "id");
        if (id.length() == 0) id = str(o, "pid");
        if (id.length() == 0) id = str(o, "post_id");
        return id;
    }

    static String postText(JSONObject o) {
        StringBuilder sb = new StringBuilder();
        String title = str(o, "title");
        if (title.length() == 0) title = str(o, "subject");
        if (title.length() > 0) sb.append(title).append(' ');
        String content = str(o, "content");
        if (content.length() == 0) content = str(o, "body");
        sb.append(content);
        return sb.toString();
    }

    /** 递归找出所有像"入族申请"的对象。 */
    static void collectApplies(Object node, List<JSONObject> out) {
        if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) collectApplies(arr.opt(i), out);
            return;
        }
        if (!(node instanceof JSONObject)) return;
        JSONObject o = (JSONObject) node;
        boolean hasId = o.has("id") || o.has("apply_id");
        boolean hasUser = o.has("uid") || o.has("nickname") || o.has("nickName") || o.has("face");
        if (hasId && hasUser) {
            out.add(o);
            return;
        }
        Iterator<String> it = o.keys();
        while (it.hasNext()) {
            Object v = o.opt(it.next());
            if (v instanceof JSONObject || v instanceof JSONArray) collectApplies(v, out);
        }
    }

    // ---------------- 设备初始化 ----------------

    public static void initDevice(Context c, Prefs p) {
        if (p.str("device_id").length() == 0) {
            String id = "";
            try {
                id = android.provider.Settings.Secure.getString(
                        c.getContentResolver(), "android_id");
            } catch (Throwable ignored) {
            }
            if (id == null || id.length() == 0) id = "android" + System.currentTimeMillis();
            p.set("device_id", id);
        }
        if (p.str("device_name").length() == 0) {
            String brand = android.os.Build.BRAND == null ? "" : android.os.Build.BRAND;
            String model = android.os.Build.MODEL == null ? "" : android.os.Build.MODEL;
            String name = brand + "_" + model;
            if (name.trim().equals("_")) name = "android_phone";
            p.set("device_name", name);
        }
        String api = p.str("api_level");
        if (api.length() == 0 || "0".equals(api)) {
            p.set("api_level", String.valueOf(Math.max(android.os.Build.VERSION.SDK_INT, 29)));
        }
    }
}
