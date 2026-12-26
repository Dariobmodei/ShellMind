package io.github.shellmind;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 智能自举接入协调器 (AiBootstrapCoordinator)：
 * 以“结构上消除错误发生空间”为设计原则，独立于 Agent 运转，负责建立第一条可靠智能连接：
 * 1. 严格区分首次安装、主动跳过、与老用户临时断连（断连绝不误弹新装引导）；
 * 2. 候选配置与当前生效配置物理隔离，每次验证分配递增 attemptId，迟到旧响应/取消/失败绝不覆盖既有好配置；
 * 3. 非敏感接入步骤与单次消费待续愿望（pendingWish）持久化：切去浏览器注册被杀后台回来续接原步骤，愿望消费即销毁绝不重复发送；
 * 4. 免费只读探测优先：DeepSeek 官方优先调用 GET /user/balance（解析 is_available），其他服务优先免费 /models 探活，未经用户确认绝不产生意外付费调用；
 * 5. 失败分类严格只陈述可观测事实，绝不推断未经证实的原因。
 */
public final class AiBootstrapCoordinator {

    public static final String DEEPSEEK_PLATFORM_URL = "https://platform.deepseek.com/";
    public static final String DEEPSEEK_API_KEYS_URL = "https://platform.deepseek.com/api_keys";
    public static final String DEEPSEEK_DEFAULT_BASE_URL = "https://api.deepseek.com/v1";
    public static final String DEEPSEEK_DEFAULT_MODEL = "deepseek-chat";

    public static final String STEP_NONE = "none";
    public static final String STEP_OPEN_PLATFORM = "open_platform";
    public static final String STEP_CREATE_KEY = "create_key";
    public static final String STEP_PASTE_KEY = "paste_key";
    public static final String STEP_READY_CONFIRM = "ready_confirm";

    private static final String PREF_SKIPPED_BOOTSTRAP = "bootstrap_user_skipped_v1";
    private static final String PREF_STEP = "bootstrap_wizard_step_v1";
    private static final String PREF_STEP_PROVIDER = "bootstrap_wizard_provider_v1";
    private static final String PREF_PENDING_WISH_ID = "bootstrap_pending_wish_id_v1";
    private static final String PREF_PENDING_WISH_TEXT = "bootstrap_pending_wish_text_v1";
    private static final String PREF_PENDING_WISH_TS = "bootstrap_pending_wish_ts_v1";

    private static final AtomicLong ATTEMPT_SEQ = new AtomicLong(1L);
    private static volatile long activeAttemptId = 0L;

    public enum ProbeStatus {
        READY,
        BALANCE_UNKNOWN_USABLE,
        INVALID_CREDENTIAL,
        INSUFFICIENT_BALANCE,
        RATE_LIMITED,
        NETWORK_UNREACHABLE,
        UNSUPPORTED_OR_BLOCKED
    }

    public static final class CandidateConfig {
        public final String providerId;
        public final String label;
        public final String baseUrl;
        public final String wireProtocol;
        public final String model;
        public final String apiKey;

        public CandidateConfig(
                String providerId,
                String label,
                String baseUrl,
                String wireProtocol,
                String model,
                String apiKey
        ) {
            this.providerId = providerId != null ? providerId.trim() : "custom";
            this.label = label != null ? label.trim() : "自定义模型";
            this.baseUrl = baseUrl != null ? baseUrl.trim() : "";
            this.wireProtocol = ModelProfileManager.PROTO_GEMINI.equals(wireProtocol)
                    ? ModelProfileManager.PROTO_GEMINI
                    : ModelProfileManager.PROTO_OPENAI;
            this.model = model != null ? model.trim() : "";
            this.apiKey = apiKey != null ? apiKey.trim() : "";
        }

        public boolean isDeepSeekOfficial() {
            return "deepseek".equalsIgnoreCase(providerId)
                    || baseUrl.toLowerCase(Locale.ROOT).contains("api.deepseek.com");
        }
    }

    public static final class ProbeOutcome {
        public final long attemptId;
        public final ProbeStatus status;
        public final int httpCode;
        public final String userMessage;
        public final String balanceSummary;
        public final boolean canCommitCandidate;
        public final boolean retryable;
        public final long checkedAtMs;

