package cn.tianlong.tlobject.aiagent.provider.claude;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.aiagent.TLConversationHistory;
import cn.tianlong.tlobject.aiagent.TLToolCall;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Claude tool_result 合并自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-05 实际 400）：Anthropic 要求 assistant 的每个 tool_use 都在
 * 紧随其后的**同一条** user 消息里有 tool_result；旧实现每个 tool 消息各自一条 user，
 * 并行多工具时报 "tool_use ids were found without tool_result blocks immediately after"。
 *
 * <p>失败退出码 1。
 */
public class TLClaudeToolResultGroupingSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        TestProvider p = new TestProvider();
        p.setDefaultModel("test-model");
        p.boot();

        List<TLConversationHistory> history = new ArrayList<>();
        history.add(new TLConversationHistory(TLConversationHistory.Role.user, "并行做两件事"));
        List<TLToolCall> calls = new ArrayList<>();
        calls.add(new TLToolCall("t1", "toolA", new LinkedHashMap<>(Map.of("x", 1))));
        calls.add(new TLToolCall("t2", "toolB", new LinkedHashMap<>(Map.of("y", 2))));
        history.add(new TLConversationHistory(TLConversationHistory.Role.assistant, calls));
        history.add(new TLConversationHistory("t1", "toolA", "result-1"));
        history.add(new TLConversationHistory("t2", "toolB", "result-2"));
        history.add(new TLConversationHistory(TLConversationHistory.Role.user, "继续"));

        String body = p.buildRequestBody(new TLMsg().setParam(AI_P_SESSIONID, "s1"),
                history, null, false);
        JsonArray msgs = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("messages");

        check("消息数 = 4（两个 tool_result 合并为一条 user）", msgs.size() == 4);
        JsonObject assistant = msgs.get(1).getAsJsonObject();
        check("assistant 含 2 个 tool_use",
                "assistant".equals(assistant.get("role").getAsString())
                        && assistant.getAsJsonArray("content").size() == 2);
        JsonObject toolUser = msgs.get(2).getAsJsonObject();
        JsonArray results = toolUser.getAsJsonArray("content");
        check("tool_result 紧跟 assistant 且为同一条 user 消息",
                "user".equals(toolUser.get("role").getAsString())
                        && results.size() == 2);
        check("两条 tool_result id 完整且按序",
                results.size() == 2
                        && "t1".equals(results.get(0).getAsJsonObject()
                                .get("tool_use_id").getAsString())
                        && "t2".equals(results.get(1).getAsJsonObject()
                                .get("tool_use_id").getAsString()));
        check("后续 user 文本不被并进 tool_result 消息",
                msgs.size() == 4 && "user".equals(msgs.get(3).getAsJsonObject()
                        .get("role").getAsString())
                        && msgs.get(3).getAsJsonObject().getAsJsonArray("content")
                                .get(0).getAsJsonObject().get("text").getAsString().equals("继续"));

        // 兼容开关：旧工具历史没有 thinking 块时补空 thinking+signature（DeepSeek 需要）
        TestProvider fill = new TestProvider();
        fill.setDefaultModel("test-model");
        fill.bootFill();
        List<TLConversationHistory> oldHistory = new ArrayList<>();
        oldHistory.add(new TLConversationHistory(TLConversationHistory.Role.user, "旧问题"));
        oldHistory.add(new TLConversationHistory(TLConversationHistory.Role.assistant,
                new ArrayList<>(List.of(new TLToolCall("t9", "toolA", new LinkedHashMap<>())))));
        oldHistory.add(new TLConversationHistory("t9", "toolA", "old-result"));
        String oldBody = fill.buildRequestBody(new TLMsg().setParam(AI_P_SESSIONID, "s2"),
                oldHistory, null, false);
        JsonArray oldMsgs = JsonParser.parseString(oldBody).getAsJsonObject()
                .getAsJsonArray("messages");
        JsonArray oldContent = oldMsgs.get(1).getAsJsonObject().getAsJsonArray("content");
        check("fillMissingThinking：旧 tool_use 历史补 thinking 块且在最前",
                oldContent.size() == 2
                        && "thinking".equals(oldContent.get(0).getAsJsonObject()
                                .get("type").getAsString())
                        && !oldContent.get(0).getAsJsonObject()
                                .get("signature").getAsString().isEmpty()
                        && "tool_use".equals(oldContent.get(1).getAsJsonObject()
                                .get("type").getAsString()));

        System.out.println("[TLClaudeToolResultGroupingSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static class TestProvider extends TLClaudeProvider {
        TestProvider() { super("claudeToolResultTest"); }
        void boot() { init(); }
        void bootFill() {
            params = new java.util.HashMap<>();
            params.put("fillMissingThinking", "true");
            setModuleParams();
            init();
        }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
