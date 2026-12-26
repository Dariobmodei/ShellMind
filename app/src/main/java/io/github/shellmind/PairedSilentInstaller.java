package io.github.shellmind;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import rikka.shizuku.Shizuku;

/**
 * 手机端 E2EE 推送双轨原地覆盖安装器（纯 Java 核心逻辑可独立 JVM 单测）：
 * - 轨道 A（静默覆盖轨）：当本地高权限服务（sm_shz_hub / Shizuku）在线时，将已校验通过的 APK
 *   暴露到 uid=2000 可读路径并经 setsid -d 脱离应用生命周期的独立后台进程执行：
 *   校验哈希 → pm install -r 原地覆盖 → 核验成功 → 自动拉起新版 MainActivity → 按新 pm path 重启 sm_shz_hub，
 *   并记录日志至 /data/local/tmp/sm_self_update.log；如被国产 ROM 安全开关拦截，诚实回报并立即平滑降级至轨道 B。
 * - 轨道 B（系统安装页一次确认轨）：当 sm_shz_hub 离线或轨道 A 受限时，Android 12+ (API 31+) 优先走
 *   PackageInstaller.Session（setRequireUserAction(USER_ACTION_NOT_REQUIRED) + 自动回退一次确认），
 *   不具备会话条件时自动回退标准系统安装页（ACTION_VIEW），全程保留原有聊天记录、密钥与电脑配对。
 */
public final class PairedSilentInstaller {

    public static final String TARGET_PACKAGE = "io.github.shellmind";
    public static final String MAIN_ACTIVITY_COMPONENT = "io.github.shellmind/.MainActivity";
    public static final String SELF_UPDATE_LOG_PATH = "/data/local/tmp/sm_self_update.log";
    public static final String STAGE_DIR = "/data/local/tmp";
    public static final String ACTION_INSTALL_STATUS = "io.github.shellmind.ACTION_PAIRED_INSTALL_STATUS";
    public static final String EXTRA_SESSION_NONCE = "sm_install_nonce";
    public static final String PERMISSION_UPDATE_WITHOUT_USER_ACTION =
            "android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION";

    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern SAFE_PKG_NAME = Pattern.compile("^[a-zA-Z0-9._]{1,128}$");
    private static final Pattern SAFE_APK_PATH = Pattern.compile("^/[A-Za-z0-9._/@+-]{1,500}\\.apk$");
    private static final Pattern SAFE_STAGE_APK_PATH =
            Pattern.compile("^/data/local/tmp/sm_update_[0-9a-f]{16}\\.apk$");

    private static final Map<String, SessionCallback> ACTIVE_SESSION_CALLBACKS = new ConcurrentHashMap<>();

    public enum Track {
        SILENT_HUB,
        PACKAGE_INSTALLER,
        SYSTEM_ACTION_VIEW
    }

    public static final class RouteDecision {
        public final Track track;
        public final boolean preferWithoutUserAction;
        public final String reason;

        public RouteDecision(Track track, boolean preferWithoutUserAction, String reason) {
            this.track = track;
            this.preferWithoutUserAction = preferWithoutUserAction;
            this.reason = reason != null ? reason : "";
        }
    }

    public static final class ValidationResult {
        public final boolean ok;
        public final String reason;

        public ValidationResult(boolean ok, String reason) {
            this.ok = ok;
            this.reason = reason != null ? reason : "";
        }

        public static ValidationResult pass() {
            return new ValidationResult(true, "");
        }

        public static ValidationResult fail(String reason) {
            return new ValidationResult(false, reason);
        }
    }

    public static final class SilentOutcome {
        public final boolean launched;
        public final boolean installedConfirmed;
        public final boolean fallbackToTrackB;
        public final boolean romBlocked;
        public final String userMessage;
        public final String rawOutput;

        public SilentOutcome(
                boolean launched,
                boolean installedConfirmed,
                boolean fallbackToTrackB,
                boolean romBlocked,
                String userMessage,
                String rawOutput
        ) {
            this.launched = launched;
            this.installedConfirmed = installedConfirmed;
            this.fallbackToTrackB = fallbackToTrackB;
            this.romBlocked = romBlocked;
            this.userMessage = userMessage != null ? userMessage : "";
            this.rawOutput = rawOutput != null ? rawOutput : "";
        }

        public static SilentOutcome fallback(boolean romBlocked, String userMessage, String rawOutput) {
            return new SilentOutcome(false, false, true, romBlocked, userMessage, rawOutput);
        }

        public static SilentOutcome inProgress(String userMessage, String rawOutput) {
            return new SilentOutcome(true, false, false, false, userMessage, rawOutput);
        }

        public static SilentOutcome succeeded(String userMessage, String rawOutput) {
            return new SilentOutcome(true, true, false, false, userMessage, rawOutput);
        }
    }