        public ProbeOutcome(
                long attemptId,
                ProbeStatus status,
                int httpCode,
                String userMessage,
                String balanceSummary,
                boolean canCommitCandidate,
                boolean retryable
        ) {
            this.attemptId = attemptId;
            this.status = status;
            this.httpCode = httpCode;
            this.userMessage = userMessage != null ? userMessage : "";
            this.balanceSummary = balanceSummary != null ? balanceSummary : "";
            this.canCommitCandidate = canCommitCandidate;
            this.retryable = retryable;
            this.checkedAtMs = System.currentTimeMillis();
        }
    }

    public static final class PendingWish {
        public final String wishId;
        public final String text;
        public final long savedAtMs;

        public PendingWish(String wishId, String text, long savedAtMs) {
            this.wishId = wishId != null ? wishId : "";
            this.text = text != null ? text : "";
            this.savedAtMs = savedAtMs;
        }

        public boolean isValid() {
            return !wishId.isEmpty() && !text.trim().isEmpty();
        }
    }

    private AiBootstrapCoordinator() {}

    /**
     * 首屏新手引导显示唯一真值判断：
     * 仅在没有任何本地密钥、也没有任何已保存电脑记录、且用户尚未主动跳过时才出现；
     * 老用户临时断网或电脑暂时离线绝不会误判为初次安装。
     */
    public static boolean shouldShowInitialBootstrap(
            boolean hasLocalKey,
            boolean hasAnySavedHost,
            boolean userSkipped
    ) {
        return !hasLocalKey && !hasAnySavedHost && !userSkipped;
    }

    public static boolean shouldShowInitialBootstrap(Context ctx) {
        if (ctx == null) return false;
        boolean hasLocalKey = SecureCredentialStore.hasSlotApiKey(ctx, "primary");
        boolean hasAnyHost = ExoHostProfileStore.hasAnyConfiguredHost(ctx);
        boolean skipped = hasUserSkippedBootstrap(ctx);
        return shouldShowInitialBootstrap(hasLocalKey, hasAnyHost, skipped);
    }

    public static boolean hasUserSkippedBootstrap(Context ctx) {
        if (ctx == null) return false;
        SharedPreferences sp = ConfigManager.prefs(ctx);
        return sp != null && sp.getBoolean(PREF_SKIPPED_BOOTSTRAP, false);
    }

    public static void markUserSkippedBootstrap(Context ctx, boolean skipped) {
        if (ctx == null) return;
        SharedPreferences sp = ConfigManager.prefs(ctx);
        if (sp != null) {
            sp.edit().putBoolean(PREF_SKIPPED_BOOTSTRAP, skipped).apply();
        }
    }

    // ==================== 接入进度持久化（仅非敏感步骤，进程被杀回来不迷路） ====================

    public static void saveWizardStep(Context ctx, String providerId, String step) {
        if (ctx == null) return;
        SharedPreferences sp = ConfigManager.prefs(ctx);
        if (sp != null) {
            sp.edit()
                    .putString(PREF_STEP_PROVIDER, providerId != null ? providerId.trim() : "")
                    .putString(PREF_STEP, step != null ? step.trim() : STEP_NONE)
                    .apply();
        }
    }

    public static String getWizardStep(Context ctx) {
        if (ctx == null) return STEP_NONE;
        SharedPreferences sp = ConfigManager.prefs(ctx);
        return sp != null ? sp.getString(PREF_STEP, STEP_NONE) : STEP_NONE;
    }

    public static String getWizardProvider(Context ctx) {
        if (ctx == null) return "";
        SharedPreferences sp = ConfigManager.prefs(ctx);
        return sp != null ? sp.getString(PREF_STEP_PROVIDER, "") : "";
    }

    public static void clearWizardStep(Context ctx) {
        saveWizardStep(ctx, "", STEP_NONE);
    }

    // ==================== 单次消费待续愿望（不丢愿望、结构上绝不重复发送） ====================

    public static PendingWish savePendingWish(Context ctx, String rawText) {
        if (ctx == null || rawText == null || rawText.trim().isEmpty()) return null;
        String clean = rawText.trim();
        String id = "wish_" + UUID.randomUUID().toString().substring(0, 8);
        long now = System.currentTimeMillis();
        SharedPreferences sp = ConfigManager.prefs(ctx);
        if (sp != null) {
            sp.edit()
                    .putString(PREF_PENDING_WISH_ID, id)
                    .putString(PREF_PENDING_WISH_TEXT, clean)
                    .putLong(PREF_PENDING_WISH_TS, now)
                    .apply();
        }
        return new PendingWish(id, clean, now);
    }

