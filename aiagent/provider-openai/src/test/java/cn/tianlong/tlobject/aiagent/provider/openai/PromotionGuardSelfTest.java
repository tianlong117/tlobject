package cn.tianlong.tlobject.aiagent.provider.openai;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.aiagent.TLConversationHistory;
import cn.tianlong.tlobject.aiagent.TLToolCall;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.util.ArrayList;
import java.util.List;

/**
 * "空正文把 reasoning 提升为正文" 守卫自测（runnable main，无 JUnit——与仓库自测惯例一致）。
 *
 * <p>背景：该兜底（f9cbc75 引入）原意是救"答案全在 reasoning 里"（模型正常收尾 stop、正文为空）。
 * 但被两种情形滥用，把英文思考当正文入库并污染历史/下游聚合（写诗、汉堡披萨多轮实测）：
 * <ul>
 *   <li>工具回合：载荷在 tool_calls，正文为空是常态（该模型 tool 回合 content 恒为空），推理只是独白；</li>
 *   <li>截断回合：finish_reason=length，推理吃光预算，独白不是答案。</li>
 * </ul>
 * 判定：正文空 + 确有推理 + 非工具回合 + 非截断 才提升。
 *
 * <p>运行：java -cp "provider-openai/target/classes;...;gson.jar;okhttp.jar;okio.jar" \
 *      cn.tianlong.tlobject.aiagent.provider.openai.PromotionGuardSelfTest
 * 失败以退出码 1 结束（可直接接进脚本）。
 */
