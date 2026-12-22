package com.musejasp.yunplayer;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.HashSet;
import java.util.Set;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Authorization 用 Android Keystore 的 AES-GCM 密钥加密后存本地，不上传任何服务器。 */
public class AuthStore {
    private static final String PREFS = "yunplayer";
    private static final String KEY_ALIAS = "yunplayer_auth_key";

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static void saveAuthorization(Context ctx, String authorization) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
            byte[] iv = cipher.getIV();
            byte[] encrypted = cipher.doFinal(authorization.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            prefs(ctx).edit()
                    .putString("auth_enc", Base64.encodeToString(combined, Base64.NO_WRAP))
                    .apply();
        } catch (Exception e) {
            throw new IllegalStateException("保存授权失败：" + e.getMessage());
        }
    }

    public static String loadAuthorization(Context ctx) {
        String stored = prefs(ctx).getString("auth_enc", null);
        if (stored == null || stored.isEmpty()) return null;
        try {
            byte[] combined = Base64.decode(stored, Base64.DEFAULT);
            byte[] iv = new byte[12];
            System.arraycopy(combined, 0, iv, 0, 12);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, iv));
            byte[] plain = cipher.doFinal(combined, 12, combined.length - 12);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    public static void clearAuthorization(Context ctx) {
        prefs(ctx).edit().remove("auth_enc").apply();
    }

    // ---- 百炼 API 密钥（与授权同等加密存储，只存手机本地） ----
    public static void saveBailianKey(Context ctx, String key) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
            byte[] iv = cipher.getIV();
            byte[] encrypted = cipher.doFinal(key.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            prefs(ctx).edit()
                    .putString("bailian_key_enc",
                            Base64.encodeToString(combined, Base64.NO_WRAP))
                    .apply();
        } catch (Exception e) {
            throw new IllegalStateException("保存密钥失败：" + e.getMessage());
        }
    }

    public static String loadBailianKey(Context ctx) {
        String stored = prefs(ctx).getString("bailian_key_enc", null);
        if (stored == null || stored.isEmpty()) return null;
        try {
            byte[] combined = Base64.decode(stored, Base64.DEFAULT);
            byte[] iv = new byte[12];
            System.arraycopy(combined, 0, iv, 0, 12);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(),
                    new GCMParameterSpec(128, iv));
            byte[] plain = cipher.doFinal(combined, 12, combined.length - 12);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            return (SecretKey) ks.getKey(KEY_ALIAS, null);
        }
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,
                "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return gen.generateKey();
    }

    // ---- 播放进度 ----
    public static void savePosition(Context ctx, String fileId, int positionMs) {
        // commit 同步落盘：退出后马上杀进程/切后台回收时 apply 的异步写会丢
        prefs(ctx).edit().putInt("pos_" + fileId, positionMs).commit();
    }

    public static int loadPosition(Context ctx, String fileId) {
        return prefs(ctx).getInt("pos_" + fileId, 0);
    }

    public static void clearPosition(Context ctx, String fileId) {
        prefs(ctx).edit().remove("pos_" + fileId).commit();
    }

    // ---- 手动封面标记（重新扫描不覆盖） ----
    public static void markManualPoster(Context ctx, String fileId) {
        Set<String> set = new HashSet<>(prefs(ctx).getStringSet("manual_posters",
                new HashSet<String>()));
        set.add(fileId);
        prefs(ctx).edit().putStringSet("manual_posters", set).apply();
    }

    public static boolean isManualPoster(Context ctx, String fileId) {
        return prefs(ctx).getStringSet("manual_posters", new HashSet<String>()).contains(fileId);
    }

    public static void clearManualPoster(Context ctx, String fileId) {
        Set<String> set = new HashSet<>(prefs(ctx).getStringSet("manual_posters",
                new HashSet<String>()));
        set.remove(fileId);
        prefs(ctx).edit().putStringSet("manual_posters", set).apply();
    }

    // ---- 选定的文件夹（JSON: [{fileId,path,mode}]） ----
    public static void saveSelectedFolders(Context ctx, String json) {
        prefs(ctx).edit().putString("selected_folders", json).apply();
    }

    public static String loadSelectedFolders(Context ctx) {
        return prefs(ctx).getString("selected_folders", null);
    }

    public static void clearSelectedFolders(Context ctx) {
        prefs(ctx).edit().remove("selected_folders").remove("library_json").apply();
    }

    // ---- 媒体库缓存 ----
    public static void saveLibrary(Context ctx, String json) {
        prefs(ctx).edit().putString("library_json", json).apply();
    }

    public static String loadLibrary(Context ctx) {
        return prefs(ctx).getString("library_json", null);
    }

    // ---- 本地打星（0-5 星，只存手机本地） ----
    public static void saveStars(Context ctx, String fileId, int stars) {
        if (stars <= 0) {
            prefs(ctx).edit().remove("star_" + fileId).apply();
        } else {
            prefs(ctx).edit().putInt("star_" + fileId, Math.min(5, stars)).apply();
        }
    }

    public static int loadStars(Context ctx, String fileId) {
        return prefs(ctx).getInt("star_" + fileId, 0);
    }

    public static java.util.Map<String, Integer> loadAllStars(Context ctx) {
        java.util.Map<String, Integer> map = new java.util.HashMap<>();
        for (java.util.Map.Entry<String, ?> e : prefs(ctx).getAll().entrySet()) {
            if (e.getKey().startsWith("star_") && e.getValue() instanceof Integer) {
                map.put(e.getKey().substring(5), (Integer) e.getValue());
            }
        }
        return map;
    }

    // ---- 近期浏览记录（打开播放的时间，只存手机本地） ----
    public static void recordRecent(Context ctx, String fileId) {
        prefs(ctx).edit().putLong("recent_" + fileId,
                System.currentTimeMillis()).apply();
    }

    public static long loadRecent(Context ctx, String fileId) {
        return prefs(ctx).getLong("recent_" + fileId, 0);
    }

    public static java.util.Map<String, Long> loadAllRecent(Context ctx) {
        java.util.Map<String, Long> map = new java.util.HashMap<>();
        for (java.util.Map.Entry<String, ?> e : prefs(ctx).getAll().entrySet()) {
            if (e.getKey().startsWith("recent_") && e.getValue() instanceof Long) {
                map.put(e.getKey().substring(7), (Long) e.getValue());
            }
        }
        return map;
    }

    public static void clearRecent(Context ctx) {
        SharedPreferences.Editor editor = prefs(ctx).edit();
        for (String key : prefs(ctx).getAll().keySet()) {
            if (key.startsWith("recent_")) editor.remove(key);
        }
        editor.apply();
    }

    // ---- 海报墙排序方式 ----
    public static void saveSortMode(Context ctx, int mode) {
        prefs(ctx).edit().putInt("sort_mode", mode).apply();
    }

    public static int loadSortMode(Context ctx) {
        return prefs(ctx).getInt("sort_mode", 0);
    }
}
