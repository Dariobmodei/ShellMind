package io.github.shellmind;

import java.io.IOException;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class RunningPackage427Test {
    @Test public void acceptOnlyOurExactSingleInstalledApp() {
        String app = BuildConfig.APPLICATION_ID, v = BuildConfig.VERSION_NAME;
        long code = BuildConfig.VERSION_CODE;
        assertTrue(RunningPackage.own(app,v,code,null));
        assertTrue(RunningPackage.own(app,v,code,new String[0]));
        assertFalse(RunningPackage.own(app,v,code,new String[]{"extra.apk"}));
        assertFalse(RunningPackage.own("another.app",v,code,null));
        assertFalse(RunningPackage.own(app,"1.0.0",code,null));
        assertFalse(RunningPackage.own(app,v,code-1,null));
    }
    @Test public void emitOnlyFivePackageFieldsAndNoPathsOrDeviceIdentifiers() throws Exception {
        String hash="1a".repeat(32);
        JSONObject report = RunningPackage.frame(hash, 8192);
        assertEquals(2,report.length());
        assertEquals("mobile.installed_package",report.getString("type"));
        JSONObject value=report.getJSONObject("package");
        assertEquals(5,value.length());
        assertEquals(BuildConfig.APPLICATION_ID,value.getString("packageName"));
        assertEquals(BuildConfig.VERSION_CODE,value.getInt("versionCode"));
        assertEquals(BuildConfig.VERSION_NAME,value.getString("versionName"));
        assertEquals(8192L,value.getLong("size"));
        assertEquals(hash,value.getString("sha256"));
    }
    @Test public void invalidSizeAndNonCanonicalDigestsAreNotReported() throws Exception {
        for (String bad:new String[]{null,"","z".repeat(64),"A".repeat(64),"5".repeat(63),"4".repeat(65)})
            try { RunningPackage.frame(bad,100); fail("invalid digest"); } catch (IOException expected) {}
        for (long size:new long[]{-1,0,268435457L})
            try { RunningPackage.frame("f".repeat(64),size); fail("invalid size"); } catch (IOException expected) {}
    }
}