    public static final class SessionCallbackOutcome {
        public final boolean completed;
        public final boolean pendingUserAction;
        public final boolean cancelled;
        public final boolean needsFallback;
        public final String userMessage;
        public final Intent confirmIntent;

        public SessionCallbackOutcome(
                boolean completed,
                boolean pendingUserAction,
                boolean cancelled,
                boolean needsFallback,
                String userMessage,
                Intent confirmIntent
        ) {
            this.completed = completed;
            this.pendingUserAction = pendingUserAction;
            this.cancelled = cancelled;
            this.needsFallback = needsFallback;
            this.userMessage = userMessage != null ? userMessage : "";
            this.confirmIntent = confirmIntent;
        }
    }

    public interface ShellRunner {
        String exec(String command);
    }

    public interface SessionCallback {
        void onSessionOutcome(SessionCallbackOutcome outcome);
    }

    private PairedSilentInstaller() {}

    /**
     * 双轨路由纯函数决策（可独立 JVM 单测）：
     * 1. 未被拦截且本地高权限服务（sm_shz_hub / Shizuku）在线时优先走轨道 A（静默覆盖自启）；
     * 2. 否则 Android 12+ (API 31+) 走轨道 B-1（PackageInstaller 会话）；
     * 3. Android 11 及以下走轨道 B-2（标准系统安装页 ACTION_VIEW）。
     */
    public static RouteDecision decideTrack(
            boolean hubAlive,
            boolean shizukuGranted,
            int sdkInt,
            boolean hasUpdateWithoutUserActionPermission,
            boolean silentAlreadyAttemptedAndFailed
    ) {
        if (!silentAlreadyAttemptedAndFailed && (hubAlive || shizukuGranted)) {
            return new RouteDecision(
                    Track.SILENT_HUB,
                    false,
                    "本地后台高权限服务在线，优先尝试静默覆盖安装并自动重新打开新版。"
            );
        }
        if (sdkInt >= 31) {
            String msg = hasUpdateWithoutUserActionPermission
                    ? "将通过系统安装会话完成无损覆盖更新（保留全部数据与配对）。"
                    : "将通过系统安装页确认一次完成覆盖更新（保留全部数据与配对）。";
            return new RouteDecision(
                    Track.PACKAGE_INSTALLER,
                    hasUpdateWithoutUserActionPermission,
                    msg
            );
        }
        return new RouteDecision(
                Track.SYSTEM_ACTION_VIEW,
                false,
                "将通过 Android 系统安装页确认一次完成覆盖更新（保留全部数据与配对）。"
        );
    }

    public static boolean isSafeSha256(String sha256Hex) {
        return sha256Hex != null && SHA256_HEX.matcher(sha256Hex).matches();
    }

    public static boolean isSafeLocalApkPath(String path) {
        if (path == null || path.isEmpty() || path.length() > 512) return false;
        if (path.contains("..") || path.contains("//") || path.contains("\\")) return false;
        return SAFE_APK_PATH.matcher(path).matches();
    }

    public static boolean isSafeStageApkPath(String path) {
        if (!isSafeLocalApkPath(path)) return false;
        return SAFE_STAGE_APK_PATH.matcher(path).matches();
    }

    public static String buildStageApkPath(String sha256Hex) {
        if (!isSafeSha256(sha256Hex)) {
            throw new IllegalArgumentException("更新包 SHA-256 格式无效，已拦截路径生成。");
        }
        return STAGE_DIR + "/sm_update_" + sha256Hex.substring(0, 16) + ".apk";
    }

    public static ValidationResult validateInstallInputs(
            String packageName,
            String apkPath,
            long apkSizeBytes,
            String sha256Hex,
            boolean requireStagePath
    ) {
        if (!TARGET_PACKAGE.equals(packageName)) {
            return ValidationResult.fail("只允许覆盖更新 ShellMind 本身，已拒绝其他包名。");
        }
        if (!isSafeSha256(sha256Hex)) {
            return ValidationResult.fail("更新包 SHA-256 校验值格式无效，已停止安装。");
        }
        if (apkSizeBytes <= 0 || apkSizeBytes > PairedUpdate.LIMIT) {
            return ValidationResult.fail("更新包大小超出允许范围，已停止安装。");
        }
        boolean pathOk = requireStagePath ? isSafeStageApkPath(apkPath) : isSafeLocalApkPath(apkPath);
        if (!pathOk) {
            return ValidationResult.fail("安装包路径不符合安全规范，已停止安装。");
        }
        return ValidationResult.pass();
    }

