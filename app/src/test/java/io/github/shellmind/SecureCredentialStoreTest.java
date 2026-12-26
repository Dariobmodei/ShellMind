package io.github.shellmind;

import android.content.Context;
import android.content.SharedPreferences;

import org.junit.Test;

import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * 专用凭据隔离组件单元测试（纯 JVM 真实 AES-256-GCM 加解密）：
 * 1. 明文密钥绝不留在 SharedPreferences 或磁盘可读文本中；
 * 2. 老用户旧 SharedPreferences 明文自动静默迁移并物理擦除；
 * 3. 删除本机凭据后重启不可再读取，且明确区分本机移除与厂商撤销。
 */
public class SecureCredentialStoreTest {

    private static Context createIsolatedContext(File dir, Map<String, Object> prefStore) {
        SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.Editor.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    String n = method.getName();
                    if ("putString".equals(n)) { prefStore.put((String) args[0], args[1]); return proxy; }
                    if ("putBoolean".equals(n)) { prefStore.put((String) args[0], args[1]); return proxy; }
                    if ("putLong".equals(n)) { prefStore.put((String) args[0], args[1]); return proxy; }
                    if ("remove".equals(n)) { prefStore.remove((String) args[0]); return proxy; }
                    if ("clear".equals(n)) { prefStore.clear(); return proxy; }
                    if ("commit".equals(n)) return true;
                    return null;
                });
        SharedPreferences sp = (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String n = method.getName();
                    if ("edit".equals(n)) return editor;
                    if ("contains".equals(n)) return prefStore.containsKey((String) args[0]);
                    if ("getString".equals(n)) {
                        Object v = prefStore.get((String) args[0]);
                        return v instanceof String ? v : args[1];
                    }
                    if ("getBoolean".equals(n)) {
                        Object v = prefStore.get((String) args[0]);
                        return v instanceof Boolean ? v : args[1];
                    }
                    if ("getLong".equals(n)) {
                        Object v = prefStore.get((String) args[0]);
                        return v instanceof Long ? v : args[1];
                    }
                    if ("getAll".equals(n)) return new HashMap<>(prefStore);
                    return null;
                });
        return new android.content.ContextWrapper(null) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) { return sp; }
            @Override public File getFilesDir() { return dir; }
            @Override public File getNoBackupFilesDir() { return new File(dir, "no_backup"); }
            @Override public Context getApplicationContext() { return this; }
        };
    }

    @Test
    public void encryptsAtRestMigratesLegacyPlaintextAndWipesOnRemove() throws Exception {
        File tmpDir = Files.createTempDirectory("sm_cred_test").toFile();
        try {
            Map<String, Object> prefStore = new HashMap<>();
            prefStore.put("api_key", "sk-legacy-plain-secret-9999");
            Context ctx = createIsolatedContext(tmpDir, prefStore);

            // 1. 首次读取自动迁移旧明文并立即擦除 SharedPreferences 里的明文
            String migrated = SecureCredentialStore.getSlotApiKey(ctx, "primary");
            assertEquals("sk-legacy-plain-secret-9999", migrated);
            assertFalse("Legacy plaintext api_key must be wiped from SharedPreferences",
                    prefStore.containsKey("api_key"));

            // 2. 磁盘密文文件存在，且不包含明文密钥字符串
            File vaultFile = new File(new File(tmpDir, "no_backup"), "sm_cred_vault_v1.enc");
            assertTrue("Encrypted vault file must exist in no_backup dir", vaultFile.exists());
            String diskRaw = new String(Files.readAllBytes(vaultFile.toPath()), StandardCharsets.UTF_8);
            assertFalse("Disk vault must never contain plaintext key", diskRaw.contains("sk-legacy-plain-secret-9999"));
            assertTrue(diskRaw.contains("AES-256-GCM"));

            // 3. 写入新密钥并验证移除后彻底不可用
            assertTrue(SecureCredentialStore.saveSlotApiKey(ctx, "primary", "sk-fresh-key-123456"));
            assertEquals("sk-fresh-key-123456", SecureCredentialStore.getSlotApiKey(ctx, "primary"));

            String removeNotice = SecureCredentialStore.removeSlotApiKey(ctx, "primary");
            assertTrue(removeNotice.contains("已从本机移除"));
            assertTrue(removeNotice.contains("撤销"));
            assertEquals("", SecureCredentialStore.getSlotApiKey(ctx, "primary"));
            assertFalse(SecureCredentialStore.hasSlotApiKey(ctx, "primary"));
            assertFalse(vaultFile.exists());
        } finally {
            deleteDir(tmpDir);
        }
    }

    private static void deleteDir(File f) {
        if (f == null || !f.exists()) return;
        File[] list = f.listFiles();
        if (list != null) for (File c : list) deleteDir(c);
        f.delete();
    }
}
