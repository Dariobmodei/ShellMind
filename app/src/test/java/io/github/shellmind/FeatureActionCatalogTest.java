package io.github.shellmind;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

/**
 * 本机功能直达目录单元测试（纯 JVM，零 API Key）：
 * 验证抽屉搜索与聊天框自然语言短指令直达所有高频与低频入口（含电脑汇报、项目群聊、检查更新、原会话回信），同时不误拦普通长对话。
 */
public class FeatureActionCatalogTest {

    @Test
    public void drawerSearchFindsCoreAndAdvancedActions() {
        List<FeatureActionCatalog.ActionEntry> keyHits = FeatureActionCatalog.searchForDrawer("密钥", 4);
        assertFalse(keyHits.isEmpty());
        assertEquals(FeatureActionCatalog.ACTION_MODEL_KEY, keyHits.get(0).id);

        List<FeatureActionCatalog.ActionEntry> relayHits = FeatureActionCatalog.searchForDrawer("中转", 4);
        assertFalse(relayHits.isEmpty());
        assertEquals(FeatureActionCatalog.ACTION_REMOTE_RELAY, relayHits.get(0).id);

        List<FeatureActionCatalog.ActionEntry> fileHits = FeatureActionCatalog.searchForDrawer("pdf", 4);
        assertFalse(fileHits.isEmpty());
        assertEquals(FeatureActionCatalog.ACTION_PC_FILES, fileHits.get(0).id);

        List<FeatureActionCatalog.ActionEntry> ocrHits = FeatureActionCatalog.searchForDrawer("识字", 4);
        assertFalse(ocrHits.isEmpty());
        assertEquals(FeatureActionCatalog.ACTION_OFFLINE_OCR, ocrHits.get(0).id);

        List<FeatureActionCatalog.ActionEntry> reportHits = FeatureActionCatalog.searchForDrawer("电脑汇报", 4);
        assertFalse(reportHits.isEmpty());
        assertEquals(FeatureActionCatalog.ACTION_DESKTOP_REPORTS, reportHits.get(0).id);

        List<FeatureActionCatalog.ActionEntry> roomHits = FeatureActionCatalog.searchForDrawer("项目群聊", 4);
        assertFalse(roomHits.isEmpty());
        assertEquals(FeatureActionCatalog.ACTION_PROJECT_ROOM, roomHits.get(0).id);

        List<FeatureActionCatalog.ActionEntry> updateHits = FeatureActionCatalog.searchForDrawer("更新", 4);
        assertFalse(updateHits.isEmpty());
        assertEquals(FeatureActionCatalog.ACTION_APP_UPDATE, updateHits.get(0).id);

        List<FeatureActionCatalog.ActionEntry> replyHits = FeatureActionCatalog.searchForDrawer("回信", 4);
        assertFalse(replyHits.isEmpty());
        assertEquals(FeatureActionCatalog.ACTION_TURN_REPLIES, replyHits.get(0).id);
    }

    @Test
    public void directIntentMatchesShortFeatureQueriesWithoutHijackingNormalChats() {
        assertEquals(FeatureActionCatalog.ACTION_MODEL_KEY,
                FeatureActionCatalog.matchDirectIntent("我要填 DeepSeek 密钥").id);
        assertEquals(FeatureActionCatalog.ACTION_PAIR_PC,
                FeatureActionCatalog.matchDirectIntent("怎么连电脑？").id);
        assertEquals(FeatureActionCatalog.ACTION_DESKTOP_REPORTS,
                FeatureActionCatalog.matchDirectIntent("打开电脑汇报").id);
        assertEquals(FeatureActionCatalog.ACTION_PROJECT_ROOM,
                FeatureActionCatalog.matchDirectIntent("打开项目群聊").id);
        assertEquals(FeatureActionCatalog.ACTION_APP_UPDATE,
                FeatureActionCatalog.matchDirectIntent("检查更新").id);
        assertEquals(FeatureActionCatalog.ACTION_TURN_REPLIES,
                FeatureActionCatalog.matchDirectIntent("查看回信").id);
        assertEquals(FeatureActionCatalog.ACTION_PC_FILES,
                FeatureActionCatalog.matchDirectIntent("打开电脑文件").id);
        assertEquals(FeatureActionCatalog.ACTION_PC_CONTROL,
                FeatureActionCatalog.matchDirectIntent("帮我撤回电脑改动").id);
        assertEquals(FeatureActionCatalog.ACTION_REMOTE_RELAY,
                FeatureActionCatalog.matchDirectIntent("怎么配公网中转").id);
        assertEquals(FeatureActionCatalog.ACTION_OFFLINE_OCR,
                FeatureActionCatalog.matchDirectIntent("拍照识字").id);

        // 普通长对话绝对不能被误拦
        assertNull(FeatureActionCatalog.matchDirectIntent(
                "请帮我分析一下今天这篇论文实验部分的数据波动原因，并顺便给三点修改建议"));
        assertNull(FeatureActionCatalog.matchDirectIntent("今天晚饭吃什么好呢"));
    }
}
