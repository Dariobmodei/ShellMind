package io.github.shellmind;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.Locale;

/**
 * 能力与凭据实证真相中心 (CapabilityEvidenceStore)：
 * 1. 将「模型能力（text / tools / vision + 凭据健康态）」与「手机系统权限」物理分离记录，绝不混为一谈；
 * 2. 四态严格诚实：UNKNOWN（未知）/ VERIFIED（已验证）/ TEMPORARILY_UNAVAILABLE（暂不可用）/ UNSUPPORTED（不支持）；
 * 3. 任何真实调用或免费探测观测到 401 / 402 / 429 / 200 即时落盘，驱动 UI 实时灭绿灯或亮绿灯，消灭假绿灯；
 * 4. 向 Agent 暴露紧凑无密钥的结构化能力现场，支撑「接通 AI 后由 Agent 自主发现缺项并协助配置」。
 */
public final class CapabilityEvidenceStore {

    public static final String STATE_UNKNOWN = "unknown";
    public static final String STATE_VERIFIED = "verified";
    public static final String STATE_TEMP_UNAVAILABLE = "temporarily_unavailable";
    public static final String STATE_UNSUPPORTED = "unsupported";

    public static final String CRED_UNKNOWN = "unknown";
    public static final String CRED_VERIFIED = "verified";
    public static final String CRED_INVALID_401 = "invalid_401";
    public static final String CRED_INSUFFICIENT_402 = "insufficient_balance_402";
    public static final String CRED_RATE_LIMITED_429 = "rate_limited_429";
    public static final String CRED_TEMP_UNAVAILABLE = "temporarily_unavailable";

    private static final String PREF_EVIDENCE_JSON = "capability_evidence_store_v1";

    public static final class ModelEvidence {
        public final String modelKey;
        public final String credentialState;
        public final String textCapability;
        public final String toolsCapability;
        public final String visionCapability;
        public final String balanceSummary;
        public final String failureReason;
        public final long checkedAtMs;
        public final boolean visionProvenUnsupported;

        public ModelEvidence(
                String modelKey,
                String credentialState,
                String textCapability,
                String toolsCapability,
                String visionCapability,
                String balanceSummary,
                String failureReason,
                long checkedAtMs
        ) {
            this(
                    modelKey,
                    credentialState,
                    textCapability,
                    toolsCapability,
                    visionCapability,
                    balanceSummary,
                    failureReason,
                    checkedAtMs,
                    STATE_UNSUPPORTED.equals(normalizeCapState(visionCapability))
                            && "vision_unsupported".equals(failureReason != null ? failureReason.trim() : "")
            );
        }

        public ModelEvidence(
                String modelKey,
                String credentialState,
                String textCapability,
                String toolsCapability,
                String visionCapability,
                String balanceSummary,
                String failureReason,
                long checkedAtMs,
                boolean visionProvenUnsupported
        ) {
            this.modelKey = modelKey != null ? modelKey : "";
            this.credentialState = normalizeCredState(credentialState);
            this.textCapability = normalizeCapState(textCapability);
            this.toolsCapability = normalizeCapState(toolsCapability);
            this.visionCapability = normalizeCapState(visionCapability);
            this.balanceSummary = balanceSummary != null ? balanceSummary : "";
            this.failureReason = failureReason != null ? failureReason : "";
            this.checkedAtMs = checkedAtMs;
            this.visionProvenUnsupported = STATE_UNSUPPORTED.equals(this.visionCapability) && visionProvenUnsupported;
        }

        public boolean isKnownBroken() {
            return CRED_INVALID_401.equals(credentialState) || CRED_INSUFFICIENT_402.equals(credentialState);
        }

        public boolean isVisionExplicitlyUnsupported() {
            return STATE_UNSUPPORTED.equals(visionCapability);
        }

