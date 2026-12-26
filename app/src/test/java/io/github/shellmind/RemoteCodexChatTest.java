package io.github.shellmind;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.Collections;
import java.util.List;
import static org.junit.Assert.*;

public class RemoteCodexChatTest {
    private final RemoteCodexChat.Target target = new RemoteCodexChat.Target("codex-session", "C:/alpha", "Alpha");
    private final RemoteCodexChat.Receipt waiting = RemoteCodexChat.Receipt.pending("request-a", "");
    private JSONObject frame() throws Exception {
        return new JSONObject().put("ok", true).put("hostId", "codex").put("sessionId", target.session)
                .put("workspaceDir", target.workspace).put("requestId", "request-a").put("deliveryId", "SD-1");
    }

    @Test public void onlyExactCodexThreadsAreSelectable() throws Exception {
        JSONObject obj = new JSONObject().put("sessions", new JSONArray().put(frame()).put(frame())
                .put(frame().put("hostId", "dsh")).put(frame().put("workspaceDir", ""))
                .put(frame().put("id", "other").put("sessionId", "selected")));
        List<RemoteCodexChat.Target> items = RemoteCodexChat.targets(obj);
        assertEquals(2, items.size());
        assertEquals("空闲 · alpha", items.get(0).label());
        assertEquals("空闲 · 独立对话", items.get(1).label());
        assertFalse(items.get(0).label().contains("codex-session"));
        assertFalse(items.get(1).label().contains("codex-session"));
        assertTrue(items.get(1).ready());
        assertEquals("/api/exoskeleton/mobile/sessions?hostId=codex", RemoteCodexChat.LIST);
    }

    @Test public void postIsExactAndLookupNeverSendsTextOrOpensNewThreads() throws Exception {
        JSONObject sent = RemoteCodexChat.body(target, waiting, " synthetic ");
        assertEquals("existing", sent.getString("mode"));
        assertEquals("synthetic", sent.getString("text"));
        assertEquals("codex", sent.getString("targetHostId"));
        assertEquals("request-a", sent.getString("idempotencyKey"));
        assertTrue(sent.getBoolean("autoActivateIdle"));
        JSONObject lost = RemoteCodexChat.body(target, waiting, null);
        assertEquals("receipt", lost.getString("action"));
        assertFalse(lost.has("text"));
        assertFalse(lost.has("deliveryId"));
        assertFalse(lost.has("mode"));
        assertEquals("request-a", lost.getString("requestId"));
        RemoteCodexChat.Receipt queued = RemoteCodexChat.read(target, waiting,
                frame().put("state", "queued").put("queued", true).put("reply", "still pending"));
        assertFalse(queued.terminal);
        assertTrue(queued.reply.isEmpty());
        JSONObject lookup = RemoteCodexChat.body(target, queued, null);
        assertEquals("SD-1", lookup.getString("deliveryId"));
        assertFalse(lookup.has("text"));
        RemoteCodexChat.Receipt completed = RemoteCodexChat.read(target, queued,
                frame().put("state", "replied").put("completed", true).put("reply", "real answer"));
        assertTrue(completed.completed);
        assertTrue(completed.terminal);
        assertEquals("real answer", completed.reply);
    }

    @Test public void partialOrMismatchedResponsesAreNeverCompleted() throws Exception {
        RemoteCodexChat.Receipt route = RemoteCodexChat.Receipt.pending("request-a", "SD-1");
        RemoteCodexChat.Receipt partial = RemoteCodexChat.read(target, route,
                frame().put("partial", true).put("reply", "so far").put("completed", true));
        assertFalse(partial.completed);
        assertFalse(partial.terminal);
        assertEquals("so far", partial.reply);
        for (String k : new String[]{"requestId","hostId","sessionId","conversationId","workspaceDir","deliveryId"}) {
            try {
                RemoteCodexChat.read(target, route, frame().put(k, "wrong").put("reply","unrelated"));
                fail(k);
            } catch (IllegalStateException expected) { assertFalse(expected.getMessage().contains("unrelated")); }
        }
    }

    @Test public void receiptIndexStaysWithTheComputerThreadAndProject() {
        ExoHostProfileStore.HostProfile a = profile("pc-a");
        assertNotEquals(target.index(a), target.index(profile("pc-b")));
        assertNotEquals(target.index(a), new RemoteCodexChat.Target("codex-session","C:/beta","Alpha").index(a));
        assertNotEquals(target.index(a), new RemoteCodexChat.Target("different","C:/alpha","Alpha").index(a));
    }

    @Test public void onlyVisibleSelectedHistorySurvivesAndCodeAndParagraphsRemainIntact() throws Exception {
        String full = "line one\n\n" + ((char) 96 + "" + (char) 96 + (char) 96) + "java\n    int value = 42;\n";
        JSONArray messages = new JSONArray();
        for (String role : new String[]{"user","assistant","tool","system"}) {
            messages.put(new JSONObject().put("role",role).put("id",role)
                    .put("phase", "user".equals(role) ? "user" : "final_answer").put("text",full));
        }
        messages.put(new JSONObject().put("id","progress").put("role","assistant").put("phase","commentary").put("text","working"));
        messages.put(new JSONObject().put("id","internal").put("role","assistant").put("phase","analysis").put("text","hidden"));
        JSONObject response = frame().put("messages",messages).put("nextCursor","older");
        RemoteCodexChat.Page page = new RemoteCodexChat.Page(target,response);
        assertEquals(3,page.messages.size());
        assertEquals("older",page.nextCursor);
        assertEquals(full,page.messages.get(1).text);
        assertEquals("Codex · 工作进展",page.messages.get(2).label());
        JSONObject next = RemoteCodexChat.historyBody(target, page.nextCursor);
        assertEquals("history",next.getString("action"));
        assertEquals("older",next.getString("cursor"));
        assertFalse(next.has("text"));
        try {
            new RemoteCodexChat.Page(target,response.put("sessionId","wrong"));
            fail("wrong conversation");
        } catch (IllegalStateException expected) { assertFalse(expected.getMessage().contains(full)); }
    }

    private ExoHostProfileStore.HostProfile profile(String id) {
        return new ExoHostProfileStore.HostProfile(id, "fixture", "", Collections.emptyList(),
                Collections.emptyList(), "fixture", "", "", "auto");
    }
}
