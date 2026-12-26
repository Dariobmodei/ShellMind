package io.github.shellmind;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 路由层与执行层硬防错守卫（原则 4 & 原则 5）：
 * 1. localOnly 隐私硬锁：用户明确要求不上传/仅本机处理时，在物理发起云端或远端请求前强制阻断，绝不靠提示词祈祷。
 * 2. 人类接管强取消：执行中收到「我来 / 停一下 / 别动」等接管指令或急停时，立刻使当前回合的 CancellationToken 失效，
 *    阻断后续任何工具动作与联网请求，并标记待恢复重读状态。
 * 3. 恢复重读现状：机主操作完毕说「继续」时，单次注入“先重新读取真实状态，勿沿用旧假设”的系统事实前缀。
 */
public final class ExecutionGuard {

    public static final class LocalOnlyBlockedException extends IllegalStateException {
        public final String targetLabel;

        public LocalOnlyBlockedException(String targetLabel) {
            super("已按你的要求留在手机本地，已阻止发往「" + (targetLabel == null ? "外部服务" : targetLabel) + "」");
            this.targetLabel = targetLabel == null ? "" : targetLabel;
        }
    }

    public static final class TurnCancelledException extends IllegalStateException {
        public final String cancelReason;

        public TurnCancelledException(String cancelReason) {
            super("当前任务已停止：" + (cancelReason == null ? "人工接管" : cancelReason));
            this.cancelReason = cancelReason == null ? "" : cancelReason;
        }
    }

    public static final class ExecutionContext {
        public final long turnId;
        public final boolean localOnly;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicReference<String> cancelReason = new AtomicReference<>("");

        ExecutionContext(long turnId, boolean localOnly) {
            this.turnId = turnId;
            this.localOnly = localOnly;
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        public String getCancelReason() {
            String r = cancelReason.get();
            return r == null ? "" : r;
        }

        public void cancel(String reason) {
            cancelReason.compareAndSet("", reason == null ? "cancelled" : reason);
            cancelled.set(true);
        }
    }

    private static final AtomicLong TURN_SEQ = new AtomicLong(0L);
    private static final AtomicReference<ExecutionContext> ACTIVE_TURN = new AtomicReference<>(null);
    private static final ThreadLocal<ExecutionContext> THREAD_TURN = new ThreadLocal<>();
    private static final AtomicBoolean AWAITING_RESUME_AFTER_TAKEOVER = new AtomicBoolean(false);

    private static final String[] LOCAL_ONLY_PHRASES = {
            "别传到网上", "不要传到网上", "别发到网上", "不要发到网上",
            "别上传", "不要上传", "不能上传", "禁止上传", "不准上传",
            "别联网", "不要联网", "不要发到云端", "别发到云端", "别发给云端", "不要发给云端",
            "仅本机", "只在本机", "留在本机", "留在本地", "只在本地", "仅本地",
            "纯本地处理", "纯离线处理", "离线处理", "只做离线",
            "local only", "do not upload", "offline only"
    };

    private static final String[] HUMAN_TAKEOVER_EXACT = {
            "我来", "我来弄", "我来操作", "我接手", "让我来", "我先来",
            "停一下", "先停一下", "先停下", "停下", "停止", "别动", "先别动", "暂停", "停手",
            "stop", "hold on", "my turn", "i got it"
    };

    private static final String[] RESUME_EXACT = {
            "继续", "继续吧", "继续做", "我弄好了", "弄好了", "好了", "交给你", "交回给你",
            "接着来", "接着做", "你可以继续了", "resume", "continue"
    };

    private ExecutionGuard() {}

    public static boolean detectExplicitLocalOnlyConstraint(String userText) {
        if (userText == null || userText.trim().isEmpty()) return false;
        String lower = userText.trim().toLowerCase(Locale.ROOT);
        for (String p : LOCAL_ONLY_PHRASES) {
            if (lower.contains(p)) return true;
        }
        return false;
    }