    public static String buildAllowedClientsCsv(List<String> extraPackages) {
        LinkedHashSet<String> allowed = new LinkedHashSet<>();
        allowed.add(TARGET_PACKAGE);
        if (extraPackages != null) {
            for (String pkg : extraPackages) {
                if (pkg == null) continue;
                String clean = pkg.trim();
                if (SAFE_PKG_NAME.matcher(clean).matches() && !"moe.shizuku.privileged.api".equals(clean)) {
                    allowed.add(clean);
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String pkg : allowed) {
            if (sb.length() > 0) sb.append(',');
            sb.append(pkg);
        }
        return sb.toString();
    }

    /**
     * 构造完全脱离 ShellMind 应用生命周期的静默覆盖脚本主体（不含外层 setsid 包装）：
     * 1. 核对暂存 APK 大小与 SHA-256；
     * 2. 执行流式 pm install -S <size> -r -i io.github.shellmind（非安全拦截失败时回退 pm install -r）；
     * 3. 核验安装成功（退出码 0 且含 Success）；
     * 4. 补授持久权限并自动拉起新版 MainActivity；
     * 5. 读取新版 pm path io.github.shellmind（tr -d '\r' 清洗）重启 sm_shz_hub；
     * 6. 全过程写日志到 /data/local/tmp/sm_self_update.log 并清理临时 APK。
     */
    public static String buildDetachedSilentUpdateInnerScript(
            String stageApkPath,
            long apkSizeBytes,
            String sha256Hex,
            String allowedClientsCsv
    ) {
        ValidationResult check = validateInstallInputs(
                TARGET_PACKAGE, stageApkPath, apkSizeBytes, sha256Hex, true);
        if (!check.ok) {
            throw new IllegalArgumentException(check.reason);
        }
        String safeAllowCsv = sanitizeAllowedClientsCsv(allowedClientsCsv);
        String qStage = PrivilegeExecutor.shQuote(stageApkPath);
        String qLog = PrivilegeExecutor.shQuote(SELF_UPDATE_LOG_PATH);
        String qSha = PrivilegeExecutor.shQuote(sha256Hex);
        String qAllow = PrivilegeExecutor.shQuote(safeAllowCsv);

        return "LOG=" + qLog + "; "
                + "APK=" + qStage + "; "
                + "SIZE=" + apkSizeBytes + "; "
                + "EXPECT_SHA=" + qSha + "; "
                + "ALLOW_CSV=" + qAllow + "; "
                + "rm -f \"$LOG\"; "
                + "{ echo \"PHASE=STARTING\"; echo \"TARGET_SIZE=$SIZE\"; echo \"TARGET_SHA=$EXPECT_SHA\"; } > \"$LOG\"; "
                + "if [ ! -f \"$APK\" ]; then echo \"RESULT=FAILED\" >> \"$LOG\"; echo \"ERR=MISSING_STAGE_APK\" >> \"$LOG\"; exit 2; fi; "
                + "ACTUAL_SIZE=$(wc -c < \"$APK\" 2>/dev/null | tr -d ' \\r\\n'); "
                + "if [ \"$ACTUAL_SIZE\" != \"$SIZE\" ]; then "
                + "echo \"RESULT=FAILED\" >> \"$LOG\"; echo \"ERR=SIZE_MISMATCH:$ACTUAL_SIZE\" >> \"$LOG\"; rm -f \"$APK\"; exit 2; fi; "
                + "if command -v sha256sum >/dev/null 2>&1; then "
                + "ACTUAL_SHA=$(sha256sum \"$APK\" 2>/dev/null | cut -d' ' -f1 | tr -d '\\r\\n'); "
                + "if [ -n \"$ACTUAL_SHA\" ] && [ \"$ACTUAL_SHA\" != \"$EXPECT_SHA\" ]; then "
                + "echo \"RESULT=FAILED\" >> \"$LOG\"; echo \"ERR=SHA256_MISMATCH\" >> \"$LOG\"; rm -f \"$APK\"; exit 2; fi; fi; "
                + "echo \"PHASE=INSTALLING\" >> \"$LOG\"; "
                + "OUT=$(cat \"$APK\" | pm install -S \"$SIZE\" -r -i " + TARGET_PACKAGE + " 2>&1); RC=$?; "
                + "echo \"PM_STREAM_RC=$RC\" >> \"$LOG\"; echo \"PM_STREAM_OUT=$OUT\" >> \"$LOG\"; "
                + "case \"$OUT\" in *Success*) OK=1 ;; *) OK=0 ;; esac; "
                + "if [ \"$RC\" -ne 0 ] || [ \"$OK\" -ne 1 ]; then "
                + "case \"$OUT\" in *USER_RESTRICTED*|*INSTALL_CANCELED_BY_USER*|*install\\ via\\ usb*|*禁止*|*安全限制*) BLOCKED=1 ;; *) BLOCKED=0 ;; esac; "
                + "if [ \"$BLOCKED\" -eq 0 ]; then "
                + "OUT2=$(pm install -r \"$APK\" 2>&1); RC2=$?; "
                + "echo \"PM_FILE_RC=$RC2\" >> \"$LOG\"; echo \"PM_FILE_OUT=$OUT2\" >> \"$LOG\"; "
                + "case \"$OUT2\" in *Success*) OK=1; RC=$RC2; OUT=\"$OUT2\" ;; *) OUT=\"$OUT2\"; RC=$RC2 ;; esac; "
                + "fi; fi; "
                + "rm -f \"$APK\"; "
                + "if [ \"$RC\" -ne 0 ] || [ \"$OK\" -ne 1 ]; then "
                + "echo \"RESULT=FAILED\" >> \"$LOG\"; echo \"ERR=$OUT\" >> \"$LOG\"; exit 1; fi; "
                + "echo \"RESULT=INSTALLED\" >> \"$LOG\"; "
                + ShizukuCompatHub.AUTO_GRANT_PERMISSIONS_CMD + "; "
                + "sleep 1; "
                + "echo \"PHASE=RELAUNCHING\" >> \"$LOG\"; "
                + "am start -n " + MAIN_ACTIVITY_COMPONENT + " --activity-clear-top --activity-single-top >> \"$LOG\" 2>&1 || am start -n " + MAIN_ACTIVITY_COMPONENT + " >> \"$LOG\" 2>&1 || true; "
                + "NEW_APK=$(pm path " + TARGET_PACKAGE + " 2>/dev/null | tr -d '\\r' | head -n 1 | cut -d: -f2); "
                + "echo \"NEW_APK=$NEW_APK\" >> \"$LOG\"; "
                + "if [ -n \"$NEW_APK\" ]; then "
                + "for _p in $(pidof sm_shz_hub 2>/dev/null); do [ \"$_p\" != \"$$\" ] && kill \"$_p\" 2>/dev/null || true; done; "
                + "sleep 0.3; "
                + "if setsid -d true >/dev/null 2>&1; then "
                + "CLASSPATH=\"$NEW_APK\" setsid -d app_process /system/bin --nice-name=sm_shz_hub "
                + "io.github.shellmind.StealthShizukuServer \"$ALLOW_CSV\" </dev/null >/data/local/tmp/sm_shz.log 2>&1 & "
                + "elif command -v setsid >/dev/null 2>&1; then "
                + "CLASSPATH=\"$NEW_APK\" setsid app_process /system/bin --nice-name=sm_shz_hub "
                + "io.github.shellmind.StealthShizukuServer \"$ALLOW_CSV\" </dev/null >/data/local/tmp/sm_shz.log 2>&1 & "
                + "else "
                + "CLASSPATH=\"$NEW_APK\" nohup app_process /system/bin --nice-name=sm_shz_hub "
                + "io.github.shellmind.StealthShizukuServer \"$ALLOW_CSV\" </dev/null >/data/local/tmp/sm_shz.log 2>&1 & "
                + "fi; "
                + "sleep 1; "
                + "echo \"HUB_PID=$(pidof sm_shz_hub 2>/dev/null)\" >> \"$LOG\"; "
                + "fi; "
                + "echo \"RESULT=DONE\" >> \"$LOG\"";
    }

    /**
     * 使用 setsid -d sh -c（优先，兼容无 -d 的 setsid 与 nohup）包装脚本，
     * 使其完全脱离 ShellMind 应用生命周期与旧 sm_shz_hub 终端。
     */
    public static String wrapWithDetachedSetsid(String innerScript) {
        if (innerScript == null || innerScript.trim().isEmpty()) {
            throw new IllegalArgumentException("后台更新脚本为空。");
        }
        String quoted = PrivilegeExecutor.shQuote(innerScript);
        return "if setsid -d true >/dev/null 2>&1; then "
                + "setsid -d sh -c " + quoted + " </dev/null >/dev/null 2>&1 & "
                + "elif command -v setsid >/dev/null 2>&1; then "
                + "setsid sh -c " + quoted + " </dev/null >/dev/null 2>&1 & "
                + "else "
                + "nohup sh -c " + quoted + " </dev/null >/dev/null 2>&1 & "
                + "fi; echo DETACHED_STARTED";
    }

    public static String buildDetachedSilentUpdateCommand(
            String stageApkPath,
            long apkSizeBytes,
            String sha256Hex,
            String allowedClientsCsv
    ) {
        String inner = buildDetachedSilentUpdateInnerScript(
                stageApkPath, apkSizeBytes, sha256Hex, allowedClientsCsv);
        return wrapWithDetachedSetsid(inner);
    }

    /**
     * 分析静默覆盖安装日志或输出，识别国产 ROM 拦截与具体失败原因，决定是否立即降级到轨道 B。
     */
    public static SilentOutcome classifySilentInstallOutput(String rawOutput) {
        String text = rawOutput != null ? rawOutput.trim() : "";
        String lower = text.toLowerCase(Locale.ROOT);

        if (text.contains("RESULT=DONE") || text.contains("RESULT=INSTALLED")) {
            return SilentOutcome.succeeded(
                    "静默覆盖安装已完成，正在自动重新打开新版 ShellMind 并重启后台服务。",
                    text);
        }

        boolean romRestricted = lower.contains("install_failed_user_restricted")
                || lower.contains("user_restricted")
                || lower.contains("install_canceled_by_user")
                || lower.contains("securityexception")
                || lower.contains("permission denial")
                || lower.contains("not allowed to install")
                || lower.contains("install via usb")
                || lower.contains("by security")
                || text.contains("禁止")
                || text.contains("安全限制")
                || text.contains("未开启USB安装")
                || text.contains("拒绝安装");
        if (romRestricted) {
            return SilentOutcome.fallback(
                    true,
                    "手机系统安全开关拦截了后台静默安装（可在开发者选项开启「USB 安装 / 允许通过调试安装应用」）。已自动切回系统安装页一次确认。",
                    text);
        }

        if (lower.contains("install_failed_insufficient_storage") || lower.contains("enospc")) {
            return SilentOutcome.fallback(
                    false,
                    "手机可用存储空间不足，后台静默安装未完成。清理空间后可在系统安装页重试。",
                    text);
        }

        if (lower.contains("install_failed_update_incompatible")
                || lower.contains("inconsistent_certificates")) {
            return SilentOutcome.fallback(
                    false,
                    "系统判定安装包签名与已装版本不兼容，已停止静默安装并切回系统安装页核对。",
                    text);
        }

        if (lower.contains("install_failed_version_downgrade")) {
            return SilentOutcome.fallback(
                    false,
                    "系统拒绝降级安装（当前已装版本不低于此包），已停止后台安装。",
                    text);
        }

        if (text.contains("RESULT=FAILED")
                || lower.contains("failure [")
                || lower.contains("err=missing_stage_apk")
                || lower.contains("err=size_mismatch")
                || lower.contains("err=sha256_mismatch")
                || text.startsWith("执行失败")) {
            String snippet = extractConciseErrorSnippet(text);
            return SilentOutcome.fallback(
                    false,
                    "后台静默覆盖未完成" + (snippet.isEmpty() ? "" : "（" + snippet + "）")
                            + "，已自动切换为系统安装页一次确认。",
                    text);
        }

        if (text.contains("PHASE=INSTALLING") || text.contains("PHASE=STARTING") || text.contains("DETACHED_STARTED")) {
            return SilentOutcome.inProgress(
                    "已在后台独立进程开始静默覆盖安装，完成后将自动重启新版 ShellMind（日志记录在 "
                            + SELF_UPDATE_LOG_PATH + "）。如手机弹出安全拦截或长时间无变化，可改用系统安装页。",
                    text);
        }

        return SilentOutcome.fallback(
                false,
                "未确认后台静默安装状态，已自动切换为系统安装页一次确认。",
                text);
    }

    /**
     * 纯 Java 可测的轨道 A 完整编排：校验入参 → 启动脱离子进程 → 有限轮询日志 → 成功或遇 ROM 拦截立刻平滑降级。
     */
    public static SilentOutcome runSilentUpdateFlow(
            String stageApkPath,
            long apkSizeBytes,
            String sha256Hex,
            String allowedClientsCsv,
            ShellRunner runner,
            int pollAttempts,
            long pollIntervalMs
    ) {
        ValidationResult check = validateInstallInputs(
                TARGET_PACKAGE, stageApkPath, apkSizeBytes, sha256Hex, true);
        if (!check.ok) {
            return SilentOutcome.fallback(false, check.reason, "");
        }
        if (runner == null) {
            return SilentOutcome.fallback(false, "高权限执行通道暂不可用，已切换为系统安装页一次确认。", "");
        }

        String launchCmd = buildDetachedSilentUpdateCommand(
                stageApkPath, apkSizeBytes, sha256Hex, allowedClientsCsv);
        String launchOut;
        try {
            launchOut = runner.exec(launchCmd);
        } catch (Throwable err) {
            return SilentOutcome.fallback(
                    false,
                    "启动后台静默安装进程失败，已自动切换为系统安装页一次确认。",
                    String.valueOf(err.getMessage()));
        }

        String safeLaunchOut = launchOut != null ? launchOut.trim() : "";
        if (!safeLaunchOut.contains("DETACHED_STARTED")) {
            SilentOutcome immediate = classifySilentInstallOutput(safeLaunchOut);
            if (immediate.fallbackToTrackB) {
                return immediate;
            }
            return SilentOutcome.fallback(
                    false,
                    "未能确认后台独立更新进程已启动，已自动切换为系统安装页一次确认。",
                    safeLaunchOut);
        }

        int attempts = Math.max(0, Math.min(20, pollAttempts));
        String lastLog = safeLaunchOut;
        String readLogCmd = "cat " + PrivilegeExecutor.shQuote(SELF_UPDATE_LOG_PATH) + " 2>/dev/null || true";
        for (int i = 0; i < attempts; i++) {
            if (pollIntervalMs > 0) {
                try {
                    Thread.sleep(pollIntervalMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            String logText;
            try {
                logText = runner.exec(readLogCmd);
            } catch (Throwable err) {
                // 若覆盖安装已生效，旧进程或旧 sm_shz_hub 正在切换，属于正常过程
                return SilentOutcome.inProgress(
                        "后台覆盖安装正在生效，新版 ShellMind 将自动重新打开。",
                        lastLog);
            }
            if (logText == null || logText.trim().isEmpty()) continue;
            lastLog = logText.trim();
            SilentOutcome verdict = classifySilentInstallOutput(lastLog);
            if (verdict.installedConfirmed || verdict.fallbackToTrackB) {
                return verdict;
            }
        }
        return classifySilentInstallOutput(lastLog);
    }

    /**
     * 映射 Android PackageInstaller 回调状态码为平实中文结果（纯 Java 可测）。
     */
    public static SessionCallbackOutcome interpretPackageInstallerStatus(
            int status,
            String statusMessage,
            Intent confirmIntent
    ) {
        String msg = statusMessage != null ? statusMessage.trim() : "";
        switch (status) {
            case PackageInstaller.STATUS_PENDING_USER_ACTION:
                if (confirmIntent != null) {
                    return new SessionCallbackOutcome(
                            false, true, false, false,
                            "请在系统确认框点一次允许，即可原地覆盖更新并保留原有数据。",
                            confirmIntent);
                }
                return new SessionCallbackOutcome(
                        false, false, false, true,
                        "系统要求确认安装，但未返回确认窗口，正在切换标准系统安装页。",
                        null);
            case PackageInstaller.STATUS_SUCCESS:
                return new SessionCallbackOutcome(
                        true, false, false, false,
                        "覆盖更新已完成。重新打开 ShellMind 即可核对新版本。",
                        null);
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                return new SessionCallbackOutcome(
                        false, false, true, false,
                        "已取消本次系统安装，当前版本与数据均未改动。可随时再次继续。",
                        null);
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                return new SessionCallbackOutcome(
                        false, false, false, false,
                        "手机存储空间不足，系统未能完成安装。清理空间后可重试。",
                        null);
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
                return new SessionCallbackOutcome(
                        false, false, false, false,
                        "系统提示当前安装包与已装版本存在冲突或签名不兼容，未改动原有数据。",
                        null);
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                return new SessionCallbackOutcome(
                        false, false, false, true,
                        "系统安全策略拦截了本次安装会话，正在尝试标准系统安装页。",
                        null);
            default:
                return new SessionCallbackOutcome(
                        false, false, false, true,
                        "系统安装会话未完成" + (msg.isEmpty() ? "" : "（" + msg + "）")
                                + "，可改用标准系统安装页继续。",
                        null);
        }
    }

    // ===== Android 运行时桥接（轨道 A 暴露 APK 与执行 + 轨道 B PackageInstaller 会话） =====

    public static boolean hasUpdateWithoutUserActionPermission(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < 31) return false;
        try {
            return ctx.checkSelfPermission(PERMISSION_UPDATE_WITHOUT_USER_ACTION)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static RouteDecision decideLiveTrack(Context ctx, boolean silentAlreadyAttemptedAndFailed) {
        boolean hubAlive = ShizukuCompatHub.isHubAlive();
        boolean granted = PrivilegeExecutor.isShizukuGranted();
        boolean canSilentSession = hasUpdateWithoutUserActionPermission(ctx);
        return decideTrack(hubAlive, granted, Build.VERSION.SDK_INT, canSilentSession, silentAlreadyAttemptedAndFailed);
    }

    /**
     * 轨道 A 运行时入口：确认高权限服务 → 将已校验 APK 暴露到 /data/local/tmp/sm_update_<sha16>.apk
     * → 拉起脱离生命周期的静默覆盖与自启进程。
     */
    public static SilentOutcome executeSilentTrackA(Context ctx, File verifiedApk, String sha256Hex) {
        if (ctx == null || verifiedApk == null || !verifiedApk.isFile()) {
            return SilentOutcome.fallback(false, "未找到已校验的安装包，已切换系统安装页。", "");
        }
        long size = verifiedApk.length();
        ValidationResult srcCheck = validateInstallInputs(
                ctx.getPackageName(), verifiedApk.getAbsolutePath(), size, sha256Hex, false);
        if (!srcCheck.ok) {
            return SilentOutcome.fallback(false, srcCheck.reason, "");
        }

        if (!PrivilegeExecutor.isShizukuGranted()) {
            if (ShizukuCompatHub.isHubAlive()) {
                PrivilegeExecutor.ensureUserServiceAsync();
                for (int w = 0; w < 6 && !PrivilegeExecutor.isShizukuGranted(); w++) {
                    try {
                        Thread.sleep(250L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            if (!PrivilegeExecutor.isShizukuGranted()) {
                return SilentOutcome.fallback(
                        false,
                        "本地后台高权限服务当前未就绪，已自动切换为系统安装页一次确认。",
                        "shizuku_not_granted");
            }
        }

        String stagePath = buildStageApkPath(sha256Hex);
        String stageError = stageVerifiedApkForShell(ctx, verifiedApk, stagePath);
        if (!stageError.isEmpty()) {
            return SilentOutcome.fallback(
                    false,
                    "无法将更新包移交至本地后台服务（" + stageError + "），已自动切换为系统安装页一次确认。",
                    stageError);
        }

        List<String> extraClients = new ArrayList<>();
        try {
            for (ShizukuCompatHub.ClientAppInfo info : ShizukuCompatHub.scanShizukuClientApps(ctx)) {
                if (info != null && info.allowed) {
                    extraClients.add(info.packageName);
                }
            }
        } catch (Throwable ignored) {}
        String allowCsv = buildAllowedClientsCsv(extraClients);

        return runSilentUpdateFlow(
                stagePath,
                size,
                sha256Hex,
                allowCsv,
                cmd -> PrivilegeExecutor.execute(PrivilegeExecutor.Mode.SHIZUKU, cmd),
                12,
                700L
        );
    }

    private static String stageVerifiedApkForShell(Context ctx, File verifiedApk, String stagePath) {
        long expectedSize = verifiedApk.length();
        // 路径 1：优先经 Shizuku.newProcess 双向管道直接从私有已校验文件流式写入 /data/local/tmp（无共享存储暴露窗口）
        if (streamApkViaShizukuPipe(verifiedApk, stagePath)) {
            if (verifyStagedSize(stagePath, expectedSize)) {
                return "";
            }
        }
        // 路径 2：回退复制到应用专属外部缓存目录，再由 uid=2000 拷贝至 /data/local/tmp 并立即清理外部副本
        File extCache = ctx.getExternalCacheDir();
        if (extCache != null) {
            File extDir = new File(extCache, "sm_updates");
            if (!extDir.exists()) extDir.mkdirs();
            File extCopy = new File(extDir, new File(stagePath).getName());
            try {
                copyFile(verifiedApk, extCopy);
                String cpCmd = "cp " + PrivilegeExecutor.shQuote(extCopy.getAbsolutePath())
                        + " " + PrivilegeExecutor.shQuote(stagePath)
                        + " && chmod 0644 " + PrivilegeExecutor.shQuote(stagePath)
                        + " && echo STAGE_CP_OK";
                String out = PrivilegeExecutor.execute(PrivilegeExecutor.Mode.SHIZUKU, cpCmd);
                if (out != null && out.contains("STAGE_CP_OK") && verifyStagedSize(stagePath, expectedSize)) {
                    return "";
                }
                return "外部缓存移交失败";
            } catch (Throwable err) {
                return err.getMessage() != null ? err.getMessage() : "复制更新包失败";
            } finally {
                try {
                    if (extCopy.exists()) extCopy.delete();
                } catch (Throwable ignored) {}
            }
        }
        return "无可用临时移交通道";
    }

    private static boolean streamApkViaShizukuPipe(File verifiedApk, String stagePath) {
        Process proc = null;
        try {
            Method m = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
            m.setAccessible(true);
            String cmd = "cat > " + PrivilegeExecutor.shQuote(stagePath)
                    + " && chmod 0644 " + PrivilegeExecutor.shQuote(stagePath);
            proc = (Process) m.invoke(null, new Object[]{new String[]{"/system/bin/sh", "-c", cmd}, null, null});
            if (proc == null) return false;
            try (InputStream in = new BufferedInputStream(new FileInputStream(verifiedApk));
                 OutputStream out = proc.getOutputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                out.flush();
            }
            return proc.waitFor(30, TimeUnit.SECONDS) && proc.exitValue() == 0;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (proc != null) {
                try { proc.destroy(); } catch (Throwable ignored) {}
            }
        }
    }

    private static boolean verifyStagedSize(String stagePath, long expectedSize) {
        String out = PrivilegeExecutor.execute(
                PrivilegeExecutor.Mode.SHIZUKU,
                "wc -c < " + PrivilegeExecutor.shQuote(stagePath) + " 2>/dev/null | tr -d ' \\r\\n'");
        if (out == null) return false;
        return String.valueOf(expectedSize).equals(out.trim());
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(src));
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.flush();
        }
    }

    public static boolean isInstallStatusReceiverRegistered(Context ctx) {
        if (ctx == null) return false;
        try {
            Intent explicit = new Intent(ctx.getApplicationContext(), PairedInstallStatusReceiver.class);
            List<ResolveInfo> receivers = ctx.getPackageManager().queryBroadcastReceivers(explicit, 0);
            return receivers != null && !receivers.isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 轨道 B-1（Android 12+ / API 31+）：使用 PackageInstaller.Session + USER_ACTION_NOT_REQUIRED 发起覆盖安装，
     * 返回非空 nonce 表示已成功提交会话；返回 null 表示当前环境不支持会话，应平滑回退标准 ACTION_VIEW 系统安装页。
     */
    public static String launchPackageInstallerSession(
            Activity owner,
            File verifiedApk,
            SessionCallback callback
    ) {
        if (owner == null || verifiedApk == null || !verifiedApk.isFile() || Build.VERSION.SDK_INT < 31) {
            return null;
        }
        Context app = owner.getApplicationContext();
        if (!isInstallStatusReceiverRegistered(app)) {
            return null;
        }
        PackageInstaller installer = app.getPackageManager().getPackageInstaller();
        if (installer == null) return null;

        String nonce = UUID.randomUUID().toString();
        ACTIVE_SESSION_CALLBACKS.put(nonce, callback);
        PackageInstaller.Session session = null;
        int sessionId = -1;
        try {
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(app.getPackageName());
            params.setSize(verifiedApk.length());
            params.setInstallReason(PackageManager.INSTALL_REASON_USER);
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);

            sessionId = installer.createSession(params);
            session = installer.openSession(sessionId);
            try (InputStream in = new BufferedInputStream(new FileInputStream(verifiedApk));
                 OutputStream out = session.openWrite("shellmind_update.apk", 0, verifiedApk.length())) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                session.fsync(out);
            }

            // targetSdk 35 下 FLAG_MUTABLE PendingIntent 必须绑定显式 Component，否则系统直接拒收
            Intent statusIntent = new Intent(app, PairedInstallStatusReceiver.class);
            statusIntent.setAction(ACTION_INSTALL_STATUS);
            statusIntent.putExtra(EXTRA_SESSION_NONCE, nonce);
            PendingIntent pendingIntent = PendingIntent.getBroadcast(
                    app,
                    sessionId,
                    statusIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            session.commit(pendingIntent.getIntentSender());
            session.close();
            session = null;
            return nonce;
        } catch (Throwable err) {
            ACTIVE_SESSION_CALLBACKS.remove(nonce);
            if (session != null) {
                try { session.abandon(); } catch (Throwable ignored) {}
                try { session.close(); } catch (Throwable ignored) {}
            } else if (sessionId >= 0) {
                try { installer.abandonSession(sessionId); } catch (Throwable ignored) {}
            }
            return null;
        }
    }

    public static void clearSessionCallback(String nonce) {
        if (nonce != null && !nonce.isEmpty()) {
            ACTIVE_SESSION_CALLBACKS.remove(nonce);
        }
    }

    static void dispatchSessionBroadcast(Context context, Intent intent) {
        if (intent == null) return;
        String nonce = intent.getStringExtra(EXTRA_SESSION_NONCE);
        if (nonce == null || nonce.isEmpty()) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        Intent confirmIntent = intent.getParcelableExtra(Intent.EXTRA_INTENT);

        SessionCallback cb = (status == PackageInstaller.STATUS_PENDING_USER_ACTION)
                ? ACTIVE_SESSION_CALLBACKS.get(nonce)
                : ACTIVE_SESSION_CALLBACKS.remove(nonce);
        if (cb == null) return;
        cb.onSessionOutcome(interpretPackageInstallerStatus(status, msg, confirmIntent));
    }

    private static String sanitizeAllowedClientsCsv(String rawCsv) {
        List<String> list = new ArrayList<>();
        if (rawCsv != null && !rawCsv.trim().isEmpty()) {
            for (String item : rawCsv.split(",")) {
                list.add(item);
            }
        }
        return buildAllowedClientsCsv(list);
    }

    private static String extractConciseErrorSnippet(String text) {
        if (text == null || text.isEmpty()) return "";
        for (String line : text.split("\\r?\\n")) {
            String t = line.trim();
            if (t.startsWith("ERR=")) {
                String v = t.substring(4).trim();
                return v.length() > 72 ? v.substring(0, 72) + "…" : v;
            }
            if (t.contains("Failure [")) {
                return t.length() > 72 ? t.substring(0, 72) + "…" : t;
            }
        }
        return "";
    }
}
