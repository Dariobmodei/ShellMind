package io.github.shellmind;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;
import static io.github.shellmind.ProjectRoomClient.*;
import static org.junit.Assert.*;

public class ProjectRoomClientTest {
    private final Project room;
    public ProjectRoomClientTest() throws Exception {
        room = new Project(new JSONObject().put("workspaceDir","@all").put("title","全部活跃会话"));
    }
    private JSONObject data(String id,String status) throws Exception {
        JSONObject active = new JSONObject().put("id","a").put("name","A").put("active",true).put("canSend",true);
        JSONObject idle = new JSONObject().put("id","b").put("name","B").put("projectName","beta").put("active",false);
        JSONObject target = new JSONObject().put("id","a").put("name","A").put("status",status).put("deliveryId","d").put("reply","answer\n\n    code");
        JSONObject msg = new JSONObject().put("id",id).put("text","   first\n\n    second").put("broadcast",true)
                .put("targets",new JSONArray().put(target));
        return new JSONObject().put("ok",true).put("workspaceDir","@all").put("title","All")
                .put("participants",new JSONArray().put(active)).put("candidates",new JSONArray().put(idle))
                .put("messages",new JSONArray().put(msg)).put("nextCursor","older");
    }
    @Test public void historyPreservesIdentityOrderContentAndStatus() throws Exception {
        Feed feed = new Feed();
        assertTrue(feed.merge(new Page(room,data("m2","未确认")),false));
        assertTrue(feed.merge(new Page(room,data("m2","已回复")),false));
        feed.merge(new Page(room,data("m2","未确认")),true);
        feed.merge(new Page(room,data("m1","已签收")),true);
        assertEquals(Arrays.asList("m1","m2"),new java.util.ArrayList<>(feed.messages.keySet()));
        Message msg = feed.messages.get("m2");
        assertTrue(msg.broadcast);
        assertEquals("   first\n\n    second",msg.text);
        assertEquals("已回复",msg.targets.get(0).status);
        assertEquals("answer\n\n    code",msg.targets.get(0).reply);
        assertEquals("d",msg.targets.get(0).deliveryId);
    }
    @Test public void groupAndExplicitDeliveryRemainDistinct() throws Exception {
        Feed feed = new Feed();
        feed.merge(new Page(room,data("quoted","已签收")),false);
        Draft plain = new Draft(room,"discuss","",Collections.emptyList(),feed);
        assertEquals("a",plain.body().getJSONArray("targets").getString(0));
        assertTrue(plain.body().getBoolean("broadcast"));
        Draft direct = new Draft(room,"process","quoted",Collections.singletonList("a"),feed);
        assertEquals("a",direct.body().getJSONArray("targets").getString(0));
        assertEquals("quoted",direct.body().getString("replyTo"));
        assertFalse(direct.body().has("broadcast"));
        assertEquals(direct.requestId,direct.body().getString("requestId"));
        assertNotEquals(plain.requestId,direct.requestId);
        feed.people.clear();
        try {direct.checkRecipients(feed); fail();} catch (IllegalStateException expected) {}
    }
    @Test public void broadcastFreezesEachMemberAndOnlyExplicitReadCounts() throws Exception {
        JSONObject history = data("q","已签收");
        history.getJSONArray("participants").put(new JSONObject().put("id","b").put("canSend",false));
        JSONObject msg = history.getJSONArray("messages").getJSONObject(0);
        msg.put("self",true);
        msg.getJSONArray("targets").put(new JSONObject().put("id","b").put("status","已回复").put("readConfirmed",true));
        Feed feed = new Feed();
        feed.merge(new Page(room,history),false);
        assertTrue(feed.messages.get("q").self);
        assertEquals(1,feed.messages.get("q").readCount());
        Draft draft = new Draft(room,"broadcast","",Collections.emptyList(),feed);
        assertEquals(Arrays.asList("a","b"),draft.targets);
        feed.people.remove("b");
        try {draft.checkRecipients(feed);fail();}catch (IllegalStateException expected){}
        feed.people.clear();
        try {new Draft(room,"empty group","",Collections.emptyList(),feed);fail();}catch (IllegalStateException expected){}
    }

    @Test public void invitationTargetsOneListedIdleAgentOnly() throws Exception {
        Feed feed = new Feed();
        feed.merge(new Page(room,data("msg","已签收")),false);
        assertFalse(feed.candidates.get("b").active);
        JSONObject invite = invitation(room,"b","req",feed);
        assertEquals("@all",invite.getString("workspaceDir"));
        assertEquals("b",invite.getString("participantId"));
        assertEquals("join",invite.getString("action"));
        try {invitation(room,"unlisted","req",feed); fail();} catch (IllegalStateException expected) {}
    }
    @Test public void rejectLateProjectAndWrongHost() throws Exception {
        try {new Page(room,data("m","已回复").put("workspaceDir","C:/beta")); fail();} catch (IllegalStateException expected) {}
        for (String host : new String[]{"dsh","antigravity","codex"}) {
            RemoteCodexChat.Target t = new RemoteCodexChat.Target(host,"sid","C:/alpha","Test");
            assertEquals(host,RemoteCodexChat.historyBody(t,"").getString("targetHostId"));
            JSONObject page = new JSONObject().put("ok",true).put("sessionId","sid").put("workspaceDir","C:/alpha")
                    .put("hostId",host).put("scope","relay").put("messages",new JSONArray());
            assertTrue(new RemoteCodexChat.Page(t,page).notice.contains("外骨骼"));
            for (String k : new String[]{"workspaceDir","hostId","sessionId"}) {
                try {new RemoteCodexChat.Page(t,new JSONObject(page.toString()).put(k,"wrong"));fail(k);}
                catch (IllegalStateException expected) {}
            }
        }
    }
}
