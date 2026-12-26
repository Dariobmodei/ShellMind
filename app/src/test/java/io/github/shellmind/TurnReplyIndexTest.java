package io.github.shellmind;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
import static io.github.shellmind.RemoteCodexChat.*;
import java.util.HashMap;
import java.util.Map;

public class TurnReplyIndexTest {
    private static final String PAIR=RemoteTurnStore.hash("phone A");
    private static final String SCOPE=RemoteTurnStore.hash("scope");
    private static final Target AG=new Target("antigravity","thread","C:/a/app","Secret AG message");
    private static final Target DSH=new Target("dsh","thread","C:/a/app","Secret DSH message");
    private static final Target CX=new Target("codex","thread","C:/b/app","Secret Codex message");
    private static final long AT=10000000000L;
    private static final class Store implements RemoteTurnStore.Values {
        final Map<String,String> m=new HashMap<>();
        public String get(String k){return m.getOrDefault(k,"");}
        public boolean put(String k,String v){m.put(k,v);return true;}
    }
    private static Receipt answer(String id){return new Receipt(id,"SD-"+id,"replied","actual secret",true,true);}
    @Test public void referencesSurviveRestartButNotPairChanges() {
        Store s=new Store();
        TurnReplyIndex x=new TurnReplyIndex(s,PAIR);
        x.track(AG,"a",SCOPE,AT);
        x.track(AG,"a",SCOPE,AT+1);
        x.track(DSH,"a",SCOPE,AT);
        x.track(CX,"a","",AT);
        assertEquals(3,x.all().size());
        assertEquals(0,new TurnReplyIndex(s,RemoteTurnStore.hash("B")).all().size());
        TurnReplyIndex.Ref ref=new TurnReplyIndex(s,PAIR).get(TurnReplyIndex.token(PAIR,AG,"a"));
        ref.verify(AG,SCOPE,PAIR);
        try{ref.verify(DSH,SCOPE,PAIR);fail();}catch(IllegalStateException ok){}
        try{ref.verify(AG,RemoteTurnStore.hash("new"),PAIR);fail();}catch(IllegalStateException ok){}
        assertFalse(s.m.toString().contains("Secret"));
        assertFalse(s.m.toString().contains(SCOPE));
    }
    @Test public void repliesOnlyOnceNoBodyAndFocusedAnswersRemainQuiet() {
        Store s=new Store();
        TurnReplyIndex x=new TurnReplyIndex(s,PAIR);
        x.track(AG,"a",SCOPE,AT);
        x.track(DSH,"a",SCOPE,AT);
        assertNull(x.finish(AG,new Receipt("a","SD-a","acknowledged","",false,false,true,"accepted"),false,AT+10));
        assertNull(x.finish(AG,new Receipt("a","SD-a","in_progress","partial",false,false),false,AT+20));
        assertNotNull(x.finish(AG,answer("a"),false,AT+30));
        assertNull(new TurnReplyIndex(s,PAIR).finish(AG,answer("a"),false,AT+31));
        assertNull(x.finish(DSH,answer("a"),true,AT+32));
        assertFalse(s.m.toString().contains("actual secret"));
        assertFalse(s.m.toString().contains("partial"));
        assertTrue(x.get(TurnReplyIndex.token(PAIR,DSH,"a")).seen);
        assertFalse(x.get(TurnReplyIndex.token(PAIR,AG,"a")).seen);
        assertNull(x.take(AT+500000,""));
    }
    @Test public void coldStartAndBackgroundReadsHaveADeadline() {
        TurnReplyIndex x=new TurnReplyIndex(new Store(),PAIR);
        x.track(CX,"b","",AT);
        assertNull(x.take(AT+29999,""));
        assertNull(x.take(AT+30000,CX.key()));
        x.enable(false);
        assertNull(x.take(AT+30000,""));
        x.enable(true);
        assertNotNull(x.take(AT+30000,""));
        assertNull(x.take(AT+89999,""));
        assertNotNull(x.take(AT+90000,""));
        assertNull(x.take(AT+TurnReplyIndex.LIFE,""));
        assertNull(x.finish(CX,answer("b"),false,AT+TurnReplyIndex.LIFE));
    }
    @Test public void backgroundDoesNotTrustPartialOrUnaddressedSuccess() throws Exception {
        Receipt request=Receipt.pending("r","SD-r");
        JSONObject route=body(CX,request,null,"");
        assertEquals("receipt",route.getString("action"));
        for(String k:new String[]{"text","materials","attachments","autoActivateIdle","timeoutMs","idempotencyKey","mode","receiptScope"})
            assertFalse(route.has(k));
        JSONObject ok=new JSONObject().put("hostId",CX.hostId).put("workspaceDir",CX.workspace)
                .put("sessionId",CX.session).put("conversationId",CX.session).put("requestId","r")
                .put("deliveryStatus","replied").put("deliveryId","SD-r").put("state","replied")
                .put("ok",true).put("completed",true).put("partial",false).put("reply","actual secret");
        Receipt result=read(CX,request,ok);
        assertTrue(proof(CX,request,ok,result));
        for(String k:new String[]{"requestId","workspaceDir","conversationId","sessionId","state","completed","reply","partial","deliveryId","deliveryStatus"}) {
            JSONObject copy=new JSONObject(ok.toString());
            copy.remove(k);
            assertFalse(k,proof(CX,request,copy,result));
        }
        assertFalse(proof(CX,request,ok.put("partial",true),result));
        assertFalse(proof(CX,request,ok.put("partial",false).put("deliveryStatus","failed"),result));
        assertFalse(proof(CX,request,ok.put("deliveryStatus","sent_live").put("requestId","other"),result));
    }
    @Test public void terminalAndReplyAreSeparate() {
        TurnReplyIndex x=new TurnReplyIndex(new Store(),PAIR);
        x.track(DSH,"a",SCOPE,AT);
        assertNull(x.finish(DSH,new Receipt("a","SD-a","done","",false,true),false,AT+100));
        assertNull(x.take(AT+30001,""));
        assertNotNull(x.take(AT+300100,""));
        assertNotNull(x.finish(DSH,answer("a"),false,AT+300110));
        assertNull(x.take(AT+800000,""));
    }
}
