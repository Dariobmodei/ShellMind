package io.github.shellmind;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.ArrayList;
import static io.github.shellmind.RemoteCodexChat.*;
import static io.github.shellmind.ConversationMaterials.*;
import static org.junit.Assert.*;

public class ConversationMaterialsTest {
    @Rule public TemporaryFolder cache = new TemporaryFolder();
    final Target t=new Target("codex","sid","C:/p","Alpha");
    final Target other=new Target("codex","sid","C:/q","Beta");
    Item item(String name,String mime,byte[] bytes) throws Exception {
        return Item.copy(cache.getRoot(),name,mime,new ByteArrayInputStream(bytes));
    }
    Item text(String s) throws Exception {
        return item("说明.md","text/markdown",s.getBytes(StandardCharsets.UTF_8));
    }
    Item pdf(int size) throws Exception {
        byte[] bytes=new byte[size];
        System.arraycopy("%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII),0,bytes,0,9);
        System.arraycopy("%%EOF".getBytes(StandardCharsets.US_ASCII),0,bytes,size-5,5);
        return item("paper.pdf","application/pdf",bytes);
    }
    JSONObject success(JSONObject chunk) throws Exception {
        int offset=chunk.getInt("offset");
        int next=offset+Base64.getDecoder().decode(chunk.getString("dataB64")).length;
        return new JSONObject().put("ok",true).put("uploadId",chunk.getString("uploadId")).put("offset",offset).put("nextOffset",next)
                .put("sha256",chunk.getString("sha256")).put("complete",next==chunk.getInt("size"));
    }
    JSONObject receipt(Attempt a) throws Exception {
        return new JSONObject().put("ok",true).put("hostId","codex").put("workspaceDir","C:/p")
                .put("sessionId","sid").put("requestId",a.requestId).put("uploadId",a.uploadId).put("deliveryId","d1")
                .put("deliveryStatus","sent_live").put("attachmentsAccepted",true)
                .put("acceptedAttachmentCount",1).put("readConfirmed",false);
    }
    @Test public void byteLimitIsInclusiveAndFailedImportsLeaveNoTemporaryFile() throws Exception {
        Item a=pdf(8*1024*1024);
        assertEquals(8*1024*1024,a.size);
        assertThrows(IllegalStateException.class,()->pdf(8*1024*1024+1));
        assertThrows(IllegalStateException.class,()->text(""));
        assertThrows(IllegalStateException.class,()->item("x.png","image/png","%PDF-1".getBytes()));
        assertThrows(IllegalStateException.class,()->item("x.docx","application/msword",new byte[10]));
        assertThrows(IllegalStateException.class,()->item("../a.txt","text/plain",new byte[]{65}));
        a.remove();
        assertEquals(0,cache.getRoot().list().length);
    }
    @Test public void recognizesImageHeadersRejectsMislabelledBinariesAndBadUtf8() throws Exception {
        byte[] png=Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
        assertEquals("image/png",item("s.png","image/png",png).mime);
        assertEquals("image/jpeg",item("a.JPG","image/jpeg",new byte[]{-1,-40,-1,0,0,0,0,0,0,0,0,0,0,0,-1,-39}).mime);
        assertEquals("image/webp",item("a.webp","image/webp",new byte[]{82,73,70,70,12,0,0,0,87,69,66,80,86,80,56,76,4,0,0,0}).mime);
        assertEquals("application/json",item("d.json","application/json","{}".getBytes()).mime);
        assertEquals("text/csv",item("d.csv","text/csv","a,b".getBytes()).mime);
        assertThrows(IllegalStateException.class,()->item("x.txt","text/plain",new byte[]{-61,40}));
        assertThrows(IllegalStateException.class,()->item("x.txt","text/plain",new byte[]{1,0,1}));
        assertThrows(IllegalStateException.class,()->text("a".repeat(100001)));
        assertThrows(IllegalStateException.class,()->text("z".repeat(400001)));
    }
    @Test public void aggregateCountBytesCharsAndAtomicAdd() throws Exception {
        Draft d=new Draft();
        d.add(List.of(pdf(8*1024*1024),pdf(4*1024*1024)));
        assertThrows(IllegalStateException.class,()->d.add(List.of(text("x"))));
        assertEquals(2,d.count());
        d.clear();
        d.add(List.of(text("测".repeat(70000)),text("b".repeat(30000))));
        assertThrows(IllegalStateException.class,()->d.add(List.of(text("x"))));
        d.clear();
        for(int i=0;i<8;++i)d.add(List.of(text("p"+i)));
        assertThrows(IllegalStateException.class,()->d.add(List.of(text("9"))));
        d.remove(7);
        assertEquals(7,d.count());
        d.clear();
        assertEquals(0,cache.getRoot().list().length);
    }
    @Test public void aFailedSliceCanRetrySameBytesWithoutResendingSuccessfulSlices() throws Exception {
        Draft d=new Draft();d.add(List.of(pdf(2*CHUNK+3),text("拟定正文")));
        Attempt a=d.prepare(t,"请阅读");
        List<String> calls=new ArrayList<>();
        assertThrows(IllegalStateException.class,()->a.upload(t,chunk->{
            calls.add(chunk.toString());
            if(chunk.getInt("offset")==CHUNK)throw new IllegalStateException("offline");
            return success(chunk);
        },s->{}));
        assertEquals(2,calls.size());
        assertSame(a,d.prepare(t,"请阅读"));
        assertThrows(IllegalStateException.class,()->a.message(t));
        assertThrows(IllegalStateException.class,()->a.upload(other,this::success,s->{}));
        a.upload(t,c->{calls.add(c.toString());return success(c);},s->{});
        assertEquals(5,calls.size());
        assertEquals(calls.get(1),calls.get(2));
        assertEquals(3,Base64.getDecoder().decode(new JSONObject(calls.get(3)).getString("dataB64")).length);
        for(String raw:calls) {
            JSONObject c=new JSONObject(raw);
            assertEquals("chunk",c.getString("action"));
            assertEquals("codex",c.getString("hostId"));
            assertEquals(t.workspace,c.getString("workspaceDir"));
            assertEquals(t.session,c.getString("sessionId"));
            assertEquals(a.requestId,c.getString("requestId"));
            assertEquals(a.uploadId,c.getString("uploadId"));
            assertNotEquals(a.requestId,a.uploadId);
        }
        JSONObject msg=a.message(t);
        assertEquals(a.requestId,msg.getString("requestId"));
        assertEquals(a.uploadId,msg.getString("uploadId"));
        assertEquals(a.requestId,msg.getString("idempotencyKey"));
        assertEquals("existing",msg.getString("mode"));
        assertEquals("codex",msg.getString("targetHostId"));
        JSONArray attachments=msg.getJSONArray("attachments");
        assertEquals(2,attachments.length());
        assertEquals(5,attachments.getJSONObject(0).length());
        assertFalse(attachments.getJSONObject(1).has("dataB64"));
        assertNotEquals(a.requestId,d.prepare(t,"新说明").requestId);
    }
    @Test public void wrongDigestOffsetOrLastPieceRejectsBeforeChat() throws Exception {
        Draft d=new Draft();d.add(List.of(text("测试")));
        for(String field:List.of("ok","offset","nextOffset","sha256","complete","sessionId","workspaceDir","hostId","requestId","uploadId")) {
            Attempt a=d.prepare(t,field);
            assertThrows(IllegalStateException.class,()->a.upload(t,c->success(c).put(field,"bad"),s->{}));
            assertThrows(IllegalStateException.class,()->a.message(t));
        }
        Attempt a=d.prepare(t,"原文件");
        Files.write(d.items().get(0).file.toPath(),"替换".getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalStateException.class,()->a.upload(t,c->{fail();return null;},s->{}));
    }
    @Test public void emptyCaptionIsVisibleLongCaptionIsNotTruncated() throws Exception {
        Draft d=new Draft();d.add(List.of(text("正文")));
        Attempt a=d.prepare(t,"");
        a.upload(t,this::success,s->{});
        assertEquals(DEFAULT_TEXT,a.message(t).getString("text"));
        String raw="abc\n"+"长".repeat(11996);
        Attempt b=d.prepare(t,raw);
        b.upload(t,this::success,s->{});
        assertEquals(raw,b.message(t).getString("text"));
        assertThrows(IllegalStateException.class,()->d.prepare(t,raw+"x"));
        assertThrows(IllegalArgumentException.class,()->body(t,Receipt.pending("x",""),raw));
        assertThrows(IllegalStateException.class,()->d.prepare(new Target("codex","","C:/p","x"),""));
        Target standalone = new Target("codex","sid","","独立会话");
        Attempt c = d.prepare(standalone, "附资料测试");
        c.upload(standalone, this::success, s -> {});
        assertEquals("", c.message(standalone).getString("workspaceDir"));
    }
    @Test public void onlyExplicitReadEvidenceConfirmsAndNoMetadataMeansUnknown() throws Exception {
        Draft d=new Draft();d.add(List.of(text("保留")));
        Attempt a=d.prepare(t,"");
        a.upload(t,this::success,s->{});
        assertFalse(a.delivery(t,receipt(a)).contains("已签收"));
        RemoteConversationState state=new RemoteConversationState();
        state.accepted(a.requestId,a.delivery(t,receipt(a)));
        assertTrue(state.accepted(a.requestId).contains("1 份资料"));
        assertEquals("",state.accepted("other"));
        assertThrows(IllegalStateException.class,()->a.delivery(t,receipt(a).put("uploadId","other")));
        assertTrue(a.delivery(t,receipt(a).put("readConfirmed",true)).contains("已签收"));
        assertThrows(IllegalStateException.class,()->a.delivery(t,receipt(a).put("acceptedAttachmentCount",2)));
        assertThrows(IllegalStateException.class,()->a.delivery(t,receipt(a).put("attachmentsAccepted",false)));
        assertThrows(IllegalStateException.class,()->a.delivery(t,receipt(a).put("workspaceDir","C:/q")));
        assertThrows(IllegalStateException.class,()->a.delivery(t,receipt(a).put("deliveryStatus","created_new")));
        assertThrows(IllegalStateException.class,()->a.delivery(t,receipt(a).put("sessionId","bad")));
        assertThrows(IllegalStateException.class,()->a.delivery(t,receipt(a).put("hostId","dsh")));
        assertThrows(IllegalStateException.class,()->a.delivery(t,receipt(a).put("requestId","wrong")));
        assertThrows(IllegalStateException.class,()->a.delivery(t,receipt(a).put("readConfirmed","true").put("state","failed")));
    }
    @Test public void changedBatchHasIndependentUploadIdentityAndPlainTextNeverCarriesIt() throws Exception {
        Draft draft=new Draft();draft.add(List.of(text("一")));
        Attempt a=draft.prepare(t,"一");
        assertSame(a,draft.prepare(t,"一"));
        draft.add(List.of(text("二")));
        Attempt b=draft.prepare(t,"一");
        assertNotEquals(a.uploadId,b.uploadId);
        assertNotEquals(a.requestId,b.requestId);
        assertNotEquals(b.requestId,b.uploadId);
        JSONObject plain=body(t,Receipt.pending("other",""),"纯文字");
        assertFalse(plain.has("uploadId"));
        assertFalse(plain.has("attachments"));
        assertThrows(IllegalStateException.class,()->b.upload(t,c->{JSONObject r=success(c);r.remove("uploadId");return r;},x->{}));
    }
    @Test public void draftsAreLocalToOriginalProjectAndOldResultCannotClearNewSelection() throws Exception {
        RemoteConversationState s=new RemoteConversationState();
        s.switchHost(t.hostId);
        s.choose(t);
        s.materials(t).add(List.of(text("项目一")));
        s.choose(other);
        assertEquals(0,s.materials(other).count());
        s.materials(other).add(List.of(text("项目二")));
        s.materials(t).clear();
        assertEquals(1,s.materials(other).count());
        s.close();
        assertEquals(1,s.materials(other).count());
        s.dispose();
        assertEquals(0,cache.getRoot().list().length);
    }
}
