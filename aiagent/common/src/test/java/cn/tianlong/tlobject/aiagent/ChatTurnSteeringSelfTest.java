package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

/** ChatTurn 轮内插话注入自测（runnable main，无 JUnit）。 */
public class ChatTurnSteeringSelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    @SuppressWarnings("unchecked")
    public static void main(String[] args) {
        // 1) 循环顶部注入：第一次 LLM 请求就能看到插话
        {
            List<TLMsg> requests = new ArrayList<>();
            QueueProvider provider = new QueueProvider(requests, ok("终答"));
            FakeSteering steering = new FakeSteering(List.of(msg("steer_1", "改第8项")));
            FakeCommitter committer = new FakeCommitter();
            turn(provider, committer, steering, StreamSink.NullStreamSink.INSTANCE).run();
            check("顶部注入：Completed", committer.lastOutcome instanceof TurnOutcome.Completed);
            check("顶部注入：首次请求含插话", hasUser(requests.get(0), "改第8项"));
            check("顶部注入：包装文案", hasUser(requests.get(0), "【用户插话·当前任务执行中】"));
        }

        // 2) 终答前拦截：第一次 drain 为空，终答分支 drain 到插话 → 不以此答收尾，续跑
        {
            List<TLMsg> requests = new ArrayList<>();
            QueueProvider provider = new QueueProvider(requests, ok("初答"), ok("终答"));
            FakeSteering steering = new FakeSteering(List.of(),
                    List.of(msg("steer_2", "第8项改成Word")));
            FakeCommitter committer = new FakeCommitter();
            turn(provider, committer, steering, StreamSink.NullStreamSink.INSTANCE).run();
            check("终答拦截：两次请求", requests.size() == 2);
            check("终答拦截：第二次请求含插话", hasUser(requests.get(1), "第8项改成Word"));
            check("终答拦截：终答为第二次", committer.lastOutcome instanceof TurnOutcome.Completed
                    && "终答".equals(((TurnOutcome.Completed) committer.lastOutcome).response()));
            check("终答拦截：初答未落 history",
                    !historyContains(committer.lastRecord.history, "初答"));
            check("终答拦截：插话已落 history",
                    historyContains(committer.lastRecord.history, "第8项改成Word"));
        }

        // 3) 首轮流式正文已进 UI：终答前拦截时封印为过程气泡（onNarration alreadyStreamed=true）
        {
            List<TLMsg> requests = new ArrayList<>();
            QueueProvider provider = new QueueProvider(requests, ok("初答"), ok("终答"));
            FakeSteering steering = new FakeSteering(List.of(),
                    List.of(msg("steer_3", "第9项加说明")));
            FakeCommitter committer = new FakeCommitter();
            RecordingSink sink = new RecordingSink();
            turn(provider, committer, steering, sink).run();
            check("流式封印：一次 narration", sink.narrations.size() == 1);
            check("流式封印：alreadyStreamed=true",
                    sink.streamed.size() == 1 && Boolean.TRUE.equals(sink.streamed.get(0)));
            check("流式封印：文本为初答", "初答".equals(sink.narrations.get(0)));
        }

        // 4) 无插话不改变行为：单次 Completed，不多请求
        {
            List<TLMsg> requests = new ArrayList<>();
            QueueProvider provider = new QueueProvider(requests, ok("唯一终答"));
            FakeSteering steering = new FakeSteering();
            FakeCommitter committer = new FakeCommitter();
            turn(provider, committer, steering, StreamSink.NullStreamSink.INSTANCE).run();
            check("无插话：一次请求", requests.size() == 1);
            check("无插话：Completed", committer.lastOutcome instanceof TurnOutcome.Completed
                    && "唯一终答".equals(((TurnOutcome.Completed) committer.lastOutcome).response()));
        }

        // 5) directOutput 直出分支拦截：直出结果回注后继续，不被短路
        {
            List<TLMsg> requests = new ArrayList<>();
            QueueProvider provider = new QueueProvider(requests,
                    toolCallResponse("poemWorkflow"), ok("终答2"));
            FakeSteering steering = new FakeSteering(List.of(),
                    List.of(msg("steer_4", "第8项改成Word")));
            FakeCommitter committer = new FakeCommitter();
            boolean[] executed = {false};
            TurnDeps deps = deps(provider, committer, steering,
                    new FakeToolManager(), new FakeDirectExecutor(executed, "直出诗"),
                    StreamSink.NullStreamSink.INSTANCE);
            ChatTurn turn = new ChatTurn("turn:test:direct",
                    seed(StreamSink.NullStreamSink.INSTANCE, List.of(), 2, "hi",
                            new ArrayList<>()), deps);
            turn.run();
            check("直出拦截：工具已执行", executed[0]);
            check("直出拦截：两次请求", requests.size() == 2);
            check("直出拦截：第二次请求含插话", hasUser(requests.get(1), "第8项改成Word"));
            check("直出拦截：终答为第二次", committer.lastOutcome instanceof TurnOutcome.Completed
                    && "终答2".equals(((TurnOutcome.Completed) committer.lastOutcome).response()));
        }

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    static ChatTurn turn(QueueProvider provider, FakeCommitter committer,
                         TurnSteering steering, StreamSink sink) {
        List<TLConversationHistory> history = new ArrayList<>();
        TurnSeed seed = seed(sink, history, 2, "hi", new ArrayList<>());
        return new ChatTurn("turn:test", seed, deps(provider, committer, steering,
                null, null, sink));
    }

    static TurnDeps deps(QueueProvider provider, FakeCommitter committer,
                         TurnSteering steering, TLBaseModule toolManager,
                         TLBaseModule executor, StreamSink sink) {
        AttachmentPipeline attachments = new AttachmentPipeline(null);
        return new TurnDeps(null, null, provider, toolManager, executor,
                (history, memory, roundStartIdx) -> new ArrayList<>(history),
                committer, new FakeObserver(), attachments,
                new ToolResultAppender(attachments), null, steering);
    }

    static TurnSeed seed(StreamSink sink, List<TLConversationHistory> history,
                         int todoGateMaxRetries, String userMessage,
                         List<TLFunctionDefinition> toolDefs) {
        TLMsg req = new TLMsg().setParam(AI_P_USERMESSAGE, userMessage);
        return new TurnSeed(req, "s1", "s1", "r1", "u1", "agent", userMessage,
                TurnPlan.NORMAL, history, 0, null, null,
                toolDefs, "test-model", 0.0, 0,
                "off", false, false, false, 10, 0, true, todoGateMaxRetries,
                sink, () -> false, null);
    }

    static SteerMessage msg(String id, String text) {
        return new SteerMessage(id, text, "u1", "login1");
    }

    static TLMsg ok(String response) {
        return new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, response);
    }

    static TLMsg toolCallResponse(String functionName) {
        TLToolCall tc = new TLToolCall();
        tc.setId("call_1");
        tc.setFunctionName(functionName);
        tc.setArguments(new java.util.HashMap<>());
        List<TLToolCall> calls = new ArrayList<>();
        calls.add(tc);
        return new TLMsg().setParam(RESULT, true)
                .setParam("hasToolCalls", true)
                .setParam(AI_P_TOOLCALLS, calls);
    }

    @SuppressWarnings("unchecked")
    static boolean hasUser(TLMsg request, String text) {
        Object raw = request.getParam(AI_P_MESSAGEHISTORY);
        if (!(raw instanceof List)) return false;
        for (TLConversationHistory h : (List<TLConversationHistory>) raw) {
            if (h.getRole() == TLConversationHistory.Role.user
                    && h.getContent() != null && h.getContent().contains(text)) return true;
        }
        return false;
    }

    static boolean historyContains(List<TLConversationHistory> history, String text) {
        if (history == null) return false;
        for (TLConversationHistory h : history)
            if (h.getContent() != null && h.getContent().contains(text)) return true;
        return false;
    }

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  ✓ " + name); }
        else { failed++; System.out.println("  ✗ " + name); }
    }

    /** 按调用顺序返回预置插话批次；耗尽返回空。 */
    static class FakeSteering implements TurnSteering {
        private final Deque<List<SteerMessage>> batches = new ArrayDeque<>();
        @SafeVarargs
        FakeSteering(List<SteerMessage>... batches) {
            this.batches.addAll(Arrays.asList(batches));
        }
        @Override public List<SteerMessage> drainSteering(String sessionId) {
            return batches.isEmpty() ? List.of() : batches.poll();
        }
    }

    /** 依次返回预置响应，并记录每次 LLM 请求（含发送视图）。 */
    static class QueueProvider extends TLBaseModule {
        private final List<TLMsg> recorded;
        private final List<TLMsg> responses;
        private int idx;
        QueueProvider(List<TLMsg> recorded, TLMsg... responses) {
            super("fakeSteerProvider");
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
        FakeToolManager() { super("fakeSteerToolManager"); }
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

    static class FakeDirectExecutor extends TLBaseModule {
        private final boolean[] executed;
        private final String text;
        FakeDirectExecutor(boolean[] executed, String text) {
            super("fakeSteerDirectExecutor");
            this.executed = executed;
            this.text = text;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            executed[0] = true;
            @SuppressWarnings("unchecked")
            List<TLToolExecutor.ToolTask> tasks =
                    (List<TLToolExecutor.ToolTask>) msg.getListParam("tasks", List.of());
            List<TLToolExecutor.ToolResult> results = new ArrayList<>();
            for (TLToolExecutor.ToolTask t : tasks)
                results.add(new TLToolExecutor.ToolResult(t.toolCallId, text));
            return createMsg().setParam(RESULT, true)
                    .setParam(AI_P_FINALANSWER, true)
                    .setParam("finalResponse", text)
                    .setParam("results", results);
        }
    }

    static class RecordingSink implements StreamSink {
        final List<String> narrations = new ArrayList<>();
        final List<Boolean> streamed = new ArrayList<>();
        String finalText;
        @Override public void onChunk(String text) { }
        @Override public void onToolEvent(String toolName, String output) { }
        @Override public void onNarration(String text, boolean alreadyStreamed, int round) {
            narrations.add(text);
            streamed.add(alreadyStreamed);
        }
        @Override public void onFinalText(String answer, boolean alreadyStreamed) {
            finalText = answer;
        }
        @Override public void onDone() { }
        @Override public void onError(String message) { }
    }

    static class FakeCommitter implements TurnCommitter {
        TurnRecord lastRecord;
        TurnOutcome lastOutcome;
        @Override public void checkpoint(TurnRecord record) { lastRecord = record; }
        @Override public void checkpointPending(TurnRecord record, PendingInfo pending) {
            lastRecord = record;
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
}
