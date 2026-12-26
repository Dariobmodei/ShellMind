package io.github.shellmind;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

import static org.junit.Assert.*;

/**
 * ShellMind v4.3.3 会话清晰度、运行中置顶与解除截断专项单元测试：
 * 1. Target 与 SessionSummary 完整解析 runState / updatedAt / projectName / summary；
 * 2. 副标题彻底告别 UUID，呈现「运行中/空闲 · 项目名/独立对话 · 相对时间」；
 * 3. 空标题或裸 UUID 标题优先用 summary 兜底，无摘要时才附 4 位简码辨识；搜索框仍支持按标题/项目/尾号搜索；
 * 4. 运行中对话自动置顶，其余按最近活跃时间倒序；
 * 5. ExoStreamHub.parseMirrorSnapshot 完整保留 25+ 条会话且绝不丢弃无 workspaceDir 的当前主对话；
 * 6. 静态防回归：MainActivity 解除 Math.min(8, ...)、MobileRedesignViews 解除 15 条硬截断、搜索提示去掉「编号」。
 */
public class SessionMetadataAndList433Test {

    private static File resolveRepoRoot() {
        File[] candidates = {
                new File("."),
                new File(".."),
                new File("../..")
        };
        for (File c : candidates) {
            if (new File(c, "app/src/main/java/io/github/shellmind/MainActivity.java").isFile()) {
                return c;
            }
        }
        fail("Cannot locate ShellMind repository root");
        return new File(".");
    }

