package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 清单门（mid-loop stale todo gate，借鉴龙小智 todo-gate）自测（runnable main，无 JUnit）。
 *
 * <p>覆盖：EVERY 提醒 / REMINDS 次后整步拒绝 / MAX_REFUSALS 后重置放行 / todo 成功后重置 /
 * SKIP 集不计数 / todo 失败不重置 / 无未完成清单不生效 / 门关闭不生效 / 拒绝批次不执行且
 * tool 结果配平（含 [清单门] 文案）。
 */
public class ChatTurnStaleTodoGateSelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    public static void main(String[] args) {
        testRemindAndReset();
        testRefuseWholeStepAndCapReset();
        testSkipToolsNotCounted();
        testTodoFailureDoesNotReset();
        testNoUnfinishedNoGate();
        testGateDisabled();
        System.out.println("\n[ChatTurnStaleTodoGateSelfTest] pass=" + passed + " fail=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ======================== 场景 ========================

    /** EVERY=2, REMINDS=2：做满 2 次提醒一次；todo 成功后重置计数。 */
    static void testRemindAndReset() {
        Flow f = new Flow(2, 2, 2);
        f.provider.add(toolCallsResponse(tc("c1", "my_tool", 1)));
        f.provider.add(toolCallsResponse(tc("c2", "my_tool", 2)));
        f.provider.add(toolCallsResponse(tc("c3", "todo", 3)));
        f.provider.add(toolCallsResponse(tc("c4", "my_tool", 4)));
        f.provider.add(finalResponse("完成"));
        f.run();
        check("1 做满 EVERY=2 次后提醒（第 3 次 LLM 请求的发送视图含 [清单提醒]）",
                f.viewBuilds.size() >= 3 && f.viewBuilds.get(2).contains("[清单提醒]"));
        check("2 第 2 次操作后尚未提醒（build#2 无提醒）",
                f.viewBuilds.size() >= 2 && !f.viewBuilds.get(1).contains("[清单提醒]"));
        check("3 todo 成功后重置计数：之后只做 1 次（<EVERY）不再提醒（build#4/5 无提醒）",
                f.viewBuilds.size() >= 4 && !f.viewBuilds.get(3).contains("[清单提醒]")
                        && !f.viewBuilds.get(4).contains("[清单提醒]"));
        check("4 全部批次正常执行（4 次）+ 正常收尾", f.executor.executed == 4
                && f.committer.lastOutcome instanceof TurnOutcome.Completed);
    }

    /** EVERY=1, REMINDS=1, MAX_REFUSALS=2：提醒后下一步整步拒绝；达上限重置放行。 */
    static void testRefuseWholeStepAndCapReset() {
        Flow f = new Flow(1, 1, 2);
        f.provider.add(toolCallsResponse(tc("c1", "my_tool", 1)));
        f.provider.add(toolCallsResponse(tc("c2", "my_tool", 2)));
        f.provider.add(toolCallsResponse(tc("c3", "my_tool", 3)));
        f.provider.add(toolCallsResponse(tc("c4", "my_tool", 4)));
        f.provider.add(finalResponse("收尾"));
        f.run();
        check("5 仅执行未被拒的批次（2 次；被拒批次不调用执行器）", f.executor.executed == 2);
        int refusedTools = 0;
        for (TLConversationHistory h : f.committer.lastRecord.history) {
            if (h.getRole() == TLConversationHistory.Role.tool && h.getContent() != null
                    && h.getContent().contains("[清单门]")) refusedTools++;
        }
        check("6 被拒批次写入 [清单门] tool 结果（2 条，tool_call 配平）", refusedTools == 2);
        long toolMsgs = f.committer.lastRecord.history.stream()
                .filter(h -> h.getRole() == TLConversationHistory.Role.tool).count();
        check("7 每个 tool_call 都有 tool 结果（fixture 1 条 + 4 批 → 5 条 tool 消息）", toolMsgs == 5);
        check("8 MAX_REFUSALS=2 用尽后重置放行（第 4 批执行）并正常收尾",
                f.executor.executed == 2 && f.committer.lastOutcome instanceof TurnOutcome.Completed
                        && "收尾".equals(f.committer.lastOutcome.response()));

        // 整步拒绝：同批多个调用全不执行
        Flow m = new Flow(1, 1, 3);
        m.provider.add(toolCallsResponse(tc("m1", "my_tool", 1)));
        m.provider.add(toolCallsResponse(tc("m2a", "my_tool", 2), tc("m2b", "other_tool", 22)));
        m.provider.add(finalResponse("完"));
        m.run();
        check("9 整步拒绝：批内 2 个调用都不执行（executed=1）", m.executor.executed == 1);
        int gateMsgs = 0;
        for (TLConversationHistory h : m.committer.lastRecord.history) {
            if (h.getRole() == TLConversationHistory.Role.tool && h.getContent() != null
                    && h.getContent().contains("[清单门]")) gateMsgs++;
        }
        check("10 整步拒绝为批内每个 tool_call 配平 [清单门] 结果（2 条）", gateMsgs == 2);
    }

    /** SKIP 工具（request_clarification / todo）不计操作数、不参与拒绝。 */
    static void testSkipToolsNotCounted() {
        Flow f = new Flow(1, 1, 2);
        f.provider.add(toolCallsResponse(tc("s1", "request_clarification", 1)));
        f.provider.add(toolCallsResponse(tc("s2", "my_tool", 2)));
        f.provider.add(finalResponse("完成"));
        f.run();
        check("11 SKIP 工具不计数（request_clarification 后无提醒）",
                f.viewBuilds.size() >= 2 && !f.viewBuilds.get(1).contains("[清单提醒]"));
        check("12 非 SKIP 操作后正常提醒", f.viewBuilds.size() >= 3
                && f.viewBuilds.get(2).contains("[清单提醒]"));
        check("13 SKIP 工具正常执行不阻断", f.executor.executed == 2
                && f.committer.lastOutcome instanceof TurnOutcome.Completed);
    }

    /** todo 工具失败不重置计数（仍会触发后续拒绝）。 */
    static void testTodoFailureDoesNotReset() {
        Flow f = new Flow(1, 1, 2);
        f.executor.failTodo = true;
        f.provider.add(toolCallsResponse(tc("f1", "my_tool", 1)));
        f.provider.add(toolCallsResponse(tc("f2", "todo", 2)));
        f.provider.add(toolCallsResponse(tc("f3", "my_tool", 3)));
        f.provider.add(finalResponse("完成"));
        f.run();
        // 第 1 批执行+提醒；第 2 批 todo 失败（不重置）；第 3 批应被拒（非 todo 操作只执行了 1 次）
        boolean gateWritten = false;
        for (TLConversationHistory h : f.committer.lastRecord.history) {
            if (h.getRole() == TLConversationHistory.Role.tool && h.getContent() != null
                    && h.getContent().contains("[清单门]")) gateWritten = true;
        }
        check("14 todo 失败不重置计数 → 下一步被整步拒绝（非 todo 操作仅执行 1 次 + [清单门]）",
                f.executor.nonTodoExecuted == 1 && gateWritten);
        check("15 收尾正常", f.committer.lastOutcome instanceof TurnOutcome.Completed);
    }

    /** 无未完成清单（历史里无 todo 结果）不生效。 */
    static void testNoUnfinishedNoGate() {
        Flow f = new Flow(1, 1, 1);
        f.withUnfinishedTodo = false;
        f.provider.add(toolCallsResponse(tc("n1", "my_tool", 1)));
        f.provider.add(toolCallsResponse(tc("n2", "my_tool", 2)));
        f.provider.add(finalResponse("完成"));
        f.run();
        check("16 无未完成清单：不提醒不拒绝（两次都执行）",
                f.executor.executed == 2 && f.committer.lastOutcome instanceof TurnOutcome.Completed);
    }

    /** 门关闭（todoStaleGateEnabled=false / every<=0）不生效。 */
    static void testGateDisabled() {
        Flow f = new Flow(1, 1, 1);
        f.staleEnabled = false;
        f.provider.add(toolCallsResponse(tc("d1", "my_tool", 1)));
        f.provider.add(toolCallsResponse(tc("d2", "my_tool", 2)));
        f.provider.add(finalResponse("完成"));
        f.run();
        check("17 门关闭：不提醒不拒绝",
                f.executor.executed == 2 && f.committer.lastOutcome instanceof TurnOutcome.Completed);
    }

    // ======================== 测试流 ========================

    static final String TODO_OPEN = "任务清单（2 项：1 进行中 / 1 待执行）：\n- [~] 步骤一\n- [ ] 步骤二\n";

    static class Flow {
        final QueueProvider provider = new QueueProvider();
        final FakeCommitter committer = new FakeCommitter();
        final FakeToolExecutor executor = new FakeToolExecutor();
        final List<String> viewBuilds = new ArrayList<>();
        boolean withUnfinishedTodo = true;
        boolean staleEnabled = true;
        final int every, reminds, maxRefusals;

        Flow(int every, int reminds, int maxRefusals) {
            this.every = every;
            this.reminds = reminds;
            this.maxRefusals = maxRefusals;
        }

        void run() {
            List<TLConversationHistory> history = new ArrayList<>();
            history.add(new TLConversationHistory(TLConversationHistory.Role.user, "做多步任务"));
            if (withUnfinishedTodo) {
                List<TLToolCall> calls = new ArrayList<>();
                calls.add(new TLToolCall("todo0", "todo", new LinkedHashMap<>()));
                history.add(new TLConversationHistory(TLConversationHistory.Role.assistant, calls));
                history.add(new TLConversationHistory("todo0", "todo", TODO_OPEN));
            }
            TurnSeed seed = new TurnSeed(new TLMsg(), "s1", "s1", "r1", "u1", "agent", "做多步任务",
                    TurnPlan.NORMAL, history, 0, null, null,
                    new ArrayList<>(), "test-model", 0.0, 0,
                    "off", false, false, false, 30, 0, true, 0,   // todoGateMaxRetries=0：关掉终答门禁，只测 mid-loop 门
                    StreamSink.NullStreamSink.INSTANCE, () -> false, null);
            seed.todoStaleGateEnabled = staleEnabled;
            seed.todoStaleEvery = every;
            seed.todoStaleReminds = reminds;
            seed.todoStaleMaxRefusals = maxRefusals;
            seed.todoStaleSkipTools = "todo,request_clarification";
            AttachmentPipeline attachments = new AttachmentPipeline(null);
            // 捕获每次发送视图里的瞬态 system（[清单提醒] 是否注入）
            TurnDeps capturing = new TurnDeps(null, null, provider, new FakeToolManager(), executor,
                    new TurnViewBuilder() {
                        @Override public List<TLConversationHistory> build(List<TLConversationHistory> hist,
                                                                           String memory, int roundStartIdx) {
                            return new ArrayList<>(hist);
                        }
                        @Override public List<TLConversationHistory> build(List<TLConversationHistory> hist,
                                                                           String memory, int roundStartIdx,
                                                                           List<TLConversationHistory> transientSystem) {
                            StringBuilder sb = new StringBuilder();
                            if (transientSystem != null)
                                for (TLConversationHistory t : transientSystem)
                                    if (t != null && t.getContent() != null) sb.append(t.getContent()).append('\n');
                            viewBuilds.add(sb.toString());
                            return new ArrayList<>(hist);
                        }
                    },
                    committer, new FakeObserver(), attachments,
                    new ToolResultAppender(attachments), null);
            new ChatTurn("turn:test:staleGate", seed, capturing).run();
        }
    }

    static TLToolCall tc(String id, String fn, int i) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("i", i);
        return new TLToolCall(id, fn, args);
    }

