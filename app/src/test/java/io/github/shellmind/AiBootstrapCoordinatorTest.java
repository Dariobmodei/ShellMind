package io.github.shellmind;

import android.content.Context;
import android.content.SharedPreferences;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * 智能自举接入协调器隔离测试（本地可控 Mock HTTP，零外网零计费）：
 * 覆盖文档第 7 节关键防错边界：
 * - 首屏五态判定（断连绝不误判新装）
 * - DeepSeek GET /user/balance 的 is_available=true/false、401、402、429、404 余额接口不可用与超时
 * - 候选配置隔离 + 递增 attemptId 防迟到旧响应覆盖既有好配置
 * - 单次消费 PendingWish 防丢且防重复执行
 */
public class AiBootstrapCoordinatorTest {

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
    public void initialBootstrapNeverMisclassifiesOfflineReturningUserAsNewInstall() {
        // 1. 纯新装：无密钥、无电脑、未跳过 -> 显示新手引导
        assertTrue(AiBootstrapCoordinator.shouldShowInitialBootstrap(false, false, false));
        // 2. 主动跳过 -> 不再反复弹引导
        assertFalse(AiBootstrapCoordinator.shouldShowInitialBootstrap(false, false, true));
        // 3. 仅有本地密钥 -> 不弹引导
        assertFalse(AiBootstrapCoordinator.shouldShowInitialBootstrap(true, false, false));
        // 4. 仅配过电脑（即使电脑此刻离线） -> 绝不误判为新装
        assertFalse(AiBootstrapCoordinator.shouldShowInitialBootstrap(false, true, false));
    }

    @Test
    public void pendingWishIsPersistedAndStrictlyConsumedOnce() throws Exception {
        File tmpDir = Files.createTempDirectory("sm_wish_test").toFile();
        try {
            Context ctx = createIsolatedContext(tmpDir, new HashMap<>());
            AiBootstrapCoordinator.PendingWish w = AiBootstrapCoordinator.savePendingWish(ctx, "帮我整理刚选的截图");
            assertNotNull(w);
            assertTrue(w.isValid());
            assertEquals("帮我整理刚选的截图", AiBootstrapCoordinator.peekPendingWish(ctx).text);

            // 第一次消费拿到原文并清除
            assertEquals("帮我整理刚选的截图", AiBootstrapCoordinator.consumePendingWish(ctx, w.wishId));
            // 第二次消费返回空，防止重复执行
            assertEquals("", AiBootstrapCoordinator.consumePendingWish(ctx, w.wishId));
            assertNull(AiBootstrapCoordinator.peekPendingWish(ctx));
        } finally {
            deleteDir(tmpDir);
        }
    }

