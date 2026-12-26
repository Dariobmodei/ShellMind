package io.github.shellmind;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class ReportDelivery422Test {
    private JSONObject item(String id) throws Exception {
        return new JSONObject().put("reportId",id).put("title","test").put("text","sample");
    }
    @Test public void versionBusinessFrameContainsOnlyAgreedFields() throws Exception {
        JSONObject hello=DesktopReports.capabilities();
        assertEquals(3,hello.length());
        assertEquals("mobile.capabilities",hello.getString("type"));
        assertEquals(BuildConfig.VERSION_NAME,hello.getString("appVersion"));
        assertTrue(hello.getBoolean("progressReport"));
        assertFalse(DesktopReports.acknowledgesCapabilities(hello));
        assertFalse(DesktopReports.acknowledgesCapabilities(new JSONObject().put("type","mobile.capabilities_ack").put("ok",false)));
        assertTrue(DesktopReports.acknowledgesCapabilities(new JSONObject().put("type","mobile.capabilities_ack").put("ok",true)));
    }
    @Test public void savingOrViewingAListIsNotOpeningAReport() throws Exception {
        JSONArray rows=DesktopReports.prepend(new JSONArray(),new DesktopReports.Report(item("r1"),12));
        assertEquals("手机已收",DesktopReports.status(rows.getJSONObject(0)));
        assertTrue(DesktopReports.pending(rows).isEmpty());
        assertFalse(DesktopReports.markOpened(rows,"missing",15));
        assertFalse(DesktopReports.confirm(rows,new JSONObject().put("type","mobile.report_ack").put("ok",true).put("reportId","r1")));
        assertTrue(DesktopReports.pending(rows).isEmpty());
    }
    @Test public void acknowledgementsMatchASingleManuallyOpenedReportAndPersist() throws Exception {
        JSONArray rows=new JSONArray().put(item("a")).put(item("b"));
        assertTrue(DesktopReports.markOpened(rows,"b",20));
        rows=new JSONArray(rows.toString());
        assertEquals(1,DesktopReports.pending(rows).size());
        JSONObject event=DesktopReports.openedFrame(DesktopReports.pending(rows).get(0));
        assertEquals("mobile.report_opened",event.getString("type"));
        assertEquals("b",event.getString("reportId"));
        assertEquals(2,event.length());
        JSONObject ack=new JSONObject().put("type","mobile.report_ack").put("reportId","a").put("ok",true);
        assertFalse(DesktopReports.confirm(rows,ack));
        assertFalse(DesktopReports.confirm(rows,ack.put("reportId","b").put("ok",false)));
        assertFalse(DesktopReports.confirm(rows,ack.put("ok","true")));
        assertFalse(DesktopReports.confirm(rows,ack.put("ok",true).put("type","mobile.capabilities_ack")));
        assertEquals(1,DesktopReports.pending(rows).size());
        assertTrue(DesktopReports.confirm(rows,ack.put("type","mobile.report_ack")));
        assertTrue(DesktopReports.pending(rows).isEmpty());
        assertEquals("手机已收",DesktopReports.status(rows.getJSONObject(0)));
        assertEquals("已打开 · 电脑已确认",DesktopReports.status(rows.getJSONObject(1)));
        assertFalse(DesktopReports.confirm(rows,ack));
        assertFalse(DesktopReports.markOpened(rows,"b",42));
    }
}
