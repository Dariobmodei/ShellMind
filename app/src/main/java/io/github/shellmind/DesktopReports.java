package io.github.shellmind;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.util.AtomicFile;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileNotFoundException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import static io.github.shellmind.RemoteRelayCommandPoller.ExecutionOutcome;

/** A receipt confirms that this paired installation has saved the record. It is never a read receipt. */
final class DesktopReports {
    static final String TYPE = "progress_report";
    private static final String CHANNEL = "shellmind_pc_reports";
    static final int MAX = 60;
    static final String OPEN = BuildConfig.APPLICATION_ID + ".OPEN_DESKTOP_REPORT.";
    private static String fingerprint(String... fields) {
        try {
            MessageDigest md=MessageDigest.getInstance("SHA-256");
            for(String field:fields) {
                byte[] part=field.getBytes(StandardCharsets.UTF_8);
                for(int i=24;i>=0;i-=8)md.update((byte)(part.length>>>i));
                md.update(part);
            }
            StringBuilder hex=new StringBuilder(64);
            for(byte v:md.digest())hex.append(Character.forDigit((v>>>4)&15,16)).append(Character.forDigit(v&15,16));
            return hex.toString();
        } catch(Exception impossible) { throw new IllegalStateException("无法核对本机汇报。",impossible); }
    }
    static String pair(ExoHostProfileStore.HostProfile h) {
        return fingerprint("pc",h.hostId,h.keyId.toLowerCase(java.util.Locale.ROOT),h.token,h.e2eeKey);
    }
    static String originalPair(String action) {
        if(action==null || !action.startsWith(OPEN))return "";
        String ref=action.substring(OPEN.length());
        return ref.matches("[0-9a-f]{64}[.][0-9a-f]{64}")?ref.substring(0,64):"";
    }
    static Report find(String action,String pair,JSONArray rows) throws Exception {
        if(pair.isEmpty() || !pair.equals(originalPair(action)))return null;
        for(int i=0;i<Math.min(MAX,rows.length());i++) {
            JSONObject row=rows.optJSONObject(i);
            if(row==null)continue;
            Report r=new Report(row,row.optLong("at"));
            if(action.equals(r.openAction(pair)))return r;
        }
        return null;
    }
    static final class Report {
        final String id, title, text, hostId, session, workspace;
        final long at;
        final PairedUpdate.Manifest update;
        Report(JSONObject data, long time) {
            id = field(data,"reportId",160);
            title = field(data,"title",160);
            text = field(data,"text",12000);
            hostId = field(data,"hostId",80);
            session = field(data,"sessionId",160);
            workspace = field(data,"workspaceDir",480);
            at = time;
            if(data!=null && data.has("update")) {
                try { update=PairedUpdate.Manifest.fromCard(data.optJSONObject("update")); }
                catch(IllegalStateException invalid) { throw new IllegalArgumentException("invalid_update"); }
            } else update=null;
            if (!id.matches("[A-Za-z0-9._:@-]{1,80}") || text.trim().isEmpty() || title.trim().isEmpty()) throw new IllegalArgumentException("invalid_report");
        }
        private static String field(JSONObject data, String name, int limit) {
            if (data == null || data.isNull(name)) return "";
            if (!(data.opt(name) instanceof String) || data.optString(name).length() > limit) throw new IllegalArgumentException("invalid_report");
            return data.optString(name);
        }
        JSONObject serialize() throws Exception {
            JSONObject saved=new JSONObject().put("reportId",id).put("title",title).put("text",text).put("hostId",hostId)
                    .put("sessionId",session).put("workspaceDir",workspace).put("at",at);
            if(update!=null)saved.put("update",update.card());
            return saved;
        }
        String openAction(String originalPair) {
            // The action distinguishes immutable PendingIntents. No address, message
            // content or authentication data is placed in an intent or notification tag.
            return OPEN + originalPair + "." + fingerprint(originalPair,id,title,text,hostId,session,workspace,
                    Long.toString(at),update==null?"":update.identity());
        }
        boolean matches(Report other) {
            return id.equals(other.id) && title.equals(other.title) && text.equals(other.text) && hostId.equals(other.hostId)
                    && session.equals(other.session) && workspace.equals(other.workspace)
                    && (update==null ? other.update==null : update.same(other.update));
        }
    }

