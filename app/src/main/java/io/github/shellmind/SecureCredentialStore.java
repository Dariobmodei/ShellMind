package io.github.shellmind;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 专用凭据隔离组件 (SecureCredentialStore)：
 * 1. Android 运行期使用 Android Keystore 托管的 AES-256-GCM 密钥加密 API 凭据，
 *    密文存放在应用私有 no_backup 目录（自动排除系统云备份），普通配置/记忆/日志/导出备份中物理不存在明文密钥；
 * 2. 对老用户旧 SharedPreferences 中的历史明文 api_key / helper_api_key 静默无损迁移并立即擦除明文；
 * 3. 明确区分「本机已移除」与「厂商侧撤销」，并提供对应厂商官方密钥管理入口；
 * 4. 纯 JVM 单测环境无 AndroidKeyStore 时自动使用进程内独立 AES-256-GCM 测试密钥，保证加解密与删除逻辑真实可测。
 */
public final class SecureCredentialStore {

    private static final String KEYSTORE_PROVIDER = "AndroidKeyStore";
    private static final String KEY_ALIAS = "shellmind_credential_vault_v1";
    private static final String VAULT_FILENAME = "sm_cred_vault_v1.enc";
    private static final String AES_GCM_NO_PADDING = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_IV_BYTES = 12;

    private static final Object LOCK = new Object();
    private static volatile SecretKey jvmFallbackKey = null;

    private SecureCredentialStore() {}

    public static String getSlotApiKey(Context ctx, String slot) {
        if (ctx == null) return "";
        String normSlot = normalizeSlot(slot);
        synchronized (LOCK) {
            JSONObject vault = loadVaultLocked(ctx);
            String stored = vault.optString(normSlot, "").trim();
            if (!stored.isEmpty()) {
                return stored;
            }
            // 无损静默迁移旧 SharedPreferences 明文并擦除旧明文
            String legacyPrefKey = "helper".equals(normSlot) ? "helper_api_key" : "api_key";
            SharedPreferences sp = ConfigManager.prefs(ctx);
            String legacy = sp != null ? sp.getString(legacyPrefKey, "").trim() : "";
            if (!legacy.isEmpty()) {
                try {
                    vault.put(normSlot, legacy);
                    if (saveVaultLocked(ctx, vault)) {
                        sp.edit().remove(legacyPrefKey).apply();
                    }
                } catch (Throwable ignored) {}
                return legacy;
            }
            return "";
        }
    }

    public static boolean hasSlotApiKey(Context ctx, String slot) {
        return !getSlotApiKey(ctx, slot).isEmpty();
    }

