package io.github.shellmind;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * ShellMind 阶段二全双工加密实时流客户端 (ExoE2eeStreamClient) 纯 JVM 端到端单元测试：
 * 1. URL 转换（http:// frp -> ws://, https:// -> wss://）+ HKDF-SHA256 双向密钥派生 + 帧级 AES-GCM 加解密与防篡改；
 * 2. 真实 TCP RFC 6455 握手验签 + 5 类多路复用帧（session.mirror / session.delta / decision.sync / control.ack / Ping-Pong）；
 * 3. 伪造服务端 authTagB64 立即拒连（绝不进入已连接态）；
 * 4. 重放与乱序 seq 帧严格拦截并主动断连；
 * 5. Wi-Fi 切 5G 断线自动重连携带 resumeFromSeq 无缝补帧（0 丢字 0 重复）+ resync_required 窗口溢出通知；
 * 6. relay.command 毫秒级先回加密 relay.ack，再经支付/密码物理硬红线守卫执行并回发加密 relay.result (blockedBySafetyGuard: true)；
 * 7. 单帧上限防 DoS、主动 close() 干净退出与零彩色 emoji/商业硬编码守卫。
 */
public class ExoE2eeStreamClientTest {

    private static final byte[] FIXED_KEY_32 = makeKey32();
    private static final String FIXED_KEY_B64 = Base64.getEncoder().encodeToString(FIXED_KEY_32);
    private static final String FIXED_KEY_ID = "9c4e71a2";
    private static final SecureRandom RNG = new SecureRandom();

    private static byte[] makeKey32() {
        byte[] b = new byte[32];
        for (int i = 0; i < 32; i++) b[i] = (byte) (0x41 + i);
        return b;
    }

    // 1. WebSocket URI 转换、HKDF-SHA256 方向隔离与帧级 AES-256-GCM 加解密/防篡改
    @Test
    public void wsUriConversionHkdfDerivationAndFrameAesGcmTamperGuard() throws Exception {
        URI frpWs = ExoE2eeStreamClient.resolveWebSocketUri("http://47.100.12.34:18957");
        assertEquals("ws://47.100.12.34:18957/api/exoskeleton/v1/e2ee/stream", frpWs.toString());

        URI domainWss = ExoE2eeStreamClient.resolveWebSocketUri("https://frp.my-lab.example/");
        assertEquals("wss://frp.my-lab.example/api/exoskeleton/v1/e2ee/stream", domainWss.toString());

        URI directWs = ExoE2eeStreamClient.resolveWebSocketUri("ws://127.0.0.1:18958/api/exoskeleton/v1/e2ee/stream");
        assertEquals("ws://127.0.0.1:18958/api/exoskeleton/v1/e2ee/stream", directWs.toString());

        // HKDF-SHA256 确定性派生，c2sKey 与 s2cKey 严格不同且长度均为 32 字节
        String cNonce = Base64.getEncoder().encodeToString("client-nonce-001".getBytes(StandardCharsets.UTF_8));
        String sNonce = Base64.getEncoder().encodeToString("server-nonce-002".getBytes(StandardCharsets.UTF_8));
        ExoE2eeStreamClient.SessionKeys k1 = ExoE2eeStreamClient.deriveSessionKeys(FIXED_KEY_32, cNonce, sNonce);
        ExoE2eeStreamClient.SessionKeys k2 = ExoE2eeStreamClient.deriveSessionKeys(FIXED_KEY_32, cNonce, sNonce);
        assertEquals(32, k1.c2sKey.length);
        assertEquals(32, k1.s2cKey.length);
        assertArrayEquals(k1.c2sKey, k2.c2sKey);
        assertArrayEquals(k1.s2cKey, k2.s2cKey);
        assertFalse("c2sKey and s2cKey MUST be direction-isolated", Arrays.equals(k1.c2sKey, k1.s2cKey));

        // 帧级加密信封格式 { s, iv, ct, tag } + AAD 校验 + 篡改拒绝
        JSONObject payload = new JSONObject().put("type", "session.delta").put("delta", "你好世界");
        JSONObject env = ExoE2eeStreamClient.encryptStreamEnvelope(
                k1.s2cKey, ExoE2eeStreamClient.DIR_S2C, 7L, "dev-01", payload, null);
        assertEquals(7L, env.getLong("s"));
        assertTrue(env.has("iv") && env.has("ct") && env.has("tag"));

        JSONObject dec = ExoE2eeStreamClient.decryptStreamEnvelope(
                k1.s2cKey, ExoE2eeStreamClient.DIR_S2C, "dev-01", env);
        assertEquals("你好世界", dec.getString("delta"));

        // 方向错误 -> AAD 验签失败
        try {
            ExoE2eeStreamClient.decryptStreamEnvelope(k1.s2cKey, ExoE2eeStreamClient.DIR_C2S, "dev-01", env);
            fail("Wrong direction AAD must fail decryption");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("decrypt_failed"));
        }