        public String badgeLabel() {
            if (CRED_INSUFFICIENT_402.equals(credentialState)) return "额度不足";
            if (CRED_INVALID_401.equals(credentialState)) return "密钥无效";
            if (CRED_RATE_LIMITED_429.equals(credentialState)) return "请求受限";
            if (CRED_TEMP_UNAVAILABLE.equals(credentialState)) return "暂未连上";
            return "";
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("modelKey", modelKey);
                o.put("credentialState", credentialState);
                o.put("text", textCapability);
                o.put("tools", toolsCapability);
                o.put("vision", visionCapability);
                o.put("balanceSummary", balanceSummary);
                o.put("failureReason", failureReason);
                o.put("checkedAt", checkedAtMs);
                if (visionProvenUnsupported) {
                    o.put("visionProvenUnsupported", true);
                }
            } catch (Throwable ignored) {}
            return o;
        }

        public static ModelEvidence fromJson(String key, JSONObject o, String rawModel) {
            if (o == null) {
                return defaultForModel(key, rawModel);
            }
            String storedVision = normalizeCapState(o.optString("vision", STATE_UNKNOWN));
            String storedReason = o.optString("failureReason", "");
            boolean provenUnsupported = o.optBoolean("visionProvenUnsupported", false)
                    || "vision_unsupported".equals(storedReason.trim());
            if (STATE_UNSUPPORTED.equals(storedVision) && !provenUnsupported) {
                storedVision = STATE_UNKNOWN;
            }
            return new ModelEvidence(
                    key,
                    o.optString("credentialState", CRED_UNKNOWN),
                    o.optString("text", STATE_UNKNOWN),
                    o.optString("tools", STATE_UNKNOWN),
                    storedVision,
                    o.optString("balanceSummary", ""),
                    storedReason,
                    o.optLong("checkedAt", 0L),
                    STATE_UNSUPPORTED.equals(storedVision) && provenUnsupported
            );
        }
    }

    private CapabilityEvidenceStore() {}

    public static String buildModelKey(String baseUrl, String model) {
        String u = baseUrl != null ? baseUrl.trim().toLowerCase(Locale.ROOT) : "";
        String m = model != null ? model.trim().toLowerCase(Locale.ROOT) : "";
        return u + "|" + m;
    }

    /**
     * 纯实证驱动：所有模型初始看图能力均为 STATE_UNKNOWN，允许直接传图给上游实测。
     */
    public static ModelEvidence defaultForModel(String key, String rawModel) {
        return new ModelEvidence(key, CRED_UNKNOWN, STATE_UNKNOWN, STATE_UNKNOWN, STATE_UNKNOWN, "", "", 0L, false);
    }

    public static synchronized ModelEvidence getEvidence(Context ctx, String baseUrl, String model) {
        String key = buildModelKey(baseUrl, model);
        if (ctx == null) return defaultForModel(key, model);
        JSONObject root = loadRootLocked(ctx);
        JSONObject models = root.optJSONObject("models");
        JSONObject item = models != null ? models.optJSONObject(key) : null;
        return ModelEvidence.fromJson(key, item, model);
    }

    public static synchronized ModelEvidence getPrimaryModelEvidence(Context ctx) {
        if (ctx == null) return defaultForModel("", "");
        ModelProfileManager.syncPrimaryFromPrefs(ctx);
        JSONObject primary = ModelProfileManager.getSlot(ctx, "primary");
        String baseUrl = primary.optString("baseUrl", "");
        String model = primary.optString("model", ConfigManager.getPreferredModel(ctx));
        return getEvidence(ctx, baseUrl, model);
    }

    public static synchronized void recordBootstrapProbe(
            Context ctx,
            AiBootstrapCoordinator.CandidateConfig candidate,
            AiBootstrapCoordinator.ProbeOutcome outcome
    ) {
        if (ctx == null || candidate == null || outcome == null) return;
        String key = buildModelKey(candidate.baseUrl, candidate.model);
        ModelEvidence prev = getEvidence(ctx, candidate.baseUrl, candidate.model);
        String nextCred = prev.credentialState;
        String nextReason = "";
        switch (outcome.status) {
            case READY:
            case BALANCE_UNKNOWN_USABLE:
                nextCred = CRED_VERIFIED;
                break;
            case INVALID_CREDENTIAL:
                nextCred = CRED_INVALID_401;
                nextReason = "http_" + outcome.httpCode;
                break;
            case INSUFFICIENT_BALANCE:
                nextCred = CRED_INSUFFICIENT_402;
                nextReason = "insufficient_balance";
                break;
            case RATE_LIMITED:
                nextCred = CRED_RATE_LIMITED_429;
                nextReason = "rate_limited";
                break;
            case NETWORK_UNREACHABLE:
            case UNSUPPORTED_OR_BLOCKED:
                nextCred = CRED_TEMP_UNAVAILABLE;
                nextReason = outcome.httpCode > 0 ? ("http_" + outcome.httpCode) : "network_unreachable";
                break;
        }
        ModelEvidence next = new ModelEvidence(
                key,
                nextCred,
                prev.textCapability,
                prev.toolsCapability,
                prev.visionCapability,
                !outcome.balanceSummary.isEmpty() ? outcome.balanceSummary : prev.balanceSummary,
                nextReason,
                System.currentTimeMillis(),
                prev.visionProvenUnsupported
        );
        saveModelEvidenceLocked(ctx, key, next);
    }

    /**
     * 在真实模型调用返回成功或 HTTP 故障后实时更新真值，确保 401/402 立刻灭绿灯，成功即恢复已验证。
     */
    public static synchronized void recordRuntimeCallOutcome(
            Context ctx,
            String baseUrl,
            String model,
            boolean success,
            int httpCode,
            String rawError
    ) {
        recordRuntimeCallOutcome(ctx, baseUrl, model, success, httpCode, rawError, false);
    }

    /**
     * 实证记录运行时调用结果：
     * - 带图调用成功时将 visionCapability 刷新为 STATE_VERIFIED；
     * - 仅当真实收到上游明确拒收图片错误时才记录 STATE_UNSUPPORTED 与 failureReason="vision_unsupported"。
     */
    public static synchronized void recordRuntimeCallOutcome(
            Context ctx,
            String baseUrl,
            String model,
            boolean success,
            int httpCode,
            String rawError,
            boolean hadImage
    ) {
        if (ctx == null) return;
        String key = buildModelKey(baseUrl, model);
        ModelEvidence prev = getEvidence(ctx, baseUrl, model);
        String low = rawError != null ? rawError.toLowerCase(Locale.ROOT) : "";
        String nextCred = prev.credentialState;
        String nextText = prev.textCapability;
        String nextVision = prev.visionCapability;
        boolean nextVisionProvenUnsupported = prev.visionProvenUnsupported;
        String nextReason = "";

        if (success) {
            nextCred = CRED_VERIFIED;
            nextText = STATE_VERIFIED;
            if (hadImage) {
                nextVision = STATE_VERIFIED;
                nextVisionProvenUnsupported = false;
            }
        } else if (httpCode == 402 || low.contains("http 402") || low.contains("insufficient balance") || low.contains("payment required")) {
            nextCred = CRED_INSUFFICIENT_402;
            nextReason = "http_402";
        } else if (httpCode == 401 || httpCode == 403 || low.contains("http 401") || low.contains("invalid_api_key") || low.contains("unauthorized")) {
            nextCred = CRED_INVALID_401;
            nextReason = "http_401";
        } else if (httpCode == 429 || low.contains("http 429") || low.contains("rate limit")) {
            nextCred = CRED_RATE_LIMITED_429;
            nextReason = "http_429";
        } else if (isVisionUnsupportedError(low)) {
            nextVision = STATE_UNSUPPORTED;
            nextVisionProvenUnsupported = true;
            nextReason = "vision_unsupported";
        } else {
            nextCred = CRED_TEMP_UNAVAILABLE;
            nextReason = httpCode > 0 ? ("http_" + httpCode) : "runtime_error";
        }

        ModelEvidence next = new ModelEvidence(
                key,
                nextCred,
                nextText,
                prev.toolsCapability,
                nextVision,
                prev.balanceSummary,
                nextReason,
                System.currentTimeMillis(),
                nextVisionProvenUnsupported
        );
        saveModelEvidenceLocked(ctx, key, next);
    }

    private static boolean isVisionUnsupportedError(String low) {
        if (low == null || low.isEmpty()) return false;
        return low.contains("image_url")
                || low.contains("does not support image")
                || low.contains("does not support vision")
                || low.contains("vision not supported")
                || low.contains("image input is not supported")
                || low.contains("images are not supported")
                || low.contains("multimodal not supported")
                || low.contains("unsupported media")
                || low.contains("不支持图片")
                || low.contains("不支持图像")
                || low.contains("不支持看图");
    }

    /**
     * 修改或重新保存模型档案时重置历史看图不支持标记，允许新配置直接传图实测，同时保留凭据与余额记录。
     */
    public static synchronized void resetVisionEvidence(Context ctx, String baseUrl, String model) {
        if (ctx == null) return;
        String key = buildModelKey(baseUrl, model);
        JSONObject root = loadRootLocked(ctx);
        JSONObject models = root.optJSONObject("models");
        JSONObject item = models != null ? models.optJSONObject(key) : null;
        if (item == null) return;
        ModelEvidence prev = ModelEvidence.fromJson(key, item, model);
        if (!STATE_UNSUPPORTED.equals(prev.visionCapability) && !prev.visionProvenUnsupported) {
            return;
        }
        String nextReason = "vision_unsupported".equals(prev.failureReason) ? "" : prev.failureReason;
        ModelEvidence next = new ModelEvidence(
                key,
                prev.credentialState,
                prev.textCapability,
                prev.toolsCapability,
                STATE_UNKNOWN,
                prev.balanceSummary,
                nextReason,
                prev.checkedAtMs,
                false
        );
        saveModelEvidenceLocked(ctx, key, next);
    }

    public static synchronized void clearModelEvidence(Context ctx, String baseUrl, String model) {
        if (ctx == null) return;
        String key = buildModelKey(baseUrl, model);
        JSONObject root = loadRootLocked(ctx);
        JSONObject models = root.optJSONObject("models");
        if (models != null) {
            models.remove(key);
            saveRootLocked(ctx, root);
        }
    }

    /**
     * 为 Agent 生成零密钥明文的紧凑结构化现场：分离「模型能力」与「手机系统权限」。
     */
    public static JSONObject buildCompactAgentContext(Context ctx, ConnectionStateEngine.Snapshot snap) {
        JSONObject out = new JSONObject();
        try {
            ModelEvidence me = getPrimaryModelEvidence(ctx);
            JSONObject modelObj = new JSONObject();
            modelObj.put("configured", SecureCredentialStore.hasSlotApiKey(ctx, "primary"));
            modelObj.put("credentialState", me.credentialState);
            modelObj.put("text", me.textCapability);
            modelObj.put("tools", me.toolsCapability);
            modelObj.put("vision", me.visionCapability);
            if (!me.balanceSummary.isEmpty()) modelObj.put("balanceSummary", me.balanceSummary);
            if (!me.failureReason.isEmpty()) modelObj.put("failureReason", me.failureReason);
            modelObj.put("checkedAt", me.checkedAtMs);
            out.put("phoneModel", modelObj);

            JSONObject permObj = new JSONObject();
            permObj.put("localOfflineOcr", STATE_VERIFIED);
            if (snap != null) {
                permObj.put("overlay", snap.overlayBallGate.isReady() ? STATE_VERIFIED : STATE_UNSUPPORTED);
                permObj.put("usageStats", snap.autoStealthGate.isReady() ? STATE_VERIFIED : STATE_UNSUPPORTED);
                permObj.put("bgDisplay", snap.bgDisplayReady ? STATE_VERIFIED : STATE_TEMP_UNAVAILABLE);
                permObj.put("desktopConnected", snap.isEngineConnected());
            }
            out.put("devicePermissions", permObj);
        } catch (Throwable ignored) {}
        return out;
    }

    private static String humanCapLabel(String state) {
        if (STATE_VERIFIED.equals(state)) return "已验证可用";
        if (STATE_UNSUPPORTED.equals(state)) return "不支持";
        if (STATE_TEMP_UNAVAILABLE.equals(state)) return "暂时不可用";
        return "待首次实测";
    }

    private static String humanCredLabel(String cred) {
        if (CRED_VERIFIED.equals(cred)) return "已验证";
        if (CRED_INVALID_401.equals(cred)) return "密钥无效(401)";
        if (CRED_INSUFFICIENT_402.equals(cred)) return "余额不足(402)";
        if (CRED_RATE_LIMITED_429.equals(cred)) return "触发限流(429)";
        if (CRED_TEMP_UNAVAILABLE.equals(cred)) return "暂时不可达";
        return "未探测";
    }

    /**
     * 供系统提示词直接注入的紧凑纯文本+结构化真值块（零密钥明文）。
     */
    public static String buildCompactAgentPromptBlock(Context ctx, ConnectionStateEngine.Snapshot snap) {
        ModelEvidence me = getPrimaryModelEvidence(ctx);
        JSONObject compact = buildCompactAgentContext(ctx, snap);
        StringBuilder sb = new StringBuilder();
        sb.append("### 结构化能力与权限真值（无密钥）\n");
        sb.append("- **手机主模型**：凭据=").append(humanCredLabel(me.credentialState))
                .append("，对话=").append(humanCapLabel(me.textCapability))
                .append("，工具=").append(humanCapLabel(me.toolsCapability))
                .append("，看图=").append(humanCapLabel(me.visionCapability));
        if (!me.balanceSummary.isEmpty()) {
            sb.append("，余额=").append(me.balanceSummary);
        }
        sb.append("\n");
        sb.append("- **结构化现场**：`").append(compact.toString()).append("`\n");
        return sb.toString();
    }

    private static String normalizeCredState(String raw) {
        if (CRED_VERIFIED.equals(raw) || CRED_INVALID_401.equals(raw)
                || CRED_INSUFFICIENT_402.equals(raw) || CRED_RATE_LIMITED_429.equals(raw)
                || CRED_TEMP_UNAVAILABLE.equals(raw)) {
            return raw;
        }
        return CRED_UNKNOWN;
    }

    private static String normalizeCapState(String raw) {
        if (STATE_VERIFIED.equals(raw) || STATE_TEMP_UNAVAILABLE.equals(raw) || STATE_UNSUPPORTED.equals(raw)) {
            return raw;
        }
        return STATE_UNKNOWN;
    }

    private static JSONObject loadRootLocked(Context ctx) {
        SharedPreferences sp = ConfigManager.prefs(ctx);
        if (sp == null) return new JSONObject();
        String raw = sp.getString(PREF_EVIDENCE_JSON, "").trim();
        if (raw.isEmpty()) return new JSONObject();
        try {
            return new JSONObject(raw);
        } catch (Throwable ignored) {
            return new JSONObject();
        }
    }

    private static void saveModelEvidenceLocked(Context ctx, String key, ModelEvidence ev) {
        JSONObject root = loadRootLocked(ctx);
        try {
            JSONObject models = root.optJSONObject("models");
            if (models == null) {
                models = new JSONObject();
                root.put("models", models);
            }
            models.put(key, ev.toJson());
            saveRootLocked(ctx, root);
        } catch (Throwable ignored) {}
    }

    private static void saveRootLocked(Context ctx, JSONObject root) {
        SharedPreferences sp = ConfigManager.prefs(ctx);
        if (sp != null) {
            sp.edit().putString(PREF_EVIDENCE_JSON, root.toString()).apply();
        }
    }
}
