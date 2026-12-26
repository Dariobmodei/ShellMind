package io.github.shellmind;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.List;

import javax.crypto.Cipher;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * 脱机无限自复活纯 Java TLS 1.3 Wireless ADB 本地握手引擎 (SelfAdbReviver v2.3)：
 * 1. 通过 PrivilegeSeedManager.autoReviveAndDiscoverWirelessAdbPort() 自动开启无线调试并发现本机 TLS 端口；
 * 2. 在 127.0.0.1 上执行标准 ADB 线协议握手：CNXN -> STLS -> 纯 Java TLSv1.3 升级（自签 DER X.509 证书 + 持久化 RSA-2048）；
 * 3. 若本机 adbd 已授权该密钥，即刻通过 OPEN shell:<cmd> 脱机拉起 Shizuku 隐身供血中枢 (sm_shz_hub)！
 */
public class SelfAdbReviver {

    static final int A_CNXN = 0x4e584e43;
    static final int A_AUTH = 0x48545541;
    static final int A_OPEN = 0x4e45504f;
    static final int A_OKAY = 0x59414b4f;
    static final int A_CLSE = 0x45534c43;
    static final int A_WRTE = 0x45545257;
    static final int A_STLS = 0x534c5453;

    static final int A_VERSION = 0x01000001;
    static final int A_STLS_VERSION = 0x01000000;
    static final int MAX_PAYLOAD = 1024 * 1024;
    private static final int A_AUTH_TOKEN = 1;
    private static final int A_AUTH_SIGNATURE = 2;
    private static final int A_AUTH_RSAPUBLICKEY = 3;
    private static final int ANDROID_PUBKEY_MODULUS_SIZE_WORDS = 64;
    private static final int ANDROID_PUBKEY_MODULUS_SIZE = ANDROID_PUBKEY_MODULUS_SIZE_WORDS * 4;
    private static final byte[] SHA1_DIGEST_INFO_PREFIX = new byte[]{
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
    };

    private static final String FEATURES_STR =
            "host::features=shell_v2,cmd,stat_v2,ls_v2,fixed_push_mkdir,apex,abb,sendrecv_v2,openscreen_mdns\0";

    public static class ReviveResult {
        public final boolean portFound;
        public final int port;
        public final boolean tlsHandshakeOk;
        public final boolean hubAlive;
        public final String detail;

        public ReviveResult(boolean portFound, int port, boolean tlsHandshakeOk, boolean hubAlive, String detail) {
            this.portFound = portFound;
            this.port = port;
            this.tlsHandshakeOk = tlsHandshakeOk;
            this.hubAlive = hubAlive;
            this.detail = detail;
        }
    }

    private static class AdbPacket {
        final int cmd;
        final int arg0;
        final int arg1;
        final byte[] payload;

        AdbPacket(int cmd, int arg0, int arg1, byte[] payload) {
            this.cmd = cmd;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.payload = payload != null ? payload : new byte[0];
        }
    }

    public static void ensurePermissionsAutoGrantedViaHub(Context ctx) {
        if (ctx == null) return;
        try {
            if (PrivilegeSeedManager.hasWriteSecureSettings(ctx)
                    && PrivilegeSeedManager.hasDump(ctx)
                    && PrivilegeSeedManager.hasWriteSettings(ctx)
                    && PrivilegeSeedManager.hasUsageStats(ctx)
                    && PrivilegeSeedManager.canDrawOverlays(ctx)) {
                return;
            }
            if (ShizukuCompatHub.isHubAlive()) {
                PrivilegeExecutor.execute(PrivilegeExecutor.Mode.SHIZUKU, ShizukuCompatHub.AUTO_GRANT_PERMISSIONS_CMD);
            }
        } catch (Throwable ignored) {}
    }

    private static final long HUB_ALIVE_POLL_MS = 5500L;
    static final int POST_TLS_INITIAL_READ_TIMEOUT_MS = 1200;
    static final int POST_TLS_AFTER_SEND_READ_TIMEOUT_MS = 3500;
    static final long INTERACTIVE_KEY_BIND_WAIT_MS = 25000L;

    enum PostTlsCnxnStatus {
        CONNECTED,
        TIMEOUT,
        PEER_REJECTED,
        UNEXPECTED_PACKET,
        IO_ERROR
    }

    static final class PostTlsCnxnOutcome {
        final PostTlsCnxnStatus status;
        final boolean sentClientCnxn;
        final String errorDetail;

        PostTlsCnxnOutcome(PostTlsCnxnStatus status, boolean sentClientCnxn, String errorDetail) {
            this.status = status;
            this.sentClientCnxn = sentClientCnxn;
            this.errorDetail = errorDetail != null ? errorDetail : "";
        }
    }

    private static boolean isExplicitUnpairedDetail(String detail) {
        return detail != null && (detail.contains("尚未授信") || detail.contains("重新用 6 位配对码"));
    }

    private static boolean isRsaAuthPendingDetail(String detail) {
        return detail != null && (detail.contains("RSA 鉴权") || detail.contains("一律允许"));
    }

