package io.github.shellmind;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;
import static io.github.shellmind.RemoteRelayCommandPoller.*;

/**
 * 同名物理电脑无损合并去重单元测试（纯 JVM）：
 * 验证旧迁移记录、局域网重复配对与 E2EE 新记录自动合并为唯一条目，
 * 同时确保两台拥有不同加密密钥与不同端点的真实同名设备绝不被误合并。
 */
public class ExoHostProfileStoreDedupTest {

    @Test
    public void mergesLegacyUnencryptedHostWithE2eeHostOfSameNameAndPreservesEndpoints() {
        ExoHostProfileStore.HostProfile legacy = new ExoHostProfileStore.HostProfile(
                "legacy-default",
                "DEMO-LAPTOP",
                "",
                Collections.singletonList("http://192.168.1.10:18956"),
                Collections.emptyList(),
                "old_token",
                "",
                "",
                "auto"
        );
        String validKey1 = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=";
        String validKid1 = "a1b2c3d4";
        ExoHostProfileStore.HostProfile modern = new ExoHostProfileStore.HostProfile(
                "exo-real-001",
                "DEMO-LAPTOP",
                "",
                Collections.singletonList("http://192.168.1.20:18956"),
                Collections.singletonList("http://203.0.113.10:18957"),
                "new_token",
                validKey1,
                validKid1,
                "antigravity",
                "Antigravity",
                ExoHostProfileStore.CHANNEL_REMOTE,
                1700000000000L,
                "http://203.0.113.10:18957"
        );

        assertTrue(ExoHostProfileStore.isSamePhysicalHost(legacy, modern));
        ExoHostProfileStore.DedupeResult res = ExoHostProfileStore.deduplicateHosts(
                Arrays.asList(legacy, modern), "legacy-default");

        assertTrue(res.changed);
        assertEquals(1, res.hosts.size());
        ExoHostProfileStore.HostProfile merged = res.hosts.get(0);
        assertEquals("exo-real-001", merged.hostId);
        assertEquals("exo-real-001", res.resolvedActiveHostId);
        assertEquals("new_token", merged.token);
        assertTrue(merged.hasE2ee());
        assertEquals("http://203.0.113.10:18957", merged.customFrpUrl);
        assertTrue(merged.lanUrls.contains("http://192.168.1.10:18956"));
        assertTrue(merged.lanUrls.contains("http://192.168.1.20:18956"));
    }

    @Test
    public void keepsTwoDistinctHostsWithDifferentKeysAndEndpointsSeparate() {
        String validKeyA = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=";
        String validKeyB = "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8=";
        ExoHostProfileStore.HostProfile hostA = new ExoHostProfileStore.HostProfile(
                "exo-host-a",
                "WORKSTATION",
                "",
                Collections.singletonList("http://192.168.1.50:18956"),
                Collections.emptyList(),
                "tok-a",
                validKeyA,
                "11112222",
                "auto"
        );
        ExoHostProfileStore.HostProfile hostB = new ExoHostProfileStore.HostProfile(
                "exo-host-b",
                "WORKSTATION",
                "",
                Collections.singletonList("http://10.0.0.8:18956"),
                Collections.emptyList(),
                "tok-b",
                validKeyB,
                "55556666",
                "auto"
        );

        assertFalse(ExoHostProfileStore.isSamePhysicalHost(hostA, hostB));
        ExoHostProfileStore.DedupeResult res = ExoHostProfileStore.deduplicateHosts(
                Arrays.asList(hostA, hostB), "exo-host-a");
        assertFalse(res.changed);
        assertEquals(2, res.hosts.size());
    }