    public static PendingWish peekPendingWish(Context ctx) {
        if (ctx == null) return null;
        SharedPreferences sp = ConfigManager.prefs(ctx);
        if (sp == null) return null;
        String id = sp.getString(PREF_PENDING_WISH_ID, "").trim();
        String txt = sp.getString(PREF_PENDING_WISH_TEXT, "").trim();
        long ts = sp.getLong(PREF_PENDING_WISH_TS, 0L);
        if (id.isEmpty() || txt.isEmpty()) return null;
        return new PendingWish(id, txt, ts);
    }

    /**
     * 原子单次消费待续愿望：仅当 wishId 匹配时返回愿望文本并立刻清除持久化记录，
     * 后续重复点击或迟到回调再次消费一律返回空字符串，从结构上杜绝重复执行同一愿望。
     */
    public static synchronized String consumePendingWish(Context ctx, String expectedWishId) {
        if (ctx == null) return "";
        PendingWish cur = peekPendingWish(ctx);
        if (cur == null || !cur.isValid()) return "";
        if (expectedWishId != null && !expectedWishId.trim().isEmpty()
                && !expectedWishId.trim().equals(cur.wishId)) {
            return "";
        }
        clearPendingWish(ctx);
        return cur.text;
    }

    public static void clearPendingWish(Context ctx) {
        if (ctx == null) return;
        SharedPreferences sp = ConfigManager.prefs(ctx);
        if (sp != null) {
            sp.edit()
                    .remove(PREF_PENDING_WISH_ID)
                    .remove(PREF_PENDING_WISH_TEXT)
                    .remove(PREF_PENDING_WISH_TS)
                    .apply();
        }
    }

    // ==================== 候选配置隔离与 attemptId 防迟到覆盖 ====================

    public static long beginCandidateAttempt() {
        long next = ATTEMPT_SEQ.incrementAndGet();
        activeAttemptId = next;
        return next;
    }

    public static void cancelActiveAttempt() {
        ATTEMPT_SEQ.incrementAndGet();
        activeAttemptId = 0L;
    }

    public static boolean isAttemptStillCurrent(long attemptId) {
        return attemptId > 0L && attemptId == activeAttemptId;
    }

    /**
     * 仅当 attemptId 仍是当前活跃尝试且探测结果允许提交时，才将候选配置原子写入主槽位；
     * 任何已取消、已切回旧助手、或迟到的旧响应一律被拒绝，绝不覆盖用户现有可用配置。
     */
    public static synchronized boolean commitVerifiedCandidate(
            Context ctx,
            long attemptId,
            CandidateConfig candidate,
            ProbeOutcome outcome
    ) {
        if (ctx == null || candidate == null || outcome == null) return false;
        if (!outcome.canCommitCandidate) return false;
        if (!isAttemptStillCurrent(attemptId)) return false;
        if (candidate.apiKey.isEmpty() || candidate.baseUrl.isEmpty()) return false;

        ModelProfileManager.saveCredentialsAndEndpoint(
                ctx,
                "primary",
                candidate.label,
                candidate.baseUrl,
                candidate.wireProtocol,
                candidate.model,
                candidate.apiKey
        );
        markUserSkippedBootstrap(ctx, false);
        clearWizardStep(ctx);
        // 提交完成后消耗该 attemptId，防止二次误提交
        activeAttemptId = 0L;
        return true;
    }

    // ==================== 免费只读探测（绝不产生意外 Token 计费） ====================

