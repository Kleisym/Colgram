package org.colgram.core;

import java.util.Collections;
import java.util.List;

/** Pure-JVM verification tests for CG79 (Qwen3.5-4B, always-on date prompt, XML+JSON tool calls). */
public class ColgramCg79Koliti4bTest {

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    public static void main(String[] args) {
        testCatalogV4();
        testDateAlwaysPrependedAndCleanSystemPrompt();
        testXmlAndJsonToolCalls();
        System.out.println("ColgramCg79Koliti4bTest: PASS");
    }

    private static void testCatalogV4() {
        ColgramAiModels.ModelSpec core = ColgramAiModels.KOLITI_CORE;
        assertTrue("koliti-core-v3.gguf".equals(core.downloadAssetName), "core asset name");
        assertTrue("koliti-vision-v3.gguf".equals(core.mmprojDownloadAssetName), "vision asset name");
        assertTrue(core.approxModelBytes == 1_214_873_856L, "core exact size");
        assertTrue(core.approxMmprojBytes == 233_624_736L, "vision exact size");
        assertTrue("koliti-pro-v3.gguf".equals(ColgramAiModels.KOLITI_PRO.downloadAssetName), "pro asset name");
        assertTrue(ColgramAiModels.KOLITI_PRO.approxModelBytes == 1_466_687_744L, "pro exact size");
        assertTrue(ColgramAiModelManager.EMBEDDED_CORE_REVISION == 5, "embedded core revision == 5");
    }

    private static void testDateAlwaysPrependedAndCleanSystemPrompt() {
        String baseSys = ColgramAiContextEngine.buildSystemPrompt(
                ColgramAiContextEngine.AssistantMode.CHAT, false, false, false);
        assertTrue(!baseSys.contains("Приветствую, коллега!"), "no negative priming in base system prompt");
        assertTrue(!baseSys.contains("Привет! Чем помочь?"), "no canned greeting example in base system prompt");
        assertTrue(baseSys.length() <= 720, "unified KV-reuse base system prompt length <= 720, got: " + baseSys.length());

        String sys = ColgramAiContextEngine.buildSystemPrompt(
                ColgramAiContextEngine.AssistantMode.AUTO, false, false, true);
        assertTrue(!sys.contains("Приветствую, коллега!"), "no negative priming in tool system prompt");
        assertTrue(!sys.contains("Привет! Чем помочь?"), "no canned greeting example in system prompt");
        assertTrue(sys.contains("<tools>"), "native <tools> guide present");
        assertTrue(sys.contains("GET_DATETIME()"), "GET_DATETIME in tool guide");

        String barePrompt = ColgramAiContextEngine.buildUserPrompt(
                "ку", "", "", "", "", "", "", "", 0, false, Collections.emptyList());
        assertTrue(!barePrompt.startsWith("[Текущая дата и время: "),
                "CG86 omits date header on bare greeting without context");
        String userPrompt = ColgramAiContextEngine.buildUserPrompt(
                "какая сегодня дата?", "", "", "", "", "", "", "", 0, false, Collections.emptyList());
        assertTrue(userPrompt.startsWith("[Текущая дата и время: "),
                "date prepended on temporal query");
        assertTrue(userPrompt.contains("2026") || userPrompt.contains("2027") || userPrompt.contains("г."),
                "contains real year marker");
    }

    private static void testXmlAndJsonToolCalls() {
        String xml = "Секунду.\n<tool_call><function=WEB_SEARCH><parameter=query>курс TON</parameter></function></tool_call>";
        List<String> xmlActs = ColgramAiAgentTools.extractToolActions(xml);
        assertTrue(xmlActs.size() == 1 && "WEB_SEARCH:курс TON".equals(xmlActs.get(0)), "XML tool call parse");
        assertTrue("Секунду.".equals(ColgramAiAgentTools.stripToolTags(xml)), "XML stripToolTags");

        String json = "Проверяю.\n<tool_call>{\"name\":\"SEND_TO_CHAT\",\"arguments\":{\"target\":\"Избранное\",\"text\":\"привет\"}}</tool_call>";
        List<String> jsonActs = ColgramAiAgentTools.extractToolActions(json);
        assertTrue(jsonActs.size() == 1 && "SEND_TO_CHAT:Избранное|привет".equals(jsonActs.get(0)), "JSON tool call parse");
        assertTrue("Проверяю.".equals(ColgramAiAgentTools.stripToolTags(json)), "JSON stripToolTags");

        String dt = "<tool_call>{\"name\":\"GET_DATETIME\",\"arguments\":{}}</tool_call>";
        List<String> dtActs = ColgramAiAgentTools.extractToolActions(dt);
        assertTrue(dtActs.size() == 1 && "GET_DATETIME".equals(dtActs.get(0)), "GET_DATETIME parse");
        assertTrue(ColgramAiAgentTools.isQueryToolAction("GET_DATETIME"), "GET_DATETIME is query tool");

        String kwargs = "<tool_call><function=WEB_SEARCH>(query=\"курс TON\")</function></tool_call>";
        List<String> kwActs = ColgramAiAgentTools.extractToolActions(kwargs);
        assertTrue(kwActs.size() == 1 && "WEB_SEARCH:курс TON".equals(kwActs.get(0)), "kwargs fallback parse");

        String placeholder = "<tool_call><function=SEND_TO_CHAT>(target, text)</function></tool_call>";
        List<String> phActs = ColgramAiAgentTools.extractToolActions(placeholder);
        assertTrue(phActs.isEmpty(), "bare placeholder rejected");
    }
}