        // seq 篡改 -> AAD 验签失败
        JSONObject badSeq = new JSONObject(env.toString()).put("s", 8L);
        try {
            ExoE2eeStreamClient.decryptStreamEnvelope(k1.s2cKey, ExoE2eeStreamClient.DIR_S2C, "dev-01", badSeq);
            fail("Tampered seq must fail AAD verification");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("decrypt_failed"));
        }

        // tag 篡改 -> AES-GCM 验签失败
        byte[] rawTag = Base64.getDecoder().decode(env.getString("tag"));
        rawTag[0] ^= 0x5A;
        JSONObject badTag = new JSONObject(env.toString())
                .put("tag", Base64.getEncoder().encodeToString(rawTag));
        try {
            ExoE2eeStreamClient.decryptStreamEnvelope(k1.s2cKey, ExoE2eeStreamClient.DIR_S2C, "dev-01", badTag);
            fail("Tampered GCM tag must fail verification");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("decrypt_failed"));
        }
    }

    // 2. 真实 TCP RFC 6455 握手验签 + 双向加密 5 类业务帧（session.mirror / session.delta / decision.sync / control.ack / Ping-Pong）
    @Test
    public void fullDuplexStreamHandshakeBidirectionalEncryptedFramesAndPingPong() throws Exception {
        final List<JSONObject> serverReceivedC2s = new CopyOnWriteArrayList<>();
        final List<Long> serverReceivedSeqs = new CopyOnWriteArrayList<>();
        final AtomicBoolean serverGotPong = new AtomicBoolean(false);
        final CountDownLatch serverGotThreeClientFrames = new CountDownLatch(3);
        final CountDownLatch clientGotAllInbound = new CountDownLatch(5); // mirror + 2 deltas + decision + controlAck
        final StringBuilder streamedText = new StringBuilder();
        final AtomicReference<String> mirroredSid = new AtomicReference<>("");
        final AtomicReference<String> decisionQid = new AtomicReference<>("");
        final AtomicReference<String> controlActionAck = new AtomicReference<>("");

        try (ServerSocket ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            int port = ss.getLocalPort();
            Thread serverTh = new Thread(() -> {
                try (Socket sock = ss.accept()) {
                    sock.setSoTimeout(5000);
                    BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
                    OutputStream out = sock.getOutputStream();
                    ServerHandshakeCtx hs = acceptWsAndHello(in, out, "sess-main-1", 0, 0L, false);

                    // 服务端下发 Ping -> 测客户端自动回掩码 Pong
                    ExoE2eeStreamClient.writeWsFrame(out, ExoE2eeStreamClient.OPCODE_PING,
                            "hb-ping-1".getBytes(StandardCharsets.US_ASCII), false);

                    // 服务端连续下发 5 条加密业务帧（seq 1..5）
                    sendServerEncrypted(out, hs, 1L, new JSONObject()
                            .put("type", "session.mirror")
                            .put("sessionId", "sess-main-1")
                            .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("text", "历史消息"))));
                    sendServerEncrypted(out, hs, 2L, new JSONObject()
                            .put("type", "session.delta")
                            .put("sessionId", "sess-main-1")
                            .put("delta", "正在分析"));
                    sendServerEncrypted(out, hs, 3L, new JSONObject()
                            .put("type", "session.delta")
                            .put("sessionId", "sess-main-1")
                            .put("delta", "全部日志。"));
                    sendServerEncrypted(out, hs, 4L, new JSONObject()
                            .put("type", "decision.sync")
                            .put("questionId", "q-stream-7")
                            .put("title", "是否应用补丁"));
                    sendServerEncrypted(out, hs, 5L, new JSONObject()
                            .put("type", "control.ack")
                            .put("action", "switch_workspace")
                            .put("ok", true));

                    // 读取客户端上行帧（Pong + 3 条加密 C2S 业务帧）
                    long lastClientSeq = 0L;
                    while (serverReceivedC2s.size() < 3 || !serverGotPong.get()) {
                        ExoE2eeStreamClient.WsFrame f = ExoE2eeStreamClient.readSingleWsFrame(in, 1024 * 1024);
                        if (f == null || f.opcode == ExoE2eeStreamClient.OPCODE_CLOSE) break;
                        if (f.opcode == ExoE2eeStreamClient.OPCODE_PONG) {
                            if ("hb-ping-1".equals(new String(f.payload, StandardCharsets.US_ASCII))) {
                                serverGotPong.set(true);
                            }
                            continue;
                        }
                        if (f.opcode == ExoE2eeStreamClient.OPCODE_TEXT) {
                            JSONObject env = new JSONObject(new String(f.payload, StandardCharsets.UTF_8));
                            long seq = env.getLong("s");
                            assertTrue("Client seq must strictly increase", seq > lastClientSeq);
                            lastClientSeq = seq;
                            serverReceivedSeqs.add(seq);
                            JSONObject plain = ExoE2eeStreamClient.decryptStreamEnvelope(
                                    hs.keys.c2sKey, ExoE2eeStreamClient.DIR_C2S, hs.deviceId, env);
                            serverReceivedC2s.add(plain);
                            serverGotThreeClientFrames.countDown();
                        }
                    }
                    Thread.sleep(200L);
                } catch (Throwable ignored) {}
            }, "sm-test-stream-srv-1");
            serverTh.setDaemon(true);
            serverTh.start();

            CountDownLatch connectedLatch = new CountDownLatch(1);
            ExoE2eeStreamClient.Config cfg = ExoE2eeStreamClient.Config.builder()
                    .baseUrl("http://127.0.0.1:" + port)
                    .deviceId("shellmind-stream-01")
                    .keyId(FIXED_KEY_ID)
                    .e2eeKeyB64(FIXED_KEY_B64)
                    .bearerToken("tok_stream_1")
                    .autoReconnect(false)
                    .pingIntervalMs(60_000L)
                    .build();

            ExoE2eeStreamClient client = new ExoE2eeStreamClient(cfg, new ExoE2eeStreamClient.StreamListener() {
                @Override
                public void onConnected(ExoE2eeStreamClient.HandshakeInfo info) {
                    connectedLatch.countDown();
                }

                @Override
                public void onSessionMirror(String sessionId, JSONObject frame) {
                    mirroredSid.set(sessionId);
                    clientGotAllInbound.countDown();
                }

                @Override
                public void onSessionDelta(String sessionId, JSONObject frame) {
                    streamedText.append(frame.optString("delta", ""));
                    clientGotAllInbound.countDown();
                }

                @Override
                public void onDecisionSync(JSONObject frame) {
                    decisionQid.set(frame.optString("questionId", ""));
                    clientGotAllInbound.countDown();
                }

                @Override
                public void onControlAck(JSONObject frame) {
                    controlActionAck.set(frame.optString("action", ""));
                    clientGotAllInbound.countDown();
                }
            });

            client.start();
            try {
                assertTrue("Client must complete RFC6455 + HKDF handshake",
                        connectedLatch.await(4, TimeUnit.SECONDS));
                assertTrue(client.isConnected());
                assertEquals("sess-main-1", client.getActiveSessionId());

                assertTrue(client.sendSessionMessage("sess-main-1", "帮我看看最新构建日志", null));
                assertTrue(client.sendDecisionResolve("q-stream-7", "同意继续", "放行"));
                assertTrue(client.sendControlAction("switch_workspace", new JSONObject().put("workspace", "demo")));

                assertTrue("Client must receive all 5 encrypted inbound frames",
                        clientGotAllInbound.await(4, TimeUnit.SECONDS));
                assertTrue("Server must receive all 3 encrypted client frames",
                        serverGotThreeClientFrames.await(4, TimeUnit.SECONDS));

                assertEquals("sess-main-1", mirroredSid.get());
                assertEquals("正在分析全部日志。", streamedText.toString());
                assertEquals("q-stream-7", decisionQid.get());
                assertEquals("switch_workspace", controlActionAck.get());
                assertEquals(5L, client.getLastAckSeq());
                assertTrue("Client must auto-reply Pong to server Ping", serverGotPong.get());
                assertEquals(Arrays.asList(1L, 2L, 3L), serverReceivedSeqs);
                assertEquals("session.send", serverReceivedC2s.get(0).getString("type"));
                assertEquals("decision.resolve", serverReceivedC2s.get(1).getString("type"));
                assertEquals("control.action", serverReceivedC2s.get(2).getString("type"));
            } finally {
                client.close();
            }
            assertTrue(client.isClosed());
            assertFalse(client.isConnected());
        }
    }

    // 3. 伪造服务端 authTagB64 必须立即拒绝并触发 onSecurityError，绝不进入已连接态
    @Test
    public void forgedServerHelloAuthTagIsRejectedImmediately() throws Exception {
        final AtomicBoolean connectedCalled = new AtomicBoolean(false);
        final AtomicReference<String> securityCode = new AtomicReference<>("");
        final CountDownLatch secLatch = new CountDownLatch(1);

        try (ServerSocket ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            int port = ss.getLocalPort();
            Thread srv = new Thread(() -> {
                try (Socket sock = ss.accept()) {
                    sock.setSoTimeout(4000);
                    BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
                    OutputStream out = sock.getOutputStream();
                    // 故意传 corruptAuthTag=true，伪造服务端 HMAC 标签
                    acceptWsAndHello(in, out, "sess-evil", 0, 0L, true);
                    Thread.sleep(200L);
                } catch (Throwable ignored) {}
            }, "sm-test-stream-forged-srv");
            srv.setDaemon(true);
            srv.start();

            ExoE2eeStreamClient.Config cfg = ExoE2eeStreamClient.Config.builder()
                    .baseUrl("http://127.0.0.1:" + port)
                    .deviceId("shellmind-forged-check")
                    .keyId(FIXED_KEY_ID)
                    .e2eeKeyB64(FIXED_KEY_B64)
                    .autoReconnect(true)
                    .build();

            ExoE2eeStreamClient client = new ExoE2eeStreamClient(cfg, new ExoE2eeStreamClient.StreamListener() {
                @Override public void onConnected(ExoE2eeStreamClient.HandshakeInfo info) { connectedCalled.set(true); }
                @Override public void onSecurityError(String code, String message) {
                    securityCode.set(code);
                    secLatch.countDown();
                }
            });
            client.start();
            try {
                assertTrue("Security error must fire on forged authTag", secLatch.await(4, TimeUnit.SECONDS));
                assertFalse("Forged server must NEVER trigger onConnected", connectedCalled.get());
                assertTrue(securityCode.get().contains("invalid_server_auth_tag"));
                assertFalse(client.isConnected());
            } finally {
                client.close();
            }
        }
    }

    // 4. 重放与乱序 seq 帧严格拒绝并主动断开连接，绝不投递重放载荷
    @Test
    public void replayOrOutOfOrderSeqFrameTriggersSecurityDisconnect() throws Exception {
        final List<String> deliveredDeltas = new CopyOnWriteArrayList<>();
        final AtomicReference<String> secErr = new AtomicReference<>("");
        final CountDownLatch secLatch = new CountDownLatch(1);

        try (ServerSocket ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            int port = ss.getLocalPort();
            Thread srv = new Thread(() -> {
                try (Socket sock = ss.accept()) {
                    sock.setSoTimeout(4000);
                    BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
                    OutputStream out = sock.getOutputStream();
                    ServerHandshakeCtx hs = acceptWsAndHello(in, out, "sess-replay", 0, 0L, false);

                    sendServerEncrypted(out, hs, 1L, new JSONObject().put("type", "session.delta").put("delta", "A"));
                    sendServerEncrypted(out, hs, 2L, new JSONObject().put("type", "session.delta").put("delta", "B"));
                    // 重放 seq=2（旧序号）-> 必须被客户端拦截断连！
                    sendServerEncrypted(out, hs, 2L, new JSONObject().put("type", "session.delta").put("delta", "REPLAY_EVIL"));
                    Thread.sleep(300L);
                } catch (Throwable ignored) {}
            }, "sm-test-stream-replay-srv");
            srv.setDaemon(true);
            srv.start();

            ExoE2eeStreamClient.Config cfg = ExoE2eeStreamClient.Config.builder()
                    .baseUrl("http://127.0.0.1:" + port)
                    .deviceId("shellmind-replay-dev")
                    .keyId(FIXED_KEY_ID)
                    .e2eeKeyB64(FIXED_KEY_B64)
                    .autoReconnect(false)
                    .build();

            ExoE2eeStreamClient client = new ExoE2eeStreamClient(cfg, new ExoE2eeStreamClient.StreamListener() {
                @Override public void onSessionDelta(String sid, JSONObject frame) {
                    deliveredDeltas.add(frame.optString("delta", ""));
                }
                @Override public void onSecurityError(String code, String message) {
                    secErr.set(code);
                    secLatch.countDown();
                }
            });
            client.start();
            try {
                assertTrue("Replay frame must trigger onSecurityError", secLatch.await(4, TimeUnit.SECONDS));
                assertTrue(secErr.get().contains("replay_or_out_of_order_seq"));
                assertEquals(Arrays.asList("A", "B"), deliveredDeltas);
                assertFalse("Replayed payload must NEVER reach listener", deliveredDeltas.contains("REPLAY_EVIL"));
            } finally {
                client.close();
            }
        }
    }

    // 5. Wi-Fi 切 5G 断线自动重连携带 resumeFromSeq 无缝补帧（0 丢字 0 重复）+ resync_required 窗口溢出回调
    @Test
    public void reconnectCarriesResumeFromSeqReplaysMissedFramesAndHandlesResyncRequired() throws Exception {
        final AtomicInteger connCount = new AtomicInteger(0);
        final AtomicLong observedResumeSeq = new AtomicLong(-1L);
        final AtomicReference<String> observedResumeSid = new AtomicReference<>("");
        final List<String> allDeltas = new CopyOnWriteArrayList<>();
        final CountDownLatch gotAllFourDeltas = new CountDownLatch(4);
        final CountDownLatch gotResync = new CountDownLatch(1);
        final AtomicLong resyncEarliest = new AtomicLong(0L);
        final AtomicLong resyncLatest = new AtomicLong(0L);

        try (ServerSocket ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            int port = ss.getLocalPort();
            Thread srv = new Thread(() -> {
                while (!ss.isClosed() && connCount.get() < 2) {
                    try (Socket sock = ss.accept()) {
                        sock.setSoTimeout(4000);
                        int n = connCount.incrementAndGet();
                        BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
                        OutputStream out = sock.getOutputStream();
                        if (n == 1) {
                            ServerHandshakeCtx hs = acceptWsAndHello(in, out, "sess-roam-1", 0, 2L, false);
                            sendServerEncrypted(out, hs, 1L, new JSONObject().put("type", "session.delta").put("delta", "第1段-"));
                            sendServerEncrypted(out, hs, 2L, new JSONObject().put("type", "session.delta").put("delta", "第2段-"));
                            // 模拟 Wi-Fi 切换 5G 时突然断链（未发 Close 直接断开 TCP）
                            Thread.sleep(100L);
                        } else {
                            ServerHandshakeCtx hs = acceptWsAndHello(in, out, "sess-roam-1", 2, 4L, false);
                            observedResumeSeq.set(hs.resumeFromSeq);
                            observedResumeSid.set(hs.clientSessionId);
                            // 服务端按 RingBuffer 补发 (resumeFromSeq=2, 4] 的 3 和 4
                            sendServerEncrypted(out, hs, 3L, new JSONObject().put("type", "session.delta").put("delta", "第3段-"));
                            sendServerEncrypted(out, hs, 4L, new JSONObject().put("type", "session.delta").put("delta", "第4段"));
                            // 再推一条 resync_required 验证窗口溢出通知
                            sendServerEncrypted(out, hs, 5L, new JSONObject()
                                    .put("type", "resync_required")
                                    .put("earliestSeq", 100L)
                                    .put("latestSeq", 120L));
                            Thread.sleep(300L);
                        }
                    } catch (Throwable ignored) {}
                }
            }, "sm-test-stream-resume-srv");
            srv.setDaemon(true);
            srv.start();

            ExoE2eeStreamClient.Config cfg = ExoE2eeStreamClient.Config.builder()
                    .baseUrl("http://127.0.0.1:" + port)
                    .deviceId("shellmind-roam-dev")
                    .keyId(FIXED_KEY_ID)
                    .e2eeKeyB64(FIXED_KEY_B64)
                    .autoReconnect(true)
                    .build();

            ExoE2eeStreamClient client = new ExoE2eeStreamClient(
                    cfg,
                    new ExoE2eeStreamClient.StreamListener() {
                        @Override
                        public void onSessionDelta(String sid, JSONObject frame) {
                            allDeltas.add(frame.optString("delta", ""));
                            gotAllFourDeltas.countDown();
                        }

                        @Override
                        public void onResyncRequired(long earliestSeq, long latestSeq, JSONObject rawFrame) {
                            resyncEarliest.set(earliestSeq);
                            resyncLatest.set(latestSeq);
                            gotResync.countDown();
                        }
                    },
                    null,
                    () -> true,
                    ms -> {} // 虚拟退避免等
            );

            client.start();
            try {
                assertTrue("All 4 seamless deltas across disconnect must arrive",
                        gotAllFourDeltas.await(4, TimeUnit.SECONDS));
                assertTrue("resync_required must be delivered", gotResync.await(4, TimeUnit.SECONDS));

                assertEquals(2L, observedResumeSeq.get());
                assertEquals("sess-roam-1", observedResumeSid.get());
                assertEquals("第1段-第2段-第3段-第4段", String.join("", allDeltas));
                assertEquals(100L, resyncEarliest.get());
                assertEquals(120L, resyncLatest.get());
                assertEquals(120L, client.getLastAckSeq());
            } finally {
                client.close();
            }
        }
    }

    // 6. relay.command 秒回加密 relay.ack + 经支付/密码物理红线守卫执行并回发加密 relay.result
    @Test
    public void relayCommandSendsImmediateAckAndEnforcesSafetyGuardResult() throws Exception {
        final List<JSONObject> serverObserved = new CopyOnWriteArrayList<>();
        final CountDownLatch gotAllFourResponses = new CountDownLatch(4); // 2 acks + 2 results

        try (ServerSocket ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            int port = ss.getLocalPort();
            Thread srv = new Thread(() -> {
                try (Socket sock = ss.accept()) {
                    sock.setSoTimeout(5000);
                    BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
                    OutputStream out = sock.getOutputStream();
                    ServerHandshakeCtx hs = acceptWsAndHello(in, out, "sess-relay-1", 0, 0L, false);

                    // 指令 1：普通 ping
                    sendServerEncrypted(out, hs, 1L, new JSONObject()
                            .put("type", "relay.command")
                            .put("commandId", "cmd-ws-ping-1")
                            .put("commandType", "ping")
                            .put("payload", new JSONObject())
                            .put("createdAt", "2026-12-23T18:00:00Z"));
                    // 指令 2：触碰支付确认红线
                    sendServerEncrypted(out, hs, 2L, new JSONObject()
                            .put("type", "relay.command")
                            .put("commandId", "cmd-ws-pay-2")
                            .put("commandType", "mobile_action")
                            .put("payload", new JSONObject()
                                    .put("op", "bg_act_batch")
                                    .put("click_text", "确认支付 299.00 元"))
                            .put("createdAt", "2026-12-23T18:00:01Z"));

                    long lastClientSeq = 0L;
                    while (serverObserved.size() < 4) {
                        ExoE2eeStreamClient.WsFrame f = ExoE2eeStreamClient.readSingleWsFrame(in, 1024 * 1024);
                        if (f == null || f.opcode == ExoE2eeStreamClient.OPCODE_CLOSE) break;
                        if (f.opcode != ExoE2eeStreamClient.OPCODE_TEXT) continue;
                        JSONObject env = new JSONObject(new String(f.payload, StandardCharsets.UTF_8));
                        long seq = env.getLong("s");
                        assertTrue(seq > lastClientSeq);
                        lastClientSeq = seq;
                        JSONObject plain = ExoE2eeStreamClient.decryptStreamEnvelope(
                                hs.keys.c2sKey, ExoE2eeStreamClient.DIR_C2S, hs.deviceId, env);
                        serverObserved.add(plain);
                        gotAllFourResponses.countDown();
                    }
                    Thread.sleep(150L);
                } catch (Throwable ignored) {}
            }, "sm-test-stream-relay-srv");
            srv.setDaemon(true);
            srv.start();

            ExoE2eeStreamClient.Config cfg = ExoE2eeStreamClient.Config.builder()
                    .baseUrl("http://127.0.0.1:" + port)
                    .deviceId("shellmind-ws-relay")
                    .keyId(FIXED_KEY_ID)
                    .e2eeKeyB64(FIXED_KEY_B64)
                    .autoReconnect(false)
                    .build();

            RemoteRelayCommandPoller.CommandExecutor guardedExec = cmd -> {
                if ("ping".equals(cmd.commandType)) {
                    JSONObject res = new JSONObject();
                    try { res.put("online", true).put("transport", "ws_e2ee"); } catch (Throwable ignored) {}
                    return RemoteRelayCommandPoller.ExecutionOutcome.success(res);
                }
                RemoteRelayCommandPoller.SafetyGuardVerdict v = RemoteRelayCommandPoller.evaluateSafetyGuard(
                        false, false, "", "", Collections.emptySet(), cmd.commandType, cmd.payload);
                if (v.blocked) {
                    return RemoteRelayCommandPoller.ExecutionOutcome.blocked(v.reason);
                }
                return RemoteRelayCommandPoller.ExecutionOutcome.success(new JSONObject());
            };

            ExoE2eeStreamClient client = new ExoE2eeStreamClient(
                    cfg, new ExoE2eeStreamClient.StreamListener() {}, guardedExec, () -> true, ms -> {});
            client.start();
            try {
                assertTrue("Server must receive both relay.ack and both relay.result frames",
                        gotAllFourResponses.await(4, TimeUnit.SECONDS));

                int idxPingAck = findFrameIndex(serverObserved, "relay.ack", "cmd-ws-ping-1");
                int idxPingRes = findFrameIndex(serverObserved, "relay.result", "cmd-ws-ping-1");
                int idxPayAck = findFrameIndex(serverObserved, "relay.ack", "cmd-ws-pay-2");
                int idxPayRes = findFrameIndex(serverObserved, "relay.result", "cmd-ws-pay-2");

                assertTrue("relay.ack for ping must arrive", idxPingAck >= 0);
                assertTrue("relay.result for ping must arrive", idxPingRes >= 0);
                assertTrue("relay.ack MUST arrive before relay.result", idxPingAck < idxPingRes);

                assertTrue("relay.ack for pay command must arrive", idxPayAck >= 0);
                assertTrue("relay.result for pay command must arrive", idxPayRes >= 0);
                assertTrue("relay.ack MUST arrive before blocked relay.result", idxPayAck < idxPayRes);

                JSONObject pingRes = serverObserved.get(idxPingRes);
                assertTrue(pingRes.getBoolean("ok"));
                assertEquals("ws_e2ee", pingRes.getJSONObject("result").getString("transport"));

                JSONObject payRes = serverObserved.get(idxPayRes);
                assertFalse("Payment confirm must fail", payRes.getBoolean("ok"));
                assertTrue("Payment confirm must propagate blockedBySafetyGuard=true",
                        payRes.optBoolean("blockedBySafetyGuard", false));
                assertFalse("Blocked command must not leak result", payRes.has("result"));
            } finally {
                client.close();
            }
        }
    }

    // 7. 单帧上限防 DoS + 退避阶梯 + 零彩色 emoji/零商业硬编码守卫
    @Test
    public void frameSizeLimitBackoffScheduleAndComplianceGuard() throws Exception {
        // 单帧超限必须抛出 IOException 防 OOM
        ByteArrayOutputStream bigWire = new ByteArrayOutputStream();
        ExoE2eeStreamClient.writeWsFrame(bigWire, ExoE2eeStreamClient.OPCODE_TEXT, new byte[2048], false);
        try {
            ExoE2eeStreamClient.readSingleWsFrame(
                    new java.io.ByteArrayInputStream(bigWire.toByteArray()), 1024);
            fail("Oversized WebSocket frame must be rejected");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("ws_frame_too_large"));
        }

        // 重连指数退避阶梯
        assertEquals(1_000L, ExoE2eeStreamClient.computeReconnectBackoffMs(1));
        assertEquals(2_000L, ExoE2eeStreamClient.computeReconnectBackoffMs(2));
        assertEquals(5_000L, ExoE2eeStreamClient.computeReconnectBackoffMs(3));
        assertEquals(15_000L, ExoE2eeStreamClient.computeReconnectBackoffMs(4));
        assertEquals(30_000L, ExoE2eeStreamClient.computeReconnectBackoffMs(5));
        assertEquals(30_000L, ExoE2eeStreamClient.computeReconnectBackoffMs(10));

        // 合规守卫：零彩色 emoji、零商业硬编码
        File f = new File("src/main/java/io/github/shellmind/ExoE2eeStreamClient.java");
        if (!f.exists()) f = new File("app/src/main/java/io/github/shellmind/ExoE2eeStreamClient.java");
        String src = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        assertFalse("ExoE2eeStreamClient must contain zero color emoji", MonoIcons.containsColorEmoji(src));
        for (String banned : Arrays.asList("com.android.chrome", "com.microsoft.emmx", "tailscale.com", "cloudflare.com")) {
            assertFalse("Must not hardcode commercial domain/pkg: " + banned, src.contains(banned));
        }
    }

    // 8. 与电脑端 Node.js daemon/e2ee-stream.mjs 跨平台逐字节确定性向量 100% 对拍
    @Test
    public void crossPlatformDeterministicVectorMatchesNodeJsByteForByte() throws Exception {
        byte[] key32 = new byte[32];
        for (int i = 0; i < 32; i++) key32[i] = (byte) i;
        String clientNonceB64 = "EBESExQVFhcYGRobHB0eHw==";
        String serverNonceB64 = "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8=";
        String deviceId = "phone-vec-1";
        byte[] iv12 = Base64.getDecoder().decode("oKGio6Slpqeoqaqr");
        byte[] exactJsonBytes = "{\"type\":\"session.delta\",\"kind\":\"token\",\"text\":\"你好\"}"
                .getBytes(StandardCharsets.UTF_8);

        ExoE2eeStreamClient.SessionKeys keys = ExoE2eeStreamClient.deriveSessionKeys(
                key32, clientNonceB64, serverNonceB64);
        assertEquals("5e15409ac67d6a1925b6b1cbc9dd76cb3593d342638bd63705f1d3d7832e7bdc",
                ExoE2eeCrypto.bytesToHex(keys.c2sKey));
        assertEquals("010c4af7100f5d7d6f46937b886b379aa3712d939c1dc1b494248d28e3b9f5f5",
                ExoE2eeCrypto.bytesToHex(keys.s2cKey));

        String authTagB64 = ExoE2eeStreamClient.computeServerHelloAuthTagB64(
                keys.s2cKey, clientNonceB64, serverNonceB64, deviceId);
        assertEquals("KO0nHmGbtu4OBH1AZ1bXTYgubKejtwtOTsnWGfQ/foI=", authTagB64);

        JSONObject encrypted = ExoE2eeStreamClient.encryptStreamRawBytes(
                keys.s2cKey, ExoE2eeStreamClient.DIR_S2C, 1L, deviceId, exactJsonBytes, iv12);
        assertEquals("tM9Gpf1VEhK5NF+H2W8jpeaqJJLkA/1qS6nI3JYBkIq8hEgCAO6vNKHEGTWLvapM3BdnacAZWw==",
                encrypted.getString("ct"));
        assertEquals("7FhDoox9rz0JMq4SdQ9gfA==", encrypted.getString("tag"));

        // 反向直接解密 Node.js 实产密文信封
        JSONObject nodeProducedEnv = new JSONObject()
                .put("s", 1L)
                .put("iv", "oKGio6Slpqeoqaqr")
                .put("ct", "tM9Gpf1VEhK5NF+H2W8jpeaqJJLkA/1qS6nI3JYBkIq8hEgCAO6vNKHEGTWLvapM3BdnacAZWw==")
                .put("tag", "7FhDoox9rz0JMq4SdQ9gfA==");
        JSONObject decrypted = ExoE2eeStreamClient.decryptStreamEnvelope(
                keys.s2cKey, ExoE2eeStreamClient.DIR_S2C, deviceId, nodeProducedEnv);
        assertEquals("session.delta", decrypted.getString("type"));
        assertEquals("token", decrypted.getString("kind"));
        assertEquals("你好", decrypted.getString("text"));
    }

    // 9. 服务端重启（hello_ok.latestSeq < resumeFromSeq 或 sessionId 变更）自动重置 seq=0 并顺利接收 seq=1 resync_required
    @Test
    public void serverRestartResetsSeqFloorAndAcceptsResyncRequiredWithoutFalseReplayError() throws Exception {
        final CountDownLatch gotResync = new CountDownLatch(1);
        final AtomicBoolean anySecurityError = new AtomicBoolean(false);
        final AtomicReference<String> resyncReason = new AtomicReference<>("");
        final AtomicBoolean handshakeMarkedReset = new AtomicBoolean(false);

        try (ServerSocket ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            int port = ss.getLocalPort();
            Thread srv = new Thread(() -> {
                try (Socket sock = ss.accept()) {
                    sock.setSoTimeout(4000);
                    BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
                    OutputStream out = sock.getOutputStream();
                    // 模拟电脑重启：新 sessionId + latestSeq=0（远小于手机携带的 resumeFromSeq=50）
                    ServerHandshakeCtx hs = acceptWsAndHello(in, out, "sess-restarted-new", 0, 0L, false);
                    assertEquals(50L, hs.resumeFromSeq);
                    // 服务端发出重启后第 1 条加密帧（seq=1）：resync_required
                    sendServerEncrypted(out, hs, 1L, new JSONObject()
                            .put("type", "resync_required")
                            .put("earliestSeq", 0L)
                            .put("latestSeq", 0L)
                            .put("reason", "server_restarted"));
                    Thread.sleep(250L);
                } catch (Throwable ignored) {}
            }, "sm-test-stream-restart-srv");
            srv.setDaemon(true);
            srv.start();

            ExoE2eeStreamClient.Config cfg = ExoE2eeStreamClient.Config.builder()
                    .baseUrl("http://127.0.0.1:" + port)
                    .deviceId("shellmind-restart-dev")
                    .keyId(FIXED_KEY_ID)
                    .e2eeKeyB64(FIXED_KEY_B64)
                    .initialSessionId("sess-before-restart")
                    .autoReconnect(false)
                    .build();

            ExoE2eeStreamClient client = new ExoE2eeStreamClient(cfg, new ExoE2eeStreamClient.StreamListener() {
                @Override
                public void onConnected(ExoE2eeStreamClient.HandshakeInfo info) {
                    handshakeMarkedReset.set(info.sessionReset);
                }

                @Override
                public void onSecurityError(String code, String message) {
                    anySecurityError.set(true);
                }

                @Override
                public void onResyncRequired(long earliestSeq, long latestSeq, JSONObject rawFrame) {
                    resyncReason.set(rawFrame.optString("reason", ""));
                    gotResync.countDown();
                }
            });
            // 模拟手机在服务端重启前已经确认到 seq=50
            client.setLastAckSeqForResume(50L);
            client.start();
            try {
                assertTrue("Client must receive seq=1 resync_required after server restart",
                        gotResync.await(4, TimeUnit.SECONDS));
                assertFalse("Must NOT misclassify restarted seq=1 as replay error", anySecurityError.get());
                assertTrue("HandshakeInfo must flag sessionReset=true", handshakeMarkedReset.get());
                assertEquals("server_restarted", resyncReason.get());
                assertEquals("sess-restarted-new", client.getActiveSessionId());
                assertEquals(1L, client.getLastAckSeq());
            } finally {
                client.close();
            }
        }
    }

    // ==================== 纯 Java ServerSocket RFC 6455 测试服务端桩 ====================

    private static final class ServerHandshakeCtx {
        final String deviceId;
        final String clientSessionId;
        final long resumeFromSeq;
        final ExoE2eeStreamClient.SessionKeys keys;

        ServerHandshakeCtx(String deviceId, String clientSessionId, long resumeFromSeq, ExoE2eeStreamClient.SessionKeys keys) {
            this.deviceId = deviceId;
            this.clientSessionId = clientSessionId;
            this.resumeFromSeq = resumeFromSeq;
            this.keys = keys;
        }
    }

    private static ServerHandshakeCtx acceptWsAndHello(
            BufferedInputStream in,
            OutputStream out,
            String serverSessionId,
            int resumedCount,
            long latestSeq,
            boolean corruptAuthTag
    ) throws Exception {
        // 1. 读 HTTP Upgrade 头
        ByteArrayOutputStream hdr = new ByteArrayOutputStream(512);
        int st = 0;
        while (true) {
            int b = in.read();
            if (b < 0) throw new IllegalStateException("eof_in_upgrade");
            hdr.write(b);
            if (st == 0 && b == '\r') st = 1;
            else if (st == 1 && b == '\n') st = 2;
            else if (st == 2 && b == '\r') st = 3;
            else if (st == 3 && b == '\n') break;
            else st = (b == '\r') ? 1 : 0;
        }
        String[] lines = new String(hdr.toByteArray(), StandardCharsets.ISO_8859_1).split("\r\n");
        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int idx = lines[i].indexOf(':');
            if (idx <= 0) continue;
            headers.put(lines[i].substring(0, idx).trim().toLowerCase(Locale.ROOT),
                    lines[i].substring(idx + 1).trim());
        }
        String wsKey = headers.getOrDefault("sec-websocket-key", "");
        String accept = ExoE2eeStreamClient.computeWebSocketAccept(wsKey);
        String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.flush();

        // 2. 读客户端明文 hello 帧
        ExoE2eeStreamClient.WsFrame helloFrame = ExoE2eeStreamClient.readSingleWsFrame(in, 65536);
        JSONObject hello = new JSONObject(new String(helloFrame.payload, StandardCharsets.UTF_8));
        assertEquals("hello", hello.getString("type"));
        assertEquals(FIXED_KEY_ID, hello.getString("keyId"));
        String deviceId = hello.getString("deviceId");
        String clientNonceB64 = hello.getString("clientNonceB64");
        String clientAuthTagB64 = hello.optString("clientAuthTagB64", "");
        assertEquals("Client hello MUST include valid clientAuthTagB64",
                ExoE2eeStreamClient.computeClientHelloAuthTagB64(FIXED_KEY_32, clientNonceB64, deviceId),
                clientAuthTagB64);
        long resumeFromSeq = hello.optLong("resumeFromSeq", 0L);
        String clientSid = hello.optString("sessionId", "");

        byte[] sNonce = new byte[16];
        RNG.nextBytes(sNonce);
        String serverNonceB64 = Base64.getEncoder().encodeToString(sNonce);
        ExoE2eeStreamClient.SessionKeys keys = ExoE2eeStreamClient.deriveSessionKeys(
                FIXED_KEY_32, clientNonceB64, serverNonceB64);
        String authTagB64 = ExoE2eeStreamClient.computeServerHelloAuthTagB64(
                keys.s2cKey, clientNonceB64, serverNonceB64, deviceId);
        if (corruptAuthTag) {
            byte[] bad = Base64.getDecoder().decode(authTagB64);
            bad[0] ^= 0xFF;
            authTagB64 = Base64.getEncoder().encodeToString(bad);
        }

        JSONObject helloOk = new JSONObject()
                .put("type", "hello_ok")
                .put("v", 1)
                .put("serverNonceB64", serverNonceB64)
                .put("sessionId", serverSessionId)
                .put("resumedCount", resumedCount)
                .put("latestSeq", latestSeq)
                .put("authTagB64", authTagB64);
        ExoE2eeStreamClient.writeWsFrame(out, ExoE2eeStreamClient.OPCODE_TEXT,
                helloOk.toString().getBytes(StandardCharsets.UTF_8), false);
        return new ServerHandshakeCtx(deviceId, clientSid, resumeFromSeq, keys);
    }

    private static void sendServerEncrypted(
            OutputStream out,
            ServerHandshakeCtx hs,
            long seq,
            JSONObject businessFrame
    ) throws Exception {
        JSONObject env = ExoE2eeStreamClient.encryptStreamEnvelope(
                hs.keys.s2cKey, ExoE2eeStreamClient.DIR_S2C, seq, hs.deviceId, businessFrame, null);
        ExoE2eeStreamClient.writeWsFrame(out, ExoE2eeStreamClient.OPCODE_TEXT,
                env.toString().getBytes(StandardCharsets.UTF_8), false);
    }

    private static int findFrameIndex(List<JSONObject> list, String type, String cmdId) {
        for (int i = 0; i < list.size(); i++) {
            JSONObject o = list.get(i);
            if (type.equals(o.optString("type", "")) && cmdId.equals(o.optString("commandId", ""))) {
                return i;
            }
        }
        return -1;
    }
}