    public static ReviveResult autoEnsureShizukuHub(Context ctx, boolean interactiveKeyBind) {
        if (ShizukuCompatHub.isHubAlive()) {
            ensurePermissionsAutoGrantedViaHub(ctx);
            return new ReviveResult(true, 0, true, true, "内置高权限服务 (uid=2000) 已在线，无需重复唤醒。");
        }
        String bootCmd = ShizukuCompatHub.buildAppProcessBootCommand(ctx);
        ReviveResult r5555 = executeLocalAdbShellInternal(
                ctx, "127.0.0.1", 5555, bootCmd,
                interactiveKeyBind ? INTERACTIVE_KEY_BIND_WAIT_MS : 3500L,
                interactiveKeyBind);
        ReviveResult r5555BootFailure = null;
        if (r5555.tlsHandshakeOk) {
            boolean alive = r5555.hubAlive || pollHubAlive(HUB_ALIVE_POLL_MS);
            if (alive) {
                ensurePermissionsAutoGrantedViaHub(ctx);
                return new ReviveResult(true, 5555, true, true,
                        "脱机本地 ADB (127.0.0.1:5555) 唤醒成功！内置高权限服务 (uid=2000) 已上线。");
            }
            String logTail = readShzBootLogTail(ctx, "127.0.0.1", 5555);
            String diagDetail = r5555.detail;
            if (!logTail.isEmpty()) {
                diagDetail = diagDetail + "；sm_shz.log 尾部：" + logTail;
            }
            r5555BootFailure = new ReviveResult(true, 5555, true, false, diagDetail);
        }
        boolean port5555AwaitingRsaAuth = isRsaAuthPendingDetail(r5555.detail);

        ReviveResult tlsRes = reviveShizukuHubOverLocalTls(ctx);
        if (tlsRes != null && tlsRes.hubAlive) {
            return tlsRes;
        }
        if (port5555AwaitingRsaAuth && (tlsRes == null || !tlsRes.portFound)) {
            return r5555;
        }
        if (r5555BootFailure != null && (tlsRes == null || !tlsRes.portFound)) {
            return r5555BootFailure;
        }
        return tlsRes != null ? tlsRes : r5555;
    }

    /**
     * 直连已知无线调试连接端口唤醒 sm_shz_hub，避免配对后丢弃已发现端口再次重扫 mDNS、盲连 5555 或重写 adb_wifi_enabled。
     */
    public static ReviveResult autoEnsureShizukuHubOnPort(Context ctx, int knownConnectPort, String knownHost) {
        return autoEnsureShizukuHubOnPort(ctx, knownConnectPort, knownHost, false);
    }

    public static ReviveResult autoEnsureShizukuHubOnPort(
            Context ctx, int knownConnectPort, String knownHost, boolean interactiveKeyBind) {
        if (ShizukuCompatHub.isHubAlive()) {
            ensurePermissionsAutoGrantedViaHub(ctx);
            return new ReviveResult(true, knownConnectPort, true, true, "内置高权限服务 (uid=2000) 已在线，无需重复唤醒。");
        }
        if (knownConnectPort <= 0) {
            return reviveShizukuHubOverLocalTls(ctx);
        }
        String bootCmd = ShizukuCompatHub.buildAppProcessBootCommand(ctx);
        SelfDiagnostics.log("ADB_REVIVE", "Direct connect known port=" + knownConnectPort
                + " host=" + (knownHost != null ? knownHost : "127.0.0.1")
                + " interactiveKeyBind=" + interactiveKeyBind);
        long authWaitMs = interactiveKeyBind ? INTERACTIVE_KEY_BIND_WAIT_MS : 4500L;
        ReviveResult res = executeLocalAdbShellOnHosts(
                ctx, knownHost, knownConnectPort, bootCmd, authWaitMs, interactiveKeyBind);
        if (res.tlsHandshakeOk) {
            if (knownConnectPort != 5555) {
                ConfigManager.saveLastWirelessAdbEndpoint(ctx, knownHost, knownConnectPort);
            }
            boolean alive = res.hubAlive || pollHubAlive(HUB_ALIVE_POLL_MS);
            if (alive) {
                ensurePermissionsAutoGrantedViaHub(ctx);
                String okMsg = knownConnectPort == 5555
                        ? "脱机本地 ADB (127.0.0.1:5555) 唤醒成功！内置高权限服务 (uid=2000) 已上线。"
                        : "脱机 TLSv1.3 本地无线 ADB 唤醒成功（端口 " + knownConnectPort + "），内置高权限服务 (uid=2000) 已上线。";
                return new ReviveResult(true, knownConnectPort, true, true, okMsg);
            }
            String logTail = readShzBootLogTail(ctx, knownHost, knownConnectPort);
            String diagDetail = res.detail;
            if (!logTail.isEmpty()) {
                diagDetail = diagDetail + "；sm_shz.log 尾部：" + logTail;
            }
            SelfDiagnostics.log("ADB_REVIVE", "Hub not alive after " + HUB_ALIVE_POLL_MS + "ms; logTail=" + logTail);
            return new ReviveResult(true, knownConnectPort, true, false, diagDetail);
        }
        return res;
    }

