package com.zaka.rtk;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 配置与凭据存储。
 *
 * 与 1.0 的差异：
 *  - device_id 由 ANDROID_ID 派生（稳定），原版是随机 16 hex，清数据就换身份；
 *  - 账号密码改用 AndroidKeyStore 里的 AES/GCM 密钥加密后落盘，原版是明文；
 *  - 老版本明文 accounts 自动迁移并清除。
 */
public final class Store {

    private static final String PREF = "rkbot";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String ALIAS = "rkbot_creds_v1";
    private static final String TAG_PREFIX = "gcm1:";

    private Store() {
    }

    public static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static String str(Context c, String k, String def) {
        return sp(c).getString(k, def);
    }

    public static int num(Context c, String k, int def) {
        return sp(c).getInt(k, def);
    }

    public static boolean bool(Context c, String k, boolean def) {
        return sp(c).getBoolean(k, def);
    }

    public static String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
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

    /** 稳定的 16 位十六进制设备号。 */
    public static String deviceId(Context c) {
        String id = sp(c).getString("device_id", "");
        if (id == null || id.length() != 16) {
            String src;
            try {
                src = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ANDROID_ID);
            } catch (Throwable t) {
                src = null;
            }
            if (src == null || src.length() == 0) src = Build.FINGERPRINT + "|" + Build.SERIAL;
            String h = md5("rkbot|" + src);
            id = h.length() >= 16 ? h.substring(0, 16) : (h + "0000000000000000").substring(0, 16);
            sp(c).edit().putString("device_id", id).apply();
        }
        return id;
    }

    public static String deviceName() {
        String brand = Build.BRAND == null ? "Android" : Build.BRAND;
        String model = Build.MODEL == null ? "Phone" : Build.MODEL;
        return brand + "_" + model;
    }

    // ---------------- 账号表 ----------------

    public static JSONArray accounts(Context c) {
        String stored = sp(c).getString("accounts_enc", null);
        if (stored == null) {
            // 迁移 1.0 的明文 accounts
            String plain = sp(c).getString("accounts", null);
            if (plain != null) {
                String enc = encryptCreds(plain);
                if (enc != null) {
                    sp(c).edit().putString("accounts_enc", enc).remove("accounts").apply();
                    stored = enc;
                } else {
                    stored = plain;
                }
                Bus.log("· 已把旧版本明文账号迁移为加密存储");
            }
        }
        if (stored == null) return new JSONArray();
        try {
            String json = decryptCreds(stored);
            return new JSONArray(json == null || json.length() == 0 ? "[]" : json);
        } catch (Throwable t) {
            Bus.log("读账号失败：" + t);
            return new JSONArray();
        }
    }

    private static JSONArray safeArray(String s) {
        try {
            return new JSONArray(s);
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    public static void saveAccounts(Context c, JSONArray arr) {
        try {
            String enc = encryptCreds(arr.toString());
            if (enc == null) {
                sp(c).edit().putString("accounts", arr.toString()).remove("accounts_enc").apply();
                Bus.log("! 本机不支持硬件密钥库，账号退化为明文存储");
            } else {
                sp(c).edit().putString("accounts_enc", enc).apply();
            }
        } catch (Throwable t) {
            Bus.log("存账号失败：" + t);
        }
    }

    public static JSONObject findAccount(Context c, String phone) {
        JSONArray arr = accounts(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && phone.equals(o.optString("phone"))) return o;
        }
        return null;
    }

    public static void upsertAccount(Context c, String phone, String pwd, String uid, String token) {
        JSONArray old = accounts(c);
        JSONArray out = new JSONArray();
        boolean replaced = false;
        for (int i = 0; i < old.length(); i++) {
            JSONObject o = old.optJSONObject(i);
            if (o == null) continue;
            if (!phone.equals(o.optString("phone"))) {
                out.put(o);
                continue;
            }
            replaced = true;
            try {
                if (pwd != null) o.put("pwd", pwd);
                if (uid != null) o.put("uid", uid);
                if (token != null) o.put("token", token);
            } catch (Throwable ignored) {
            }
            out.put(o);
        }
        if (!replaced) {
            JSONObject o = new JSONObject();
            try {
                o.put("phone", phone);
                o.put("pwd", pwd == null ? "" : pwd);
                o.put("uid", uid == null ? "" : uid);
                o.put("token", token == null ? "" : token);
            } catch (Throwable ignored) {
            }
            out.put(o);
        }
        saveAccounts(c, out);
    }

    // ---------------- 凭据加解密 ----------------

    private static SecretKey credKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(KEYSTORE);
        ks.load(null);
        if (ks.containsAlias(ALIAS)) {
            KeyStore.Entry e = ks.getEntry(ALIAS, null);
            if (e instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) e).getSecretKey();
            }
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        kg.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }

    private static String encryptCreds(String plain) {
        if (Build.VERSION.SDK_INT < 23) return null;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, credKey());
            byte[] iv = c.getIV();
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] all = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, all, 0, iv.length);
            System.arraycopy(ct, 0, all, iv.length, ct.length);
            return TAG_PREFIX + Base64.encodeToString(all, Base64.NO_WRAP);
        } catch (Throwable t) {
            Bus.log("加密账号失败：" + t);
            return null;
        }
    }

    private static String decryptCreds(String stored) {
        if (stored.startsWith(TAG_PREFIX)) {
            try {
                byte[] all = Base64.decode(stored.substring(TAG_PREFIX.length()), Base64.NO_WRAP);
                byte[] iv = new byte[12];
                byte[] ct = new byte[all.length - 12];
                System.arraycopy(all, 0, iv, 0, 12);
                System.arraycopy(all, 12, ct, 0, ct.length);
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.DECRYPT_MODE, credKey(), new GCMParameterSpec(128, iv));
                return new String(c.doFinal(ct), StandardCharsets.UTF_8);
            } catch (Throwable t) {
                Bus.log("解密账号失败（密钥库被重置？需重新登录）：" + t);
                return "[]";
            }
        }
        return stored;
    }
}