    static TLMsg toolCallsResponse(TLToolCall... calls) {
        List<TLToolCall> list = new ArrayList<>();
        for (TLToolCall c : calls) list.add(c);
        return new TLMsg().setParam(RESULT, true)
                .setParam("hasToolCalls", true).setParam(AI_P_TOOLCALLS, list);
    }

    static TLMsg finalResponse(String text) {
        return new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, text)
                .setParam(AI_P_FINISH_REASON, "stop");
    }

    static class QueueProvider extends TLBaseModule {
        private final List<TLMsg> responses = new ArrayList<>();
        private int idx;

        QueueProvider() { super("staleGateProvider"); }
        void add(TLMsg m) { responses.add(m); }
        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if (idx >= responses.size())
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_RESPONSE, "（测试 Provider 响应已耗尽）");
            return responses.get(idx++);
        }
    }

    static class FakeToolManager extends TLBaseModule {
        FakeToolManager() { super("staleGateToolManager"); }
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
                t.args = c.getArguments();
                tasks.add(t);
            }
            return createMsg().setParam("tasks", tasks);
        }
    }

    static class FakeToolExecutor extends TLBaseModule {
        int executed;
        int nonTodoExecuted;
        boolean failTodo;
        FakeToolExecutor() { super("staleGateToolExecutor"); }
        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            @SuppressWarnings("unchecked")
            List<TLToolExecutor.ToolTask> tasks =
                    (List<TLToolExecutor.ToolTask>) msg.getListParam("tasks", List.of());
            List<TLToolExecutor.ToolResult> results = new ArrayList<>();
            for (TLToolExecutor.ToolTask t : tasks) {
                executed++;
                boolean isTodo = t.functionName != null && t.functionName.toLowerCase().contains("todo");
                if (!isTodo) nonTodoExecuted++;
                TLToolExecutor.ToolResult tr;
                if (isTodo) {
                    tr = new TLToolExecutor.ToolResult(t.toolCallId, TODO_OPEN);
                    if (failTodo) tr.finalStatus = TOOL_STATUS_ERROR;
                    else tr.finalStatus = TOOL_STATUS_DONE;
                } else {
                    tr = new TLToolExecutor.ToolResult(t.toolCallId,
                            "工具输出-" + (t.args == null ? "" : t.args.get("i")));
                    tr.finalStatus = TOOL_STATUS_DONE;
                }
                results.add(tr);
            }
            return createMsg().setParam(RESULT, true).setParam("results", results);
        }
    }

    static class FakeCommitter implements TurnCommitter {
        TurnRecord lastRecord;
        TurnOutcome lastOutcome;
        @Override public void checkpoint(TurnRecord record) { }
        @Override public void checkpointPending(TurnRecord record, PendingInfo pending) { }
        @Override public CommitResult commit(TurnRecord record, TurnOutcome outcome) {
            lastRecord = record;
            lastOutcome = outcome;
            return new CommitResult(new TLMsg().setParam(RESULT, true), outcome.response());
        }
    }

    static class FakeObserver implements TurnObserver {
        @Override public void traceStage(String sessionId, String rootSid, String roundId,
                                         String userId, String stage, String detail,
                                         long durationMs, String payload) { }
        @Override public String formatHistory(List<TLConversationHistory> history) { return ""; }
        @Override public String formatResponse(String content, List<TLToolCall> toolCalls,
                                               String reasoning) { return ""; }
        @Override public String withTruncationNotice(String text, String finishReason) {
            return text == null ? "" : text;
        }
        @Override public String emptyHistoryPlaceholder(String finishReason) { return "（无输出）"; }
        @Override public void reportTokenUsage(String sessionId, String rootSid, String userId,
                                               long[] usage, long[] cache) { }
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) passed++; else failed++;
    }
}
