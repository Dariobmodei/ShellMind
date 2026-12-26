package io.github.shellmind;

import android.content.Intent;
import android.content.pm.PackageInstaller;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * E2EE 推送双轨覆盖自更新纯 JVM 单元测试：
 * 1. 双轨路由决策（轨道 A 静默覆盖 vs 轨道 B Android 12+ PackageInstaller / 标准系统安装页）；
 * 2. 防注入安全路径、包名、SHA-256 与白名单校验；
 * 3. 脱离生命周期的静默覆盖脚本生成（setsid -d、pm install -S/-r、am start 拉起新版、按新 pm path 重启 sm_shz_hub、写日志）；
 * 4. 国产 ROM 拦截自动降级与 PackageInstaller 状态回调解析。
 */
public class PairedSilentInstallerTest {

    private static final String VALID_SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Test
    public void routeDecisionPrioritizesSilentHubAndFallsBackCleanlyBySdk() {
        PairedSilentInstaller.RouteDecision hubOnline =
                PairedSilentInstaller.decideTrack(true, true, 35, true, false);
        assertEquals(PairedSilentInstaller.Track.SILENT_HUB, hubOnline.track);

        PairedSilentInstaller.RouteDecision hubAliveOnly =
                PairedSilentInstaller.decideTrack(true, false, 35, true, false);
        assertEquals(PairedSilentInstaller.Track.SILENT_HUB, hubAliveOnly.track);

        // 轨道 A 一旦失败/被拦截，必须立刻切到轨道 B 不死循环
        PairedSilentInstaller.RouteDecision afterSilentRejectedApi35 =
                PairedSilentInstaller.decideTrack(true, true, 35, true, true);
        assertEquals(PairedSilentInstaller.Track.PACKAGE_INSTALLER, afterSilentRejectedApi35.track);
        assertTrue(afterSilentRejectedApi35.preferWithoutUserAction);

        // sm_shz_hub 离线时：Android 12+ (API 31+) 选 PackageInstaller，Android 11 (API 30) 选 ACTION_VIEW
        PairedSilentInstaller.RouteDecision offlineApi31 =
                PairedSilentInstaller.decideTrack(false, false, 31, false, false);
        assertEquals(PairedSilentInstaller.Track.PACKAGE_INSTALLER, offlineApi31.track);
        assertFalse(offlineApi31.preferWithoutUserAction);

        PairedSilentInstaller.RouteDecision offlineApi30 =
                PairedSilentInstaller.decideTrack(false, false, 30, false, false);
        assertEquals(PairedSilentInstaller.Track.SYSTEM_ACTION_VIEW, offlineApi30.track);
    }

    @Test
    public void securityValidationBlocksPathTraversalShellInjectionAndForeignPackages() {
        String validStage = PairedSilentInstaller.buildStageApkPath(VALID_SHA);
        assertEquals("/data/local/tmp/sm_update_0123456789abcdef.apk", validStage);
        assertTrue(PairedSilentInstaller.isSafeStageApkPath(validStage));
        assertTrue(PairedSilentInstaller.validateInstallInputs(
                PairedSilentInstaller.TARGET_PACKAGE, validStage, 24_000_000L, VALID_SHA, true).ok);

        // 禁止更新其他包名
        assertFalse(PairedSilentInstaller.validateInstallInputs(
                "com.evil.other", validStage, 24_000_000L, VALID_SHA, true).ok);

        // 禁止路径穿越、空格与一切 shell 注入元字符
        String[] badPaths = {
                "",
                null,
                "relative/update.apk",
                "/data/local/tmp/../evil.apk",
                "/data/local/tmp/sm_update_0123456789abcdef.apk;rm -rf /",
                "/data/local/tmp/sm_update_$(id).apk",
                "/data/local/tmp/sm_update_`id`.apk",
                "/data/local/tmp/sm_update_a|b.apk",
                "/data/local/tmp/sm_update_a&b.apk",
                "/data/local/tmp/sm_update_a'b.apk",
                "/data/local/tmp/sm_update_a\"b.apk",
                "/data/local/tmp/sm_update_a b.apk",
                "/data/local/tmp/sm_update_0123456789abcdef.apk\nid",
                "/data/local/tmp/not_an_apk.sh",
                "/sdcard/sm_update_0123456789abcdef.apk"
        };
        for (String bad : badPaths) {
            assertFalse("Stage path must be rejected: " + bad, PairedSilentInstaller.isSafeStageApkPath(bad));
        }

        // 禁止非法 SHA-256 与非法体积
        assertFalse(PairedSilentInstaller.isSafeSha256("ABC".repeat(22)));
        assertFalse(PairedSilentInstaller.isSafeSha256(VALID_SHA.toUpperCase()));
        assertFalse(PairedSilentInstaller.validateInstallInputs(
                PairedSilentInstaller.TARGET_PACKAGE, validStage, 0L, VALID_SHA, true).ok);
        assertFalse(PairedSilentInstaller.validateInstallInputs(
                PairedSilentInstaller.TARGET_PACKAGE, validStage, PairedUpdate.LIMIT + 1L, VALID_SHA, true).ok);

        // 白名单包名清洗防注入
        String csv = PairedSilentInstaller.buildAllowedClientsCsv(Arrays.asList(
                "com.example.good",
                "bad;rm -rf /",
                "moe.shizuku.privileged.api",
                "com.example.good",
                "org.valid_2.app"
        ));
        assertEquals("io.github.shellmind,com.example.good,org.valid_2.app", csv);
    }