    public static boolean saveSlotApiKey(Context ctx, String slot, String rawApiKey) {
        if (ctx == null) return false;
        String normSlot = normalizeSlot(slot);
        String clean = rawApiKey != null ? rawApiKey.trim() : "";
        synchronized (LOCK) {
            JSONObject vault = loadVaultLocked(ctx);
            try {
                if (clean.isEmpty()) {
                    vault.remove(normSlot);
                } else {
                    vault.put(normSlot, clean);
                }
                boolean ok = saveVaultLocked(ctx, vault);
                // 物理清理旧明文位置，确保普通 prefs 永不残留明文密钥
                SharedPreferences sp = ConfigManager.prefs(ctx);
                if (sp != null) {
                    String legacyPrefKey = "helper".equals(normSlot) ? "helper_api_key" : "api_key";
                    if (sp.contains(legacyPrefKey)) {
                        sp.edit().remove(legacyPrefKey).apply();
                    }
                }
                return ok;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    /**
     * 移除本机保存的凭据副本（重启后立即可验证不可再调用）。
     * 返回清晰的状态说明：区分「本机已移除」与「厂商侧需在官方平台手动撤销」。
     */
    public static String removeSlotApiKey(Context ctx, String slot) {
        if (ctx == null) return "";
        saveSlotApiKey(ctx, slot, "");
        return "已从本机移除这把密钥，本机将不再使用它；如需彻底作废，请到对应服务商官方后台撤销。";
    }

    public static String resolveProviderRevokeUrl(String baseUrl) {
        String low = baseUrl != null ? baseUrl.toLowerCase(Locale.ROOT) : "";
        if (low.contains("deepseek.com")) return "https://platform.deepseek.com/api_keys";
        if (low.contains("generativelanguage.googleapis.com")) return "https://aistudio.google.com/apikey";
        if (low.contains("siliconflow.cn")) return "https://cloud.siliconflow.cn/account/ak";
        if (low.contains("openrouter.ai")) return "https://openrouter.ai/keys";
        if (low.contains("dashscope.aliyuncs.com")) return "https://bailian.console.aliyun.com/";
        if (low.contains("volces.com")) return "https://console.volcengine.com/ark";
        return "";
    }

    public static String maskSecretPreview(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() <= 8) return "••••••••";
        return s.substring(0, 4) + "••••" + s.substring(s.length() - 4);
    }

    static void resetForTest() {
        synchronized (LOCK) {
            jvmFallbackKey = null;
        }
    }

    private static String normalizeSlot(String slot) {
        return "helper".equalsIgnoreCase(slot != null ? slot.trim() : "") ? "helper" : "primary";
    }

    private static File resolveVaultFile(Context ctx) {
        File dir = null;
        try {
            dir = ctx.getNoBackupFilesDir();
        } catch (Throwable ignored) {}
        if (dir == null) {
            try {
                File filesDir = ctx.getFilesDir();
                if (filesDir != null) {
                    dir = new File(filesDir, "no_backup");
                }
            } catch (Throwable ignored) {}
        }
        if (dir != null && !dir.exists()) {
            try { dir.mkdirs(); } catch (Throwable ignored) {}
        }
        return dir != null ? new File(dir, VAULT_FILENAME) : null;
    }

    private static JSONObject loadVaultLocked(Context ctx) {
        File f = resolveVaultFile(ctx);
        if (f == null || !f.exists() || f.length() <= 0) {
            return new JSONObject();
        }
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] raw = new byte[(int) Math.min(f.length(), 65536)];
            int n = fis.read(raw);
            if (n <= 0) return new JSONObject();
            String envelopeStr = new String(raw, 0, n, StandardCharsets.UTF_8).trim();
            JSONObject env = new JSONObject(envelopeStr);
            String ivB64 = env.optString("iv", "");
            String ctB64 = env.optString("ct", "");
            if (ivB64.isEmpty() || ctB64.isEmpty()) return new JSONObject();
            byte[] iv = Base64.getDecoder().decode(ivB64);
            byte[] ct = Base64.getDecoder().decode(ctB64);
            SecretKey key = getOrCreateSecretKeyLocked();
            Cipher cipher = Cipher.getInstance(AES_GCM_NO_PADDING);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] plain = cipher.doFinal(ct);
            return new JSONObject(new String(plain, StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            return new JSONObject();
        }
    }

    private static boolean saveVaultLocked(Context ctx, JSONObject vault) {
        File f = resolveVaultFile(ctx);
        if (f == null) return false;
        try {
            if (vault == null || vault.length() == 0) {
                if (f.exists()) f.delete();
                return true;
            }
            byte[] plain = vault.toString().getBytes(StandardCharsets.UTF_8);
            SecretKey key = getOrCreateSecretKeyLocked();
            Cipher cipher = Cipher.getInstance(AES_GCM_NO_PADDING);
            byte[] iv;
            byte[] ct;
            if (isAndroidKeystoreAvailable()) {
                // Android Keystore 强制使用随机生成 IV
                cipher.init(Cipher.ENCRYPT_MODE, key);
                iv = cipher.getIV();
                ct = cipher.doFinal(plain);
            } else {
                iv = new byte[GCM_IV_BYTES];
                new SecureRandom().nextBytes(iv);
                cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
                ct = cipher.doFinal(plain);
            }
            JSONObject env = new JSONObject();
            env.put("v", 1);
            env.put("alg", "AES-256-GCM");
            env.put("iv", Base64.getEncoder().encodeToString(iv));
            env.put("ct", Base64.getEncoder().encodeToString(ct));

            File tmp = new File(f.getParentFile(), VAULT_FILENAME + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(env.toString().getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
            if (!tmp.renameTo(f)) {
                try (FileOutputStream fos = new FileOutputStream(f)) {
                    fos.write(env.toString().getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                }
                tmp.delete();
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isAndroidKeystoreAvailable() {
        try {
            KeyStore ks = KeyStore.getInstance(KEYSTORE_PROVIDER);
            ks.load(null);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static SecretKey getOrCreateSecretKeyLocked() throws Exception {
        if (isAndroidKeystoreAvailable()) {
            KeyStore ks = KeyStore.getInstance(KEYSTORE_PROVIDER);
            ks.load(null);
            KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER);
                KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .setRandomizedEncryptionRequired(true)
                        .build();
                kg.init(spec);
                return kg.generateKey();
            }
        }
        // 纯 JVM 单测环境使用进程内独立 AES-256 密钥
        if (jvmFallbackKey == null) {
            byte[] k = new byte[32];
            new SecureRandom().nextBytes(k);
            jvmFallbackKey = new SecretKeySpec(k, "AES");
        }
        return jvmFallbackKey;
    }
}
