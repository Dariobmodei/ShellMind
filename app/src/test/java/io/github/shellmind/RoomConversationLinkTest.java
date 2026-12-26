package io.github.shellmind;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class RoomConversationLinkTest {
    private static final String ROOM="C:/lab/red", OTHER="C:/lab/blue", MSG="room-123";
    private static final String SID="322f448e-dd2a-41fe-896e-b6c097fa29d0";
    private static final String CODEX="p-23da66ce9db8ee3e7eaf4d", AG="p-a40678c27235f0ce2ed189", DSH="p-eb127b2e94431b3a5b9f51";
    private static JSONObject fixture(String host, String member, String dir) throws Exception {
        return new JSONObject().put("ok",true).put("workspaceDir", ROOM).put("participantId",member)
                .put("messageId",MSG).put("source","session").put("otherWorkspace",false)
                .put("conversation",new JSONObject().put("sessionId",SID).put("hostId",host)
                        .put("workspaceDir",dir).put("title","同名对话"));
    }
    private static void reject(JSONObject body, String member) throws Exception {
        try { RoomConversationLink.read(body,ROOM,member,MSG); fail("unverified session accepted"); }
        catch(IllegalStateException expected) { assertNotNull(expected.getMessage()); }
    }

    @Test public void exactRoomMemberMatchesDaemonAcrossThreeHosts() throws Exception {
        for(String[] tuple : new String[][] {{"codex",CODEX},{"dsh",DSH},{"antigravity",AG}}) {
            String host=tuple[0], id=tuple[1];
            assertEquals(id,RoomConversationLink.memberId(host,SID));
            JSONObject request=RoomConversationLink.request(ROOM,id,MSG);
            assertEquals("conversation",request.getString("action"));
            assertEquals(4,request.length());
            assertFalse(request.toString().contains(SID));
            RoomConversationLink link=RoomConversationLink.read(fixture(host,id,ROOM),ROOM,id,MSG);
            assertEquals(host,link.target.hostId);
            assertEquals(SID,link.target.session);
            assertFalse(link.projectOnly || link.differentWorkspace);
        }
    }

    @Test public void receivedProjectSnapshotRequiresExplicitLabelAndOriginalPair() throws Exception {
        RoomConversationLink link=RoomConversationLink.read(
                fixture("antigravity",AG,OTHER).put("source","project"),ROOM,AG,MSG);
        assertTrue(link.projectOnly && link.differentWorkspace);
        assertEquals(OTHER,link.target.workspace);
        reject(fixture("codex",CODEX,ROOM).put("source","project"),CODEX);
        reject(fixture("dsh",DSH,ROOM).put("source","project"),DSH);
        JSONObject global=fixture("codex",CODEX,OTHER).put("workspaceDir","@all");
        assertFalse(RoomConversationLink.read(global,"@all",CODEX,MSG).differentWorkspace);
    }

    @Test public void oldOrMixedRepliesNeverOpenDifferentThread() throws Exception {
        reject(fixture("dsh",CODEX,ROOM),CODEX);
        reject(fixture("codex",CODEX,ROOM).put("workspaceDir",OTHER),CODEX);
        reject(fixture("codex",CODEX,ROOM).put("ok","true"),CODEX);
        reject(fixture("codex",CODEX,ROOM).put("participantId",AG),CODEX);
        reject(fixture("codex",CODEX,ROOM).put("messageId","other"),CODEX);
        reject(fixture("codex",CODEX,ROOM).put("source","unknown"),CODEX);
        reject(fixture("codex",CODEX,""),CODEX);
        reject(fixture("codex",CODEX,"C:/lab/../other"),CODEX);
        for(String id : new String[]{"", "strm_123", "ws:456", SID.replace('2','4')}) {
            JSONObject data=fixture("dsh",DSH,ROOM);
            data.getJSONObject("conversation").put("sessionId",id);
            reject(data,DSH);
        }
    }
}