    @Test
    public void detachedSilentUpdateScriptContainsDetachPmInstallRelaunchHubRestartAndLog() {
        String stage = PairedSilentInstaller.buildStageApkPath(VALID_SHA);
        String cmd = PairedSilentInstaller.buildDetachedSilentUpdateCommand(
                stage, 18_500_000L, VALID_SHA, "io.github.shellmind,com.example.client");

        // 外层脱离应用与旧终端生命周期
        assertTrue("Command must prefer setsid -d sh -c", cmd.contains("setsid -d sh -c "));
        assertTrue("Command must keep setsid fallback", cmd.contains("setsid sh -c "));
        assertTrue("Command must keep nohup fallback", cmd.contains("nohup sh -c "));
        assertTrue("Command must confirm detached launch", cmd.contains("echo DETACHED_STARTED"));

        // 内层脚本校验、安装、自启新版、按新 pm path 重启 sm_shz_hub、写日志
        String inner = PairedSilentInstaller.buildDetachedSilentUpdateInnerScript(
                stage, 18_500_000L, VALID_SHA, "io.github.shellmind,com.example.client");
        assertTrue(inner.contains(PairedSilentInstaller.SELF_UPDATE_LOG_PATH));
        assertTrue(inner.contains("sha256sum"));
        assertTrue(inner.contains("pm install -S \"$SIZE\" -r -i io.github.shellmind"));
        assertTrue(inner.contains("pm install -r \"$APK\""));
        // -i 参数在部分 ROM 可能触发 SecurityException，不可因此跳过 pm install -r 兜底
        assertFalse("SecurityException on -i stream install must still allow pm install -r fallback",
                inner.contains("*USER_RESTRICTED*|*SecurityException*"));
        assertTrue(inner.contains("am start -n io.github.shellmind/.MainActivity"));
        assertTrue(inner.contains("--activity-clear-top"));
        assertTrue(inner.contains("pm path io.github.shellmind"));
        assertTrue(inner.contains("tr -d '\\r'"));
        assertTrue(inner.contains("--nice-name=sm_shz_hub"));
        assertTrue(inner.contains("io.github.shellmind.StealthShizukuServer"));
        assertTrue(inner.contains("RESULT=INSTALLED"));
        assertTrue(inner.contains("RESULT=DONE"));
        assertTrue(inner.contains("RESULT=FAILED"));
    }

