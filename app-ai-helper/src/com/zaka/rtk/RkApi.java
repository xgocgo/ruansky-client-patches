package com.zaka.rtk;

import android.util.Base64;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSession;

/**
 * 软天空移动端协议（自 1.0 的 RkApi 还原）。
 *
 * 与 1.0 的差异：
 *  - 优先走 HTTPS，TLS 层失败再回退 http；主机名校验用本服务白名单（服务端给 rtkapi 发的是
 *    rtkapi2 的证书，链仍按系统 CA 校验，只是不因主机名不匹配而整条拒绝）；
 *  - 网络异常、5xx 各重试一次；
 *  - 每次调用返回是否成功由码判断，失败原因写日志，不再静默返回 null。
 */
public class RkApi {

    static final String SECRET = "P.8CGq@Wr~Vs]!4!";
    private static final byte[] KEY = SECRET.getBytes();

    /** v1：登录/会员/帖子列表。证书错配且 443 挂的是另一个站点，探明后直连 http。 */
    static final String API_V1 = "https://rtkapi.ruansky.net/";
    /** v2：详情/评论读写，正常 HTTPS。 */
    static final String API_V2 = "https://rtkapi2.ruansky.net/";

    /** 探测结果：v1 主机的 443 不可用，后续跳过 TLS 直接明文。 */
    private static volatile boolean v1_tls_unusable = false;

    private static final String[] ALLOWED_CERT_HOSTS = {
            "rtkapi.ruansky.net", "rtkapi2.ruansky.net", "ruansky.net", "*.ruansky.net"
    };

    private static final String[] COMMON_KEYS = {"channel", "version", "api_level", "phone_model"};

    /** 只接受「本服务自己的」证书；证书链本身依旧由系统 CA 校验。 */
    private static final HostnameVerifier VERIFIER = new HostnameVerifier() {
        @Override
        public boolean verify(String host, SSLSession session) {
            try {
                Certificate[] chain = session.getPeerCertificates();
                if (chain == null || chain.length == 0) return false;
                X509Certificate cert = (X509Certificate) chain[0];
                java.util.Collection<List<?>> san = cert.getSubjectAlternativeNames();
                if (san != null) {
                    for (List<?> e : san) {
                        if (e.size() < 2 || !(e.get(0) instanceof Integer)) continue;
                        if (((Integer) e.get(0)) != 2) continue;
                        Object v = e.get(1);
                        if (v == null) continue;
                        String dns = v.toString().toLowerCase();
                        for (String a : ALLOWED_CERT_HOSTS) {
                            if (a.equalsIgnoreCase(dns)) return true;
                            if (a.startsWith("*.") && dns.endsWith(a.substring(1))) return true;
                        }
                    }
                }
                String dn = cert.getSubjectDN().getName().toLowerCase();
                for (String a : ALLOWED_CERT_HOSTS) {
                    if (!a.startsWith("*.") && dn.contains(a)) return true;
                }
                return false;
            } catch (Throwable t) {
                return false;
            }
        }
    };

    public String uid = "";
    public String token = "";
    public String version = "8740";
    /** 服务端按 api_level 卡客户端，第三方统一填 36（真机 SDK 多少都一样）。 */
    public String apiLevel = "36";
    public String channel = "rtk";
    private final String deviceId;
    private final String deviceName;
    private final String osVersion;

    public RkApi(String deviceId, String deviceName) {
        this.deviceId = deviceId == null ? "" : deviceId;
        this.deviceName = deviceName == null ? "" : deviceName;
        this.osVersion = android.os.Build.VERSION.RELEASE == null
                ? "14" : android.os.Build.VERSION.RELEASE;
    }

    // ---------------- 协议底层 ----------------