    private static String readRepoFile(String relPath) throws Exception {
        return new String(Files.readAllBytes(new File(resolveRepoRoot(), relPath).toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void targetParsesMetadataBuildsUuidFreeSubtitleAndSortsRunningFirst() throws Exception {
        ZonedDateTime now = ZonedDateTime.of(2026, 12, 25, 22, 40, 0, 0, ZoneId.systemDefault());
        long nowMs = now.toInstant().toEpochMilli();
        String tsJustNow = now.minusSeconds(20).toInstant().toString();
        String ts3MinAgo = now.minusMinutes(3).toInstant().toString();
        String tsTodayEarlier = now.withHour(21).withMinute(15).toInstant().toString();
        String tsYesterday = now.minusDays(1).withHour(18).withMinute(0).toInstant().toString();

        String uuidRunning = "a1b2c3d4-1f65-4f7a-9c3b-bdf866a5e9f0";
        String uuidIdleNew = "11111111-2222-3333-4444-55555555aaaa";
        String uuidIdleOld = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeee9999";
        String uuidBlankTitle = "99999999-8888-7777-6666-555555557b3e";

        JSONObject payload = new JSONObject()
                .put("hostId", "antigravity")
                .put("sessions", new JSONArray()
                        .put(new JSONObject()
                                .put("id", uuidIdleOld)
                                .put("sessionId", uuidIdleOld)
                                .put("hostId", "antigravity")
                                .put("workspaceDir", "C:\\repo\\OldProject")
                                .put("title", "昨天讨论的化学路线")
                                .put("runState", "RUN_STATE_IDLE")
                                .put("updatedAt", tsYesterday))
                        .put(new JSONObject()
                                .put("id", uuidIdleNew)
                                .put("sessionId", uuidIdleNew)
                                .put("hostId", "antigravity")
                                .put("workspaceDir", "C:\\repo\\ShellMind")
                                .put("projectName", "随身外骨骼")
                                .put("title", "真机体验打磨与打包")
                                .put("runState", "RUN_STATE_IDLE")
                                .put("updatedAt", ts3MinAgo))
                        .put(new JSONObject()
                                .put("id", uuidRunning)
                                .put("sessionId", uuidRunning)
                                .put("hostId", "antigravity")
                                .put("workspaceDir", "")
                                .put("title", "当前手机远程控制主对话")
                                .put("runState", "RUN_STATE_RUNNING")
                                .put("updatedAt", tsJustNow)
                                .put("summary", "正在修复会话列表显示"))
                        .put(new JSONObject()
                                .put("id", uuidBlankTitle)
                                .put("sessionId", uuidBlankTitle)
                                .put("hostId", "antigravity")
                                .put("workspaceDir", "")
                                .put("title", uuidBlankTitle)
                                .put("runState", "RUN_STATE_IDLE")
                                .put("updatedAt", tsTodayEarlier)));

        List<RemoteCodexChat.Target> list = RemoteCodexChat.targets(payload, "antigravity");
        assertEquals(4, list.size());

        // 1. 运行中会话必须排在第一位（即使无 workspaceDir）
        RemoteCodexChat.Target first = list.get(0);
        assertEquals(uuidRunning, first.session);
        assertTrue(first.isRunning());
        assertEquals("当前手机远程控制主对话", first.title);
        assertEquals("运行中 · 独立对话 · 刚刚", first.subtitle(nowMs));
        assertFalse(first.subtitle(nowMs).contains("a1b2c3d4"));
        assertFalse(first.subtitle(nowMs).contains("e9f0"));
        assertTrue(first.matchesQuery("e9f0"));
        assertTrue(first.matchesQuery("主对话"));

        // 2. 其余按最近活跃时间倒序，优先使用 projectName
        RemoteCodexChat.Target second = list.get(1);
        assertEquals(uuidIdleNew, second.session);
        assertFalse(second.isRunning());
        assertEquals("空闲 · 随身外骨骼 · 3 分钟前", second.subtitle(nowMs));
        assertFalse(second.subtitle(nowMs).contains("11111111"));
        assertTrue(second.matchesQuery("随身外骨骼"));

        // 3. 裸 UUID 标题自动净化为「反重力 对话 #7b3e」
        RemoteCodexChat.Target third = list.get(2);
        assertEquals(uuidBlankTitle, third.session);
        assertTrue(third.fallbackTitle);
        assertEquals("反重力 对话 #7b3e", third.title);
        assertEquals("空闲 · 独立对话 · 今天 21:15", third.subtitle(nowMs));

        // 4. 昨天的时间格式 + 文件夹末段作项目名
        RemoteCodexChat.Target fourth = list.get(3);
        assertEquals(uuidIdleOld, fourth.session);
        assertEquals("空闲 · OldProject · 昨天", fourth.subtitle(nowMs));
    }

    @Test
    public void emptyTitleUsesSummaryBeforeShortCodeFallback() {
        RemoteCodexChat.Target withSummary = new RemoteCodexChat.Target(
                "codex", "abcdef12-0000-0000-0000-000000009f01", "C:/work/demo",
                "", "RUN_STATE_IDLE", "", "Demo项目", "修复打包脚本与单测");
        assertEquals("修复打包脚本与单测", withSummary.title);
        assertFalse(withSummary.fallbackTitle);

        RemoteCodexChat.Target noTitleNoSummary = new RemoteCodexChat.Target(
                "dsh", "abcdef12-0000-0000-0000-000000009f01", "",
                "", "RUN_STATE_IDLE", "", "", "");
        assertEquals("DSH 对话 #9f01", noTitleNoSummary.title);
        assertTrue(noTitleNoSummary.fallbackTitle);
    }

    @Test
    public void mirrorSnapshotPreservesAll25SessionsAndStandaloneRunningPrimarySession() throws Exception {
        long baseMs = Instant.parse("2026-12-25T15:00:00Z").toEpochMilli();
        JSONArray sessions = new JSONArray();
        for (int i = 0; i < 24; i++) {
            String host = (i % 3 == 0) ? "codex" : ((i % 3 == 1) ? "antigravity" : "dsh");
            sessions.put(new JSONObject()
                    .put("id", "sess-item-" + i)
                    .put("sessionId", "sess-item-" + i)
                    .put("hostId", host)
                    .put("workspaceDir", "C:/proj/p" + i)
                    .put("projectName", "项目" + i)
                    .put("title", "第 " + i + " 条真实中文对话")
                    .put("runState", "RUN_STATE_IDLE")
                    .put("updatedAt", Instant.ofEpochMilli(baseMs - i * 60_000L).toString()));
        }
        // 第 25 条放在数组最后，且无 workspaceDir，属于当前正在运行的主对话
        String activePrimaryUuid = "a1b2c3d4-1f65-4f7a-9c3b-bdf866a5e9f0";
        sessions.put(new JSONObject()
                .put("id", activePrimaryUuid)
                .put("sessionId", activePrimaryUuid)
                .put("hostId", "antigravity")
                .put("workspaceDir", "")
                .put("title", "当前反重力主会话")
                .put("runState", "RUN_STATE_RUNNING")
                .put("updatedAt", Instant.ofEpochMilli(baseMs + 5_000L).toString()));

        JSONObject frame = new JSONObject()
                .put("type", "session.mirror")
                .put("hostId", "antigravity")
                .put("sessionId", activePrimaryUuid)
                .put("workspaceDir", "")
                .put("title", "当前反重力主会话")
                .put("runState", "RUN_STATE_RUNNING")
                .put("sessions", sessions);

        ExoStreamHub.MirrorSnapshot snap = ExoStreamHub.parseMirrorSnapshot(frame);
        assertEquals("Mirror must keep all 25 sessions without truncation", 25, snap.sessions.size());
        ExoStreamHub.SessionSummary top = snap.sessions.get(0);
        assertEquals(activePrimaryUuid, top.sessionId);
        assertEquals("", top.workspaceDir);
        assertTrue(top.isRunning());
        assertEquals("当前反重力主会话", top.displayTitle());
        assertTrue(top.displaySubtitle(baseMs + 10_000L).startsWith("运行中 · 独立对话"));
        assertFalse(top.displaySubtitle(baseMs + 10_000L).contains("a1b2c3d4"));
        assertTrue(top.toTarget().ready());
    }

    @Test
    public void uiSourcesRemovedLegacyTruncationAndUuidSubtitlesAndSearchJargon() throws Exception {
        String mainSrc = readRepoFile("app/src/main/java/io/github/shellmind/MainActivity.java")
                + "\n" + readRepoFile("app/src/main/java/io/github/shellmind/AgentHostSwitcherDialog.java");
        String paneSrc = readRepoFile("app/src/main/java/io/github/shellmind/RemoteConversationPane.java");
        String viewsSrc = readRepoFile("app/src/main/java/io/github/shellmind/MobileRedesignViews.java");

        assertFalse("MainActivity must remove Math.min(8, mirrorSnap.sessions.size()) truncation",
                mainSrc.contains("Math.min(8, mirrorSnap.sessions.size())"));
        assertTrue("MainActivity must provide expandable view-all button for >12 sessions",
                mainSrc.contains("查看全部 ") && mainSrc.contains("defaultSessionLimit = 12"));

        assertFalse("MobileRedesignViews must remove Math.min(st.directTargets.size(), 15) truncation",
                viewsSrc.contains("Math.min(st.directTargets.size(), 15)"));
        assertTrue("MobileRedesignViews must provide expandable view-all button for >12 direct targets",
                viewsSrc.contains("查看全部 ") && viewsSrc.contains("DEFAULT_DIRECT_TARGETS_COLLAPSED = 12"));

        assertTrue("RemoteConversationPane search hint must use plain Chinese without 编号",
                paneSrc.contains("搜索对话名称或项目"));
        assertFalse("RemoteConversationPane search hint must not say 编号",
                paneSrc.contains("搜索会话、项目或编号"));

        // 零彩色 Emoji 守卫
        assertFalse(MonoIcons.containsColorEmoji(paneSrc));
        assertFalse(MonoIcons.containsColorEmoji(viewsSrc));
    }
}