public class PromotionGuardSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        // ================= 非流式 parseResponse =================
        TestProvider p = new TestProvider();

        TLMsg r1 = p.parseResponse(json("", "let me think about the tools", toolCalls(), "tool_calls"), new TLMsg());
        check("parseResponse 工具回合：推理不塞正文（正文留空）",
                isEmpty(r1.getStringParam(AI_P_RESPONSE, "")));

        TLMsg r2 = p.parseResponse(json("", "I ran out of budget…", null, "length"), new TLMsg());
        check("parseResponse 截断回合：推理不塞正文（正文留空）",
                isEmpty(r2.getStringParam(AI_P_RESPONSE, "")));

        TLMsg r3 = p.parseResponse(json("", "the answer is 42", null, "stop"), new TLMsg());
        check("parseResponse 正常收尾：保留原兜底（答案在推理里 → 提升）",
                "the answer is 42".equals(r3.getStringParam(AI_P_RESPONSE, "")));

        // ================= 出站 reasoning_content 回传（DeepSeek thinking 模式） =================
        TLMsg reqMsg = new TLMsg().setParam(AI_P_REASONING_MODE, "off");
        List<TLConversationHistory> withReasoning = new ArrayList<>();
        withReasoning.add(new TLConversationHistory(TLConversationHistory.Role.user, "hi"));
        TLConversationHistory asst = new TLConversationHistory(
                TLConversationHistory.Role.assistant, "answer");
        asst.setReasoningContent("think-token");
        withReasoning.add(asst);
        String reqBody = p.buildRequestBody(reqMsg, withReasoning, null, false);
        check("出站 assistant 带回 reasoning_content",
                reqBody.contains("\"reasoning_content\":\"think-token\""));

        List<TLConversationHistory> noReasoning = new ArrayList<>();
        noReasoning.add(new TLConversationHistory(TLConversationHistory.Role.user, "hi"));
        noReasoning.add(new TLConversationHistory(TLConversationHistory.Role.assistant, "answer"));
        String reqBody2 = p.buildRequestBody(reqMsg, noReasoning, null, false);
        check("无推理的 assistant 不带 reasoning_content",
                !reqBody2.contains("reasoning_content"));

        // 配置开关 echoReasoningContent=false：不接受该字段的网关/非思考模型可关闭回传
        TestProvider pNoEcho = new TestProvider();
        pNoEcho.configure("echoReasoningContent", "false");
        String reqBodyNoEcho = pNoEcho.buildRequestBody(reqMsg, withReasoning, null, false);
        check("echoReasoningContent=false 时不回传 reasoning_content",
                !reqBodyNoEcho.contains("reasoning_content"));

        // #5（分析 1225-1）：OpenAI 流式回合累计缓存统计并回填 totals
        TestProvider sc = new TestProvider();
        sc.feedStream(sse(
                "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"}}]}",
                "{\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,"
                        + "\"total_tokens\":15,\"prompt_cache_hit_tokens\":8,"
                        + "\"prompt_cache_miss_tokens\":2,\"cache_creation_input_tokens\":1}}",
                finishChunk("stop")));
        TLMsg doneCache = sc.lastDone();
        check("流式 done 回填 cacheHitTokensTotal=8",
                doneCache.getLongParam(AI_P_CACHEHITTOKENS_TOTAL, -1L) == 8L);
        check("流式 done 回填 cacheMissTokensTotal=2",
                doneCache.getLongParam(AI_P_CACHEMISSTOKENS_TOTAL, -1L) == 2L);
        check("流式 done 回填 cacheCreationTokensTotal=1",
                doneCache.getLongParam(AI_P_CACHECREATIONTOKENS_TOTAL, -1L) == 1L);
        long[] sessionStats = sc.getSessionCacheStats("selfTestSession");
        check("流式缓存统计已累计到会话级",
                sessionStats[0] == 1L && sessionStats[1] == 8L && sessionStats[2] == 2L);

        // ================= 流式 StreamCallback（done 事件） =================
        TestProvider s1 = new TestProvider();
        s1.feedStream(sse(deltaReasoning("let me think about the tools"),
                deltaToolCall("c1", "f", "{}"), finishChunk("tool_calls")));
        check("流式 工具回合：done 正文为空（不提升）",
                isEmpty(s1.lastDone().getStringParam(AI_P_RESPONSE, "")));
        check("流式 工具回合：done 仍带 toolCalls",
                "c1".equals(firstToolCallId(s1.lastDone())));

        TestProvider s2 = new TestProvider();
        s2.feedStream(sse(deltaReasoning("I ran out of budget…"), finishChunk("length")));
        TLMsg done2 = s2.lastDone();
        check("流式 截断回合：done 正文为空（不提升）",
                isEmpty(done2.getStringParam(AI_P_RESPONSE, "")));
        check("流式 截断回合：done 带 finish_reason=length（供上层如实告知）",
                "length".equals(done2.getStringParam(AI_P_FINISH_REASON, "")));

        TestProvider s3 = new TestProvider();
        s3.feedStream(sse(deltaReasoning("the answer is 42"), finishChunk("stop")));
        check("流式 正常收尾：保留原兜底（提升）",
                "the answer is 42".equals(s3.lastDone().getStringParam(AI_P_RESPONSE, "")));

        // ================= 截断的 tool_calls：参数不完整必须标记 =================
        // 背景：max_tokens=4096 时模型把整段译文塞进工具参数，arguments JSON 被截断；
        // 旧行为是解析失败后静默当空参数，agent 照常执行 → 8 轮 missing userMessage 白烧。
        TestProvider pTrunc = new TestProvider();
        TLToolCall truncTc = firstToolCall(pTrunc.parseResponse(
                json("", null, truncatedToolCalls(), "length"), new TLMsg()));
        check("非流式 截断 tool args：标记 argumentsInvalid",
                truncTc != null && truncTc.isArgumentsInvalid());

        TLToolCall okTc = firstToolCall(pTrunc.parseResponse(
                json("", null, toolCalls(), "tool_calls"), new TLMsg()));
        check("非流式 正常 tool args：不误标",
                okTc != null && !okTc.isArgumentsInvalid()
                        && okTc.getArguments() != null && okTc.getArguments().isEmpty());

        // 合法的无参工具即使 finish_reason=length 也不误标：参数缺失 ≠ 参数被截断
        // （只有"非空字符串解析失败"才是截断证据，避免把无参调用逼成重试循环）
        TLToolCall missingTc = firstToolCall(pTrunc.parseResponse(
                json("", null, noArgsToolCalls(), "length"), new TLMsg()));
        check("非流式 length 且无参工具：不误标",
                missingTc != null && !missingTc.isArgumentsInvalid());

        TLToolCall noArgOk = firstToolCall(pTrunc.parseResponse(
                json("", null, noArgsToolCalls(), "tool_calls"), new TLMsg()));
        check("非流式 无参工具（tool_calls 收尾）：不误标",
                noArgOk != null && !noArgOk.isArgumentsInvalid());

        // 重复键 ≠ 截断：finish_reason=tool_calls、参数长度正常，也必须标记 invalid；
        // 2026-10-31 真机 codeAgent 的 code_execution arguments 里 language 出现两次，
        // 旧日志却统一写成"可能被 max_tokens 截断"，把排查引向输出长度。
        TLToolCall dupTc = firstToolCall(pTrunc.parseResponse(
                json("", null, duplicateKeyToolCalls(), "tool_calls"), new TLMsg()));
        check("非流式 重复键 tool args：标记 argumentsInvalid",
                dupTc != null && dupTc.isArgumentsInvalid());
        check("重复键归类不误报截断",
                TLOpenAiProvider.classifyToolArgsFailure("tool_calls",
                        new JsonSyntaxException("duplicate key: language")).contains("重复键"));

        TestProvider sTrunc = new TestProvider();
        sTrunc.feedStream(sse(
                deltaToolCall("c2", "f", "{\\\"task\\\":\\\"abc"), finishChunk("length")));
        TLToolCall streamTrunc = firstToolCall(sTrunc.lastDone());
        check("流式 截断 tool args：标记 argumentsInvalid",
                streamTrunc != null && streamTrunc.isArgumentsInvalid());

        // ================= trace 文件大小上限轮转 =================
        // 背景：某 provider 的文件名落到 "default" 后，所有会话/所有日子的调用全追加进同一个
        // .trace（实测 176MB 且无轮转）。上限轮转保证任何单文件有界（当前 + .1 两份）。
        try {
            java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("tlTraceRotation");
            TestProvider tr = new TestProvider();
            String body = "{\"payload\":\"" + "x".repeat(1500) + "\"}";
            tr.writeTracesForRotation(tmp.toString(), 4000, 8, body);
            try (java.util.stream.Stream<java.nio.file.Path> st = java.nio.file.Files.list(tmp)) {
                java.util.List<java.nio.file.Path> files = st.collect(java.util.stream.Collectors.toList());
                long maxLen = files.stream().mapToLong(fp -> {
                    try { return java.nio.file.Files.size(fp); } catch (Exception ex) { return 0; }
                }).max().orElse(0);
                check("trace 轮转：文件数≤2（当前 + .1）", files.size() <= 2);
                check("trace 轮转：确有转储（8 次写入触发）", files.size() == 2);
                check("trace 轮转：单文件有界（≤上限×1.6）", maxLen <= 6400);
            }
            try (java.util.stream.Stream<java.nio.file.Path> st = java.nio.file.Files.list(tmp)) {
                for (java.nio.file.Path fp : st.collect(java.util.stream.Collectors.toList())) {
                    java.nio.file.Files.deleteIfExists(fp);
                }
            }
            java.nio.file.Files.deleteIfExists(tmp);
        } catch (Exception e) {
            check("trace 轮转：执行异常 " + e, false);
        }

        System.out.println("========================================");
        System.out.println("PromotionGuardSelfTest: passed=" + passed + ", failed=" + failed);
        if (failed > 0) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    // ======================== 断言 ========================

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("[PASS] " + name);
        } else {
            failed++;
            System.out.println("[FAIL] " + name);
        }
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    private static String firstToolCallId(TLMsg m) {
        Object v = m.getParam(AI_P_TOOLCALLS);
        if (!(v instanceof List) || ((List<?>) v).isEmpty()) return "";
        Object first = ((List<?>) v).get(0);
        try {
            return (String) first.getClass().getMethod("getId").invoke(first);
        } catch (Exception e) {
            return "";
        }
    }

    @SuppressWarnings("unchecked")
    private static TLToolCall firstToolCall(TLMsg m) {
        List<TLToolCall> calls = (List<TLToolCall>) m.getListParam(AI_P_TOOLCALLS, null);
        return calls == null || calls.isEmpty() ? null : calls.get(0);
    }

    // ======================== 测试替身 ========================

    /** 捕获出站消息、屏蔽日志/工厂依赖的 Provider 替身 */
    static class TestProvider extends TLOpenAiProvider implements TLAiAgentParamString {
        final List<TLMsg> sent = new ArrayList<>();

        TestProvider() {
            super("promotionGuardSelfTest");
            gson = new GsonBuilder().setDateFormat("yyyy-MM-dd HH:mm:ss").create();
        }

        /** 覆盖一个 provider 配置参数并重跑 setModuleParams（不读 XML） */
        void configure(String key, String value) {
            params = new java.util.HashMap<>();
            params.put(key, value);
            setModuleParams();
        }

        @Override
        public TLMsg putMsg(String moduleName, TLMsg msg) {
            sent.add(msg);
            return null;
        }

        @Override
        public void putLog(String content, LogLevel logLevel) { /* 自测静默 */ }

        /** 把一段 SSE 文本喂给流式回调，模拟 provider 收到 HTTP 响应 */
        void feedStream(String sseText) {
            Response resp = new Response.Builder()
                    .request(new Request.Builder().url("http://localhost/v1/chat/completions").build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body(ResponseBody.create(MediaType.parse("text/event-stream"), sseText))
                    .build();
            try {
                new StreamCallback("selfTest", "onStreamChunk", "selfTestSession", new TLMsg())
                        .onResponse(null, resp);
            } catch (Exception e) {
                System.out.println("[ERROR] feedStream: " + e);
            }
        }

        TLMsg lastDone() {
            for (int i = sent.size() - 1; i >= 0; i--) {
                if (sent.get(i).parseBoolean(AI_P_STREAMDONE, false)) return sent.get(i);
            }
            return new TLMsg();
        }

        /**
         * trace 轮转自测：设 traceDir/上限后连写 n 次。
         * 放类内是因为 traceDir/traceFileMaxBytes/traceLlmCall 是 TLLlmProvider 的 protected 成员，
         * 跨包只能经由子类自身访问。
         */
        void writeTracesForRotation(String dir, long capBytes, int n, String body) {
            debugMode = true;
            traceDir = dir;
            traceFileMaxBytes = capBytes;
            for (int i = 0; i < n; i++) {
                traceLlmCall("sess_rot", "selfTest", body, body, 200, "m", 1L, "r1");
            }
        }
    }

    // ======================== JSON/SSE 构造 ========================

    private static String json(String content, String reasoning, String toolCalls, String finish) {
        return "{\"id\":\"t1\",\"choices\":[{\"index\":0,\"finish_reason\":\"" + finish + "\",\"message\":{"
                + "\"role\":\"assistant\",\"content\":\"" + content + "\""
                + (reasoning == null ? "" : ",\"reasoning_content\":\"" + reasoning + "\"")
                + (toolCalls == null ? "" : ",\"tool_calls\":" + toolCalls)
                + "}}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}";
    }

    private static String toolCalls() {
        return "[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"f\",\"arguments\":\"{}\"}}]";
    }

    /** arguments 是被截断的 JSON（值本身是 "{\"task\":\"abc"，缺收尾引号/大括号） */
    private static String truncatedToolCalls() {
        return "[{\"id\":\"c2\",\"type\":\"function\",\"function\":{\"name\":\"f\","
                + "\"arguments\":\"{\\\"task\\\":\\\"abc\"}}]";
    }

    /** arguments 对象里 language 键重复（Gson Map 适配器抛 duplicate key，与长度/截断无关） */
    private static String duplicateKeyToolCalls() {
        return "[{\"id\":\"c4\",\"type\":\"function\",\"function\":{\"name\":\"code_execution\","
                + "\"arguments\":\"{\\\"language\\\":\\\"python\\\",\\\"code\\\":\\\"print(1)\\\","
                + "\\\"language\\\":\\\"python\\\"}\"}}]";
    }

    /** 合法的无参工具（function 里没有 arguments 字段） */
    private static String noArgsToolCalls() {
        return "[{\"id\":\"c3\",\"type\":\"function\",\"function\":{\"name\":\"f\"}}]";
    }

    private static String sse(String... chunks) {
        StringBuilder sb = new StringBuilder();
        for (String c : chunks) sb.append("data: ").append(c).append("\n\n");
        sb.append("data: [DONE]\n\n");
        return sb.toString();
    }

    private static String deltaReasoning(String text) {
        return "{\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"" + text + "\"}}]}";
    }

    private static String deltaToolCall(String id, String fn, String args) {
        return "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"" + id
                + "\",\"type\":\"function\",\"function\":{\"name\":\"" + fn + "\",\"arguments\":\"" + args + "\"}}]}}]}";
    }

    private static String finishChunk(String finish) {
        return "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"" + finish + "\"}]}";
    }
}