    private static boolean pollHubAlive(long maxWaitMs) {
        long deadline = System.currentTimeMillis() + Math.max(0L, maxWaitMs);
        while (System.currentTimeMillis() < deadline) {
            if (ShizukuCompatHub.isHubAlive()) {
                return true;
            }
            try {
                Thread.sleep(200L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return ShizukuCompatHub.isHubAlive();
    }

    private static String readShzBootLogTail(Context ctx, String knownHost, int knownPort) {
        try {
            File f = new File("/data/local/tmp/sm_shz.log");
            if (f.exists() && f.canRead() && f.length() > 0) {
                byte[] raw = readAll(f);
                String text = new String(raw, StandardCharsets.UTF_8).trim();
                if (!text.isEmpty()) {
                    return text.length() > 280 ? text.substring(text.length() - 280) : text;
                }
            }
        } catch (Throwable ignored) {}
        if (ctx != null && knownPort > 0) {
            try {
                ReviveResult tailRes = executeLocalAdbShellOnHosts(
                        ctx, knownHost, knownPort, "tail -n 10 /data/local/tmp/sm_shz.log 2>/dev/null || true", 2000L, false);
                if (tailRes != null && tailRes.detail != null) {
                    int idx = tailRes.detail.indexOf("输出：");
                    if (idx >= 0) {
                        String tail = tailRes.detail.substring(idx + 3).trim();
                        if (!tail.isEmpty()) {
                            return tail.length() > 280 ? tail.substring(tail.length() - 280) : tail;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        return "";
    }

    public static ReviveResult reviveShizukuHubOverLocalTls(Context ctx) {
        if (ShizukuCompatHub.isHubAlive()) {
            ensurePermissionsAutoGrantedViaHub(ctx);
            return new ReviveResult(true, 0, true, true, "内置高权限服务 (uid=2000) 已在线，无需重复唤醒。");
        }

        // 优先复用最近一次成功连接的无线调试 (host, port)，先做 350ms TCP 连通探活
        int rememberedPort = ConfigManager.getLastWirelessAdbPort(ctx);
        String rememberedHost = ConfigManager.getLastWirelessAdbHost(ctx);
        ReviveResult rememberedFail = null;
        if (rememberedPort > 0 && rememberedPort != 5555) {
            PrivilegeSeedManager.WirelessEndpoint liveRemembered =
                    PrivilegeSeedManager.probeReachableWirelessEndpoint(rememberedHost, rememberedPort);
            if (liveRemembered != null) {
                SelfDiagnostics.log("ADB_REVIVE",
                        "Reusing reachable remembered wireless endpoint "
                                + liveRemembered.host + ":" + liveRemembered.port);
                ReviveResult r = autoEnsureShizukuHubOnPort(ctx, liveRemembered.port, liveRemembered.host, false);
                if (r != null && r.hubAlive) {
                    return r;
                }
                rememberedFail = r;
                if (r != null && isExplicitUnpairedDetail(r.detail)) {
                    return r;
                }
            } else {
                SelfDiagnostics.log("ADB_REVIVE",
                        "Remembered wireless endpoint unreachable, fallback to NSD: "
                                + (rememberedHost.isEmpty() ? "127.0.0.1" : rememberedHost) + ":" + rememberedPort);
            }
        }

        PrivilegeSeedManager.WirelessEndpoint ep =
                PrivilegeSeedManager.autoReviveAndDiscoverWirelessAdbEndpoint(ctx, 4500);
        if (ep == null || ep.port <= 0) {
            if (rememberedFail != null) {
                return rememberedFail;
            }
            SelfDiagnostics.log("ADB_REVIVE", "autoRevive port=-1 (no wifi or adb_wifi blocked)");
            return new ReviveResult(false, -1, false, false,
                    "未探测到本机无线调试 TLS 端口（请确认已连接 Wi-Fi 且系统无线调试开关处于开启状态；也可点下方手动填 5 位连接端口）。");
        }

        SelfDiagnostics.log("ADB_REVIVE", "Discovered local _adb-tls-connect " + ep.host + ":" + ep.port);
        return autoEnsureShizukuHubOnPort(ctx, ep.port, ep.host, false);
    }

    public static ReviveResult executeLocalShellOverTls(Context ctx, int port, String shellCommand) {
        return executeLocalAdbShell(ctx, port, shellCommand, 4500L);
    }

    public static ReviveResult executeLocalShellOverTls(Context ctx, String knownHost, int port, String shellCommand) {
        return executeLocalAdbShellOnHosts(ctx, knownHost, port, shellCommand, 4500L, false);
    }

    public static ReviveResult executeLocalAdbShell(Context ctx, int port, String shellCommand, long authWaitMs) {
        return executeLocalAdbShellOnHosts(ctx, null, port, shellCommand, authWaitMs, authWaitMs >= 5000L);
    }

    private static ReviveResult executeLocalAdbShellOnHosts(
            Context ctx, String knownHost, int port, String shellCommand, long authWaitMs, boolean interactiveKeyBind) {
        List<String> hosts = new ArrayList<>(2);
        if (knownHost != null && !knownHost.trim().isEmpty() && !"127.0.0.1".equals(knownHost.trim())) {
            hosts.add(knownHost.trim());
        }
        hosts.add("127.0.0.1");

        ReviveResult lastRes = null;
        for (int i = 0; i < hosts.size(); i++) {
            String h = hosts.get(i);
            ReviveResult r = executeLocalAdbShellInternal(ctx, h, port, shellCommand, authWaitMs, interactiveKeyBind);
            if (r.tlsHandshakeOk || r.hubAlive) {
                return r;
            }
            lastRes = r;
            // 若已连通并走完协议判断（例如明确未授信密钥或 RSA 鉴权等待），无需对另一路重复握手
            if (isExplicitUnpairedDetail(r.detail) || isRsaAuthPendingDetail(r.detail)) {
                return r;
            }
        }
        return lastRes != null ? lastRes
                : new ReviveResult(false, port, false, ShizukuCompatHub.isHubAlive(), "连接无线调试端口失败。");
    }

    static PostTlsCnxnOutcome exchangePostTlsCnxn(
            Socket sock, InputStream in, OutputStream out,
            int initialReadTimeoutMs, int postSendReadTimeoutMs) {
        boolean needSendClientCnxn = false;
        try {
            sock.setSoTimeout(Math.max(200, initialReadTimeoutMs));
            AdbPacket postTls = readPacketStrict(in);
            if (postTls.cmd == A_CNXN) {
                return new PostTlsCnxnOutcome(PostTlsCnxnStatus.CONNECTED, false, "");
            }
            needSendClientCnxn = true;
        } catch (SocketTimeoutException ste) {
            needSendClientCnxn = true;
        } catch (EOFException | SSLException | SocketException rejectErr) {
            return new PostTlsCnxnOutcome(
                    PostTlsCnxnStatus.PEER_REJECTED,
                    false,
                    rejectErr.getClass().getSimpleName() + ": " + rejectErr.getMessage());
        } catch (IOException ioe) {
            return new PostTlsCnxnOutcome(
                    PostTlsCnxnStatus.IO_ERROR,
                    false,
                    ioe.getClass().getSimpleName() + ": " + ioe.getMessage());
        }

        if (needSendClientCnxn) {
            try {
                sock.setSoTimeout(Math.max(500, postSendReadTimeoutMs));
                sendPacket(out, A_CNXN, A_VERSION, MAX_PAYLOAD, FEATURES_STR.getBytes(StandardCharsets.UTF_8));
                AdbPacket postTls = readPacketStrict(in);
                if (postTls.cmd == A_CNXN) {
                    return new PostTlsCnxnOutcome(PostTlsCnxnStatus.CONNECTED, true, "");
                }
                return new PostTlsCnxnOutcome(
                        PostTlsCnxnStatus.UNEXPECTED_PACKET,
                        true,
                        "unexpected cmd=0x" + Integer.toHexString(postTls.cmd));
            } catch (SocketTimeoutException ste) {
                return new PostTlsCnxnOutcome(
                        PostTlsCnxnStatus.TIMEOUT,
                        true,
                        "SocketTimeoutException: " + ste.getMessage());
            } catch (EOFException | SSLException | SocketException rejectErr) {
                return new PostTlsCnxnOutcome(
                        PostTlsCnxnStatus.PEER_REJECTED,
                        true,
                        rejectErr.getClass().getSimpleName() + ": " + rejectErr.getMessage());
            } catch (IOException ioe) {
                return new PostTlsCnxnOutcome(
                        PostTlsCnxnStatus.IO_ERROR,
                        true,
                        ioe.getClass().getSimpleName() + ": " + ioe.getMessage());
            }
        }
        return new PostTlsCnxnOutcome(PostTlsCnxnStatus.IO_ERROR, false, "unknown");
    }

    /**
     * 根据 TLS 升级后的 CNXN 交换结果决策状态持久化与返回错误：
     * - CONNECTED：标记已配对并记住端口，返回 null 继续执行 shell；
     * - TIMEOUT / IO_ERROR / UNEXPECTED_PACKET：严禁误清已配对标记，返回明确重试提示；
     * - PEER_REJECTED：仅在对端明确立即 EOF/断开拒绝时清除配对标记并提示重新配对。
     */
    static ReviveResult evaluatePostTlsCnxnOutcome(
            Context ctx, String host, int port, PostTlsCnxnOutcome outcome) {
        if (outcome == null) {
            return new ReviveResult(true, port, false, ShizukuCompatHub.isHubAlive(),
                    "端口 `" + host + ":" + port + "` TLSv1.3 握手后状态未知，请重试。");
        }
        if (outcome.status == PostTlsCnxnStatus.CONNECTED) {
            ConfigManager.markWirelessAdbPaired(ctx, true);
            ConfigManager.saveLastWirelessAdbEndpoint(ctx, host, port);
            return null;
        }
        if (outcome.status == PostTlsCnxnStatus.TIMEOUT) {
            SelfDiagnostics.log("ADB_REVIVE",
                    "TLS 1.3 post-handshake CNXN timeout on " + host + ":" + port
                            + " (preserve paired flag): " + outcome.errorDetail);
            return new ReviveResult(true, port, false, ShizukuCompatHub.isHubAlive(),
                    "端口 `" + host + ":" + port + "` TLSv1.3 握手后等待 adbd 响应超时（已保留配对状态，请重试或重新开关一次无线调试）。");
        }
        if (outcome.status == PostTlsCnxnStatus.PEER_REJECTED) {
            ConfigManager.markWirelessAdbPaired(ctx, false);
            SelfDiagnostics.log("ADB_REVIVE",
                    "TLS 1.3 handshake ok, peer rejected/closed on CNXN (unpaired key): " + outcome.errorDetail);
            return new ReviveResult(true, port, false, ShizukuCompatHub.isHubAlive(),
                    "端口 `" + host + ":" + port + "` TLSv1.3 握手成功，但对端立即断开拒绝（本机 adbd 尚未授信 ShellMind 密钥，请重新用 6 位配对码完成一次无线调试配对）。");
        }
        SelfDiagnostics.log("ADB_REVIVE",
                "TLS 1.3 post-handshake error on " + host + ":" + port + ": " + outcome.errorDetail);
        return new ReviveResult(true, port, false, ShizukuCompatHub.isHubAlive(),
                "端口 `" + host + ":" + port + "` TLSv1.3 握手后通信异常（已保留配对状态）：" + outcome.errorDetail);
    }

    private static ReviveResult executeLocalAdbShellInternal(
            Context ctx, String targetHost, int port, String shellCommand, long authWaitMs, boolean interactiveKeyBind) {
        String host = (targetHost != null && !targetHost.trim().isEmpty()) ? targetHost.trim() : "127.0.0.1";
        Socket plain = null;
        SSLSocket sslSocket = null;
        try {
            KeyPair kp = loadOrCreateKeyPair(ctx);
            X509Certificate cert = buildSelfSignedX509(kp);

            int connectTimeoutMs = Math.max(1500, (int) Math.min(3500L, authWaitMs));
            plain = new Socket();
            plain.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            plain.setSoTimeout(5000);

            InputStream in = plain.getInputStream();
            OutputStream out = plain.getOutputStream();

            // 1. 发送初始 CNXN（触发 adbd 返回 STLS 或 AUTH）
            sendPacket(out, A_CNXN, A_VERSION, MAX_PAYLOAD, FEATURES_STR.getBytes(StandardCharsets.UTF_8));
            AdbPacket first = readPacket(in);
            if (first == null) {
                return new ReviveResult(true, port, false, ShizukuCompatHub.isHubAlive(),
                        "端口 `" + host + ":" + port + "` 已连通，但 adbd 无响应。");
            }

            boolean usedTls = false;
            Socket activeSocket = plain;
            if (first.cmd == A_STLS) {
                // 2. 回应 STLS 并升级 Socket 为纯 Java TLSv1.3 客户端握手
                sendPacket(out, A_STLS, A_STLS_VERSION, 0, null);
                SSLContext sslCtx = createTls13Context(kp.getPrivate(), cert);
                SSLSocketFactory factory = sslCtx.getSocketFactory();
                sslSocket = (SSLSocket) factory.createSocket(plain, host, port, true);
                sslSocket.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
                sslSocket.setUseClientMode(true);
                sslSocket.startHandshake();
                usedTls = true;
                activeSocket = sslSocket;

                in = sslSocket.getInputStream();
                out = sslSocket.getOutputStream();

                // 3. TLS 加密信道内短超时探测服务端是否先发 CNXN，超时或非 CNXN 立即补发 CNXN，区分超时与拒绝
                PostTlsCnxnOutcome cnxnOutcome = exchangePostTlsCnxn(
                        sslSocket, in, out,
                        POST_TLS_INITIAL_READ_TIMEOUT_MS,
                        POST_TLS_AFTER_SEND_READ_TIMEOUT_MS);
                ReviveResult cnxnFailure = evaluatePostTlsCnxnOutcome(ctx, host, port, cnxnOutcome);
                if (cnxnFailure != null) {
                    return cnxnFailure;
                }
                sslSocket.setSoTimeout(5000);
            } else if (first.cmd == A_AUTH) {
                if (first.arg0 != A_AUTH_TOKEN || first.payload.length == 0) {
                    return new ReviveResult(true, port, false, ShizukuCompatHub.isHubAlive(),
                            "端口 `" + host + ":" + port + "` 返回未知 AUTH 挑战 (arg0=" + first.arg0 + ")。");
                }
                byte[] sig = signAdbAuthToken(kp.getPrivate(), first.payload);
                sendPacket(out, A_AUTH, A_AUTH_SIGNATURE, 0, sig);
                AdbPacket authResp = readPacket(in);
                if (authResp != null && authResp.cmd == A_AUTH && authResp.arg0 == A_AUTH_TOKEN) {
                    byte[] pubPayload = encodeAndroidAdbPublicKeyPayload((RSAPublicKey) kp.getPublic());
                    sendPacket(out, A_AUTH, A_AUTH_RSAPUBLICKEY, 0, pubPayload);
                    int waitMs = interactiveKeyBind
                            ? (int) Math.max(INTERACTIVE_KEY_BIND_WAIT_MS, authWaitMs)
                            : (int) Math.max(1500L, Math.min(3500L, authWaitMs));
                    SelfDiagnostics.log("ADB_REVIVE",
                            "Port " + host + ":" + port + " requires RSA AUTH approval; waitMs=" + waitMs
                                    + " interactive=" + interactiveKeyBind);
                    plain.setSoTimeout(waitMs);
                    authResp = readPacket(in);
                    plain.setSoTimeout(5000);
                }
                if (authResp == null || authResp.cmd != A_CNXN) {
                    return new ReviveResult(true, port, false, ShizukuCompatHub.isHubAlive(),
                            "本机调试端口 `" + host + ":" + port + "` 处于 RSA 鉴权模式：请在屏幕弹出「允许 USB 调试吗？」弹窗时勾选「一律允许」并确认（勾选一次后拔线纯 4G 也可自动唤醒）。");
                }
            } else if (first.cmd != A_CNXN) {
                return new ReviveResult(true, port, false, ShizukuCompatHub.isHubAlive(),
                        "端口 `" + host + ":" + port + "` 返回未知 ADB 帧：0x" + Integer.toHexString(first.cmd));
            }

            // 4. OPEN shell:<command> 并接收输出（预留足够窗口接完 sm_shz_hub 驻留确认与日志首行）
            int localId = 1;
            String dest = "shell:" + shellCommand + "\0";
            sendPacket(out, A_OPEN, localId, 0, dest.getBytes(StandardCharsets.UTF_8));

            StringBuilder output = new StringBuilder();
            long deadline = System.currentTimeMillis() + 5500L;
            activeSocket.setSoTimeout(1500);
            while (System.currentTimeMillis() < deadline) {
                AdbPacket p;
                try {
                    p = readPacketStrict(in);
                } catch (SocketTimeoutException ste) {
                    continue;
                } catch (IOException ioe) {
                    break;
                }
                if (p.cmd == A_OKAY) {
                    continue;
                } else if (p.cmd == A_WRTE) {
                    if (p.payload.length > 0) {
                        output.append(new String(p.payload, StandardCharsets.UTF_8));
                    }
                    sendPacket(out, A_OKAY, localId, p.arg0, null);
                } else if (p.cmd == A_CLSE) {
                    sendPacket(out, A_CLSE, localId, p.arg0, null);
                    break;
                }
            }

            Thread.sleep(350);
            boolean alive = ShizukuCompatHub.isHubAlive();
            String protoLabel = usedTls ? "TLSv1.3 本地无线 ADB" : "本地 RSA ADB";
            String trimmedOut = output.toString().trim();
            SelfDiagnostics.log("ADB_REVIVE", protoLabel + " shell exec finished " + host + ":" + port
                    + " hubAlive=" + alive
                    + (trimmedOut.isEmpty() ? "" : " out=" + (trimmedOut.length() > 160 ? trimmedOut.substring(0, 160) : trimmedOut)));
            return new ReviveResult(true, port, true, alive,
                    (alive ? "脱机 " + protoLabel + " 唤醒成功！内置高权限服务 (uid=2000) 已上线。"
                            : protoLabel + " 命令已投递到端口 `" + host + ":" + port + "`，输出：" + trimmedOut));
        } catch (Throwable e) {
            SelfDiagnostics.log("ADB_REVIVE", "ADB revive err " + host + ":" + port + " msg=" + e.getMessage());
            return new ReviveResult(true, port, false, ShizukuCompatHub.isHubAlive(),
                    "调试端口 `" + host + ":" + port + "` 握手未完成：" + e.getMessage());
        } finally {
            try { if (sslSocket != null) sslSocket.close(); } catch (Throwable ignored) {}
            try { if (plain != null) plain.close(); } catch (Throwable ignored) {}
        }
    }

    static byte[] encodeAndroidRsaPublicKeyBytes(RSAPublicKey pub) {
        BigInteger mod = pub.getModulus();
        BigInteger two32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = two32.subtract(mod.mod(two32).modInverse(two32)).mod(two32);
        BigInteger rr = BigInteger.ONE.shiftLeft(4096).mod(mod);

        byte[] modLe = toLittleEndian256(mod);
        byte[] rrLe = toLittleEndian256(rr);

        ByteBuffer bb = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(ANDROID_PUBKEY_MODULUS_SIZE_WORDS);
        bb.putInt(n0inv.intValue());
        bb.put(modLe);
        bb.put(rrLe);
        bb.putInt(pub.getPublicExponent().intValue());
        return bb.array();
    }

    static byte[] buildAdbPublicKeyPayloadBytes(RSAPublicKey pub) {
        return encodeAndroidAdbPublicKeyPayload(pub);
    }

    static byte[] encodeAndroidAdbPublicKeyPayload(RSAPublicKey pub) {
        byte[] raw = encodeAndroidRsaPublicKeyBytes(pub);
        String b64 = java.util.Base64.getEncoder().encodeToString(raw);
        return (b64 + " shellmind@local\0").getBytes(StandardCharsets.UTF_8);
    }

    static byte[] signAdbAuthToken(PrivateKey priv, byte[] token20) throws Exception {
        if (priv == null || token20 == null || token20.length == 0) {
            throw new IllegalArgumentException("Invalid private key or auth token");
        }
        byte[] digestInfo = new byte[SHA1_DIGEST_INFO_PREFIX.length + token20.length];
        System.arraycopy(SHA1_DIGEST_INFO_PREFIX, 0, digestInfo, 0, SHA1_DIGEST_INFO_PREFIX.length);
        System.arraycopy(token20, 0, digestInfo, SHA1_DIGEST_INFO_PREFIX.length, token20.length);
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, priv);
        return cipher.doFinal(digestInfo);
    }

    private static byte[] toLittleEndian256(BigInteger val) {
        byte[] be = val.toByteArray();
        byte[] fixedBe = new byte[ANDROID_PUBKEY_MODULUS_SIZE];
        if (be.length >= ANDROID_PUBKEY_MODULUS_SIZE) {
            System.arraycopy(be, be.length - ANDROID_PUBKEY_MODULUS_SIZE, fixedBe, 0, ANDROID_PUBKEY_MODULUS_SIZE);
        } else {
            System.arraycopy(be, 0, fixedBe, ANDROID_PUBKEY_MODULUS_SIZE - be.length, be.length);
        }
        byte[] le = new byte[ANDROID_PUBKEY_MODULUS_SIZE];
        for (int i = 0; i < ANDROID_PUBKEY_MODULUS_SIZE; i++) {
            le[i] = fixedBe[ANDROID_PUBKEY_MODULUS_SIZE - 1 - i];
        }
        return le;
    }

    static void sendPacket(OutputStream out, int cmd, int arg0, int arg1, byte[] payload) throws IOException {
        byte[] data = payload != null ? payload : new byte[0];
        int checksum = 0;
        for (byte b : data) checksum += (b & 0xff);

        ByteBuffer hdr = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(cmd);
        hdr.putInt(arg0);
        hdr.putInt(arg1);
        hdr.putInt(data.length);
        hdr.putInt(checksum);
        hdr.putInt(cmd ^ 0xffffffff);
        out.write(hdr.array());
        if (data.length > 0) out.write(data);
        out.flush();
    }

    private static AdbPacket readPacketStrict(InputStream in) throws IOException {
        byte[] hdrBytes = new byte[24];
        DataInputStream dis = new DataInputStream(in);
        dis.readFully(hdrBytes);
        ByteBuffer bb = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN);
        int cmd = bb.getInt();
        int arg0 = bb.getInt();
        int arg1 = bb.getInt();
        int len = bb.getInt();
        bb.getInt(); // checksum
        bb.getInt(); // magic
        byte[] payload = new byte[0];
        if (len < 0 || len > MAX_PAYLOAD) {
            throw new IOException("ADB frame length out of bounds: " + len);
        }
        if (len > 0) {
            payload = new byte[len];
            dis.readFully(payload);
        }
        return new AdbPacket(cmd, arg0, arg1, payload);
    }

    private static AdbPacket readPacket(InputStream in) throws IOException {
        try {
            return readPacketStrict(in);
        } catch (IOException e) {
            return null;
        }
    }

    static SSLContext createTls13Context(KeyPair kp) throws Exception {
        X509Certificate cert = buildSelfSignedX509(kp);
        return createTls13Context(kp.getPrivate(), cert);
    }

    static X509ExtendedKeyManager createClientKeyManager(PrivateKey privKey, X509Certificate cert) {
        final String alias = "shellmind_adb";
        final X509Certificate[] chain = new X509Certificate[]{cert};
        return new X509ExtendedKeyManager() {
            @Override public String[] getClientAliases(String keyType, java.security.Principal[] issuers) { return new String[]{alias}; }
            @Override public String chooseClientAlias(String[] keyType, java.security.Principal[] issuers, Socket socket) { return alias; }
            @Override public String chooseEngineClientAlias(String[] keyType, java.security.Principal[] issuers, SSLEngine engine) { return alias; }
            @Override public String[] getServerAliases(String keyType, java.security.Principal[] issuers) { return null; }
            @Override public String chooseServerAlias(String keyType, java.security.Principal[] issuers, Socket socket) { return null; }
            @Override public String chooseEngineServerAlias(String keyType, java.security.Principal[] issuers, SSLEngine engine) { return null; }
            @Override public X509Certificate[] getCertificateChain(String al) { return chain; }
            @Override public PrivateKey getPrivateKey(String al) { return privKey; }
        };
    }

    private static SSLContext createTls13Context(PrivateKey privKey, X509Certificate cert) throws Exception {
        KeyManager km = createClientKeyManager(privKey, cert);
        TrustManager tm = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] c, String a) {}
            @Override public void checkServerTrusted(X509Certificate[] c, String a) {}
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        ctx.init(new KeyManager[]{km}, new TrustManager[]{tm}, new SecureRandom());
        return ctx;
    }

    static synchronized KeyPair getOrCreateKeyPair(Context ctx) throws Exception {
        return loadOrCreateKeyPair(ctx);
    }

    private static synchronized KeyPair loadOrCreateKeyPair(Context ctx) throws Exception {
        File privFile = new File(ctx.getFilesDir(), "adb_reviver.pk8");
        File pubFile = new File(ctx.getFilesDir(), "adb_reviver.pub");
        if (privFile.exists() && pubFile.exists()) {
            try {
                byte[] privBytes = readAll(privFile);
                byte[] pubBytes = readAll(pubFile);
                KeyFactory kf = KeyFactory.getInstance("RSA");
                PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(privBytes));
                PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(pubBytes));
                return new KeyPair(pub, priv);
            } catch (Throwable ignored) {}
        }
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048, new SecureRandom());
        KeyPair kp = kpg.generateKeyPair();
        try (FileOutputStream fos = new FileOutputStream(privFile)) {
            fos.write(kp.getPrivate().getEncoded());
        }
        try (FileOutputStream fos = new FileOutputStream(pubFile)) {
            fos.write(kp.getPublic().getEncoded());
        }
        return kp;
    }

    public static String getPublicKeyFingerprintHint(Context ctx) {
        try {
            KeyPair kp = loadOrCreateKeyPair(ctx);
            byte[] b = kp.getPublic().getEncoded();
            String b64 = Base64.encodeToString(b, Base64.NO_WRAP);
            return b64.length() > 16 ? b64.substring(0, 16) + "..." : b64;
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /**
     * 纯 Java 构建极简 DER 编码自签名 X.509 v3 证书（RFC 5280 §4.1.2.5 UTCTime，无第三方库依赖）
     */
    static X509Certificate buildSelfSignedX509(KeyPair kp) throws Exception {
        byte[] ver = derExplicit(0, derInteger(BigInteger.valueOf(2))); // v3 = 2
        byte[] serial = derInteger(BigInteger.valueOf(System.currentTimeMillis()));
        // sha256WithRSAEncryption OID: 1.2.840.113549.1.1.11
        byte[] algId = derSequence(derConcat(new byte[]{0x06, 0x09, 0x2a, (byte) 0x86, 0x48,
                (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0b}, new byte[]{0x05, 0x00}));
        // CN=ShellMind
        byte[] name = derSequence(derSet(derSequence(derConcat(
                new byte[]{0x06, 0x03, 0x55, 0x04, 0x03},
                derUtf8("ShellMind")))));
        // Validity: UTCTime (0x17) 240101000000Z .. 450101000000Z (RFC 5280 §4.1.2.5: years <= 2049 MUST use UTCTime)
        byte[] validity = derSequence(derConcat(
                derUtcTime("240101000000Z"),
                derUtcTime("450101000000Z")));
        byte[] spki = kp.getPublic().getEncoded();

        byte[] tbs = derSequence(derConcat(ver, serial, algId, name, validity, name, spki));
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(kp.getPrivate());
        signer.update(tbs);
        byte[] sigBytes = signer.sign();

        byte[] bitString = new byte[sigBytes.length + 1];
        bitString[0] = 0x00;
        System.arraycopy(sigBytes, 0, bitString, 1, sigBytes.length);

        byte[] certDer = derSequence(derConcat(tbs, algId, derWrap(0x03, bitString)));
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certDer));
    }

    private static byte[] derInteger(BigInteger v) { return derWrap(0x02, v.toByteArray()); }
    private static byte[] derUtf8(String s) { return derWrap(0x0c, s.getBytes(StandardCharsets.UTF_8)); }
    private static byte[] derUtcTime(String s) { return derWrap(0x17, s.getBytes(StandardCharsets.US_ASCII)); }
    private static byte[] derSequence(byte[] body) { return derWrap(0x30, body); }
    private static byte[] derSet(byte[] body) { return derWrap(0x31, body); }
    private static byte[] derExplicit(int tag, byte[] body) { return derWrap(0xa0 | tag, body); }

    private static byte[] derWrap(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        int len = content.length;
        if (len < 128) {
            out.write(len);
        } else if (len < 256) {
            out.write(0x81);
            out.write(len);
        } else {
            out.write(0x82);
            out.write((len >> 8) & 0xff);
            out.write(len & 0xff);
        }
        out.write(content, 0, content.length);
        return out.toByteArray();
    }

    private static byte[] derConcat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }

    private static byte[] readAll(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int r = fis.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
            return buf;
        }
    }
}
