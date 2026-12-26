package io.github.shellmind;

import org.json.JSONObject;
import org.junit.Test;
import static io.github.shellmind.RemoteCodexChat.*;
import static org.junit.Assert.*;

public class RemoteTurnReceiptTest {
    @Test public void quietRefreshPreservesOnlyTheSameVerifiedUserRow() {
        Message original=new Message("1","user","user","same","DSH","","SD-1");
        Message tick=new Message("1","user","user","same","DSH");
        assertSame(original,tick.retainVerified(original));
        assertSame(tick,tick.retainVerified(null));
        for(Message changed:new Message[]{
                new Message("2","user","user","same","DSH"),
                new Message("1","user","user","edited","DSH"),
                new Message("1","user","user","same","Other"),
                new Message("1","assistant","user","same","DSH"),
                new Message("1","user","user","same","DSH","","SD-2"),
                new Message("1","user","user","same","DSH","new-request","")})
            assertSame(changed,changed.retainVerified(original));
    }

    private static Target target(String host) {return new Target(host,"session-A","C:/alpha/same","sample");}
    private static Receipt request() {return Receipt.pending("request-A","");}
    private static JSONObject frame(Target t) throws Exception {
        return new JSONObject().put("ok",true).put("receiptSupported",true).put("hostId",t.hostId)
                .put("sessionId",t.session).put("conversationId",t.session).put("workspaceDir",t.workspace)
                .put("requestId","request-A").put("deliveryId","SD-1").put("deliveryStatus","delivered")
                .put("state","replied").put("completed",true).put("reply","reply to A");
    }
    @Test public void antigravityReplyIsRecoverableByOriginalRequestId() throws Exception {
        Target t=target("antigravity");
        Receipt result=read(t,request(),frame(t));
        assertTrue(result.completed);
        assertEquals("reply to A",result.reply);
    }
    @Test public void dshReplyIsRecoverableByOriginalRequestId() throws Exception {
        Target t=target("dsh");
        Receipt result=read(t,request(),frame(t));
        assertTrue(result.completed);
        assertEquals("SD-1",result.deliveryId);
    }
    @Test public void scopedLookupHasNoSendFieldsAndNeverLeaksToOldServersOrCodex() throws Exception {
        for(String host:new String[]{"antigravity","dsh"}) {
            Target t=target(host);
            String scope="a".repeat(64);
            JSONObject lookup=body(t,request(),null,scope);
            assertEquals("receipt",lookup.getString("action"));
            assertEquals(scope,lookup.getString("receiptScope"));
            assertEquals(host,lookup.getString("targetHostId"));
            assertEquals(6,lookup.length());
            for(String key:new String[]{"deliveryId","text","attachments","uploadId","mode","autoActivateIdle","idempotencyKey","timeoutMs"})
                assertFalse(key,lookup.has(key));
            assertEquals("SD-1",body(t,Receipt.pending("request-A","SD-1"),null,scope).getString("deliveryId"));
            assertEquals(scope,body(t,request(),"hi",scope).getString("receiptScope"));
            assertFalse(body(t,request(),"old").has("receiptScope"));
            try {body(t,request(),null);fail();}catch(IllegalStateException expected){}
            try {body(t,request(),null,scope.toUpperCase());fail();}catch(IllegalStateException expected){}
            try {body(target("codex"),request(),"message",scope);fail();}catch(IllegalStateException expected){}
        }
    }
    @Test public void everyBindingAndCapabilityIsRequiredForNonCodex() throws Exception {
        Target t=target("antigravity");
        for(String key:new String[]{"hostId","sessionId","conversationId","workspaceDir","requestId","deliveryId",
                "deliveryStatus","receiptSupported","ok","state"}) {
            JSONObject changed=frame(t);changed.remove(key);
            try {read(t,request(),changed);fail(key);}catch(IllegalStateException expected){}
        }
        for(String key:new String[]{"hostId","sessionId","conversationId","workspaceDir","requestId","deliveryId"}) {
            try {read(t,Receipt.pending("request-A","SD-1"),frame(t).put(key,"other"));fail(key);}
            catch(IllegalStateException expected){assertFalse(expected.getMessage().contains("reply to A"));}
        }
        for(String status:new String[]{"created_live","queued_timeline",""}) {
            try {read(t,request(),frame(t).put("deliveryStatus",status));fail(status);}catch(IllegalStateException expected){}
        }
        try {read(t,request(),frame(t).put("receiptSupported","true"));fail();}catch(IllegalStateException expected){}
    }
    @Test public void aWakeOrAcknowledgementNeverManufacturesAnAnswer() throws Exception {
        Target t=target("dsh");
        for(String s:new String[]{"queued","accepted","delivered","acknowledged","in_progress","done","failed","unknown"}) {
            Receipt r=read(t,request(),frame(t).put("state",s).put("wake",new JSONObject().put("state","accepted")));
            assertFalse(r.completed);
            assertEquals("",r.reply);
            assertEquals("accepted",r.wake);
            assertFalse(r.readConfirmed);
            assertFalse(r.title().contains("已回复"));
            assertFalse(r.title().contains("已签收"));
            assertEquals(s.equals("done") || s.equals("failed"),r.terminal);
        }
        assertTrue(read(t,request(),frame(t).put("state","acknowledged").put("readConfirmed",true)).title().contains("已签收"));
        for(JSONObject changed:new JSONObject[]{frame(t).put("partial",true),frame(t).put("completed",false),
                frame(t).put("reply","   "),frame(t).put("reply",JSONObject.NULL),frame(t).put("completed","true")}) {
            Receipt r=read(t,request(),changed);
            assertFalse(r.completed);assertTrue(r.reply.isEmpty());
        }
        String longText="    int x = 0;\n\n"+"段落内容\n".repeat(6000)+"  end  \n";
        assertEquals(longText,read(t,request(),frame(t).put("reply",longText)).reply);
    }

