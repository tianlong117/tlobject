package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * ChatTurn 步数/token 预算与畸形工具调用早停自测（runnable main，无 JUnit）。
 *
 * <p>守：① 步数将尽（最后 2 次 LLM 调用前）注入瞬态「[步数预算收尾]」提醒（不落 history）；
 * ② 单轮 token 预算（seed.maxTurnTokens）：80% 注入「[token 预算提醒]」，用尽后模型仍要调工具
 * 则直接 Truncated 不再执行工具；③ 工具调用参数非法（JSON 畸形/截断）累计达上限（seed.invalidArgsMax）
 * 以 NoProgress 提前收尾，避免长上下文输出劣化时反复白烧步数。</p>
 */
public class ChatTurnBudgetSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        testIterationNearLimitReminder();
        testTokenBudgetWarnThenFinish();
        testTokenBudgetExhaustedStopsTools();
        testBudgetExhaustedAllowsOneReportWrite();
        testInvalidArgsStop();
        testInvalidArgsConsecutiveReset();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    /** ① 步数将尽：max=4 时第 3、4 次 LLM 请求带「[步数预算收尾]」瞬态提醒；第 1、2 次不带。 */
    static void testIterationNearLimitReminder() {
        List<TLMsg> requests = new ArrayList<>();
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests,
                ChatTurnMixedBatchSelfTest.toolCallResponse("fn_a"),
                ChatTurnMixedBatchSelfTest.toolCallResponse("fn_a"),
                ChatTurnMixedBatchSelfTest.toolCallResponse("fn_a"),
                ChatTurnMixedBatchSelfTest.ok("done"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        CountingExecutor exec = new CountingExecutor();
        TurnSeed seed = seed(4, StreamSink.NullStreamSink.INSTANCE);
        new ChatTurn("turn:test:budgetRemind", seed,
                deps(provider, committer, new ChatTurnMixedBatchSelfTest.FakeToolManager(), exec)).run();
        check("步数提醒：终态 Completed", committer.lastOutcome instanceof TurnOutcome.Completed);
        check("步数提醒：4 次 LLM 请求", requests.size() == 4);
        check("步数提醒：第 1/2 次不含收尾提醒",
                !historyHas(requests.get(0), "[步数预算收尾]")
                        && !historyHas(requests.get(1), "[步数预算收尾]"));
        check("步数提醒：第 3 次（max-1）起注入收尾提醒",
                historyHas(requests.get(2), "[步数预算收尾]"));
        check("步数提醒：第 4 次（max）仍带收尾提醒",
                historyHas(requests.get(3), "[步数预算收尾]"));
    }

    /** ②-1 token 预算 80%：注入「[token 预算提醒]」，模型直接终答则正常 Completed。 */
    static void testTokenBudgetWarnThenFinish() {
        List<TLMsg> requests = new ArrayList<>();
        TLMsg r1 = withTokens(ChatTurnMixedBatchSelfTest.toolCallResponse("fn_a"), 800, 100, 900);
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests, r1, ChatTurnMixedBatchSelfTest.ok("final"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        CountingExecutor exec = new CountingExecutor();
        TurnSeed seed = seed(10, StreamSink.NullStreamSink.INSTANCE);
        seed.maxTurnTokens = 1000;
        new ChatTurn("turn:test:tokenWarn", seed,
                deps(provider, committer, new ChatTurnMixedBatchSelfTest.FakeToolManager(), exec)).run();
        check("token 提醒：终态 Completed", committer.lastOutcome instanceof TurnOutcome.Completed);
        check("token 提醒：第 2 次请求带 80% 提醒",
                requests.size() == 2 && historyHas(requests.get(1), "[token 预算提醒]"));
    }

    /** ②-2 token 预算用尽：仍要调工具 → 直接 Truncated，不再执行该批工具。 */
    static void testTokenBudgetExhaustedStopsTools() {
        List<TLMsg> requests = new ArrayList<>();
        TLMsg r1 = withTokens(ChatTurnMixedBatchSelfTest.toolCallResponse("fn_a"), 1100, 100, 1200);
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests, r1, ChatTurnMixedBatchSelfTest.toolCallResponse("fn_a"),
                ChatTurnMixedBatchSelfTest.ok("不应走到这里"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        CountingExecutor exec = new CountingExecutor();
        TurnSeed seed = seed(10, StreamSink.NullStreamSink.INSTANCE);
        seed.maxTurnTokens = 1000;
        new ChatTurn("turn:test:tokenOver", seed,
                deps(provider, committer, new ChatTurnMixedBatchSelfTest.FakeToolManager(), exec)).run();
        check("token 用尽：终态 Truncated", committer.lastOutcome instanceof TurnOutcome.Truncated);
        check("token 用尽：文案含 token 预算",
                committer.lastOutcome != null && committer.lastOutcome.response().contains("token 预算"));
        check("token 用尽：第 2 次请求带耗尽提示",
                requests.size() == 2 && historyHas(requests.get(1), "[token 预算耗尽]"));
        check("token 用尽：超预算后的工具批次未执行（executor 只被调 1 次）", exec.calls == 1);
    }

    /** ②-3 token 预算用尽：放行一次最终报告写入（file_operation write/edit），之后仍调工具才截断。 */
    static void testBudgetExhaustedAllowsOneReportWrite() {
        // A) 耗尽后写一次报告 → 直接终答 → Completed（不是 Truncated）
        List<TLMsg> reqA = new ArrayList<>();
        TLMsg wa = withTokens(fileWriteResponse("write", "report.md"), 1200, 100, 1300);
        ChatTurnMixedBatchSelfTest.QueueProvider pa = new ChatTurnMixedBatchSelfTest.QueueProvider(
                reqA, wa, ChatTurnMixedBatchSelfTest.ok("done"));
        ChatTurnMixedBatchSelfTest.FakeCommitter ca = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        CountingExecutor ea = new CountingExecutor();
        TurnSeed sa = seed(10, StreamSink.NullStreamSink.INSTANCE);
        sa.maxTurnTokens = 1000;
        new ChatTurn("turn:test:budgetWriteOk", sa,
                deps(pa, ca, new ChatTurnMixedBatchSelfTest.FakeToolManager(), ea)).run();
        check("预算耗尽放行写报告：终态 Completed", ca.lastOutcome instanceof TurnOutcome.Completed);
        check("预算耗尽放行写报告：执行器只执行 1 次（写报告）", ea.calls == 1);
        check("预算耗尽放行写报告：第 2 次请求带耗尽提示",
                reqA.size() == 2 && historyHas(reqA.get(1), "[token 预算耗尽]"));

        // B) 耗尽后放行写一次；再次调工具 → Truncated（只放行一次）
        List<TLMsg> reqB = new ArrayList<>();
        TLMsg wb1 = withTokens(fileWriteResponse("write", "report.md"), 1200, 100, 1300);
        TLMsg wb2 = fileWriteResponse("edit", "report.md");
        ChatTurnMixedBatchSelfTest.QueueProvider pb = new ChatTurnMixedBatchSelfTest.QueueProvider(
                reqB, wb1, wb2, ChatTurnMixedBatchSelfTest.toolCallResponse("fn_a"));
        ChatTurnMixedBatchSelfTest.FakeCommitter cb = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        CountingExecutor eb = new CountingExecutor();
        TurnSeed sb = seed(10, StreamSink.NullStreamSink.INSTANCE);
        sb.maxTurnTokens = 1000;
        new ChatTurn("turn:test:budgetWriteOnce", sb,
                deps(pb, cb, new ChatTurnMixedBatchSelfTest.FakeToolManager(), eb)).run();
        check("预算耗尽只放行一次写入：终态 Truncated", cb.lastOutcome instanceof TurnOutcome.Truncated);
        check("预算耗尽只放行一次写入：执行器共执行 2 次（首轮+一次放行）", eb.calls == 2);
        check("预算耗尽只放行一次写入：第 3 次请求后才停", reqB.size() == 3);
    }

    /** ③ 参数非法连续达上限：NoProgress 提前收尾（第二轮即触发，不再等 max iterations）。 */
    static void testInvalidArgsStop() {
        List<TLMsg> requests = new ArrayList<>();
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests,
                ChatTurnMixedBatchSelfTest.toolCallResponse("fn_a"),
                ChatTurnMixedBatchSelfTest.toolCallResponse("fn_a"),
                ChatTurnMixedBatchSelfTest.ok("不应走到这里"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        CountingExecutor exec = new CountingExecutor();
        TurnSeed seed = seed(10, StreamSink.NullStreamSink.INSTANCE);
        seed.invalidArgsMax = 2;
        new ChatTurn("turn:test:invalidArgs", seed,
                deps(provider, committer, new InvalidArgsToolManager(), exec)).run();
        check("非法参数：终态 NoProgress", committer.lastOutcome instanceof TurnOutcome.NoProgress);
        check("非法参数：文案含参数非法提示", committer.lastOutcome != null
                && committer.lastOutcome.response().contains("工具调用参数非法"));
        check("非法参数：提前停止（只发起 2 次 LLM 请求）", requests.size() == 2);
    }

    /** ③-2 非法参数按「连续」计数：中间有正常批次即清零，不被累计误杀。 */
    static void testInvalidArgsConsecutiveReset() {
        List<TLMsg> requests = new ArrayList<>();
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests,
                ChatTurnMixedBatchSelfTest.toolCallResponse("fn_a"),   // 非法 #1
                ChatTurnMixedBatchSelfTest.toolCallResponse("fn_a"),   // 正常（清零）
                ChatTurnMixedBatchSelfTest.toolCallResponse("fn_a"),   // 非法 #1（重新计数）
                ChatTurnMixedBatchSelfTest.ok("done"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        CountingExecutor exec = new CountingExecutor();
        TurnSeed seed = seed(10, StreamSink.NullStreamSink.INSTANCE);
        seed.invalidArgsMax = 2;
        new ChatTurn("turn:test:invalidArgsReset", seed,
                deps(provider, committer, new AlternatingInvalidToolManager(), exec)).run();
        check("非法参数连续计数：中间成功清零 → 终态 Completed（不被累计误杀）",
                committer.lastOutcome instanceof TurnOutcome.Completed);
        check("非法参数连续计数：共 4 次 LLM 请求", requests.size() == 4);
    }

    static TLMsg fileWriteResponse(String operation, String path) {
        TLToolCall tc = new TLToolCall("call_w", "file_operation",
                new HashMap<>(Map.of("operation", operation, "path", path, "content", "x")));
        List<TLToolCall> calls = new ArrayList<>();
        calls.add(tc);
        return new TLMsg().setParam(RESULT, true).setParam("hasToolCalls", true)
                .setParam(AI_P_TOOLCALLS, calls);
    }

    // ==================== 测试工具 ====================

    /** 发送视图：把 transientSystems 附进本次请求（生产由 TLAiAgent.buildSendList 做；测试替身默认忽略瞬态消息）。 */
    static TurnDeps deps(ChatTurnMixedBatchSelfTest.QueueProvider provider,
                         ChatTurnMixedBatchSelfTest.FakeCommitter committer,
                         TLBaseModule toolManager, TLBaseModule executor) {
        AttachmentPipeline attachments = new AttachmentPipeline(null);
        TurnViewBuilder vb = new TurnViewBuilder() {
            @Override public List<TLConversationHistory> build(List<TLConversationHistory> history,
                                                               String memoryContext, int roundStartIdx) {
                return new ArrayList<>(history);
            }
            @Override public List<TLConversationHistory> build(List<TLConversationHistory> history,
                                                               String memoryContext, int roundStartIdx,
                                                               List<TLConversationHistory> transientSystem) {
                List<TLConversationHistory> out = new ArrayList<>(history);
                if (transientSystem != null) out.addAll(transientSystem);
                return out;
            }
        };
        return new TurnDeps(null, null, provider, toolManager, executor, vb,
                committer, new ChatTurnMixedBatchSelfTest.FakeObserver(), attachments,
                new ToolResultAppender(attachments), null,
                new ChatTurnMixedBatchSelfTest.FakeSteering(List.of()), null);
    }

    static TurnSeed seed(int maxIter, StreamSink sink) {
        TLMsg req = new TLMsg().setParam(AI_P_USERMESSAGE, "hi");
        return new TurnSeed(req, "s1", "s1", "r1", "u1", "agent", "hi",
                TurnPlan.NORMAL, new ArrayList<>(), 0, null, null,
                List.of(), "test-model", 0.0, 0,
                "off", false, false, false, maxIter, 0, true, 2,
                sink, () -> false, null);
    }

    static TLMsg withTokens(TLMsg resp, int prompt, int completion, int total) {
        resp.setParam(AI_P_PROMPTTOKENS, prompt);
        resp.setParam(AI_P_COMPLETIONTOKENS, completion);
        resp.setParam(AI_P_TOTALTOKENS, total);
        return resp;
    }

    static boolean historyHas(TLMsg llmReq, String marker) {
        if (llmReq == null) return false;
        Object h = llmReq.getParam(AI_P_MESSAGEHISTORY);
        if (!(h instanceof List)) return false;
        for (Object o : (List<?>) h) {
            if (o instanceof TLConversationHistory ch && ch.getContent() != null
                    && ch.getContent().contains(marker)) return true;
        }
        return false;
    }

    static class CountingExecutor extends TLBaseModule {
        int calls;

        CountingExecutor() { super("budgetCountingExec"); }

        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            calls++;
            @SuppressWarnings("unchecked")
            List<TLToolExecutor.ToolTask> tasks =
                    (List<TLToolExecutor.ToolTask>) msg.getListParam("tasks", List.of());
            List<TLToolExecutor.ToolResult> results = new ArrayList<>();
            for (TLToolExecutor.ToolTask t : tasks)
                results.add(new TLToolExecutor.ToolResult(t.toolCallId, "out"));
            return createMsg().setParam(RESULT, true).setParam("results", results);
        }
    }

    /** 第 1/3/5… 次解析标 invalidArgs=true，第 2/4/6… 次正常（测连续计数清零）。 */
    static class AlternatingInvalidToolManager extends TLBaseModule {
        int calls;

        AlternatingInvalidToolManager() { super("alternatingInvalidToolManager"); }

        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            @SuppressWarnings("unchecked")
            List<TLToolCall> cs = (List<TLToolCall>) msg.getListParam(AI_P_TOOLCALLS, List.of());
            boolean bad = (calls++ % 2 == 0);
            List<TLToolExecutor.ToolTask> tasks = new ArrayList<>();
            for (TLToolCall c : cs) {
                TLToolExecutor.ToolTask t = new TLToolExecutor.ToolTask();
                t.toolCallId = c.getId();
                t.moduleName = "fakeModule";
                t.functionName = c.getFunctionName();
                t.args = new HashMap<>();
                t.invalidArgs = bad;
                tasks.add(t);
            }
            return createMsg().setParam("tasks", tasks);
        }
    }

    /** 每个工具任务都标 invalidArgs=true（模拟模型输出参数 JSON 畸形/被截断）。 */
    static class InvalidArgsToolManager extends TLBaseModule {
        InvalidArgsToolManager() { super("invalidArgsToolManager"); }

        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            @SuppressWarnings("unchecked")
            List<TLToolCall> calls = (List<TLToolCall>) msg.getListParam(AI_P_TOOLCALLS, List.of());
            List<TLToolExecutor.ToolTask> tasks = new ArrayList<>();
            for (TLToolCall c : calls) {
                TLToolExecutor.ToolTask t = new TLToolExecutor.ToolTask();
                t.toolCallId = c.getId();
                t.moduleName = "fakeModule";
                t.functionName = c.getFunctionName();
                t.args = new HashMap<>();
                t.invalidArgs = true;
                tasks.add(t);
            }
            return createMsg().setParam("tasks", tasks);
        }
    }

    private static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("[PASS] " + name); }
        else { failed++; System.out.println("[FAIL] " + name); }
    }
}