    public static boolean isHumanTakeoverCommand(String userText) {
        if (userText == null) return false;
        String clean = stripTrailingPunctuation(userText.trim()).toLowerCase(Locale.ROOT);
        if (clean.isEmpty() || clean.length() > 14) return false;
        for (String kw : HUMAN_TAKEOVER_EXACT) {
            if (clean.equals(kw)) return true;
        }
        return false;
    }

    public static boolean isResumeAfterTakeoverCommand(String userText) {
        if (!AWAITING_RESUME_AFTER_TAKEOVER.get() || userText == null) return false;
        String clean = stripTrailingPunctuation(userText.trim()).toLowerCase(Locale.ROOT);
        if (clean.isEmpty() || clean.length() > 16) return false;
        for (String kw : RESUME_EXACT) {
            if (clean.equals(kw)) return true;
        }
        return false;
    }

    public static ExecutionContext beginTurn(boolean localOnly) {
        ExecutionContext next = new ExecutionContext(TURN_SEQ.incrementAndGet(), localOnly);
        ExecutionContext prev = ACTIVE_TURN.getAndSet(next);
        if (prev != null && !prev.isCancelled()) {
            prev.cancel("superseded_by_new_turn");
        }
        return next;
    }

    public static void bindThreadTurn(ExecutionContext ctx) {
        if (ctx == null) {
            THREAD_TURN.remove();
        } else {
            THREAD_TURN.set(ctx);
        }
    }

    public static void unbindThreadTurn() {
        THREAD_TURN.remove();
    }

    public static ExecutionContext getActiveTurn() {
        return ACTIVE_TURN.get();
    }

    public static ExecutionContext getCurrentOrActiveTurn() {
        ExecutionContext t = THREAD_TURN.get();
        return t != null ? t : ACTIVE_TURN.get();
    }

    public static void clearTurnIfMatches(ExecutionContext ctx) {
        if (ctx != null) {
            ACTIVE_TURN.compareAndSet(ctx, null);
        }
    }

    public static boolean cancelActiveTurn(String reason, boolean markHumanTakeover) {
        if (markHumanTakeover) {
            AWAITING_RESUME_AFTER_TAKEOVER.set(true);
        }
        ExecutionContext cur = ACTIVE_TURN.get();
        if (cur != null) {
            cur.cancel(reason);
            return true;
        }
        return false;
    }

    public static boolean isAwaitingResumeAfterTakeover() {
        return AWAITING_RESUME_AFTER_TAKEOVER.get();
    }

    public static String consumeResumePromptPrefix() {
        if (!AWAITING_RESUME_AFTER_TAKEOVER.compareAndSet(true, false)) {
            return "";
        }
        return "[系统事实：机主刚刚亲自接管并操作了手机。继续前请先重新读取当前屏幕或设备真实状态，不要沿用接管前的旧页面假设。]\n";
    }

    public static void assertCloudCallPermitted(ExecutionContext ctx, String targetLabel) {
        if (ctx == null) return;
        if (ctx.isCancelled()) {
            throw new TurnCancelledException(ctx.getCancelReason());
        }
        if (ctx.localOnly) {
            throw new LocalOnlyBlockedException(targetLabel);
        }
    }

    public static void assertActionPermitted(ExecutionContext ctx, String actionLabel) {
        if (ctx == null) return;
        if (ctx.isCancelled()) {
            throw new TurnCancelledException(ctx.getCancelReason());
        }
    }

    public static void resetForTest() {
        ExecutionContext prev = ACTIVE_TURN.getAndSet(null);
        if (prev != null) prev.cancel("test_reset");
        THREAD_TURN.remove();
        AWAITING_RESUME_AFTER_TAKEOVER.set(false);
    }

    private static String stripTrailingPunctuation(String s) {
        int end = s.length();
        while (end > 0) {
            char c = s.charAt(end - 1);
            if (c == '。' || c == '！' || c == '!' || c == '，' || c == ',' || c == '？' || c == '?' || c == ' ') {
                end--;
            } else {
                break;
            }
        }
        return s.substring(0, end);
    }
}