    private static final class Memory implements RemoteTurnStore.Values {
        final java.util.Map<String,String> data=new java.util.HashMap<>();
        public String get(String k){return data.getOrDefault(k,"");}
        public boolean put(String k,String v){data.put(k,v);return true;}
    }
    private static ExoHostProfileStore.HostProfile pair(String id) {
        return new ExoHostProfileStore.HostProfile("same","test","",java.util.Collections.emptyList(),
                java.util.Collections.emptyList(),"different-"+id,"","same-key","auto");
    }
    @Test public void recordsSurviveRestartWithoutBodyAndDoNotCrossPairHostProjectOrThread() throws Exception {
        Memory memory=new Memory();
        RemoteTurnStore a=new RemoteTurnStore(memory,pair("A"));
        Target t=target("antigravity");
        String scope=a.scope();
        assertTrue(scope.matches("[a-f0-9]{64}"));
        a.reserve(t,"request-A","not saved here",3);
        a.reserve(t,"request-B","newer",0);
        RemoteTurnStore restarted=new RemoteTurnStore(memory,pair("A"));
        assertEquals(scope,restarted.scope());
        assertNotEquals(scope,new RemoteTurnStore(new Memory(),pair("A")).scope());
        RemoteTurnStore other=new RemoteTurnStore(memory,pair("B"));
        assertNotEquals(scope,other.scope());
        assertTrue(other.list(t).isEmpty());
        assertTrue(a.list(target("dsh")).isEmpty());
        assertTrue(a.list(new Target("antigravity","session-B",t.workspace,"copy")).isEmpty());
        assertTrue(a.list(new Target("antigravity",t.session,"C:/beta/same","copy")).isEmpty());
        assertEquals(2,restarted.list(t).size());
        Receipt recovered=read(t,restarted.list(t).get(1).route,frame(t));
        restarted.update(t,recovered);
        assertEquals("request-B",a.list(t).get(0).route.requestId);
        assertEquals("",a.list(t).get(0).route.deliveryId);
        RemoteTurnStore.Entry older=a.list(t).get(1);
        assertEquals("SD-1",older.route.deliveryId);assertTrue(older.route.completed);
        assertTrue(older.matches("not saved here"));assertEquals(3,older.attachments);
        for(String value:memory.data.values()) {
            assertFalse(value.contains("not saved here"));
            assertFalse(value.contains("reply to A"));
            assertFalse(value.contains("different-A"));
        }
    }
    @Test public void aLateOrConflictingResponseCannotRewriteCompletedOrSignedRequests() throws Exception {
        Memory memory=new Memory();
        RemoteTurnStore store=new RemoteTurnStore(memory,pair("A"));
        Target t=target("antigravity");
        store.reserve(t,"request-A","text",0);
        Receipt signed=read(t,request(),frame(t).put("state","acknowledged").put("readConfirmed",true));
        store.update(t,signed);
        assertEquals("acknowledged",store.update(t,read(t,request(),frame(t).put("state","queued"))).state);
        store.update(t,read(t,request(),frame(t)));
        for(JSONObject changed:new JSONObject[]{frame(t).put("deliveryId","other"),frame(t).put("reply","another"),
                frame(t).put("state","queued"),frame(t).put("requestId","not in book")}) {
            try {store.update(t,read(t,request(),changed));fail();}catch(IllegalStateException expected){}
        }
        assertTrue(store.list(t).get(0).route.completed);
        assertEquals(1,store.list(t).size());
    }
    @Test public void historyScopeIsOptionalAndOnlyExactDeliveryMapsToOriginalBubble() throws Exception {
        RemoteTurnStore store=new RemoteTurnStore(new Memory(),pair("A"));
        Target t=target("antigravity");
        String scope=store.scope();
        assertFalse(historyBody(t,"",scope,store.list(t)).has("receiptScope"));
        for(int i=0;i<25;i++)store.reserve(t,"r"+i,"identical",0);
        store.reserve(t,"request-A","identical",0);
        store.update(t,read(t,request(),frame(t)));
        java.util.List<RemoteTurnStore.Entry> rows=store.list(t);
        JSONObject h=historyBody(t,"",scope,rows);
        assertEquals(scope,h.getString("receiptScope"));
        assertEquals(20,h.getJSONArray("requestIds").length());
        assertEquals("request-A",h.getJSONArray("requestIds").getString(0));
        assertFalse(historyBody(target("codex"),"",scope,rows).has("receiptScope"));
        assertFalse(historyBody(t,"","",rows).has("requestIds"));
        assertNull(RemoteTurnStore.exact(rows,new Message("a","user","user","identical","AG")));
        assertNull(RemoteTurnStore.exact(rows,new Message("a","assistant","final_answer","identical","AG","","SD-1")));
        assertNull(RemoteTurnStore.exact(rows,new Message("a","user","user","identical","AG","r1","SD-1")));
        assertEquals("request-A",RemoteTurnStore.exact(rows,new Message("a","user","user","identical","AG","","SD-1")).requestId);
    }
    @Test public void materialScopeNeverChangesTargetAndLegacyCodexRoutesAreRetained() throws Exception {
        Memory memory=new Memory();
        Target c=target("codex"),t=target("dsh");
        ExoHostProfileStore.HostProfile owner=pair("A");
        memory.put(c.index(owner),"legacy-id\nSD-old");
        RemoteTurnStore store=new RemoteTurnStore(memory,owner);
        assertEquals("SD-old",store.list(c).get(0).route.deliveryId);
        store.reserve(c,"request-new","new",0);
        assertEquals(2,store.list(c).size());
        JSONObject part=new JSONObject().put("hostId",t.hostId).put("sessionId",t.session).put("workspaceDir",t.workspace)
                .put("action","chunk").put("dataB64","AA==");
        String binding=store.scope();
        assertEquals(binding,scoped(t,part,binding).get("receiptScope"));
        assertEquals(binding,body(t,request(),"caption",binding).get("receiptScope"));
        for(String key:new String[]{"hostId","sessionId","workspaceDir","targetHostId"}) {
            try {scoped(t,new JSONObject(part.toString()).put(key,"other"),binding);fail(key);}catch(IllegalStateException expected){}
        }
    }


    @Test public void recoveredOriginalClearsOnlyAnUntouchedDraftAndDoesNotBlockAFollowup() throws Exception {
        Target t=target("antigravity");
        RemoteConversationState s=new RemoteConversationState();
        s.switchHost(t.hostId);s.choose(t);
        Receipt queued=read(t,request(),frame(t).put("state","queued").put("completed",false));
        Receipt signed=read(t,request(),frame(t).put("state","acknowledged").put("readConfirmed",true));
        assertTrue(request().unconfirmed());
        assertFalse(queued.unconfirmed());
        assertFalse(signed.unconfirmed());
        s.edit("unchanged");
        s.await(t,"request-A","unchanged");
        assertFalse(s.recovered(t,request()));
        assertTrue(s.recovered(t,queued));
        assertEquals("",s.draft(t));
        s.edit("new draft");
        s.await(t,"request-A","new draft");
        s.edit("my revision");
        assertFalse(s.recovered(t,signed));
        assertEquals("my revision",s.draft(t));
        s.await(t,"request-B","my revision");
        assertFalse(s.recovered(t,signed));
    }
}