    public static ProbeOutcome probeCandidateWithoutCharge(
            long attemptId,
            CandidateConfig candidate,
            int timeoutMs
    ) {
        if (candidate == null || candidate.baseUrl.isEmpty()) {
            return new ProbeOutcome(attemptId, ProbeStatus.UNSUPPORTED_OR_BLOCKED, 0,
                    "请先填写服务地址。", "", false, false);
        }
        if (candidate.apiKey.isEmpty()) {
            return new ProbeOutcome(attemptId, ProbeStatus.INVALID_CREDENTIAL, 0,
                    "请先粘贴这把密钥。", "", false, false);
        }
        int safeTimeout = Math.max(1500, Math.min(12000, timeoutMs > 0 ? timeoutMs : 6000));

        // 1. DeepSeek 官方或显式选择 DeepSeek 路径：优先走免费只读 GET /user/balance（看 is_available）
        if (candidate.isDeepSeekOfficial()) {
            String balanceUrl = buildDeepSeekBalanceUrl(candidate.baseUrl);
            HttpResult bal = httpGetWithBearer(balanceUrl, candidate.apiKey, safeTimeout);
            if (bal.networkError) {
                return new ProbeOutcome(attemptId, ProbeStatus.NETWORK_UNREACHABLE, 0,
                        "暂时没连上，原有配置还在。请检查网络后重试。", "", false, true);
            }
            if (bal.code == 401 || bal.code == 403) {
                return new ProbeOutcome(attemptId, ProbeStatus.INVALID_CREDENTIAL, bal.code,
                        "平台没有接受这把密钥，请检查是否复制完整。", "", false, false);
            }
            if (bal.code == 402) {
                return new ProbeOutcome(attemptId, ProbeStatus.INSUFFICIENT_BALANCE, bal.code,
                        "这份 API 额度目前不够。你可以查看余额或换个助手。", "", false, false);
            }
            if (bal.code == 429) {
                return new ProbeOutcome(attemptId, ProbeStatus.RATE_LIMITED, bal.code,
                        "现在请求太多了，稍后再试。", "", false, true);
            }
            if (bal.code >= 200 && bal.code < 300) {
                return parseDeepSeekBalanceBody(attemptId, bal.code, bal.body);
            }
            // 余额接口不可用（例如 404/500/503）：不能据此谎称欠费，回落查只读 /models 验证凭据
            String modelsUrl = buildOpenAiModelsUrl(candidate.baseUrl);
            HttpResult mRes = httpGetWithBearer(modelsUrl, candidate.apiKey, safeTimeout);
            if (mRes.networkError) {
                return new ProbeOutcome(attemptId, ProbeStatus.NETWORK_UNREACHABLE, 0,
                        "暂时没连上，原有配置还在。请检查网络后重试。", "", false, true);
            }
            if (mRes.code == 401 || mRes.code == 403) {
                return new ProbeOutcome(attemptId, ProbeStatus.INVALID_CREDENTIAL, mRes.code,
                        "平台没有接受这把密钥，请检查是否复制完整。", "", false, false);
            }
            if (mRes.code >= 200 && mRes.code < 300) {
                return new ProbeOutcome(attemptId, ProbeStatus.BALANCE_UNKNOWN_USABLE, mRes.code,
                        "密钥已通过核对，暂时查不到余额，你可以保存后直接试用。", "余额未知", true, true);
            }
            return new ProbeOutcome(attemptId, ProbeStatus.UNSUPPORTED_OR_BLOCKED, bal.code,
                    "这个入口暂时用不了（HTTP " + bal.code + "）。可以稍后再试或换一种接入方式。", "", false, true);
        }

        // 2. Gemini 原生协议：免费只读 GET /models?key=...
        if (ModelProfileManager.PROTO_GEMINI.equals(candidate.wireProtocol)) {
            String cleanBase = stripTrailingSlash(candidate.baseUrl);
            String url = cleanBase + "/models?key=" + candidate.apiKey;
            HttpResult r = httpGetPlain(url, safeTimeout);
            return classifyGenericModelsProbe(attemptId, r);
        }

        // 3. 其他 OpenAI 兼容服务：免费只读 GET /models（Bearer 鉴权）
        String modelsUrl = buildOpenAiModelsUrl(candidate.baseUrl);
        HttpResult r = httpGetWithBearer(modelsUrl, candidate.apiKey, safeTimeout);
        return classifyGenericModelsProbe(attemptId, r);
    }

    static ProbeOutcome parseDeepSeekBalanceBody(long attemptId, int httpCode, String body) {
        try {
            JSONObject obj = new JSONObject(body != null ? body : "{}");
            if (!obj.has("is_available")) {
                return new ProbeOutcome(attemptId, ProbeStatus.BALANCE_UNKNOWN_USABLE, httpCode,
                        "密钥已连上，暂时查不到余额，你可以保存后直接试用。", "余额未知", true, true);
            }
            boolean available = obj.optBoolean("is_available", false);
            String summary = formatBalanceInfosSummary(obj.optJSONArray("balance_infos"));
            if (available) {
                String msg = summary.isEmpty()
                        ? "已核对密钥，当前有可用额度。"
                        : ("已核对密钥，当前可用额度：" + summary + "。");
                return new ProbeOutcome(attemptId, ProbeStatus.READY, httpCode, msg, summary, true, false);
            }
            String msg = summary.isEmpty()
                    ? "这份 API 额度目前不够。你可以去官方平台查看余额，或换个助手。"
                    : ("这份 API 额度目前不够（当前 " + summary + "）。你可以去官方平台查看余额，或换个助手。");
            return new ProbeOutcome(attemptId, ProbeStatus.INSUFFICIENT_BALANCE, httpCode, msg, summary, false, false);
        } catch (Throwable ignored) {
            return new ProbeOutcome(attemptId, ProbeStatus.BALANCE_UNKNOWN_USABLE, httpCode,
                    "密钥已连上，暂时查不到余额，你可以保存后直接试用。", "余额未知", true, true);
        }
    }