    @Test
    public void romBlockedAndFailedOutputsTriggerHonestImmediateFallbackToTrackB() {
        String stage = PairedSilentInstaller.buildStageApkPath(VALID_SHA);

        // 场景 1：国产 ROM 安全开关拦截（INSTALL_FAILED_USER_RESTRICTED）→ 立即诚实回报并降级轨道 B
        AtomicInteger calls = new AtomicInteger(0);
        PairedSilentInstaller.SilentOutcome romBlocked = PairedSilentInstaller.runSilentUpdateFlow(
                stage,
                12_000_000L,
                VALID_SHA,
                "io.github.shellmind",
                cmd -> {
                    int n = calls.incrementAndGet();
                    if (n == 1) return "DETACHED_STARTED";
                    return "PHASE=STARTING\nPHASE=INSTALLING\nRESULT=FAILED\n"
                            + "ERR=Failure [INSTALL_FAILED_USER_RESTRICTED: Install canceled by user]";
                },
                5,
                0L
        );
        assertTrue(romBlocked.fallbackToTrackB);
        assertTrue(romBlocked.romBlocked);
        assertFalse(romBlocked.installedConfirmed);
        assertTrue(romBlocked.userMessage.contains("安全开关"));
        assertTrue(romBlocked.userMessage.contains("系统安装页"));
        assertEquals(2, calls.get());

        // 场景 2：SecurityException 拦截 → 立即降级轨道 B
        PairedSilentInstaller.SilentOutcome secBlocked = PairedSilentInstaller.classifySilentInstallOutput(
                "RESULT=FAILED\nERR=java.lang.SecurityException: Permission Denial: install via USB disabled");
        assertTrue(secBlocked.fallbackToTrackB);
        assertTrue(secBlocked.romBlocked);

        // 场景 3：静默覆盖安装成功并自动重启新版 → 不降级
        List<String> executed = new ArrayList<>();
        PairedSilentInstaller.SilentOutcome ok = PairedSilentInstaller.runSilentUpdateFlow(
                stage,
                12_000_000L,
                VALID_SHA,
                "io.github.shellmind",
                cmd -> {
                    executed.add(cmd);
                    if (executed.size() == 1) return "DETACHED_STARTED";
                    if (executed.size() == 2) return "PHASE=INSTALLING";
                    return "PHASE=STARTING\nPHASE=INSTALLING\nRESULT=INSTALLED\nPHASE=RELAUNCHING\nRESULT=DONE";
                },
                5,
                0L
        );
        assertTrue(ok.launched);
        assertTrue(ok.installedConfirmed);
        assertFalse(ok.fallbackToTrackB);
        assertFalse(ok.romBlocked);
        assertEquals(3, executed.size());

        // 场景 4：启动命令本身未返回 DETACHED_STARTED（通道失效）→ 立即降级轨道 B
        PairedSilentInstaller.SilentOutcome launchFailed = PairedSilentInstaller.runSilentUpdateFlow(
                stage,
                12_000_000L,
                VALID_SHA,
                "io.github.shellmind",
                cmd -> "执行失败: shizuku disconnected",
                3,
                0L
        );
        assertTrue(launchFailed.fallbackToTrackB);
        assertFalse(launchFailed.installedConfirmed);
    }

    @Test
    public void packageInstallerStatusOutcomesHandleConfirmCancelSuccessAndFallback() {
        Intent mockConfirm = new Intent();
        PairedSilentInstaller.SessionCallbackOutcome pending =
                PairedSilentInstaller.interpretPackageInstallerStatus(
                        PackageInstaller.STATUS_PENDING_USER_ACTION, "", mockConfirm);
        assertTrue(pending.pendingUserAction);
        assertSame(mockConfirm, pending.confirmIntent);
        assertFalse(pending.needsFallback);

        PairedSilentInstaller.SessionCallbackOutcome pendingMissingIntent =
                PairedSilentInstaller.interpretPackageInstallerStatus(
                        PackageInstaller.STATUS_PENDING_USER_ACTION, "", null);
        assertFalse(pendingMissingIntent.pendingUserAction);
        assertTrue(pendingMissingIntent.needsFallback);

        PairedSilentInstaller.SessionCallbackOutcome success =
                PairedSilentInstaller.interpretPackageInstallerStatus(
                        PackageInstaller.STATUS_SUCCESS, "", null);
        assertTrue(success.completed);
        assertFalse(success.cancelled);
        assertFalse(success.needsFallback);

        PairedSilentInstaller.SessionCallbackOutcome aborted =
                PairedSilentInstaller.interpretPackageInstallerStatus(
                        PackageInstaller.STATUS_FAILURE_ABORTED, "user canceled", null);
        assertTrue(aborted.cancelled);
        assertFalse(aborted.completed);
        assertTrue(aborted.userMessage.contains("取消"));

        PairedSilentInstaller.SessionCallbackOutcome blocked =
                PairedSilentInstaller.interpretPackageInstallerStatus(
                        PackageInstaller.STATUS_FAILURE_BLOCKED, "blocked", null);
        assertTrue(blocked.needsFallback);
    }
}