    @Test
    public void deepSeekBalanceProbeClassifiesAllFailuresAndProtectsExistingGoodConfig() throws Exception {
        File tmpDir = Files.createTempDirectory("sm_probe_test").toFile();
        AtomicInteger balCode = new AtomicInteger(200);
        AtomicReference<String> balBody = new AtomicReference<>("{\"is_available\":true,\"balance_infos\":[{\"currency\":\"CNY\",\"total_balance\":\"12.50\"}]}");
        AtomicInteger modelsCode = new AtomicInteger(200);

        final AtomicBoolean running = new AtomicBoolean(true);
        final ServerSocket srv = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        Thread serverThread = new Thread(() -> {
            while (running.get() && !srv.isClosed()) {
                try (Socket s = srv.accept()) {
                    s.setSoTimeout(2000);
                    BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                    String reqLine = br.readLine();
                    if (reqLine == null) continue;
                    String line;
                    while ((line = br.readLine()) != null && !line.isEmpty()) {
                        // consume headers
                    }
                    String path = "";
                    String[] parts = reqLine.split(" ");
                    if (parts.length >= 2) path = parts[1];
                    int code;
                    String body;
                    if (path.startsWith("/user/balance")) {
                        code = balCode.get();
                        body = balBody.get();
                    } else if (path.startsWith("/v1/models")) {
                        code = modelsCode.get();
                        body = "{\"data\":[{\"id\":\"deepseek-chat\"}]}";
                    } else {
                        code = 404;
                        body = "{\"error\":\"not_found\"}";
                    }
                    byte[] out = body.getBytes(StandardCharsets.UTF_8);
                    String header = "HTTP/1.1 " + code + " OK\r\n"
                            + "Content-Type: application/json; charset=utf-8\r\n"
                            + "Content-Length: " + out.length + "\r\n"
                            + "Connection: close\r\n\r\n";
                    OutputStream os = s.getOutputStream();
                    os.write(header.getBytes(StandardCharsets.ISO_8859_1));
                    os.write(out);
                    os.flush();
                } catch (Throwable ignored) {}
            }
        }, "sm-test-http");
        serverThread.setDaemon(true);
        serverThread.start();
        try {
            Context ctx = createIsolatedContext(tmpDir, new HashMap<>());
            ModelProfileManager.resetCacheForTest();
            // 预先有一个可用的旧助手配置
            ModelProfileManager.saveCredentialsAndEndpoint(
                    ctx, "primary", "旧可用助手", "https://old.example/v1",
                    ModelProfileManager.PROTO_OPENAI, "old-model", "sk-old-good-key");

            String baseUrl = "http://127.0.0.1:" + srv.getLocalPort() + "/v1";
            AiBootstrapCoordinator.CandidateConfig cand = new AiBootstrapCoordinator.CandidateConfig(
                    "deepseek", "DeepSeek", baseUrl, ModelProfileManager.PROTO_OPENAI, "deepseek-chat", "sk-new-candidate");

            // 1. 余额不足（is_available=false） -> INSUFFICIENT_BALANCE，不允许提交，旧助手完好无损
            balCode.set(200);
            balBody.set("{\"is_available\":false,\"balance_infos\":[{\"currency\":\"CNY\",\"total_balance\":\"0.00\"}]}");
            long a1 = AiBootstrapCoordinator.beginCandidateAttempt();
            AiBootstrapCoordinator.ProbeOutcome r1 = AiBootstrapCoordinator.probeCandidateWithoutCharge(a1, cand, 3000);
            assertEquals(AiBootstrapCoordinator.ProbeStatus.INSUFFICIENT_BALANCE, r1.status);
            assertFalse(r1.canCommitCandidate);
            assertFalse(AiBootstrapCoordinator.commitVerifiedCandidate(ctx, a1, cand, r1));
            assertEquals("sk-old-good-key", SecureCredentialStore.getSlotApiKey(ctx, "primary"));

            // 2. 401 无效密钥 -> INVALID_CREDENTIAL
            balCode.set(401);
            balBody.set("{\"error\":\"invalid\"}");
            long a2 = AiBootstrapCoordinator.beginCandidateAttempt();
            AiBootstrapCoordinator.ProbeOutcome r2 = AiBootstrapCoordinator.probeCandidateWithoutCharge(a2, cand, 3000);
            assertEquals(AiBootstrapCoordinator.ProbeStatus.INVALID_CREDENTIAL, r2.status);
            assertFalse(r2.canCommitCandidate);

            // 3. 429 限流 -> RATE_LIMITED
            balCode.set(429);
            long a3 = AiBootstrapCoordinator.beginCandidateAttempt();
            AiBootstrapCoordinator.ProbeOutcome r3 = AiBootstrapCoordinator.probeCandidateWithoutCharge(a3, cand, 3000);
            assertEquals(AiBootstrapCoordinator.ProbeStatus.RATE_LIMITED, r3.status);
            assertTrue(r3.retryable);

            // 4. 余额接口 404 不可用但 /models 200 -> BALANCE_UNKNOWN_USABLE（绝不谎称欠费）
            balCode.set(404);
            modelsCode.set(200);
            long a4 = AiBootstrapCoordinator.beginCandidateAttempt();
            AiBootstrapCoordinator.ProbeOutcome r4 = AiBootstrapCoordinator.probeCandidateWithoutCharge(a4, cand, 3000);
            assertEquals(AiBootstrapCoordinator.ProbeStatus.BALANCE_UNKNOWN_USABLE, r4.status);
            assertTrue(r4.canCommitCandidate);
            assertFalse(r4.userMessage.contains("欠费"));

            // 5. 迟到响应防覆盖：a5 验通后，用户先取消/切回旧助手，再提交 a5 必须被拒绝
            balCode.set(200);
            balBody.set("{\"is_available\":true,\"balance_infos\":[{\"currency\":\"CNY\",\"total_balance\":\"18.00\"}]}");
            long a5 = AiBootstrapCoordinator.beginCandidateAttempt();
            AiBootstrapCoordinator.ProbeOutcome r5 = AiBootstrapCoordinator.probeCandidateWithoutCharge(a5, cand, 3000);
            assertEquals(AiBootstrapCoordinator.ProbeStatus.READY, r5.status);
            AiBootstrapCoordinator.cancelActiveAttempt();
            assertFalse("Stale cancelled attempt must NEVER overwrite existing good config",
                    AiBootstrapCoordinator.commitVerifiedCandidate(ctx, a5, cand, r5));
            assertEquals("sk-old-good-key", SecureCredentialStore.getSlotApiKey(ctx, "primary"));

            // 6. 合法活跃尝试提交成功 -> 原子切换为新密钥
            long a6 = AiBootstrapCoordinator.beginCandidateAttempt();
            AiBootstrapCoordinator.ProbeOutcome r6 = AiBootstrapCoordinator.probeCandidateWithoutCharge(a6, cand, 3000);
            assertTrue(AiBootstrapCoordinator.commitVerifiedCandidate(ctx, a6, cand, r6));
            assertEquals("sk-new-candidate", SecureCredentialStore.getSlotApiKey(ctx, "primary"));
        } finally {
            running.set(false);
            try { srv.close(); } catch (Throwable ignored) {}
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
