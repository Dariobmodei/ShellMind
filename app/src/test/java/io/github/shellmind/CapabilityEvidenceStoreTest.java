package io.github.shellmind;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * 能力与凭据实证真相表单元测试（纯 JVM）：
 * 验证纯实证驱动看图判定、老版本误标缓存无感自愈、真实上游拒图记录、带图成功刷新、
 * 401/402 实时灭绿灯，以及零明文 Agent 现场导出。
 */
public class CapabilityEvidenceStoreTest {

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
    public void deepseekModelsStartWithUnknownVisionAndOnlyMarkUnsupportedOnRealUpstreamError() throws Exception {
        File tmpDir = Files.createTempDirectory("sm_cap_vision_test").toFile();
        try {
            Context ctx = createIsolatedContext(tmpDir, new HashMap<>());
            ModelProfileManager.resetCacheForTest();
            String url = "https://api.deepseek.com/v1";

            // 1. deepseek-flash 与 deepseek-chat 初始 vision 必须为 unknown，绝不被静态拦截
            ModelProfileManager.saveCredentialsAndEndpoint(
                    ctx, "primary", "DeepSeek Flash", url, ModelProfileManager.PROTO_OPENAI, "deepseek-flash", "sk-secret-flash");
            CapabilityEvidenceStore.ModelEvidence flashInit = CapabilityEvidenceStore.getPrimaryModelEvidence(ctx);
            assertEquals(CapabilityEvidenceStore.STATE_UNKNOWN, flashInit.visionCapability);
            assertFalse(flashInit.isVisionExplicitlyUnsupported());
            assertFalse(flashInit.isKnownBroken());

            ModelProfileManager.saveCredentialsAndEndpoint(
                    ctx, "primary", "DeepSeek", url, ModelProfileManager.PROTO_OPENAI, "deepseek-chat", "sk-secret-do-not-leak");
            CapabilityEvidenceStore.ModelEvidence chatInit = CapabilityEvidenceStore.getPrimaryModelEvidence(ctx);
            assertEquals(CapabilityEvidenceStore.STATE_UNKNOWN, chatInit.visionCapability);
            assertFalse(chatInit.isVisionExplicitlyUnsupported());

            // 2. 真实运行收到 HTTP 402 -> 立刻标记额度不足（灭绿灯），但不会误标看图不支持
            CapabilityEvidenceStore.recordRuntimeCallOutcome(
                    ctx, url, "deepseek-chat", false, 402, "OpenAI-API HTTP 402: Insufficient Balance");
            CapabilityEvidenceStore.ModelEvidence after402 = CapabilityEvidenceStore.getPrimaryModelEvidence(ctx);
            assertTrue(after402.isKnownBroken());
            assertEquals("额度不足", after402.badgeLabel());
            assertEquals(CapabilityEvidenceStore.STATE_UNKNOWN, after402.visionCapability);
            assertFalse(after402.isVisionExplicitlyUnsupported());

            // 3. 给 Agent 的紧凑现场绝不包含明文密钥，且分离模型能力与手机权限
            JSONObject agentCtx = CapabilityEvidenceStore.buildCompactAgentContext(ctx, null);
            assertFalse(agentCtx.toString().contains("sk-secret-do-not-leak"));
            assertEquals("insufficient_balance_402", agentCtx.getJSONObject("phoneModel").getString("credentialState"));
            assertEquals("unknown", agentCtx.getJSONObject("phoneModel").getString("vision"));
            assertEquals("verified", agentCtx.getJSONObject("devicePermissions").getString("localOfflineOcr"));

            // 4. 充值后文本调用成功 -> 恢复已验证，看图仍为 unknown（等待真实发图验证）
            CapabilityEvidenceStore.recordRuntimeCallOutcome(ctx, url, "deepseek-chat", true, 200, "");
            CapabilityEvidenceStore.ModelEvidence okEv = CapabilityEvidenceStore.getPrimaryModelEvidence(ctx);
            assertFalse(okEv.isKnownBroken());
            assertEquals(CapabilityEvidenceStore.STATE_VERIFIED, okEv.textCapability);
            assertEquals(CapabilityEvidenceStore.STATE_UNKNOWN, okEv.visionCapability);

            // 5. 只有真实收到上游明确拒收图片错误后，才标为 unsupported 且记录 failureReason="vision_unsupported"
            CapabilityEvidenceStore.recordRuntimeCallOutcome(
                    ctx, url, "deepseek-chat", false, 400, "OpenAI-API HTTP 400: model does not support image input");
            CapabilityEvidenceStore.ModelEvidence afterVisionReject = CapabilityEvidenceStore.getPrimaryModelEvidence(ctx);
            assertEquals(CapabilityEvidenceStore.STATE_UNSUPPORTED, afterVisionReject.visionCapability);
            assertTrue(afterVisionReject.isVisionExplicitlyUnsupported());
            assertEquals("vision_unsupported", afterVisionReject.failureReason);

            // 6. 一旦带图调用成功返回，允许正常刷新为 verified
            CapabilityEvidenceStore.recordRuntimeCallOutcome(
                    ctx, url, "deepseek-chat", true, 200, "", true);
            CapabilityEvidenceStore.ModelEvidence afterVisionOk = CapabilityEvidenceStore.getPrimaryModelEvidence(ctx);
            assertEquals(CapabilityEvidenceStore.STATE_VERIFIED, afterVisionOk.visionCapability);
            assertFalse(afterVisionOk.isVisionExplicitlyUnsupported());
        } finally {
            deleteDir(tmpDir);
        }
    }