    private static String formatBalanceInfosSummary(JSONArray infos) {
        if (infos == null || infos.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < infos.length(); i++) {
            JSONObject item = infos.optJSONObject(i);
            if (item == null) continue;
            String cur = item.optString("currency", "").trim();
            String total = item.optString("total_balance", "").trim();
            if (total.isEmpty()) continue;
            if (sb.length() > 0) sb.append(" / ");
            if (!cur.isEmpty()) sb.append(cur).append(" ");
            sb.append(total);
        }
        return sb.toString();
    }

    private static ProbeOutcome classifyGenericModelsProbe(long attemptId, HttpResult r) {
        if (r.networkError) {
            return new ProbeOutcome(attemptId, ProbeStatus.NETWORK_UNREACHABLE, 0,
                    "暂时没连上，原有配置还在。请检查网络后重试。", "", false, true);
        }
        if (r.code == 401 || r.code == 403) {
            return new ProbeOutcome(attemptId, ProbeStatus.INVALID_CREDENTIAL, r.code,
                    "平台没有接受这把密钥，请检查是否复制完整。", "", false, false);
        }
        if (r.code == 402) {
            return new ProbeOutcome(attemptId, ProbeStatus.INSUFFICIENT_BALANCE, r.code,
                    "这份 API 额度目前不够。你可以查看余额或换个助手。", "", false, false);
        }
        if (r.code == 429) {
            return new ProbeOutcome(attemptId, ProbeStatus.RATE_LIMITED, r.code,
                    "现在请求太多了，稍后再试。", "", false, true);
        }
        if (r.code >= 200 && r.code < 300) {
            return new ProbeOutcome(attemptId, ProbeStatus.READY, r.code,
                    "已核对服务和密钥，可以使用。", "", true, false);
        }
        return new ProbeOutcome(attemptId, ProbeStatus.UNSUPPORTED_OR_BLOCKED, r.code,
                "这个入口暂时用不了（HTTP " + r.code + "）。可以稍后再试或换一种接入方式。", "", false, true);
    }

    static String buildDeepSeekBalanceUrl(String baseUrl) {
        String clean = stripTrailingSlash(baseUrl);
        if (clean.endsWith("/v1")) {
            clean = clean.substring(0, clean.length() - 3);
        }
        return clean + "/user/balance";
    }

    static String buildOpenAiModelsUrl(String baseUrl) {
        String clean = stripTrailingSlash(baseUrl);
        if (clean.endsWith("/models")) return clean;
        return clean + "/models";
    }

    private static String stripTrailingSlash(String raw) {
        String s = raw != null ? raw.trim() : "";
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static final class HttpResult {
        final int code;
        final String body;
        final boolean networkError;

        HttpResult(int code, String body, boolean networkError) {
            this.code = code;
            this.body = body != null ? body : "";
            this.networkError = networkError;
        }
    }

    private static HttpResult httpGetWithBearer(String urlStr, String apiKey, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            int code = conn.getResponseCode();
            String body = readStreamSafe(code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream());
            return new HttpResult(code, body, false);
        } catch (Throwable ignored) {
            return new HttpResult(0, "", true);
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    private static HttpResult httpGetPlain(String urlStr, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("Accept", "application/json");
            int code = conn.getResponseCode();
            String body = readStreamSafe(code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream());
            return new HttpResult(code, body, false);
        } catch (Throwable ignored) {
            return new HttpResult(0, "", true);
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String readStreamSafe(InputStream is) {
        if (is == null) return "";
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null && sb.length() < 16384) {
                sb.append(line).append('\n');
            }
            return sb.toString().trim();
        } catch (Throwable ignored) {
            return "";
        }
    }
}
