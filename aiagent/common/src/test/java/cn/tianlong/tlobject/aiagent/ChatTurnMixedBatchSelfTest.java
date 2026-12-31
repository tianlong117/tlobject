package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * ChatTurn 混合工具批次 / 批次超时 / checkpoint 去重自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-12 DeepSeek 1212 分析核实）：
 * <ul>
 *   <li>H1：审批待批/被拒/澄清时，同批其他工具往往已执行并产生副作用；旧实现删除整条
 *       assistant(tool_calls) 且不写其他结果，恢复时模型看不到已做的调用、可能重复执行。
 *       现修复：已执行结果配平成独立的 assistant(tool_calls 子集)+tool 消息对保留。</li>
 *   <li>M4：executionTimeoutMs 批次超时被记成"已中断"（aborted），部分结果随净化丢失。
 *       现修复：按 abortReason=executionTimeout 路由到超时分支（Timeout 终态 + 占位结果）。</li>
 *   <li>M5：每轮顶部无条件 checkpoint 与工具批次后的写重复。现修复：顶部只在有新插话/
 *       未落盘消息时写。</li>
 * </ul>
 *
 * <p>失败退出码 1。
 */
public class ChatTurnMixedBatchSelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    public static void main(String[] args) {
        testPendingKeepsExecutedResults();
        testRejectedKeepsExecutedResults();
        testClarifiedKeepsExecutedResults();
        testBatchTimeoutRoutesToTimeout();
        testCheckpointDedup();
        testSchemaGateDefersToPendingControlState();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    // ==================== H1：混合批次保留已执行结果 ====================

    /** 两个工具：call_1 已执行，call_2 待审批 → 已执行结果必须进 history/checkpoint。 */
    static void testPendingKeepsExecutedResults() {
        List<TLMsg> requests = new ArrayList<>();
        QueueProvider provider = new QueueProvider(requests, toolCallResponse("fn_exec", "fn_gate"));
        FakeCommitter committer = new FakeCommitter();
        TLMsg execResponse = new TLMsg().setParam(RESULT, true)
                .setParam("pendingApproval", true)
                .setParam("pendingToolCallId", "call_2")
                .setParam(AI_P_APPROVAL_ID, "ap_1")
                .setParam("finalResponse", "等待审批")
                .setParam("results", results(result("call_1", "done-1")));
        TurnDeps deps = deps(provider, committer,
                new FakeToolManager(), new FakeExecutor(execResponse), StreamSink.NullStreamSink.INSTANCE);
        ChatTurn turn = new ChatTurn("turn:test:pending",
                seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE), deps);
        turn.run();