    @Test
    public void legacyCachedUnsupportedWithoutFailureReasonAutoHealsToUnknown() throws Exception {
        File tmpDir = Files.createTempDirectory("sm_cap_heal_test").toFile();
        try {
            Map<String, Object> prefStore = new HashMap<>();
            String url = "https://api.deepseek.com/v1";
            String flashKey = CapabilityEvidenceStore.buildModelKey(url, "deepseek-flash");
            String chatKey = CapabilityEvidenceStore.buildModelKey(url, "deepseek-chat");
            String realRejectKey = CapabilityEvidenceStore.buildModelKey("https://api.example.com/v1", "text-only-pro");

            JSONObject models = new JSONObject();
            // 老版本静态黑名单误标：vision=unsupported 但 failureReason=""
            models.put(flashKey, new JSONObject()
                    .put("modelKey", flashKey)
                    .put("credentialState", CapabilityEvidenceStore.CRED_VERIFIED)
                    .put("text", CapabilityEvidenceStore.STATE_VERIFIED)
                    .put("tools", CapabilityEvidenceStore.STATE_UNKNOWN)
                    .put("vision", CapabilityEvidenceStore.STATE_UNSUPPORTED)
                    .put("failureReason", "")
                    .put("checkedAt", 1700000000000L));
            // 老版本静默误标且叠加非视觉报错（如 402）
            models.put(chatKey, new JSONObject()
                    .put("modelKey", chatKey)
                    .put("credentialState", CapabilityEvidenceStore.CRED_INSUFFICIENT_402)
                    .put("text", CapabilityEvidenceStore.STATE_UNKNOWN)
                    .put("tools", CapabilityEvidenceStore.STATE_UNKNOWN)
                    .put("vision", CapabilityEvidenceStore.STATE_UNSUPPORTED)
                    .put("failureReason", "http_402")
                    .put("checkedAt", 1700000000000L));
            // 真实上游拒收图片后落盘：vision=unsupported 且 failureReason="vision_unsupported"
            models.put(realRejectKey, new JSONObject()
                    .put("modelKey", realRejectKey)
                    .put("credentialState", CapabilityEvidenceStore.CRED_VERIFIED)
                    .put("text", CapabilityEvidenceStore.STATE_VERIFIED)
                    .put("tools", CapabilityEvidenceStore.STATE_UNKNOWN)
                    .put("vision", CapabilityEvidenceStore.STATE_UNSUPPORTED)
                    .put("failureReason", "vision_unsupported")
                    .put("checkedAt", 1700000000000L));

            prefStore.put("capability_evidence_store_v1", new JSONObject().put("models", models).toString());
            Context ctx = createIsolatedContext(tmpDir, prefStore);
            ModelProfileManager.resetCacheForTest();

            CapabilityEvidenceStore.ModelEvidence healedFlash =
                    CapabilityEvidenceStore.getEvidence(ctx, url, "deepseek-flash");
            assertEquals(CapabilityEvidenceStore.STATE_UNKNOWN, healedFlash.visionCapability);
            assertFalse(healedFlash.isVisionExplicitlyUnsupported());
            assertEquals(CapabilityEvidenceStore.CRED_VERIFIED, healedFlash.credentialState);

            CapabilityEvidenceStore.ModelEvidence healedChat =
                    CapabilityEvidenceStore.getEvidence(ctx, url, "deepseek-chat");
            assertEquals(CapabilityEvidenceStore.STATE_UNKNOWN, healedChat.visionCapability);
            assertFalse(healedChat.isVisionExplicitlyUnsupported());

            CapabilityEvidenceStore.ModelEvidence realReject =
                    CapabilityEvidenceStore.getEvidence(ctx, "https://api.example.com/v1", "text-only-pro");
            assertEquals(CapabilityEvidenceStore.STATE_UNSUPPORTED, realReject.visionCapability);
            assertTrue(realReject.isVisionExplicitlyUnsupported());
            assertEquals("vision_unsupported", realReject.failureReason);
        } finally {
            deleteDir(tmpDir);
        }
    }