    private LinkedHashMap<String, String> common() {
        LinkedHashMap<String, String> m = new LinkedHashMap<String, String>();
        m.put("channel", channel);
        m.put("version", version);
        m.put("api_level", apiLevel);
        m.put("phone_model", deviceName);
        return m;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static String buildQuery(Map<String, String> m) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : m.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
        }
        return sb.toString();
    }

    private static String md5(String s) {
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

    private static String signPairs(List<String> pairs) {
        List<String> sorted = new ArrayList<String>(pairs);
        Collections.sort(sorted);
        StringBuilder sb = new StringBuilder(SECRET);
        for (String p : sorted) sb.append('&').append(p);
        return md5(sb.toString());
    }

    private static String[] keys(String... extra) {
        String[] out = new String[COMMON_KEYS.length + extra.length];
        System.arraycopy(COMMON_KEYS, 0, out, 0, COMMON_KEYS.length);
        System.arraycopy(extra, 0, out, COMMON_KEYS.length, extra.length);
        return out;
    }

    /** 解密响应：{"data":b64,"iv":b64}，AES/CBC/NoPadding，尾部填充退化裁剪。 */
    static String decrypt(String payload) throws Exception {
        JSONObject o = new JSONObject(payload);
        byte[] ct = Base64.decode(o.getString("data"), Base64.DEFAULT);
        byte[] iv = Base64.decode(o.getString("iv"), Base64.DEFAULT);
        Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(KEY, "AES"), new IvParameterSpec(iv));
        String s = new String(c.doFinal(ct), "UTF-8");
        int n = s.length();
        while (n > 0) {
            char ch = s.charAt(n - 1);
            if (ch != 0 && ch != ' ' && ch != '\n' && ch != '\r' && ch != '\t') break;
            n--;
        }
        return s.substring(0, n);
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        try {
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
        } finally {
            r.close();
        }
        return sb.toString();
    }

    private static String httpOnce(String url, boolean post, String body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(25000);
            conn.setRequestProperty("User-Agent", "okhttp/3.12.0");
            conn.setRequestProperty("Accept", "*/*");
            if (conn instanceof HttpsURLConnection) {
                ((HttpsURLConnection) conn).setHostnameVerifier(VERIFIER);
            }
            if (post) {
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                OutputStream os = conn.getOutputStream();
                try {
                    os.write(body.getBytes("UTF-8"));
                    os.flush();
                } finally {
                    os.close();
                }
            }
            int code = conn.getResponseCode();
            return readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
        } finally {
            conn.disconnect();
        }
    }

    private static boolean looksHtml(String s) {
        if (s == null) return false;
        String t = s.trim();
        return t.startsWith("<");
    }

    /**
     * HTTPS 优先；TLS 谈不下来、或对端在 443 上回的是网页（v1 主机就是这种），
     * 记下结论并回退明文，之后不再重复试探。
     */
    private static String http(String url, boolean post, String body) throws Exception {
        if (!url.startsWith("https://")) {
            return httpOnce(url, post, body);
        }
        if (v1_tls_unusable && url.contains("rtkapi.ruansky.net")) {
            return httpOnce("http://" + url.substring(8), post, body);
        }
        try {
            String r = httpOnce(url, post, body);
            if (!looksHtml(r)) return r;
            Bus.log("! 该主机 https 返回网页而非接口，改走 http");
        } catch (javax.net.ssl.SSLException se) {
            Bus.log("! TLS 握手失败，改走 http：" + se.getClass().getSimpleName());
        }
        if (url.contains("rtkapi.ruansky.net")) v1_tls_unusable = true;
        return httpOnce("http://" + url.substring(8), post, body);
    }

    private static String httpRetry(String url, boolean post, String body) throws Exception {
        try {
            return http(url, post, body);
        } catch (Exception first) {
            Bus.log("! 请求失败，2 秒后重试：" + first);
            Thread.sleep(2000);
            return http(url, post, body);
        }
    }

    /**
     * 追加设备指纹档位。服务端给写接口加了必传字段后，靠它逐级补齐。
     * 档位只影响 POST（写操作），读接口保持原样。
     */
    /** 读系统属性（android.os.SystemProperties 是隐藏 API，用反射）。 */
    private static String prop(String key) {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method m = c.getMethod("get", String.class);
            Object v = m.invoke(null, key);
            return v == null ? "" : String.valueOf(v);
        } catch (Throwable t) {
            return "";
        }
    }

    /** 官方 os_info：V1__<ROM>__<版本>…，识别不到才 V1__unknown。 */
    public static String osInfoValue() {
        String inc = prop("ro.build.version.incremental");
        String miOs = prop("ro.mi.os.version.incremental");
        String miui = prop("ro.miui.ui.version.code");
        if (miOs.length() > 0) {
            return "V1__HyperOS__" + miOs + "__" + inc + "__" + miui;
        }
        if (miui.length() > 0) {
            return "V1__MIUI__" + miui + "__" + inc;
        }
        String hw = prop("hw_sc.build.platform.version");
        if (hw.length() > 0) return "V1__HarmonyOS__" + hw;
        String magic = prop("ro.build.version.magic");
        if (magic.length() > 0) return "V1__MagicOS__" + magic;
        String emui = prop("ro.build.version.emui");
        if (emui.length() > 0) return "V1__EmotionUI__" + emui;
        String color = prop("ro.build.version.opporom");
        if (color.length() > 0) return "V1__ColorOS__" + color;
        String oplus = prop("ro.build.version.oplusrom");
        if (oplus.length() > 0) return "V1__OPPOrom__" + oplus;
        String vivo = prop("ro.vivo.os.build.display.id");
        if (vivo.length() > 0) return "V1__FuntouchOS__" + vivo + "__" + prop("ro.vivo.os.version");
        String realme = prop("ro.build.version.realmeui");
        if (realme.length() > 0) return "V1__realmeUI__" + realme;
        String flyme = prop("ro.build.display.id");
        if (flyme.toLowerCase().contains("flyme")) return "V1__Flyme__" + flyme;
        return "V1__unknown";
    }

    private void addDeviceExtras(LinkedHashMap<String, String> m, int level, String mid) {
        if (level >= 1) m.put("os_info", "android_" + android.os.Build.VERSION.SDK_INT);
        if (level >= 2) m.put("family_id", "0");
        if (level >= 3) m.put("device_id", deviceId);
        if (level >= 4) m.put("platform", "android");
        if (level >= 5) m.put("client", "android");
        if (level >= 6) {
            m.put("img", "[]");
            m.put("at", "[]");
            m.put("type", "1");
            m.put("module_id", mid == null ? "" : mid);
        }
        if (level >= 7) {
            m.put("brand", android.os.Build.BRAND == null ? "" : android.os.Build.BRAND);
            m.put("model", android.os.Build.MODEL == null ? "" : android.os.Build.MODEL);
        }
        if (level >= 8) m.put("client_version", version);
        if (level >= 9) {
            m.put("check", "");
            m.put("from", "android");
        }
        if (level >= 10) {
            // 服务端认 $*$ 前缀（不参与签名）的写法，补两份
            m.put("$*$os_info", "android_" + android.os.Build.VERSION.SDK_INT);
            m.put("$*$device_id", deviceId);
            m.put("$*$family_id", "0");
        }
        if (level >= 11) {
            // 实测评论对象用的是 cmt_content / reply_id / root_reply_id 这套命名，补上旧名对照
            String c = m.get("content");
            m.put("cmt_content", c == null ? "" : c);
            String rc = m.get("reply_cmt_id");
            m.put("reply_id", rc == null ? "0" : rc);
            String rt = m.get("root_cmt_id");
            m.put("root_reply_id", rt == null ? "0" : rt);
        }
        if (level >= 12) {
            String pid = m.get("pid");
            m.put("post_id", pid == null ? "" : pid);
            m.put("mid_id", m.get("mid") == null ? "" : m.get("mid"));
        }
    }

    /** 最近一次请求实际发出的参数名（诊断用）。 */
    public static volatile String lastParamNames = "";

    /** 探测档位上限（0=原始参数集）。 */
    public static final int MAX_EXTRA_LEVEL = 12;

    private JSONObject request0(String base, String path, LinkedHashMap<String, String> params,
                                String[] signKeys, boolean post, int extraLevel, boolean signAll) {
        LinkedHashMap<String, String> merged = common();
        if (params != null) merged.putAll(params);
        if (post) merged.put("os_info", osInfoValue());   // 官方所有 POST 都带
        if (post && extraLevel > 0) addDeviceExtras(merged, extraLevel, merged.get("mid"));
        List<String> pairs = new ArrayList<String>();
        if (signAll) {
            for (String k : merged.keySet()) {
                if ("key".equals(k)) continue;
                String v = merged.get(k);
                pairs.add(k + "=" + (v == null ? "" : v));
            }
        } else {
            for (String k : signKeys) {
                String v = merged.get(k);
                pairs.add(k + "=" + (v == null ? "" : v));
            }
        }
        merged.put("key", signPairs(pairs));
        StringBuilder nameBuf = new StringBuilder();
        for (String k : merged.keySet()) {
            if (nameBuf.length() > 0) nameBuf.append(',');
            nameBuf.append(k);
        }
        lastParamNames = nameBuf.toString();
        String query = buildQuery(merged);
        String url = base + path + "?" + query;
        try {
            String raw = httpRetry(url, post, post ? query : null);
            if (raw == null || raw.trim().length() == 0) {
                Bus.log("! 空响应：" + path);
                return null;
            }
            return new JSONObject(decrypt(raw));
        } catch (Exception e) {
            Bus.log("! " + path + " 异常：" + e);
            return null;
        }
    }

    public JSONObject request(String base, String path, LinkedHashMap<String, String> params,
                              String[] signKeys, boolean post) {
        return request(base, path, params, signKeys, post, 0, false);
    }

    public JSONObject request(String base, String path, LinkedHashMap<String, String> params,
                              String[] signKeys, boolean post, int extraLevel, boolean signAll) {
        JSONObject r = request0(base, path, params, signKeys, post, extraLevel, signAll);
        if (r != null && r.optInt("code", -1) == 400 && r.optString("msg", "").contains("密钥")) {
            JSONObject again = request0(base, path, params, COMMON_KEYS, post, extraLevel, signAll);
            if (again != null && again.optInt("code", -1) != 400) return again;
        }
        return r;
    }

    /** 响应是否属于「参数不全」，属于就值得升档重试。 */
    public static boolean missingParam(JSONObject r) {
        if (r == null) return false;
        String m = r.optString("msg", "");
        return m.contains("必传") || m.contains("缺少") || m.contains("参数");
    }

    // ---------------- 端点 ----------------

    public JSONObject login(String uname, String upsw) {
        LinkedHashMap<String, String> p = new LinkedHashMap<String, String>();
        p.put("uname", uname);
        p.put("upsw", md5(upsw));
        p.put("device_id", deviceId);
        p.put("device_name", deviceName);
        p.put("client_id", "1");   // 官方 y.n() 常量，不参与签名
        JSONObject r = request(API_V1, "member/loginVerify", p,
                keys("uname", "upsw", "device_id", "device_name"), false);
        if (r != null && r.optInt("code", -1) == 0) {
            JSONObject data = r.optJSONObject("data");
            String u = find(data, "uid");
            String t = find(data, "token");
            if (u != null) uid = u;
            if (t != null) token = t;
        }
        return r;
    }

    private static String find(JSONObject o, String key) {
        if (o == null) return null;
        String direct = o.optString(key, "");
        if (direct.length() > 0 && !"null".equals(direct)) return direct;
        Iterator<String> it = o.keys();
        while (it.hasNext()) {
            JSONObject child = o.optJSONObject(it.next());
            if (child != null) {
                String r = find(child, key);
                if (r != null) return r;
            }
        }
        return null;
    }

    public JSONObject modules() {
        LinkedHashMap<String, String> p = new LinkedHashMap<String, String>();
        p.put("uid", uid);
        p.put("token", token);
        return request(API_V1, "members/modulesListForHome", p, COMMON_KEYS, false);
    }

    public JSONObject myPosts(int page) {
        LinkedHashMap<String, String> p = new LinkedHashMap<String, String>();
        p.put("uid", uid);
        p.put("token", token);
        p.put("page", String.valueOf(page));
        p.put("limit", "10");
        return request(API_V1, "members/myPosts", p, COMMON_KEYS, false);
    }

    public JSONObject posts(String mid, int page, int limit) {
        LinkedHashMap<String, String> p = new LinkedHashMap<String, String>();
        p.put("uid", uid);
        p.put("token", token);
        p.put("mid", mid);
        p.put("type", "0");
        p.put("tags", "");
        p.put("page", String.valueOf(page));
        p.put("limit", String.valueOf(limit));
        return request(API_V1, "members/postsList", p, COMMON_KEYS, false);
    }

    public JSONObject detail(String pid) {
        LinkedHashMap<String, String> p = new LinkedHashMap<String, String>();
        p.put("pid", pid);
        p.put("page", "1");
        p.put("limit", "10");
        p.put("order", "0");
        p.put("owner", "0");
        p.put("di", di());
        p.put("uid", uid);
        p.put("token", token);
        return request(API_V2, "bbs/detail", p, keys("pid", "di"), false);
    }

    public JSONObject comments(String pid, String mid, int page, int limit) {
        LinkedHashMap<String, String> p = new LinkedHashMap<String, String>();
        p.put("pid", pid);
        p.put("mid", mid);
        p.put("uid", uid);
        p.put("token", token);
        p.put("page", String.valueOf(page));
        p.put("limit", String.valueOf(limit));
        p.put("order", "2");
        p.put("owner", "0");
        return request(API_V2, "bbs/comment-list", p, keys("pid", "order"), false);
    }

    /** 发顶层评论。 */
    public JSONObject comment(String pid, String mid, String content) {
        return comment(pid, mid, content, "0", "0", "");
    }

    /** 发评论；带 root/reply 即楼中楼追评。 */
    public JSONObject comment(String pid, String mid, String content,
                              String rootCmtId, String replyCmtId, String toUser) {
        return comment(pid, mid, content, rootCmtId, replyCmtId, toUser, 0, false);
    }

    /** extraLevel/signAll 由调用方按探测结果传入。 */
    public JSONObject comment(String pid, String mid, String content,
                              String rootCmtId, String replyCmtId, String toUser,
                              int extraLevel, boolean signAll) {
        LinkedHashMap<String, String> p = new LinkedHashMap<String, String>();
        p.put("pid", pid);
        p.put("mid", mid);
        p.put("content", b64(content));
        p.put("display_mode", "2");
        p.put("root_cmt_id", rootCmtId == null ? "" : rootCmtId);
        p.put("reply_cmt_id", replyCmtId == null ? "" : replyCmtId);
        p.put("toUser", toUser == null ? "" : toUser);
        p.put("device_name", deviceName);
        p.put("os_version", osVersion);
        p.put("uid", uid);
        p.put("token", token);
        return request(API_V2, "bbs/posts/comment", p,
                keys("uid", "token", "display_mode", "pid"), true, extraLevel, signAll);
    }

    // ---------------- 请求结构变体（诊断用） ----------------

    /** 服务端按 base64 严格解码 content，明文会被判成"没传"。 */
    public static String b64(String text) {
        try {
            return android.util.Base64.encodeToString(
                    (text == null ? "" : text).getBytes("UTF-8"), android.util.Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    private LinkedHashMap<String, String> commentParams(String pid, String mid, String content,
                                                        String rootCmtId, String replyCmtId,
                                                        String toUser) {
        LinkedHashMap<String, String> p = new LinkedHashMap<String, String>();
        p.put("pid", pid);
        p.put("mid", mid);
        p.put("content", b64(content));
        p.put("display_mode", "2");
        p.put("root_cmt_id", rootCmtId == null ? "" : rootCmtId);
        p.put("reply_cmt_id", replyCmtId == null ? "" : replyCmtId);
        p.put("toUser", toUser == null ? "" : toUser);
        p.put("device_name", deviceName);
        p.put("os_version", osVersion);
        p.put("uid", uid);
        p.put("token", token);
        return p;
    }

    private LinkedHashMap<String, String> signed(LinkedHashMap<String, String> params,
                                                 String[] signKeys) {
        LinkedHashMap<String, String> merged = common();
        merged.putAll(params);
        List<String> pairs = new ArrayList<String>();
        for (String k : signKeys) {
            String v = merged.get(k);
            pairs.add(k + "=" + (v == null ? "" : v));
        }
        merged.put("key", signPairs(pairs));
        return merged;
    }

    private static String formOf(LinkedHashMap<String, String> m) {
        return buildQuery(m);
    }

    private static String multipartOf(LinkedHashMap<String, String> m, String boundary) {
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, String> e : m.entrySet()) {
            sb.append("--").append(boundary).append("\r\n");
            sb.append("Content-Disposition: form-data; name=\"").append(e.getKey()).append("\"\r\n\r\n");
            sb.append(e.getValue() == null ? "" : e.getValue()).append("\r\n");
        }
        sb.append("--").append(boundary).append("--\r\n");
        return sb.toString();
    }

    private JSONObject sendRaw(String url, String body, String contentType) {
        return sendRaw(url, body, contentType, false);
    }

    /** dalvikUa=true 时不设 UA，交给系统默认（官方 Volley 就是系统默认 UA）。 */
    private JSONObject sendRaw(String url, String body, String contentType, boolean dalvikUa) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(25000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            if (!dalvikUa) conn.setRequestProperty("User-Agent", "okhttp/3.12.0");
            if (contentType != null) conn.setRequestProperty("Content-Type", contentType);
            byte[] payload = body == null ? new byte[0] : body.getBytes("UTF-8");
            conn.setFixedLengthStreamingMode(payload.length);
            java.io.OutputStream os = conn.getOutputStream();
            try {
                if (payload.length > 0) os.write(payload);
                os.flush();
            } finally {
                os.close();
            }
            int http = conn.getResponseCode();
            String raw = readAll(http >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (raw == null || raw.trim().length() == 0) {
                Bus.log("· 空响应 HTTP " + http);
                return null;
            }
            return new JSONObject(decrypt(raw));
        } catch (Exception e) {
            Bus.log("· 请求异常：" + e);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 同一份参数用不同结构发一遍，定位服务端到底怎么取参：
     * 0=query+form body（现状） 1=仅 form body 2=仅 query（空 body）
     * 3=multipart body 4=仅 form body 且带 charset
     */
    public JSONObject commentVariant(String pid, String mid, String content, int variant, int level) {
        return commentVariant(pid, mid, content, variant, level, "0");
    }

    /** idv: root_cmt_id/reply_cmt_id/toUser 的占位值（"0" 会被 PHP empty() 判为未传）。 */
    public JSONObject commentVariant(String pid, String mid, String content,
                                     int variant, int level, String idv) {
        LinkedHashMap<String, String> p = commentParams(pid, mid, content, idv, idv, idv);
        p.put("os_info", osInfoValue());          // 官方 h$d.o() 每次都塞，且不参与签名
        if (level > 0) addDeviceExtras(p, level, mid);
        LinkedHashMap<String, String> full = new LinkedHashMap<String, String>(common());
        full.putAll(p);
        List<String> pairs = new ArrayList<String>();
        for (String k : keys("uid", "token", "display_mode", "pid")) {
            String v = full.get(k);
            pairs.add(k + "=" + (v == null ? "" : v));
        }
        full.put("key", signPairs(pairs));
        String query = formOf(full);
        String url = API_V2 + "bbs/posts/comment";
        String form = "application/x-www-form-urlencoded";
        switch (variant) {
            case 0:
                try {
                    return new JSONObject(decrypt(httpRetry(url + "?" + query, true, query)));
                } catch (Exception e) {
                    Bus.log("· 变体0异常：" + e);
                    return null;
                }
            case 1:
                return sendRaw(url, query, form);
            case 2:
                return sendRaw(url + "?" + query, "", form);
            case 3: {
                String boundary = "----rk" + System.currentTimeMillis();
                return sendRaw(url, multipartOf(full, boundary),
                        "multipart/form-data; boundary=" + boundary);
            }
            case 4:
                return sendRaw(url, query, form + "; charset=UTF-8");
            default:
                return null;
        }
    }

    /**
     * 完全照官方客户端的形态发一次：http://rtkapi2（服务端 data2）、body-only、
     * root/reply 用空串或 "0"、UA 用系统默认或 okhttp。
     */
    public JSONObject commentOfficial(String pid, String mid, String content,
                                      String idv, boolean dalvikUa, String osInfo) {
        return commentOfficial(pid, mid, content, idv, idv, dalvikUa, osInfo);
    }

    /** toUser 填楼主 uid（抓包里改版就是这么发的，空值会被服务端判为未传）。 */
    public JSONObject commentOfficial(String pid, String mid, String content, String idv,
                                      String toUser, boolean dalvikUa, String osInfo) {
        LinkedHashMap<String, String> p = commentParams(pid, mid, content, idv, idv, toUser);
        p.put("os_info", osInfo == null || osInfo.length() == 0 ? osInfoValue() : osInfo);
        LinkedHashMap<String, String> full = new LinkedHashMap<String, String>(common());
        full.putAll(p);
        List<String> pairs = new ArrayList<String>();
        for (String k : keys("uid", "token", "display_mode", "pid")) {
            String v = full.get(k);
            pairs.add(k + "=" + (v == null ? "" : v));
        }
        full.put("key", signPairs(pairs));
        return sendRaw("http://rtkapi2.ruansky.net/bbs/posts/comment",
                buildQuery(full), "application/x-www-form-urlencoded", dalvikUa);
    }

    /** device_id 混淆：每 8 字符反转。 */
    public String di() {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i + 8 <= deviceId.length()) {
            out.append(new StringBuilder(deviceId.substring(i, i + 8)).reverse());
            i += 8;
        }
        out.append(deviceId.substring(i));
        return out.toString();
    }

    /** 明文密码的 md5（登录用）。 */
    public static String pwdHash(String pwd) {
        return md5(pwd == null ? "" : pwd);
    }

    static List<String> asList(String[] a) {
        return Arrays.asList(a);
    }
}