        check("pending：终态 PendingApproval", committer.lastOutcome instanceof TurnOutcome.PendingApproval);
        check("pending：走 checkpointPending", committer.pending != null);
        List<TLConversationHistory> h = committer.lastRecord.history;
        check("pending：已执行结果 call_1 落 history",
                hasToolMsg(h, "call_1", "done-1"));
        check("pending：合成 assistant 只声明已执行子集",
                assistantDeclaresExactly(h, Set.of("call_1")));
        check("pending：未执行的 call_2 不留 orphan tool 消息",
                !hasToolMsgId(h, "call_2"));
    }

    /** 两个工具：call_1 已执行，call_2 被用户拒绝 → 已执行结果保留 + 拒绝说明照旧。 */
    static void testRejectedKeepsExecutedResults() {
        List<TLMsg> requests = new ArrayList<>();
        QueueProvider provider = new QueueProvider(requests, toolCallResponse("fn_exec", "fn_gate"));
        FakeCommitter committer = new FakeCommitter();
        TLMsg execResponse = new TLMsg().setParam(RESULT, true)
                .setParam("rejected", true)
                .setParam("rejectReason", "用户拒绝")
                .setParam("finalResponse", "操作已拒绝")
                .setParam("results", results(result("call_1", "done-1")));
        TurnDeps deps = deps(provider, committer,
                new FakeToolManager(), new FakeExecutor(execResponse), StreamSink.NullStreamSink.INSTANCE);
        new ChatTurn("turn:test:rejected", seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE), deps).run();

        check("rejected：终态 Rejected", committer.lastOutcome instanceof TurnOutcome.Rejected);
        List<TLConversationHistory> h = committer.lastRecord.history;
        check("rejected：已执行结果 call_1 落 history", hasToolMsg(h, "call_1", "done-1"));
        check("rejected：拒绝说明保留", historyContainsRole(h,
                TLConversationHistory.Role.user, "操作已被用户拒绝"));
        check("rejected：合成 assistant 只声明已执行子集",
                assistantDeclaresExactly(h, Set.of("call_1")));
    }

    /** 两个工具：call_1 已执行，call_2 请求澄清 → 已执行结果保留。 */
    static void testClarifiedKeepsExecutedResults() {
        List<TLMsg> requests = new ArrayList<>();
        QueueProvider provider = new QueueProvider(requests, toolCallResponse("fn_exec", "fn_ask"));
        FakeCommitter committer = new FakeCommitter();
        TLMsg execResponse = new TLMsg().setParam(RESULT, true)
                .setParam("clarified", true)
                .setParam("clarificationQuestion", "用哪版？")
                .setParam("finalResponse", "请确认用哪版？")
                .setParam("results", results(result("call_1", "done-1")));
        TurnDeps deps = deps(provider, committer,
                new FakeToolManager(), new FakeExecutor(execResponse), StreamSink.NullStreamSink.INSTANCE);
        new ChatTurn("turn:test:clarified", seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE), deps).run();

        check("clarified：终态 Clarified", committer.lastOutcome instanceof TurnOutcome.Clarified);
        List<TLConversationHistory> h = committer.lastRecord.history;
        check("clarified：已执行结果 call_1 落 history", hasToolMsg(h, "call_1", "done-1"));
    }

    /** 2026-12-31 审计1231-3 N4：混批里 schema 预算达上限 + 同时有待审批工具 → 仍走
     *  checkpointPending 落审批断点（旧实现 schema 门禁先 NoProgress 收尾，审批记录孤儿化）。 */
    static void testSchemaGateDefersToPendingControlState() {
        List<TLMsg> requests = new ArrayList<>();
        QueueProvider provider = new QueueProvider(requests, toolCallResponse("fn_bad", "fn_gate"));
        FakeCommitter committer = new FakeCommitter();
        TLToolExecutor.ToolResult bad = result("call_1", "参数错误");
        bad.errorCode = ERRORCODE_INVALID_ARGUMENTS;
        TLMsg execResponse = new TLMsg().setParam(RESULT, true)
                .setParam("pendingApproval", true)
                .setParam("pendingToolCallId", "call_2")
                .setParam(AI_P_APPROVAL_ID, "ap_2")
                .setParam("finalResponse", "等待审批")
                .setParam("results", results(bad));
        TurnDeps deps = deps(provider, committer,
                new FakeToolManager(), new FakeExecutor(execResponse), StreamSink.NullStreamSink.INSTANCE);
        ChatTurn turn = new ChatTurn("turn:test:schemaPending",
                seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE), deps);
        turn.setSchemaFailureConfig(true, 1, 1);
        turn.run();
        check("N4 schema 达上限 + pending：仍走 checkpointPending（不留孤儿审批）",
                committer.lastOutcome instanceof TurnOutcome.PendingApproval
                        && committer.pending != null);
    }

    // ==================== M4：批次超时 ====================

    /** aborted + abortReason=executionTimeout → Timeout 终态（不是"已中断"），部分结果+占位落史。 */
    static void testBatchTimeoutRoutesToTimeout() {
        List<TLMsg> requests = new ArrayList<>();
        QueueProvider provider = new QueueProvider(requests, toolCallResponse("fn_slow", "fn_slower"));
        FakeCommitter committer = new FakeCommitter();
        TLMsg execResponse = new TLMsg().setParam(RESULT, true)
                .setParam("aborted", true)
                .setParam("abortReason", "executionTimeout(5s)")
                .setParam("results", results(result("call_1", "done-1")));
        RecordingSink sink = new RecordingSink();
        TurnDeps deps = deps(provider, committer,
                new FakeToolManager(), new FakeExecutor(execResponse), sink);
        new ChatTurn("turn:test:timeout", seed(List.of(), "hi", sink), deps).run();

        check("batchTimeout：终态 Timeout 而非 Aborted",
                committer.lastOutcome instanceof TurnOutcome.Timeout);
        List<TLConversationHistory> h = committer.lastRecord.history;
        check("batchTimeout：已执行结果 call_1 落 history", hasToolMsg(h, "call_1", "done-1"));
        check("batchTimeout：未完成任务补超时占位",
                hasToolMsgContains(h, "call_2", "工具执行超时"));
        check("batchTimeout：终帧不是「已中断」",
                sink.finalText != null && !sink.finalText.contains(TurnOutcome.ABORTED_TEXT));
    }

    // ==================== M5：checkpoint 去重 ====================

    /** 无插话的正常工具循环：顶部不再重写（只保留工具批次后的一次 checkpoint）。 */
    static void testCheckpointDedup() {
        List<TLMsg> requests = new ArrayList<>();
        QueueProvider provider = new QueueProvider(requests,
                toolCallResponse("fn_exec"), ok("终答"));
        FakeCommitter committer = new FakeCommitter();
        TLMsg execResponse = new TLMsg().setParam(RESULT, true)
                .setParam("results", results(result("call_1", "done-1")));
        TurnDeps deps = deps(provider, committer,
                new FakeToolManager(), new FakeExecutor(execResponse), StreamSink.NullStreamSink.INSTANCE);
        new ChatTurn("turn:test:ckpt", seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE), deps).run();
        check("无插话：一次 checkpoint（工具批次后），顶部不重写",
                committer.checkpointCount == 1);

        // 有插话：顶部安全点仍需写（插话必须持久化），工具批次后一次 → 共 2 次
        List<TLMsg> requests2 = new ArrayList<>();
        QueueProvider provider2 = new QueueProvider(requests2,
                toolCallResponse("fn_exec"), ok("终答"));
        FakeCommitter committer2 = new FakeCommitter();
        FakeSteering steering = new FakeSteering(List.of(steer("st1", "改第8项")));
        TurnDeps deps2 = depsWith(provider2, committer2,
                new FakeToolManager(), new FakeExecutor(execResponse), steering,
                StreamSink.NullStreamSink.INSTANCE);
        new ChatTurn("turn:test:ckpt2", seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE), deps2).run();
        check("有插话：顶部安全点写入（共 2 次）", committer2.checkpointCount == 2);
    }

    // ==================== 夹具 ====================

    static TurnSeed seed(List<TLConversationHistory> history, String userMessage, StreamSink sink) {
        TLMsg req = new TLMsg().setParam(AI_P_USERMESSAGE, userMessage);
        return new TurnSeed(req, "s1", "s1", "r1", "u1", "agent", userMessage,
                TurnPlan.NORMAL, history, 0, null, null,
                List.of(), "test-model", 0.0, 0,
                "off", false, false, false, 10, 0, true, 2,
                sink, () -> false, null);
    }

    static TurnDeps deps(QueueProvider provider, FakeCommitter committer,
                         TLBaseModule toolManager, TLBaseModule executor, StreamSink sink) {
        return depsWith(provider, committer, toolManager, executor,
                new FakeSteering(List.of()), sink);
    }

    static TurnDeps depsWith(QueueProvider provider, FakeCommitter committer,
                             TLBaseModule toolManager, TLBaseModule executor,
                             TurnSteering steering, StreamSink sink) {
        AttachmentPipeline attachments = new AttachmentPipeline(null);
        return new TurnDeps(null, null, provider, toolManager, executor,
                (history, memory, roundStartIdx) -> new ArrayList<>(history),
                committer, new FakeObserver(), attachments,
                new ToolResultAppender(attachments), null, steering);
    }

    static TLMsg ok(String response) {
        return new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, response);
    }

    static TLMsg toolCallResponse(String... functionNames) {
        List<TLToolCall> calls = new ArrayList<>();
        for (int i = 0; i < functionNames.length; i++) {
            TLToolCall tc = new TLToolCall();
            tc.setId("call_" + (i + 1));
            tc.setFunctionName(functionNames[i]);
            tc.setArguments(new HashMap<>());
            calls.add(tc);
        }
        return new TLMsg().setParam(RESULT, true)
                .setParam("hasToolCalls", true)
                .setParam(AI_P_TOOLCALLS, calls);
    }

    static List<TLToolExecutor.ToolResult> results(TLToolExecutor.ToolResult... rs) {
        return new ArrayList<>(List.of(rs));
    }

    static TLToolExecutor.ToolResult result(String callId, String output) {
        return new TLToolExecutor.ToolResult(callId, output);
    }

    static SteerMessage steer(String id, String text) {
        return new SteerMessage(id, text, "u1", "login1");
    }

    static boolean hasToolMsgId(List<TLConversationHistory> history, String callId) {
        for (TLConversationHistory h : history)
            if (h.getRole() == TLConversationHistory.Role.tool
                    && callId.equals(h.getToolCallId())) return true;
        return false;
    }

    static boolean hasToolMsg(List<TLConversationHistory> history, String callId, String text) {
        for (TLConversationHistory h : history)
            if (h.getRole() == TLConversationHistory.Role.tool
                    && callId.equals(h.getToolCallId())
                    && h.getContent() != null && h.getContent().contains(text)) return true;
        return false;
    }

    static boolean hasToolMsgContains(List<TLConversationHistory> history, String callId, String text) {
        for (TLConversationHistory h : history)
            if (h.getRole() == TLConversationHistory.Role.tool
                    && callId.equals(h.getToolCallId())
                    && h.getContent() != null && h.getContent().contains(text)) return true;
        return false;
    }

    static boolean historyContainsRole(List<TLConversationHistory> history,
                                       TLConversationHistory.Role role, String text) {
        for (TLConversationHistory h : history)
            if (h.getRole() == role && h.getContent() != null && h.getContent().contains(text))
                return true;
        return false;
    }

    /** 存在一条 assistant(tool_calls)，其声明的 id 集合恰好等于 expected。 */
    static boolean assistantDeclaresExactly(List<TLConversationHistory> history, Set<String> expected) {
        for (TLConversationHistory h : history) {
            if (!h.isAssistantWithToolCalls()) continue;
            Set<String> ids = new HashSet<>();
            for (TLToolCall tc : h.getToolCalls())
                if (tc != null && tc.getId() != null) ids.add(tc.getId());
            if (ids.equals(expected)) return true;
        }
        return false;
    }

    /** 依次返回预置响应，并记录每次 LLM 请求。 */
    static class QueueProvider extends TLBaseModule {
        private final List<TLMsg> recorded;
        private final List<TLMsg> responses;
        private int idx;
        QueueProvider(List<TLMsg> recorded, TLMsg... responses) {
            super("fakeMixedProvider");
            this.recorded = recorded;
            this.responses = List.of(responses);
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            recorded.add(msg);
            if (idx >= responses.size())
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_RESPONSE, "（测试 Provider 响应已耗尽）");
            return responses.get(idx++);
        }
    }

    static class FakeToolManager extends TLBaseModule {
        FakeToolManager() { super("fakeMixedToolManager"); }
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

    static class FakeExecutor extends TLBaseModule {
        private final TLMsg response;
        FakeExecutor(TLMsg response) {
            super("fakeMixedExecutor");
            this.response = response;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            return response;
        }
    }

    static class FakeSteering implements TurnSteering {
        private final List<SteerMessage> batch;
        FakeSteering(List<SteerMessage> batch) { this.batch = batch; }
        private boolean drained;
        @Override public List<SteerMessage> drainSteering(String sessionId) {
            if (drained) return List.of();
            drained = true;
            return batch;
        }
    }

    static class RecordingSink implements StreamSink {
        String finalText;
        @Override public void onChunk(String text) { }
        @Override public void onToolEvent(String toolName, String output) { }
        @Override public void onNarration(String text, boolean alreadyStreamed, int round) { }
        @Override public void onFinalText(String answer, boolean alreadyStreamed) { finalText = answer; }
        @Override public void onDone() { }
        @Override public void onError(String message) { }
    }

    static class FakeCommitter implements TurnCommitter {
        TurnRecord lastRecord;
        TurnOutcome lastOutcome;
        PendingInfo pending;
        int checkpointCount;
        @Override public void checkpoint(TurnRecord record) {
            lastRecord = record;
            checkpointCount++;
        }
        @Override public void checkpointPending(TurnRecord record, PendingInfo pending) {
            lastRecord = record;
            this.pending = pending;
            checkpointCount++;
        }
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
            return text;
        }
        @Override public String emptyHistoryPlaceholder(String finishReason) { return "（无输出）"; }
        @Override public void reportTokenUsage(String sessionId, String rootSid, String userId,
                                               long[] usage, long[] cache) { }
    }

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  ✓ " + name); }
        else { failed++; System.out.println("  ✗ " + name); }
    }
}