    @Test
    public void switchingOrUpdatingPrimaryProfileDoesNotRetainOldVisionRejection() throws Exception {
        File tmpDir = Files.createTempDirectory("sm_cap_switch_test").toFile();
        try {
            Context ctx = createIsolatedContext(tmpDir, new HashMap<>());
            ModelProfileManager.resetCacheForTest();
            String url = "https://api.deepseek.com/v1";

            ModelProfileManager.saveCredentialsAndEndpoint(
                    ctx, "primary", "DeepSeek", url, ModelProfileManager.PROTO_OPENAI, "deepseek-chat", "sk-secret-1");
            CapabilityEvidenceStore.recordRuntimeCallOutcome(
                    ctx, url, "deepseek-chat", false, 400, "HTTP 400: vision not supported");
            assertTrue(CapabilityEvidenceStore.getPrimaryModelEvidence(ctx).isVisionExplicitlyUnsupported());

            // 切换到 deepseek-flash 后绝不残留旧模型的看图不支持状态
            ModelProfileManager.selectPrimaryModel(ctx, "deepseek-flash");
            CapabilityEvidenceStore.ModelEvidence switched = CapabilityEvidenceStore.getPrimaryModelEvidence(ctx);
            assertEquals(CapabilityEvidenceStore.STATE_UNKNOWN, switched.visionCapability);
            assertFalse(switched.isVisionExplicitlyUnsupported());

            // 重新修改保存 deepseek-chat 档案后，也复位其历史看图不支持标记以便重新实测
            ModelProfileManager.saveCredentialsAndEndpoint(
                    ctx, "primary", "DeepSeek", url, ModelProfileManager.PROTO_OPENAI, "deepseek-chat", "sk-secret-2");
            CapabilityEvidenceStore.ModelEvidence reconfigured = CapabilityEvidenceStore.getPrimaryModelEvidence(ctx);
            assertEquals(CapabilityEvidenceStore.STATE_UNKNOWN, reconfigured.visionCapability);
            assertFalse(reconfigured.isVisionExplicitlyUnsupported());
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