    static JSONArray prepend(JSONArray old, Report r) throws Exception {
        JSONArray out = new JSONArray().put(r.serialize());
        for (int i=0; i<old.length(); i++) {
            JSONObject row = old.getJSONObject(i);
            if (r.id.equals(row.optString("reportId"))) {
                if (!r.matches(new Report(row,0))) throw new IllegalArgumentException("report_id_conflict");
                return old;
            }
            // A pending confirmation cannot be lost when the visible history rotates.
            if (out.length() < MAX || pendingOpen(row)) out.put(row);
        }
        return out;
    }
    static JSONObject receipt(Report r, boolean notified, boolean duplicate) throws Exception {
        return new JSONObject().put("reportId",r.id).put("received",true).put("stored",true)
                .put("displayed",false).put("notified",notified).put("duplicate",duplicate);
    }
    static JSONObject capabilities() throws Exception {
        return new JSONObject().put("type","mobile.capabilities").put("appVersion",BuildConfig.VERSION_NAME)
                .put("progressReport",true);
    }
    static boolean acknowledgesCapabilities(JSONObject reply) {
        return reply != null && "mobile.capabilities_ack".equals(reply.optString("type"))
                && Boolean.TRUE.equals(reply.opt("ok"));
    }
    static JSONObject openedFrame(String id) throws Exception {
        if (id == null || !id.matches("[A-Za-z0-9._:@-]{1,80}")) throw new IllegalArgumentException("invalid_report");
        return new JSONObject().put("type","mobile.report_opened").put("reportId",id);
    }
    private static boolean pendingOpen(JSONObject row) {
        return row != null && row.optLong("openedAt") > 0 && !Boolean.TRUE.equals(row.opt("openedConfirmed"));
    }
    static String status(JSONObject row) {
        if (row.optLong("openedAt") <= 0) return "手机已收";
        return pendingOpen(row) ? "已打开 · 等待电脑确认" : "已打开 · 电脑已确认";
    }
    static List<String> pending(JSONArray rows) {
        List<String> ids = new ArrayList<>();
        for (int i=0; i<rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (pendingOpen(row)) ids.add(row.optString("reportId"));
        }
        return ids;
    }
    static boolean markOpened(JSONArray rows,String id,long at) throws Exception {
        if (at <= 0 || id == null || id.isEmpty()) return false;
        for (int i=0; i<rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            if (id.equals(row.optString("reportId")) && row.optLong("openedAt") <= 0) {
                row.put("openedAt",at);
                return true;
            }
        }
        return false;
    }
    static boolean confirm(JSONArray rows,JSONObject ack) throws Exception {
        if (ack == null || !Boolean.TRUE.equals(ack.opt("ok")) || !"mobile.report_ack".equals(ack.optString("type"))
                || !(ack.opt("reportId") instanceof String) || ack.optString("reportId").isEmpty()) return false;
        for (int i=0; i<rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            if (pendingOpen(row) && ack.optString("reportId").equals(row.optString("reportId"))) {
                row.put("openedConfirmed",true);
                return true;
            }
        }
        return false;
    }
    private static AtomicFile store(Context app, ExoHostProfileStore.HostProfile host) {
        return new AtomicFile(new File(app.getNoBackupFilesDir(),"desktop-reports-"+pair(host)+".json"));
    }
    static synchronized JSONArray read(Context app, ExoHostProfileStore.HostProfile host) throws Exception {
        try { return new JSONArray(new String(store(app,host).readFully(),StandardCharsets.UTF_8)); }
        catch (FileNotFoundException absent) {
            // Older releases keyed plain reports by host and key. Bind those records
            // to the first matching upgrade without moving them to a second pairing.
            String legacy=UUID.nameUUIDFromBytes((host.hostId+"\n"+host.keyId).getBytes(StandardCharsets.UTF_8)).toString();
            File dir=app.getNoBackupFilesDir();
            AtomicFile old=new AtomicFile(new File(dir,"desktop-reports-"+legacy+".json"));
            AtomicFile migrated=new AtomicFile(new File(dir,"desktop-reports-"+legacy+".migrated"));
            if(migrated.getBaseFile().exists())return new JSONArray();
            try {
                JSONArray rows=new JSONArray(new String(old.readFully(),StandardCharsets.UTF_8));
                for(int i=0;i<rows.length();i++)rows.getJSONObject(i).remove("update");
                persist(app,host,rows);
                FileOutputStream out=migrated.startWrite();
                try {out.write(1);migrated.finishWrite(out);}
                catch(Exception failed){migrated.failWrite(out);throw failed;}
                return rows;
            } catch(FileNotFoundException noOldFile) {return new JSONArray();}
        }
    }
    private static void persist(Context app, ExoHostProfileStore.HostProfile host, JSONArray rows) throws Exception {
        AtomicFile file = store(app,host);
        FileOutputStream out = file.startWrite();
        try {
            out.write(rows.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(out);
        } catch (Exception failure) {
            file.failWrite(out);
            throw failure;
        }
    }
    static synchronized boolean opened(Context app, ExoHostProfileStore.HostProfile host, Report report) {
        try {
            ExoHostProfileStore.HostProfile current = ExoHostProfileStore.getActiveHost(app);
            if (!host.samePair(current)) return false;
            JSONArray rows = read(app,host);
            boolean found = false;
            for (int i=0; i<rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                if (report.id.equals(row.optString("reportId")) && report.at==row.optLong("at") && report.matches(new Report(row,0))) found=true;
            }
            if (!found) return false;
            if (markOpened(rows,report.id,System.currentTimeMillis())) persist(app,host,rows);
            return true;
        } catch (Exception ignored) { return false; }
    }
    static synchronized void acknowledged(Context app,ExoHostProfileStore.HostProfile host,JSONObject ack) {
        try {
            JSONArray rows = read(app,host);
            if (confirm(rows,ack)) persist(app,host,rows);
        } catch (Exception ignored) { /* A failed write remains pending for the next authenticated connection. */ }
    }
    static synchronized ExecutionOutcome receive(Context app, String authenticatedKeyId, JSONObject data) {
        if (ConfigManager.isCleanShieldStealthActive(app) || AutoStealthGuard.isTrueStealthActive(app)) {
            return ExecutionOutcome.blocked("stealth_active");
        }
        ExoHostProfileStore.HostProfile host = ExoHostProfileStore.getActiveHost(app);
        if (host == null || !host.hasToken() || !host.hasE2ee() || !host.keyId.equalsIgnoreCase(authenticatedKeyId)) {
            return ExecutionOutcome.failure("report_source_changed");
        }
        try {
            Report report = new Report(data,System.currentTimeMillis());
            JSONArray old = read(app,host);
            JSONArray next = prepend(old,report);
            if (next == old) return ExecutionOutcome.success(receipt(report,false,true));
            persist(app,host,next);
            if (!report.matches(new Report(read(app,host).getJSONObject(0),0))) return ExecutionOutcome.failure("report_not_saved");
            return ExecutionOutcome.success(receipt(report,post(app,host,report),false));
        } catch (IllegalArgumentException invalid) {
            return ExecutionOutcome.failure("invalid_or_conflicting_report");
        } catch (Exception unavailable) {
            return ExecutionOutcome.failure("report_not_saved");
        }
    }
    static boolean notificationsEnabled(Context app) {
        try {
            NotificationManager nm=app.getSystemService(NotificationManager.class);
            if(nm==null || !nm.areNotificationsEnabled())return false;
            NotificationChannel channel=nm.getNotificationChannel(CHANNEL);
            return channel==null || channel.getImportance()!=NotificationManager.IMPORTANCE_NONE;
        } catch(Exception ignored) {return false;}
    }
    private static boolean post(Context app, ExoHostProfileStore.HostProfile host, Report report) {
        try {
            NotificationManager nm = app.getSystemService(NotificationManager.class);
            if (nm == null || !nm.areNotificationsEnabled()) return false;
            nm.createNotificationChannel(new NotificationChannel(CHANNEL,"电脑汇报",NotificationManager.IMPORTANCE_DEFAULT));
            if (nm.getNotificationChannel(CHANNEL).getImportance() == NotificationManager.IMPORTANCE_NONE) return false;
            String action=report.openAction(pair(host));
            Intent intent = new Intent(app,DesktopReportActivity.class).setAction(action)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent click = PendingIntent.getActivity(app,401, intent,PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification notice = new Notification.Builder(app,CHANNEL).setContentTitle("电脑汇报 · " + report.title)
                    .setContentText(report.text).setStyle(new Notification.BigTextStyle().bigText(report.text))
                    .setSmallIcon(android.R.drawable.ic_dialog_info).setContentIntent(click)
                    .setVisibility(Notification.VISIBILITY_SECRET).setAutoCancel(true).build();
            nm.notify("sm-pc-report-" + action.substring(action.length()-64),401,notice);
            return true;
        } catch (Exception denied) { return false; }
    }
}
