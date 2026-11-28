package com.zaka.rtk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * DeepSeek（OpenAI 兼容）调用。与 1.0 相比：多一次重试、失败原因写进日志。
 */
public class DeepSeek {

    private final String apiKey;
    private final String baseUrl;
    private final String model;
    private final String persona;

    public static final String DEFAULT_PERSONA =
            "你是一个普通网友，说话口语化、简短、接地气，喜欢用网络用语，不装不端着。";

    public DeepSeek(String key, String base, String model, String persona) {
        this.apiKey = key == null ? "" : key.trim();
        String b = base == null ? "" : base.trim();
        this.baseUrl = b.length() == 0 ? "https://api.deepseek.com" : b;
        String m = model == null ? "" : model.trim();
        this.model = m.length() == 0 ? "deepseek-chat" : m;
        String p = persona == null ? "" : persona.trim();
        this.persona = p.length() == 0 ? DEFAULT_PERSONA : p;
    }

    public String genPostComment(String title, String author) {
        return chat("你要在论坛帖子下面留一条评论。要求：\n"
                + "1. 只输出评论正文，不要引号、不要解释、不要署名；\n"
                + "2. 12~30个字，像真人随手打字，可以带一个表情或网络用语；\n"
                + "3. 贴合帖子标题内容，别应付；\n"
                + "4. 不要提自己是AI。\n\n"
                + "帖子标题：" + title + "\n发帖人：" + (author == null || author.length() == 0 ? "楼主" : author));
    }

    public String genReply(String title, String other) {
        return chat("论坛里有人回了你的评论。请回他一句。要求：\n"
                + "1. 只输出回复正文，不要引号、不要解释；\n"
                + "2. 10~25个字，语气自然口语化，可以带表情；\n"
                + "3. 承接对方说的话，别答非所问；\n"
                + "4. 不要提自己是AI。\n\n"
                + "帖子标题：" + title + "\n对方说：" + other);
    }

    /** 成功返回正文，失败返回 null 并写日志。 */
    /** 成功返回正文；失败返回 null，并把原因写进 err[0]。 */
    public String chat(String user) {
        String[] err = new String[1];
        String text = chatOnce(user, err);
        if (text != null) return text;
        Bus.log("! AI 调用失败：" + err[0] + "，2 秒后重试一次");
        try {
            Thread.sleep(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        err[0] = null;
        return chatOnce(user, err);
    }

    private String chatOnce(String user, String[] err) {
        HttpURLConnection conn = null;
        try {
            String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
            JSONArray messages = new JSONArray();
            JSONObject sys = new JSONObject();
            sys.put("role", "system");
            sys.put("content", persona);
            messages.put(sys);
            JSONObject usr = new JSONObject();
            usr.put("role", "user");
            usr.put("content", user);
            messages.put(usr);

            JSONObject body = new JSONObject();
            body.put("model", model);
            body.put("messages", messages);
            body.put("temperature", 0.7);
            body.put("max_tokens", 220);
            body.put("stream", false);

            conn = (HttpURLConnection) new URL(base + "/chat/completions").openConnection();
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(60000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            OutputStream os = conn.getOutputStream();
            try {
                os.write(body.toString().getBytes("UTF-8"));
                os.flush();
            } finally {
                os.close();
            }

            int code = conn.getResponseCode();
            String raw = readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (code != 200) {
                err[0] = "HTTP" + code + " " + cut(raw, 160);
                return null;
            }

            JSONObject o = new JSONObject(raw);
            JSONArray choices = o.optJSONArray("choices");
            if (choices == null || choices.length() == 0) {
                err[0] = "返回为空";
                return null;
            }
            JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
            String content = msg == null ? null : msg.optString("content", "");
            if (content == null || content.trim().length() == 0) {
                err[0] = "返回无内容";
                return null;
            }
            return content.trim();
        } catch (Throwable t) {
            err[0] = t.toString();
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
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

    private static String cut(String s, int n) {
        if (s == null) return "";
        s = s.replace("\n", " ").trim();
        return s.length() > n ? s.substring(0, n) + "…" : s;
    }
}
