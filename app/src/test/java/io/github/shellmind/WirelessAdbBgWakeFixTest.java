package io.github.shellmind;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.junit.Test;

import java.io.DataInputStream;
import java.io.File;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * 无线调试调起后台副屏全链路 4 条根因修复纯 JVM 回归测试：
 * 1. ShizukuCompatHub.buildAppProcessBootCommand: tr -d '\r' + 非空校验 + setsid -d 回退链 + 驻留轮询防 SIGHUP 0 字节秒杀；
 * 2. PrivilegeSeedManager & WirelessAdbPairer: API 34+ NSD 分包空地址不早注销 + TCP 连通探活跳过死端口；
 * 3. SelfAdbReviver & ConfigManager: TLS 1.3 升级后 CNXN 短超时时序、超时不误清配对标记、立即 EOF 才提示重配对、记忆端口；
 * 4. MainActivity 向导手动 5 位连接端口与无条件状态回显 + SelfDiagnostics.log 同步写 Android Log。
 */
public class WirelessAdbBgWakeFixTest {

    @Test
    public void shizukuCompatHubBootCommandCleansCrDetachesWithSetsidDAndWaitsForBoot() throws Exception {
        File tmpDir = Files.createTempDirectory("sm_boot_cmd_test").toFile();
        try {
            Context ctx = createInMemoryContext(tmpDir, new ConcurrentHashMap<>());
            String cmd = ShizukuCompatHub.buildAppProcessBootCommand(ctx);

            assertFalse("Must never use pkill -f", cmd.contains("pkill -f"));
            assertTrue("Must clean CR from pm path output", cmd.contains("tr -d '\\r'"));
            assertTrue("Must validate non-empty APK path",
                    cmd.contains("if [ -z \"$P\" ]; then echo NO_SHELLMIND_APK; exit 1; fi"));
            assertTrue("Must prefer setsid -d on Android 14/15", cmd.contains("setsid -d true"));
            assertTrue("Must launch app_process with setsid -d", cmd.contains("setsid -d app_process"));
            assertTrue("Must keep plain setsid fallback", cmd.contains("elif command -v setsid"));
            assertTrue("Must keep nohup fallback", cmd.contains("nohup app_process"));
            assertTrue("Must ignore SIGHUP and redirect stdio cleanly",
                    cmd.contains("trap '' HUP")
                            && cmd.contains("</dev/null >/data/local/tmp/sm_shz.log 2>&1 &"));
            assertTrue("Must poll pidof and sm_shz.log before shell exits",
                    cmd.contains("while [ \"$_i\" -lt 10 ]")
                            && cmd.contains("sleep 0.2")
                            && cmd.contains("pidof sm_shz_hub")
                            && cmd.contains("-s /data/local/tmp/sm_shz.log")
                            && cmd.contains("HUB_PID=$_hp")
                            && cmd.contains("cat /data/local/tmp/sm_shz.log"));
            assertFalse("Must not contain invalid POSIX '&;' syntax", cmd.contains("&;"));
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    @Test
    public void nsdApi34AccumulatorHoldsPortOnlyFallbackUntilHostArrives() throws Exception {
        PrivilegeSeedManager.Api34UpdateAccumulator acc = new PrivilegeSeedManager.Api34UpdateAccumulator();

        // 1. 收到 SRV 分包（port > 0 但 hostAddresses 为空且 host 为 null）：不提前完成，先暂存兜底端口
        assertFalse("Port-only update must NOT finish resolution prematurely",
                acc.onServiceUpdate(41234, Collections.emptyList(), null));
        assertEquals(41234, acc.getPendingPortOnly());
        assertNull(acc.getResolvedEndpoint());

        // 2. 后续回调携带真实本机地址：立即完成并记录本机匹配
        InetAddress loopback = InetAddress.getLoopbackAddress();
        assertTrue("Update with real host address must complete resolution",
                acc.onServiceUpdate(41234, Collections.singletonList(loopback), null));
        PrivilegeSeedManager.WirelessEndpoint resolved = acc.getResolvedEndpoint();
        assertNotNull(resolved);
        assertEquals("127.0.0.1", resolved.host);
        assertEquals(41234, resolved.port);
        assertTrue(acc.isResolvedLocalMatch());

        // 源码守卫：PrivilegeSeedManager 与 WirelessAdbPairer 均在 API 34+ 空地址分包时不注销回调
        String seedSrc = readMainJava("PrivilegeSeedManager.java");
        assertTrue(seedSrc.contains("Api34UpdateAccumulator"));
        assertTrue(seedSrc.contains("probeReachableWirelessEndpoint("));
        String pairSrc = readMainJava("WirelessAdbPairer.java");
        assertTrue(pairSrc.contains("if (!PrivilegeSeedManager.hasAnyHostAddress(addrs, legacyHost))"));
        assertTrue(pairSrc.contains("pendingPortOnly.set(si.getPort())"));
    }

    @Test
    public void nsdTcpProbeSkipsStaleDeadPortAndSelectsLiveEndpoint() throws Exception {
        int deadPort;
        try (ServerSocket deadSock = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            deadPort = deadSock.getLocalPort();
        }

        try (ServerSocket liveSock = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int livePort = liveSock.getLocalPort();

            // 真实 socket 探活：已关闭的死端口返回 null，监听中的活端口返回可用端点
            assertNull("Closed stale port must be rejected by TCP probe",
                    PrivilegeSeedManager.probeReachableWirelessEndpoint("127.0.0.1", deadPort));
            PrivilegeSeedManager.WirelessEndpoint liveEp =
                    PrivilegeSeedManager.probeReachableWirelessEndpoint("127.0.0.1", livePort);
            assertNotNull("Listening port must pass TCP probe", liveEp);
            assertEquals("127.0.0.1", liveEp.host);
            assertEquals(livePort, liveEp.port);

            // 候选列表第一个为僵尸死端口、第二个为活端口 -> 自动跳过死端口返回活端口
            List<PrivilegeSeedManager.WirelessEndpoint> candidates = Arrays.asList(
                    new PrivilegeSeedManager.WirelessEndpoint("127.0.0.1", deadPort),
                    new PrivilegeSeedManager.WirelessEndpoint("127.0.0.1", livePort)
            );
            PrivilegeSeedManager.WirelessEndpoint picked = PrivilegeSeedManager.selectFirstReachableEndpoint(
                    candidates, 350, PrivilegeSeedManager.DEFAULT_ENDPOINT_PROBE);
            assertNotNull(picked);
            assertEquals(livePort, picked.port);

            // 先测 host:port，失败后再测 127.0.0.1:port 回退验证
            List<String> probedOrder = new ArrayList<>();
            PrivilegeSeedManager.WirelessEndpoint fallbackPicked =
                    PrivilegeSeedManager.probeReachableWirelessEndpoint(
                            "192.168.1.88", livePort, 350, (h, p, timeoutMs) -> {
                                probedOrder.add(h + ":" + p);
                                return "127.0.0.1".equals(h) && p == livePort;
                            });
            assertNotNull(fallbackPicked);
            assertEquals("127.0.0.1", fallbackPicked.host);
            assertEquals(livePort, fallbackPicked.port);
            assertEquals(Arrays.asList("192.168.1.88:" + livePort, "127.0.0.1:" + livePort), probedOrder);
        }
    }

    @Test
    public void selfAdbReviverPostTlsCnxnTimingTimeoutPreservesPairedFlagAndRejectClearsIt() throws Exception {
        File tmpDir = Files.createTempDirectory("sm_tls_cnxn_test").toFile();
        try {
            Context ctx = createInMemoryContext(tmpDir, new ConcurrentHashMap<>());

            // 0. 记忆端口读写与 5555 隔离验证
            assertEquals(0, ConfigManager.getLastWirelessAdbPort(ctx));
            ConfigManager.saveLastWirelessAdbEndpoint(ctx, "192.168.1.5", 5555);
            assertEquals("Port 5555 must not overwrite dynamic wireless port memory",
                    0, ConfigManager.getLastWirelessAdbPort(ctx));
            ConfigManager.saveLastWirelessAdbEndpoint(ctx, "192.168.1.5", 43219);
            assertEquals("192.168.1.5", ConfigManager.getLastWirelessAdbHost(ctx));
            assertEquals(43219, ConfigManager.getLastWirelessAdbPort(ctx));

            // 1. 场景 A：服务端升级后主动先发 A_CNXN -> 立即成功，不补发客户端 CNXN，标记已配对并记住端口
            SelfAdbReviver.PostTlsCnxnOutcome serverFirstOutcome = runSimulatedPostTlsExchange((serverSock) -> {
                SelfAdbReviver.sendPacket(serverSock.getOutputStream(),
                        SelfAdbReviver.A_CNXN, SelfAdbReviver.A_VERSION, SelfAdbReviver.MAX_PAYLOAD,
                        "device::\0".getBytes(StandardCharsets.UTF_8));
            }, 600, 1000);
            assertEquals(SelfAdbReviver.PostTlsCnxnStatus.CONNECTED, serverFirstOutcome.status);
            assertFalse("Should accept server-first CNXN without resending", serverFirstOutcome.sentClientCnxn);
            assertNull(SelfAdbReviver.evaluatePostTlsCnxnOutcome(ctx, "127.0.0.1", 40111, serverFirstOutcome));
            assertTrue(ConfigManager.isWirelessAdbPaired(ctx));
            assertEquals(40111, ConfigManager.getLastWirelessAdbPort(ctx));

            // 2. 场景 B：服务端等待客户端先发 A_CNXN 再回复 -> 短超时后立刻发 CNXN 并成功
            final AtomicBoolean serverReceivedClientCnxn = new AtomicBoolean(false);
            SelfAdbReviver.PostTlsCnxnOutcome clientRetryOutcome = runSimulatedPostTlsExchange((serverSock) -> {
                byte[] hdr = new byte[24];
                DataInputStream dis = new DataInputStream(serverSock.getInputStream());
                dis.readFully(hdr);
                ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
                int cmd = bb.getInt();
                bb.getInt();
                bb.getInt();
                int len = bb.getInt();
                if (len > 0) {
                    byte[] body = new byte[len];
                    dis.readFully(body);
                }
                if (cmd == SelfAdbReviver.A_CNXN) {
                    serverReceivedClientCnxn.set(true);
                    SelfAdbReviver.sendPacket(serverSock.getOutputStream(),
                            SelfAdbReviver.A_CNXN, SelfAdbReviver.A_VERSION, SelfAdbReviver.MAX_PAYLOAD,
                            "device::\0".getBytes(StandardCharsets.UTF_8));
                }
            }, 250, 1500);
            assertEquals(SelfAdbReviver.PostTlsCnxnStatus.CONNECTED, clientRetryOutcome.status);
            assertTrue("Must send client CNXN after short initial timeout", clientRetryOutcome.sentClientCnxn);
            assertTrue("Server must have received client CNXN", serverReceivedClientCnxn.get());
            assertNull(SelfAdbReviver.evaluatePostTlsCnxnOutcome(ctx, "192.168.3.9", 40222, clientRetryOutcome));
            assertTrue(ConfigManager.isWirelessAdbPaired(ctx));
            assertEquals("192.168.3.9", ConfigManager.getLastWirelessAdbHost(ctx));
            assertEquals(40222, ConfigManager.getLastWirelessAdbPort(ctx));

            // 3. 场景 C：普通 SocketTimeoutException -> 严禁误清 markWirelessAdbPaired(ctx, false)
            ConfigManager.markWirelessAdbPaired(ctx, true);
            SelfAdbReviver.PostTlsCnxnOutcome timeoutOutcome = runSimulatedPostTlsExchange((serverSock) -> {
                try { Thread.sleep(1200L); } catch (InterruptedException ignored) {}
            }, 200, 300);
            assertEquals(SelfAdbReviver.PostTlsCnxnStatus.TIMEOUT, timeoutOutcome.status);
            SelfAdbReviver.ReviveResult timeoutResult =
                    SelfAdbReviver.evaluatePostTlsCnxnOutcome(ctx, "127.0.0.1", 40222, timeoutOutcome);
            assertNotNull(timeoutResult);
            assertFalse(timeoutResult.tlsHandshakeOk);
            assertTrue("Timeout must NOT clear wireless_adb_paired flag",
                    ConfigManager.isWirelessAdbPaired(ctx));
            assertTrue("Timeout detail should explain paired state was preserved",
                    timeoutResult.detail.contains("已保留配对状态"));

            // 4. 场景 D：对端在 TLS 握手后立即 EOF/关闭拒绝 -> 清除配对标记并提示重新配对
            ConfigManager.markWirelessAdbPaired(ctx, true);
            SelfAdbReviver.PostTlsCnxnOutcome eofOutcome = runSimulatedPostTlsExchange((serverSock) -> {
                serverSock.close();
            }, 600, 600);
            assertEquals(SelfAdbReviver.PostTlsCnxnStatus.PEER_REJECTED, eofOutcome.status);
            SelfAdbReviver.ReviveResult rejectResult =
                    SelfAdbReviver.evaluatePostTlsCnxnOutcome(ctx, "127.0.0.1", 40222, eofOutcome);
            assertNotNull(rejectResult);
            assertFalse(rejectResult.tlsHandshakeOk);
            assertFalse("Explicit peer EOF rejection must clear wireless_adb_paired flag",
                    ConfigManager.isWirelessAdbPaired(ctx));
            assertTrue("Peer rejection detail must prompt re-pairing",
                    rejectResult.detail.contains("尚未授信") && rejectResult.detail.contains("6 位配对码"));
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    @Test
    public void selfDiagnosticsLogsSafelyOnJvmAndMainActivityWizardExposesManualPortAndUnconditionalFeedback() throws Exception {
        // 1. SelfDiagnostics.log 纯 JVM 调用不崩且写入内存事件 + 源码同步输出到 android.util.Log
        SelfDiagnostics.log("ADB_REVIVE", "jvm-safe-log-check-427");
        JSONArray recent = SelfDiagnostics.getRecentEventsJson();
        boolean found = false;
        for (int i = 0; i < recent.length(); i++) {
            if (recent.optString(i, "").contains("jvm-safe-log-check-427")) {
                found = true;
                break;
            }
        }
        assertTrue("SelfDiagnostics.log must still append to in-memory ring buffer", found);
        String diagSrc = readMainJava("SelfDiagnostics.java");
        assertTrue("SelfDiagnostics.log must mirror to android.util.Log ShellMindDiag",
                diagSrc.contains("android.util.Log.i(\"ShellMindDiag\", line)"));

        // 2. WirelessPairingWizardDialog 无线调试向导修复：无条件显示直连唤醒状态 + 手动 5 位连接端口 + 交互 5555 授信
        String wizardSrc = readMainJava("WirelessPairingWizardDialog.java");
        int wizardStart = wizardSrc.indexOf("public void showWirelessPairingStepWizard()");
        assertTrue("showWirelessPairingStepWizard must exist", wizardStart > 0);
        int wizardEnd = wizardSrc.indexOf("private void updateWirelessPairPortBanner(", wizardStart);
        assertTrue("updateWirelessPairPortBanner must follow wizard", wizardEnd > wizardStart);
        String wizardBody = wizardSrc.substring(wizardStart, wizardEnd);

        assertFalse("Must remove !hasDesktopHost bug that hid direct wake status when PC host is bound",
                wizardBody.contains("if (!hasDesktopHost && directWakeStatusText[0] != null"));
        assertTrue("Must render directWakeStatusText unconditionally inside quickWakeCard",
                wizardBody.contains("if (directWakeStatusText[0] != null && !directWakeStatusText[0].isEmpty())"));
        assertTrue("Must expose manual 5-digit connect port input",
                wizardBody.contains("手动填 5 位连接端口"));
        assertTrue("Must expose connect-by-port action button",
                wizardBody.contains("按端口连接唤醒"));
        assertTrue("Manual direct wake must allow interactive 5555 key bind",
                wizardBody.contains("triggerDirectConnectWake.accept(0, true)")
                        && wizardBody.contains("triggerDirectConnectWake.accept(parsedPort, true)"));
    }

    private interface ServerAction {
        void handle(Socket serverSock) throws Exception;
    }

    private static SelfAdbReviver.PostTlsCnxnOutcome runSimulatedPostTlsExchange(
            ServerAction serverAction, int initialTimeoutMs, int postSendTimeoutMs) throws Exception {
        final AtomicReference<Throwable> serverErr = new AtomicReference<>(null);
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int port = ss.getLocalPort();
            Thread serverThread = new Thread(() -> {
                try (Socket accepted = ss.accept()) {
                    accepted.setSoTimeout(2500);
                    serverAction.handle(accepted);
                } catch (Throwable t) {
                    serverErr.set(t);
                }
            }, "sm-test-post-tls");
            serverThread.setDaemon(true);
            serverThread.start();

            try (Socket client = new Socket("127.0.0.1", port)) {
                OutputStream out = client.getOutputStream();
                return SelfAdbReviver.exchangePostTlsCnxn(
                        client, client.getInputStream(), out, initialTimeoutMs, postSendTimeoutMs);
            } finally {
                serverThread.join(2000L);
            }
        }
    }

    private static String readMainJava(String fileName) throws Exception {
        File direct = new File("src/main/java/io/github/shellmind/" + fileName);
        if (!direct.exists()) {
            direct = new File("app/src/main/java/io/github/shellmind/" + fileName);
        }
        assertTrue("Main source file must exist: " + direct.getPath(), direct.exists());
        return new String(Files.readAllBytes(direct.toPath()), StandardCharsets.UTF_8);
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
