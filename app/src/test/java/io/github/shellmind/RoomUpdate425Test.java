package io.github.shellmind;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.*;
import static io.github.shellmind.ProjectRoomClient.*;
import static org.junit.Assert.*;

public class RoomUpdate425Test {
    private static JSONObject room(String dir,String title) throws Exception {
        return new JSONObject().put("workspaceDir",dir).put("title",title);
    }
    private static Map<String,String> titles(JSONObject... rooms) throws Exception {
        List<Project> results=projects(new JSONObject().put("projects",new JSONArray(Arrays.asList(rooms))));
        Map<String,String> map=new HashMap<>();
        for(Project p:results)map.put(p.dir,p.title);
        return map;
    }
    private static JSONObject row(String id) throws Exception {
        return new JSONObject().put("id",id).put("name",id).put("canSend",true);
    }
    private static JSONObject data(String dir,JSONObject... messages) throws Exception {
        return new JSONObject().put("ok",true).put("workspaceDir",dir)
                .put("messages",new JSONArray(Arrays.asList(messages)));
    }
    @Test public void onlyDuplicateTitlesShowShortestUsefulParentRegardlessOfOrder() throws Exception {
        JSONObject a=room("C:/private/Orange/archive/demo","demo");
        JSONObject b=room("D:\\secret\\Green\\archive\\demo","demo");
        JSONObject c=room("/lab/Blue/demo","demo"),single=room("C:/hidden/once","once");
        JSONObject all=room("@all","全部活跃会话");
        Map<String,String> result=titles(a,b,c,single,all);
        assertEquals(result,titles(c,all,b,single,a));
        assertEquals("demo · Orange/archive",result.get(a.getString("workspaceDir")));
        assertEquals("demo · Green/archive",result.get(b.getString("workspaceDir")));
        assertEquals("demo · Blue",result.get("/lab/Blue/demo"));
        assertEquals("once",result.get("C:/hidden/once"));
        assertEquals("全部活跃会话",result.get("@all"));
    }
    @Test public void sameParentSiblingsAndIdenticalDriveSuffixesRemainDistinct() throws Exception {
        Map<String,String> drive=titles(room("C:/a/demo","same"),room("D:/a/demo","same"));
        assertEquals("same · C:/a",drive.get("C:/a/demo"));
        assertEquals("same · D:/a",drive.get("D:/a/demo"));
        assertEquals(2,new HashSet<>(titles(room("/p/one","same"),room("/p/two","same")).values()).size());
        JSONObject x=room("C:/a/demo","same"),y=room("C:\\a\\demo","same");
        assertEquals(2,new HashSet<>(titles(x,y).values()).size());
        assertEquals(titles(x,y),titles(y,x));
    }
    @Test public void oldBroadcastWithNoActualAudienceIsDiscussionOnly() throws Exception {
        Message old=new Message(row("m").put("broadcast",true).put("targets",new JSONArray()));
        assertFalse(old.broadcast);
        assertEquals("普通讨论",old.mode());
        Message current=new Message(row("m").put("broadcast",true).put("targets",new JSONArray().put(row("a"))));
        assertTrue(current.broadcast);
        assertEquals("群发",current.mode());
        assertEquals(0,current.readCount());
    }
    @Test public void exactOriginalNeverAcceptsAnotherGroupAnotherMessageOrAPage() throws Exception {
        Project p=new Project(room("C:/group","group"));
        JSONObject wanted=row("entry").put("text","  intro\n\n    original\n");
        JSONObject request=historyRequest(p,"","entry");
        assertEquals(3,request.length());
        assertEquals("entry",request.getString("messageId"));
        assertFalse(request.has("cursor"));
        assertFalse(historyRequest(p,"page","").has("messageId"));
        try {historyRequest(p,"page","entry");fail();}catch(IllegalStateException expected){}
        assertEquals(wanted.getString("text"),checkedOriginal(p,"entry",data(p.dir,wanted)).text);
        for(JSONObject invalid:new JSONObject[]{data("D:/group",wanted),data(p.dir,row("other")),data(p.dir,wanted,row("other")),data(p.dir)}) {
            try {checkedOriginal(p,"entry",invalid);fail();}catch(IllegalStateException expected){}
        }
    }
    @Test public void ticketTextStaysCompleteAndSummariesStayIdentified() throws Exception {
        String body="  body\n\n    code\n".repeat(63)+"original end";
        for(String tag:new String[]{"event","summary","excerpt"}) {
            Message item=new Message(row("id").put("text",body).put("record",new JSONObject().put("origin",tag)
                    .put("version","v17").put("verificationId","verify").put("previewVersionId","preview")));
            assertTrue(item.needsDetail());
            assertTrue(item.recordLabel().contains(tag.equals("event")?"原件":tag.equals("summary")?"摘要":"节选"));
            for(String label:new String[]{"v17","verify","preview"})assertTrue(item.recordLabel().contains(label));
            assertEquals(body,item.text);
            assertTrue(preview(body).endsWith("…"));
        }
        String symbol=Character.toString(0x2000B);
        assertEquals("x".repeat(479)+symbol+"…",preview("x".repeat(479)+symbol+"after"));
    }
    @Test public void rosterDiffDetectsSwapsWithSameCountAndDoesNotDependOnOrder() throws Exception {
        Project project=new Project(room("group","project"));
        Feed feed=new Feed();
        JSONObject original=data("group").put("participants",new JSONArray().put(row("a")).put(row("b")));
        feed.merge(new Page(project,original),false);
        Draft draft=new Draft(project,"content","",Collections.emptyList(),feed);
        assertEquals("",feed.rosterDelta(new Page(project,data("group").put("participants",new JSONArray().put(row("b")).put(row("a"))))));
        Page replacement=new Page(project,data("group").put("participants",new JSONArray().put(row("a")).put(row("c"))));
        assertTrue(feed.rosterDelta(replacement).contains("新增 1"));
        assertTrue(feed.rosterDelta(replacement).contains("移出 1"));
        feed.merge(replacement,false);
        try {draft.checkRecipients(feed);fail();}catch(IllegalStateException expected){}
        assertEquals(Arrays.asList("a","b"),draft.targets);
    }
    @Test public void uncertainInvitationIsOnlyAvailableAsAnOriginalUntilConfirmed() throws Exception {
        Project project=new Project(room("group","project"));
        Feed feed=new Feed();
        JSONObject data=data(project.dir).put("pendingInvitations",new JSONArray().put(row("x").put("messageId","old")))
                .put("candidates",new JSONArray().put(row("x")).put(row("y")));
        feed.merge(new Page(project,data),false);
        assertEquals("old",feed.pending.get("x").invitationId);
        assertFalse(feed.candidates.containsKey("x"));
        assertTrue(feed.candidates.containsKey("y"));
        try {invitation(project,"x","new",feed);fail();}catch(IllegalStateException expected){}
    }
}
