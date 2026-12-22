package io.github.shellmind;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Calendar;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedKeyManager;

import static org.junit.Assert.*;

/**
 * ShellMind v4.2.0 无线调试 mTLS 握手 + 副屏防循环 + 本机 Agent 五层误拦截精准修复回归单测。
 */
public class ShellMindV42FixAuditTest {

    @After
    public void tearDown() {
        PrivilegeSeedManager.setAccessibilityPulsedByShellMind(false);
        ShellMindAccessibilityService.setLastScreenSensitiveForTest(false);
    }

    // 1. SelfAdbReviver mTLS KeyManager (chooseEngineClientAlias) + RFC 5280 UTCTime (0x17) X.509 证书验证
    @Test
    public void selfAdbReviverTlsKeyManagerEngineAliasAndUtcTimeCert() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();

        X509Certificate cert = SelfAdbReviver.buildSelfSignedX509(kp);
        assertNotNull(cert);

        // 重新用 CertificateFactory 解析 DER，确认证书严格合法且有效期 2024..2045
        byte[] encoded = cert.getEncoded();
        X509Certificate reparsed = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(encoded));
        assertNotNull(reparsed);
        reparsed.verify(kp.getPublic());

        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        cal.setTime(reparsed.getNotBefore());
        assertEquals(2024, cal.get(Calendar.YEAR));
        cal.setTime(reparsed.getNotAfter());
        assertEquals(2045, cal.get(Calendar.YEAR));

        // 严格检查 TBS Validity 字段：两个时间元素必须均为 UTCTime (0x17)，绝不能出现非法 GeneralizedTime (0x18)
        byte[] tbs = reparsed.getTBSCertificate();
        String tbsAscii = new String(tbs, StandardCharsets.ISO_8859_1);
        assertTrue("Certificate TBS must contain UTCTime notBefore 240101000000Z",
                tbsAscii.contains("\u0017\r240101000000Z"));
        assertTrue("Certificate TBS must contain UTCTime notAfter 450101000000Z",
                tbsAscii.contains("\u0017\r450101000000Z"));
        assertFalse("Certificate TBS must NOT encode pre-2050 dates as GeneralizedTime (0x18)",
                tbsAscii.contains("\u0018\u000f20240101000000Z")
                        || tbsAscii.contains("\u0018\u000f20450101000000Z"));

        // 验证 X509ExtendedKeyManager 重写了 chooseEngineClientAlias(..., SSLEngine)
        SSLContext sslCtx = SelfAdbReviver.createTls13Context(kp);
        assertNotNull(sslCtx);
        SSLEngine engine = sslCtx.createSSLEngine("127.0.0.1", 37123);
        X509ExtendedKeyManager km = SelfAdbReviver.createClientKeyManager(kp.getPrivate(), cert);
        assertEquals("shellmind_adb", km.chooseEngineClientAlias(new String[]{"RSA"}, null, engine));
        assertNull(km.chooseEngineServerAlias("RSA", null, engine));
        assertEquals("shellmind_adb", km.chooseClientAlias(new String[]{"RSA"}, null, null));
        assertEquals(1, km.getCertificateChain("shellmind_adb").length);
        assertNotNull(km.getPrivateKey("shellmind_adb"));
    }

    // 2. ConfigManager 无线调试已配对持久化读写 + 2 级自动隐身默认关闭
    @Test
    public void configManagerWirelessAdbPairedPersistenceAndAutoStealthDefaultOff() throws Exception {
        File tmpDir = Files.createTempDirectory("sm_v42_cfg").toFile();
        try {
            Context ctx = createInMemoryContext(tmpDir, new ConcurrentHashMap<>());
            assertFalse("Wireless ADB paired must default to false", ConfigManager.isWirelessAdbPaired(ctx));
            ConfigManager.markWirelessAdbPaired(ctx, true);
            assertTrue("Wireless ADB paired must persist true", ConfigManager.isWirelessAdbPaired(ctx));
            ConfigManager.markWirelessAdbPaired(ctx, false);
            assertFalse("Wireless ADB paired must clear back to false", ConfigManager.isWirelessAdbPaired(ctx));

            assertFalse("Level-2 auto stealth guard must default to false",
                    ConfigManager.isAutoStealthEnabled(ctx));
            assertFalse("Level-2 auto stealth disable wifi adb must default to false",
                    ConfigManager.isAutoStealthDisableWifiAdb(ctx));
            ConfigManager.setAutoStealthEnabled(ctx, true);
            assertTrue(ConfigManager.isAutoStealthEnabled(ctx));
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    // 3. OEM 成功判据对「管家已调起...」判定为 true，对失败/未找到判定为 false
    @Test
    public void oemInvokeSuccessRecognizesGuanjiaPrefix() {
        assertTrue(StockAssistantScaffold.isOemInvokeSuccess("管家已调起本机原厂「识屏」处理文本：翻译"));
        assertTrue(StockAssistantScaffold.isOemInvokeSuccess("管家已通过高权限通道拉起「小布助手」半屏组件"));
        assertTrue(StockAssistantScaffold.isOemInvokeSuccess("管家已为你打开本机原厂「语音助手」"));
        assertTrue(StockAssistantScaffold.isOemInvokeSuccess("✅ 已完成原厂调用"));
        assertTrue(StockAssistantScaffold.isOemInvokeSuccess("已打开第三方助手「豆包」"));

        assertFalse(StockAssistantScaffold.isOemInvokeSuccess("未成功拉起「小布助手」原厂代理入口"));
        assertFalse(StockAssistantScaffold.isOemInvokeSuccess("管家已尝试调用但执行失败"));
        assertFalse(StockAssistantScaffold.isOemInvokeSuccess("已扫描但未找到匹配组件"));
        assertFalse(StockAssistantScaffold.isOemInvokeSuccess(null));
    }

    // 4. FastNluEngine & DynamicSurfaceAssembler 不再误截胡记忆/备忘内容查询
    @Test
    public void fastNluDoesNotHijackMemoryContentQuery() throws Exception {
        assertTrue(DynamicSurfaceAssembler.isContentQuerySentence("帮我显示记忆里上次的报销记录"));
        assertTrue(DynamicSurfaceAssembler.isContentQuerySentence("显示我记忆里上次写的会议要点"));

        assertFalse("Should not hijack memory content query",
                DynamicSurfaceAssembler.inferLocalSurfaceRequest("帮我显示记忆里上次的报销记录").matched);
        assertFalse("Should not hijack memory content query",
                DynamicSurfaceAssembler.inferLocalSurfaceRequest("显示我记忆里上次写的会议要点").matched);

        File tmpDir = Files.createTempDirectory("sm_v42_nlu").toFile();
        try {
            Context ctx = createInMemoryContext(tmpDir, new ConcurrentHashMap<>());
            FastNluEngine.FastResult r1 = FastNluEngine.tryExecuteLocal(ctx, "帮我显示记忆里上次的报销记录");
            assertFalse("FastNluEngine must pass memory content query to AI", r1.matched);

            FastNluEngine.FastResult r2 = FastNluEngine.tryExecuteLocal(ctx, "显示我记忆里上次写的会议要点");
            assertFalse("FastNluEngine must pass memory note query to AI", r2.matched);
        } finally {
            deleteRecursively(tmpDir);
        }

        // 明确的卡片/面板请求仍正常工作
        assertTrue(DynamicSurfaceAssembler.inferLocalSurfaceRequest("打开功能面板").matched);
        assertTrue(DynamicSurfaceAssembler.inferLocalSurfaceRequest("把我的记忆卡片显示出来").matched);
    }

    // 5. PrivilegeExecutor.isRiskyShellCommand 拦截真高危命令，不误伤普通只读查询
    @Test
    public void privilegeExecutorRiskyShellCommandWordBoundaryPrecision() {
        // 真高危命令必须拦截
        assertTrue(PrivilegeExecutor.isRiskyShellCommand("rm -rf /"));
        assertTrue(PrivilegeExecutor.isRiskyShellCommand("rm -rf /data/local/tmp/*"));
        assertTrue(PrivilegeExecutor.isRiskyShellCommand("pm uninstall com.example.app"));
        assertTrue(PrivilegeExecutor.isRiskyShellCommand("reboot"));
        assertTrue(PrivilegeExecutor.isRiskyShellCommand("reboot recovery"));
        assertTrue(PrivilegeExecutor.isRiskyShellCommand("reboot edl"));
        assertTrue(PrivilegeExecutor.isRiskyShellCommand("dd if=/dev/zero of=/dev/block/sda"));
        assertTrue(PrivilegeExecutor.isRiskyShellCommand("sm format public:179,1"));
        assertTrue(PrivilegeExecutor.isRiskyShellCommand("echo ok; reboot"));
        assertTrue(PrivilegeExecutor.isHighRisk("pm uninstall com.example.app"));

        // 普通含 format / recovery / dd / edl 片段的只读查询绝不误伤
        assertFalse(PrivilegeExecutor.isRiskyShellCommand("stat --format=%s /sdcard/Download/demo.txt"));
        assertFalse(PrivilegeExecutor.isRiskyShellCommand("date +\"%Y-%m-%d\" # format date"));
        assertFalse(PrivilegeExecutor.isRiskyShellCommand("dumpsys package | grep recovery"));
        assertFalse(PrivilegeExecutor.isRiskyShellCommand("getprop ro.boot.recovery_state"));
        assertFalse(PrivilegeExecutor.isRiskyShellCommand("echo \"add item to schedule\""));
        assertFalse(PrivilegeExecutor.isRiskyShellCommand("logcat -d | grep -i format"));
        assertFalse(PrivilegeExecutor.isRiskyShellCommand("pm list packages | grep medline"));
    }

    // 6. AiRouterClient 真实权限注入不再虚假吹牛“自带免电脑长期授权 (SEED)”且 update_config 路由枚举对齐
    @Test
    public void aiRouterClientInjectsHonestRuntimePermissionsAndValidRouteEnum() throws Exception {
        File tmpDir = Files.createTempDirectory("sm_v42_prompt").toFile();
        try {
            Context ctx = createInMemoryContext(tmpDir, new ConcurrentHashMap<>());
            String sysPrompt = AiRouterClient.buildFrozenSystemInstruction(ctx, "SH (基础沙箱模式)", "{}", false);
            assertNotNull(sysPrompt);
            assertFalse("System prompt must NOT falsely claim built-in SEED privilege",
                    sysPrompt.contains("本应用自带免电脑长期授权"));
            assertTrue("System prompt must inject real bgDisplay status",
                    sysPrompt.contains("后台副屏就绪"));
            assertTrue("System prompt must inject real accessibility status",
                    sysPrompt.contains("无障碍已开启"));
            assertTrue("System prompt must inject real high-privilege status",
                    sysPrompt.contains("系统高权限(Shizuku/Shell)"));
            assertTrue("System prompt must inject real notification listener status",
                    sysPrompt.contains("通知使用权"));
            assertTrue("System prompt must inject real stealth mode status",
                    sysPrompt.contains("当前处于隐身模式"));

            JSONArray decls = AiRouterClient.buildToolDeclarations(ctx, false);
            JSONObject updateCfg = null;
            for (int i = 0; i < decls.length(); i++) {
                JSONObject d = decls.optJSONObject(i);
                if (d != null && "update_config".equals(d.optString("name"))) {
                    updateCfg = d;
                    break;
                }
            }
            assertNotNull("update_config tool declaration must exist", updateCfg);
            String routeDesc = updateCfg.getJSONObject("parameters")
                    .getJSONObject("properties")
                    .getJSONObject("exo_route_mode")
                    .optString("description", "");
            assertTrue(routeDesc.contains("auto"));
            assertTrue(routeDesc.contains("desktop_first"));
            assertTrue(routeDesc.contains("local_only"));
            assertFalse("Invalid local_first must be removed from schema", routeDesc.contains("local_first"));
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    // 7. 无障碍非脉冲开启标志验证 + 安全拦截与普通失败分类 + 敏感标志重置 + sm_shz_hub setsid 启动脚本
    @Test
    public void accessibilityNonPulsedFlagAndAuditAndBootGuards() throws Exception {
        File tmpDir = Files.createTempDirectory("sm_v42_a11y").toFile();
        try {
            Context ctx = createInMemoryContext(tmpDir, new ConcurrentHashMap<>());
            // 未经 ShellMind 脉冲开启（模拟用户在系统设置手动开启）-> finally 清理绝不误杀
            PrivilegeSeedManager.setAccessibilityPulsedByShellMind(false);
            assertFalse(PrivilegeSeedManager.wasAccessibilityPulsedByShellMind());
            assertFalse("Manual accessibility must NOT be disabled by finally cleanup",
                    PrivilegeSeedManager.disableOwnAccessibilityIfPulsedOnly(ctx));

            // 由 ShellMind 脉冲开启 -> 清理返回 true 并复位标志
            PrivilegeSeedManager.setAccessibilityPulsedByShellMind(true);
            assertTrue(PrivilegeSeedManager.wasAccessibilityPulsedByShellMind());
            assertTrue(PrivilegeSeedManager.disableOwnAccessibilityIfPulsedOnly(ctx));
            assertFalse(PrivilegeSeedManager.wasAccessibilityPulsedByShellMind());

            // 敏感屏幕标志在新对话开始时自动清除黏滞态
            ShellMindAccessibilityService.setLastScreenSensitiveForTest(true);
            assertTrue(ShellMindAccessibilityService.isLastScreenSensitive());
            ShellMindAccessibilityService.resetLastScreenSensitiveOnNewTurn();
            assertFalse(ShellMindAccessibilityService.isLastScreenSensitive());

            // 区分真正安全拦截与普通执行未完成
            assertTrue(MainActivity.isSecurityBlockedAudit("run_shell", "高危命令已被拦截（需机主在界面当面确认）。"));
            assertTrue(MainActivity.isSecurityBlockedAudit("bg_app_session", "已拦截最终付款扣款点击"));
            assertFalse(MainActivity.isSecurityBlockedAudit("后台小屏幕 [bg_search]", "后台副屏尚未激活"));
            assertFalse(MainActivity.isSecurityBlockedAudit("并行小窗 [美团]", "未在本机找到可启动应用"));

            // 未开启通知使用权时明确返回大白话提示而非静默空数组
            assertEquals(ShellMindNotificationService.NOTIF_ACCESS_MISSING_HINT,
                    ShellMindNotificationService.getRecentNotificationsOrPermissionHint(ctx));
            assertEquals(ShellMindNotificationService.NOTIF_ACCESS_MISSING_HINT,
                    ShellMindNotificationService.replyDirect(ctx, "张三", "好的"));

            // ShizukuCompatHub 启动命令含僵尸清理与 setsid 脱离会话，且严禁使用 pkill -f 误杀父 sh -c 进程
            String bootCmd = ShizukuCompatHub.buildAppProcessBootCommand(ctx);
            assertFalse("pkill -f kills parent sh -c command line containing sm_shz_hub",
                    bootCmd.contains("pkill -f"));
            assertTrue(bootCmd.contains("pidof sm_shz_hub"));
            assertTrue(bootCmd.contains("killall sm_shz_hub"));
            assertTrue(bootCmd.contains("setsid"));
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static Context createInMemoryContext(File filesDir, Map<String, Object> spStore) {
        SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.Editor.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if (name.startsWith("put") && args != null && args.length == 2) {
                        spStore.put(String.valueOf(args[0]), args[1]);
                        return proxy;
                    }
                    if ("remove".equals(name) && args != null && args.length == 1) {
                        spStore.remove(String.valueOf(args[0]));
                        return proxy;
                    }
                    if ("clear".equals(name)) {
                        spStore.clear();
                        return proxy;
                    }
                    if ("commit".equals(name)) return true;
                    return null;
                });

        SharedPreferences sp = (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("edit".equals(name)) return editor;
                    if ("getString".equals(name)) {
                        Object v = spStore.get(args[0]);
                        return v instanceof String ? v : args[1];
                    }
                    if ("getBoolean".equals(name)) {
                        Object v = spStore.get(args[0]);
                        return v instanceof Boolean ? v : args[1];
                    }
                    if ("getInt".equals(name)) {
                        Object v = spStore.get(args[0]);
                        return v instanceof Integer ? v : args[1];
                    }
                    if ("getLong".equals(name)) {
                        Object v = spStore.get(args[0]);
                        return v instanceof Long ? v : args[1];
                    }
                    if ("contains".equals(name)) return spStore.containsKey(args[0]);
                    if ("getAll".equals(name)) return spStore;
                    return null;
                });

        return new ContextWrapper(null) {
            @Override public File getFilesDir() { return filesDir; }
            @Override public Context getApplicationContext() { return this; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) { return sp; }
            @Override public String getPackageName() { return "io.github.shellmind"; }
        };
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursively(c);
            }
        }
        f.delete();
    }
}
