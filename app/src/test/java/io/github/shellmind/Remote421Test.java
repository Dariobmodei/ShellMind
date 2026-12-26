package io.github.shellmind;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static io.github.shellmind.RemoteCodexChat.*;
import static org.junit.Assert.*;

public class Remote421Test {
    private Target a = new Target("codex","one","C:/p","A");
    private Target b = new Target("codex","one","C:/q","B");
    private Target c = new Target("antigravity","one","C:/p","C");
    private JSONObject json(Target t) throws Exception {
        return new JSONObject().put("id",t.session).put("hostId",t.hostId).put("sessionId",t.session)
                .put("workspaceDir",t.workspace).put("title",t.title);
    }
    @Test public void listFiltersHostAndRejectsStaleEntries() throws Exception {
        JSONObject payload = new JSONObject().put("hostId","codex").put("sessions",new JSONArray()
                .put(json(a)).put(json(b)).put(json(c)).put(json(a))
                .put(json(a).put("workspaceDir","")).put(json(a).put("source","host_state").put("workspaceDir","C:/x")));
        List<Target> rows = targets(payload,"codex");
        assertEquals(3,rows.size());
        assertTrue(rows.get(2).ready());
        assertEquals("", historyBody(rows.get(2),"").getString("workspaceDir"));
        assertFalse(new Target("codex", "", "C:/p", "NoSid").ready());
        assertFalse(new Target("codex", "ws:1", "C:/p", "Ws").ready());
        try { historyBody(new Target("codex", "ws:1", "", "Ws"), ""); fail(); } catch(IllegalStateException expected) {}
        try { targets(payload,"antigravity");fail(); }catch(IllegalStateException expected){}
    }
    @Test public void staleRepliesAndDraftsStayInTheirOwnHostAndProject() {
        RemoteConversationState state = new RemoteConversationState();
        state.switchHost("codex");
        int first = state.choose(a);
        state.edit("alpha");
        assertTrue(state.submit(a));
        assertFalse(state.submit(a));
        state.choose(b);
        state.edit("beta");
        assertFalse(state.accepts(first,a));
        assertTrue(state.selected(b));
        state.switchHost("antigravity");
        assertNull(state.current);
        state.choose(c);
        state.edit("gamma");
        state.returned(a,"alpha","arrived",false);
        assertEquals("",state.update(c));
        assertEquals("alpha",state.draft(a));
        assertEquals("beta",state.draft(b));
        assertEquals("gamma",state.draft(c));
        state.switchHost("codex");
        state.choose(a);
        assertFalse(state.accepts(first,a));
        assertEquals("arrived",state.update(a));
        assertFalse(state.busy(a));
        assertTrue(state.submit(a));
        state.returned(a,"alpha","accepted",true);
        assertEquals("",state.draft(a));
        assertEquals("beta",state.draft(b));
        state.close();
        assertFalse(state.accepts(state.revision(),a));
    }
    @Test public void nonCodexSendCannotChangeTargetOrFakeReply() throws Exception {
        Receipt route=Receipt.pending("req","");
        JSONObject req=body(c,route,"message");
        assertEquals("antigravity",req.getString("targetHostId"));
        assertTrue(req.getBoolean("autoActivateIdle"));
        assertEquals("existing",req.getString("mode"));
        JSONObject queued=json(c).put("ok",true).put("requestId","req").put("deliveryStatus","queued_for_hook_inject")
                .put("reply","not a real reply").put("deliveryId","abc");
        assertFalse(relayReceipt(c,route,queued).contains("not a real reply"));
        for(String k:new String[]{"hostId","sessionId","workspaceDir","requestId"}) {
            try {relayReceipt(c,route,new JSONObject(queued.toString()).put(k,"other"));fail(k);}
            catch(IllegalStateException expected){}
        }
        try {body(c,route,null);fail();}catch(IllegalStateException expected){}
    }
    @Test public void reportsAreScopedAndDoNotClaimHumanRead() throws Exception {
        JSONObject data=new JSONObject().put("reportId","r").put("title","Synthetic").put("text","stored");
        DesktopReports.Report report = new DesktopReports.Report(data,10);
        JSONArray saved=DesktopReports.prepend(new JSONArray(),report);
        assertSame(saved,DesktopReports.prepend(saved,report));
        try {DesktopReports.prepend(saved,new DesktopReports.Report(data.put("text","conflict"),11));fail();}
        catch(IllegalArgumentException expected){}
        JSONObject result=DesktopReports.receipt(report,false,false);
        assertTrue(result.getBoolean("received"));
        assertTrue(result.getBoolean("stored"));
        assertFalse(result.getBoolean("displayed"));
        assertFalse(result.getBoolean("notified"));
        assertFalse(result.has("readConfirmed"));
        assertFalse(result.has("text"));
    }
    @Test public void chunkValidationRejectsChangedHashOffsetAndLength() throws Exception {
        JSONObject m=new JSONObject().put("ok",true).put("packageName",BuildConfig.APPLICATION_ID)
                .put("versionName","9.9.0").put("versionCode",99).put("sha256",String.format("%064x",1)).put("size",6);
        PairedUpdate.Manifest info=new PairedUpdate.Manifest(m);
        assertTrue(info.newer());
        assertFalse(new PairedUpdate.Manifest(m.put("versionCode",BuildConfig.VERSION_CODE)).newer());
        try {new PairedUpdate.Manifest(m.put("packageName","other"));fail();}catch(IllegalStateException expected){}
        JSONObject chunk=new JSONObject().put("ok",true).put("offset",0).put("sha256",info.digest).put("dataB64","AQID");
        assertArrayEquals(new byte[]{1,2,3},PairedUpdate.chunk(info,0,3,chunk));
        try {PairedUpdate.chunk(info,1,3,chunk);fail();}catch(IllegalStateException expected){}
        try {PairedUpdate.chunk(info,0,4,chunk);fail();}catch(IllegalStateException expected){}
        try {PairedUpdate.chunk(info,0,3,chunk.put("sha256","different"));fail();}catch(IllegalStateException expected){}
    }
    @Test public void downloadResumesAtValidatedBoundaryAndCleansChangedBytes() throws Exception {
        File root=Files.createTempDirectory("sm-update").toFile();
        File source=new File(root,"source");
        byte[] bytes=new byte[PairedUpdate.BLOCK+16];
        for(int i=0;i<bytes.length;i++)bytes[i]=(byte)(i*31);
        Files.write(source.toPath(),bytes);
        String digest=AppSelfUpdater.computeFileSha256Hex(source);
        JSONObject meta=new JSONObject().put("ok",true).put("packageName",BuildConfig.APPLICATION_ID)
                .put("versionName","9.9.0").put("versionCode",99).put("sha256",digest).put("size",bytes.length);
        PairedUpdate.Manifest manifest=new PairedUpdate.Manifest(meta);
        AtomicInteger calls=new AtomicInteger();
        PairedUpdate.Transport transport=body -> {
            int off=body.getInt("offset"), len=body.getInt("length");
            assertEquals(digest,body.getString("sha256"));
            int call=calls.incrementAndGet();
            if(call==2) throw new java.io.IOException("interrupted");
            if(call==3) assertEquals(PairedUpdate.BLOCK,off);
            return new JSONObject().put("ok",true).put("sha256",digest).put("offset",off)
                    .put("dataB64",Base64.getEncoder().encodeToString(Arrays.copyOfRange(bytes,off,off+len)));
        };
        try {PairedUpdate.download(root,manifest,transport,progress->{});fail();}catch(java.io.IOException expected){}
        File apk=PairedUpdate.download(root,manifest,transport,progress->{});
        assertArrayEquals(bytes,Files.readAllBytes(apk.toPath()));
        assertEquals(3,calls.get());
        assertTrue(apk.delete());
        bytes[1]++;
        try {PairedUpdate.download(root,manifest,transport,progress->{});fail();}catch(IllegalStateException expected){}
        assertFalse(apk.exists());
        assertFalse(new File(root,"paired-"+digest+".part").exists());
        assertTrue(source.delete());
        assertTrue(root.delete());
    }
}