    @Test
    public void channelDisplayLabelUsesPlainChinese() {
        ExoHostProfileStore.HostProfile p = new ExoHostProfileStore.HostProfile(
                "exo-1", "MyPC", "", Collections.emptyList(),
                Collections.singletonList("http://1.2.3.4:18957"),
                "tok", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", "k1",
                "auto", "自动分派", ExoHostProfileStore.CHANNEL_REMOTE, 123L, "http://1.2.3.4:18957");
        assertEquals("远程已连", p.channelDisplayLabel());
        assertFalse(p.channelDisplayLabel().toLowerCase().contains("frp"));
    }

    private static ExoHostProfileStore.HostProfile workstation(String id, String token, String key, String keyId) {
        return new ExoHostProfileStore.HostProfile(id, "实验电脑", "",
                Collections.emptyList(), Collections.singletonList("http://192.0.2.7:11000"),
                token, key, keyId, "auto");
    }
    @Test public void sharedNameAndRemoteEndpointDoNotMergeDistinctPairings() {
        var a=workstation("pair-A","local-A","AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=","11112222");
        var b=workstation("pair-B","local-B","ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8=","33334444");
        assertTrue(a.hasE2ee() && b.hasE2ee());
        assertFalse(ExoHostProfileStore.isSamePhysicalHost(a,b));
        assertFalse(a.samePair(b));
        assertTrue(a.samePair(a));
        assertNotEquals(a.identityLabel(),b.identityLabel());
        assertTrue(a.identityLabel().contains(a.hostName));
        assertFalse(a.identityLabel().contains(a.token));
        assertFalse(a.identityLabel().contains(a.keyId));
        for(String active:Arrays.asList("pair-A","pair-B")) {
            var saved=ExoHostProfileStore.deduplicateHosts(Arrays.asList(a,b),active);
            assertFalse(saved.changed);
            assertEquals(2,saved.hosts.size());
            assertEquals("local-A",saved.hosts.get(0).token);
            assertEquals("local-B",saved.hosts.get(1).token);
            assertEquals(active,saved.resolvedActiveHostId);
        }
    }
    @Test public void aRepeatedPairingStillMergesAndKeepsCurrentDevice() {
        var a=workstation("pair-A","local-A","AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=","11112222");
        var duplicate=workstation("pair-other","local-A",a.e2eeKey,a.keyId);
        var saved=ExoHostProfileStore.deduplicateHosts(Arrays.asList(a,duplicate),a.hostId);
        assertTrue(saved.changed);
        assertEquals(1,saved.hosts.size());
        assertEquals(a.hostId,saved.resolvedActiveHostId);
    }

    @Test public void sameReportNumberDoesNotReplayAcrossComputersOrLegacyInbox() {
        var one=workstation("pair-A","tok-A","AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=","11112222");
        var two=workstation("pair-B","tok-B","ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8=","33334444");
        assertNotEquals(PairedJournal.fileName(one),PairedJournal.fileName(two));
        var shared=new InMemoryCommandJournalStore();
        var a=new PairedJournal(new InMemoryCommandJournalStore(),shared);
        var b=new PairedJournal(new InMemoryCommandJournalStore(),shared);
        var report=new CommandJournalEntry("same-id","progress_report",JOURNAL_STATE_TERMINAL_PENDING,
                true,new org.json.JSONObject(),"",false,"ok",1L,1L);
        shared.put(report);
        assertNull(a.get("same-id"));
        assertNull(b.get("same-id"));
        a.put(report);
        assertSame(report,a.get("same-id"));
        assertNull(b.get("same-id"));
        assertEquals(1,a.listPendingReports().size());
        assertTrue(b.listPendingReports().isEmpty());
        shared.put(new CommandJournalEntry("legacy","other",JOURNAL_STATE_TERMINAL_PENDING,
                true,new org.json.JSONObject(),"old",false,"ok",2L,2L));
        assertFalse(a.get("legacy").ok);
        assertEquals(JOURNAL_STATE_IN_PROGRESS,a.get("legacy").state);
        assertNull(a.get("legacy").result);
        assertTrue(b.listPendingReports().isEmpty());
    }
}
