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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Claude extended thinking 块回传自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P1-11）：强制开启 thinking 却丢弃 signature/redacted_thinking，
 * 构建历史从不回传 thinking 块——开了 thinking 的工具回合下一轮会被 API 拒绝；
 * budget_tokens 也未与 max_tokens 联动（要求 budget &lt; max_tokens）。
 *
 * <p>失败退出码 1。
 */
public class TLClaudeThinkingBlocksSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        TestProvider p = new TestProvider();
        p.setDefaultModel("claude-sonnet-5-5");
        p.boot();

        parseKeepsThinkingBlocks(p);
        requestEchoesThinkingBlocks(p);
        budgetClampedBelowMaxTokens(p);

        System.out.println("[TLClaudeThinkingBlocksSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    /** 非流式响应：thinking+signature / redacted_thinking 必须原样保留。 */
    static void parseKeepsThinkingBlocks(TestProvider p) {
        String json = "{\"content\":["
                + "{\"type\":\"thinking\",\"thinking\":\"plan\",\"signature\":\"sig123\"},"
                + "{\"type\":\"redacted_thinking\",\"data\":\"opaque-data\"},"
                + "{\"type\":\"text\",\"text\":\"answer\"}],"
                + "\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":1,\"output_tokens\":2}}";
        TLMsg r = p.parseResponse(json, new TLMsg());
        List<Map<String, Object>> blocks = blocksOf(r);
        check("解析保留 2 个 thinking 块", blocks != null && blocks.size() == 2);
        check("thinking 块保留 signature",
                blocks != null && blocks.size() >= 1
                        && "thinking".equals(blocks.get(0).get("type"))
                        && "sig123".equals(blocks.get(0).get("signature")));
        TLMsg maxTokens = p.parseResponse(
                "{\"content\":[],\"stop_reason\":\"max_tokens\"}", new TLMsg());
        check("非流式 max_tokens 映射 finishReason=length",
                "length".equals(maxTokens.getStringParam(AI_P_FINISH_REASON, "")));
        TLMsg toolUse = p.parseResponse(
                "{\"content\":[],\"stop_reason\":\"tool_use\"}", new TLMsg());
        check("非流式 tool_use 映射 finishReason=tool_calls",
                "tool_calls".equals(toolUse.getStringParam(AI_P_FINISH_REASON, "")));

        check("redacted_thinking 块保留 data",
                blocks != null && blocks.size() >= 2
                        && "redacted_thinking".equals(blocks.get(1).get("type"))
                        && "opaque-data".equals(blocks.get(1).get("data")));
    }

    /** 请求体：assistant 历史的 thinking 块必须排在 text/tool_use 之前原样回传。 */
    static void requestEchoesThinkingBlocks(TestProvider p) {
        Map<String, Object> tb = new LinkedHashMap<>();
        tb.put("type", "thinking");
        tb.put("thinking", "plan");
        tb.put("signature", "sig123");
        List<Map<String, Object>> blocks = new ArrayList<>();
        blocks.add(tb);
        Map<String, Object> meta = new HashMap<>();
        meta.put(AI_P_THINKINGBLOCKS, blocks);

        TLConversationHistory assistant = new TLConversationHistory(
                TLConversationHistory.Role.assistant,
                new ArrayList<>(List.of(new TLToolCall("t1", "todo",
                        new LinkedHashMap<>(Map.of("text", "x"))))));
        assistant.setMetadata(meta);
        TLConversationHistory user = new TLConversationHistory(
                TLConversationHistory.Role.user, "hi");

        String body = p.buildRequestBody(msg(false), List.of(user, assistant), null, false);
        JsonObject b = JsonParser.parseString(body).getAsJsonObject();
        JsonArray msgs = b.getAsJsonArray("messages");
        JsonObject asst = msgs.get(msgs.size() - 1).getAsJsonObject();
        JsonArray content = asst.getAsJsonArray("content");
        check("assistant content 含回传的 thinking 块",
                content.size() >= 2
                        && "thinking".equals(content.get(0).getAsJsonObject().get("type").getAsString())
                        && "sig123".equals(content.get(0).getAsJsonObject().get("signature").getAsString()));
        check("thinking 块排在 tool_use 之前",
                content.size() >= 2
                        && "tool_use".equals(content.get(1).getAsJsonObject().get("type").getAsString()));
    }

    /** budget_tokens 必须小于 max_tokens（Anthropic 硬约束）。 */
    static void budgetClampedBelowMaxTokens(TestProvider p) {
        TLMsg m = new TLMsg()
                .setParam(AI_P_MODEL, "claude-opus-5-5")   // 含 opus → 强制 thinking
                .setParam(AI_P_MAXTOKENS, 1024)
                .setParam(AI_P_THINKING_BUDGET, 4000);
        String body = p.buildRequestBody(m, List.of(
                new TLConversationHistory(TLConversationHistory.Role.user, "hi")), null, false);
        JsonObject b = JsonParser.parseString(body).getAsJsonObject();
        int budget = b.getAsJsonObject("thinking").get("budget_tokens").getAsInt();
        int maxTokens = b.get("max_tokens").getAsInt();
        // M-M4：Anthropic 硬约束 budget_tokens >= 1024 且 < max_tokens——max_tokens 过小时自动抬升
        check("M-M4 budget_tokens 保持 >=1024 且 < max_tokens（budget=" + budget + " max_tokens=" + maxTokens + "）",
                budget >= 1024 && maxTokens >= budget + 1);
    }

    static TLMsg msg(boolean stream) {
        return new TLMsg().setParam(AI_P_SESSIONID, "s1");
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> blocksOf(TLMsg r) {
        Object v = r.getParam(AI_P_THINKINGBLOCKS);
        return v instanceof List ? (List<Map<String, Object>>) v : null;
    }

    static class TestProvider extends TLClaudeProvider {
        TestProvider() { super("claudeThinkingTest"); }
        void boot() { init(); }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
