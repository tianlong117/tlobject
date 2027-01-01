package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 截断续写拼接（finish_reason=length/incomplete，借鉴龙小智 joinTruncated）自测（runnable main）。
 *
 * <p>覆盖：length 后自动续写并拼接全文（中间段不加截断提示）；续写用尽仍 length → 拼接+提示+
 * outputTruncated；开关关闭行为不变（不续写、仍 outputTruncated 标记）；incomplete 同样续写；
 * 续写后改走工具调用 → 旧段不参与最终拼接；TurnRecord.finishReason/outputTruncated 写入。
 */
public class ChatTurnLengthContinueSelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    public static void main(String[] args) {
        testContinueJoin();
        testContinueExhaustedStillTruncated();
        testDisabledBehaviorUnchanged();
        testIncompleteContinue();
        testToolCallAfterContinueClearsSegments();
        System.out.println("\n[ChatTurnLengthContinueSelfTest] pass=" + passed + " fail=" + failed);
        if (failed > 0) System.exit(1);
    }

    static void testContinueJoin() {
        Flow f = new Flow(true, 1);
        f.provider.add(finalResponse("第一段", "length"));
        f.provider.add(finalResponse("第二段", "stop"));
        f.run();
        String resp = f.committer.lastOutcome.response();
        check("1 length 后自动续写并拼接全文", resp.equals("第一段\n第二段")
                && f.committer.lastOutcome instanceof TurnOutcome.Completed);
        check("2 中间段不加入截断提示（最终无 [TRUNC]）", !resp.contains("[TRUNC]"));
        check("3 一次续写只多用 1 次 LLM 请求（共 2 次）", f.provider.idx == 2);
        check("4 TurnRecord：finishReason=stop、outputTruncated=false",
                "stop".equals(f.committer.lastRecord.finishReason)
                        && !f.committer.lastRecord.outputTruncated);
        // history：assistant 第一段 + hidden user 继续 + assistant 拼接全文
        List<TLConversationHistory> h = f.committer.lastRecord.history;
        boolean hasPartial = false, hasContinue = false, hasJoined = false;
        for (TLConversationHistory x : h) {
            if (x.getRole() == TLConversationHistory.Role.assistant
                    && "第一段".equals(x.getContent())) hasPartial = true;
            if (x.getRole() == TLConversationHistory.Role.user
                    && x.getContent() != null && x.getContent().contains("继续")
                    && x.getContent().contains("接着写")) hasContinue = true;
            if (x.getRole() == TLConversationHistory.Role.assistant
                    && "第一段\n第二段".equals(x.getContent())) hasJoined = true;
        }
        check("5 history 含中间段 + 续写指令 + 最终拼接", hasPartial && hasContinue && hasJoined);
    }

    static void testContinueExhaustedStillTruncated() {
        Flow f = new Flow(true, 1);
        f.provider.add(finalResponse("甲", "length"));
        f.provider.add(finalResponse("乙", "length"));
        f.run();
        String resp = f.committer.lastOutcome.response();
        check("6 续写用尽仍截断：拼接全文 + 截断提示", resp.equals("甲\n乙[TRUNC]"));
        check("7 续写用尽仍截断：outputTruncated=true、finishReason=length",
                f.committer.lastRecord.outputTruncated
                        && "length".equals(f.committer.lastRecord.finishReason));
        check("8 续写上限 1 → 共 2 次 LLM 请求（不再续）", f.provider.idx == 2);
    }

    static void testDisabledBehaviorUnchanged() {
        Flow f = new Flow(false, 1);
        f.provider.add(finalResponse("半截", "length"));
        f.provider.add(finalResponse("不应被消费", "stop"));
        f.run();
        String resp = f.committer.lastOutcome.response();
        check("9 开关关闭：不续写、加截断提示（原行为）", resp.equals("半截[TRUNC]") && f.provider.idx == 1);
        check("10 开关关闭：仍标记 outputTruncated + finishReason=length",
                f.committer.lastRecord.outputTruncated
                        && "length".equals(f.committer.lastRecord.finishReason));
    }

    static void testIncompleteContinue() {
        Flow f = new Flow(true, 1);
        f.provider.add(finalResponse("上半", "incomplete"));
        f.provider.add(finalResponse("下半", "stop"));
        f.run();
        check("11 incomplete 同样触发续写拼接（最终无提示）",
                f.committer.lastOutcome.response().equals("上半\n下半")
                        && !f.committer.lastRecord.outputTruncated);
    }

    static void testToolCallAfterContinueClearsSegments() {
        Flow f = new Flow(true, 1);
        f.provider.add(finalResponse("前段", "length"));
        // 续写后模型改走工具调用：旧段已在 history，不参与最终拼接
        f.provider.add(new TLMsg().setParam(RESULT, true).setParam("hasToolCalls", true)
                .setParam(AI_P_TOOLCALLS, new ArrayList<>(List.of(
                        new TLToolCall("tc1", "my_tool", new LinkedHashMap<>(Map.of("i", 1)))))));
        f.provider.add(finalResponse("终答", "stop"));
        f.run();
        String resp = f.committer.lastOutcome.response();
        check("12 续写后改走工具调用：最终答案不拼接旧段", "终答".equals(resp)
                && f.executor.executed == 1 && f.committer.lastOutcome instanceof TurnOutcome.Completed);
    }

    // ======================== 测试流 ========================

    static class Flow {
        final QueueProvider provider = new QueueProvider();
        final FakeCommitter committer = new FakeCommitter();
        final FakeToolExecutor executor = new FakeToolExecutor();
        final boolean autoContinue;
        final int maxContinue;

        Flow(boolean autoContinue, int maxContinue) {
            this.autoContinue = autoContinue;
            this.maxContinue = maxContinue;
        }

        void run() {
            List<TLConversationHistory> history = new ArrayList<>();
            history.add(new TLConversationHistory(TLConversationHistory.Role.user, "写长文"));
            TurnSeed seed = new TurnSeed(new TLMsg(), "s1", "s1", "r1", "u1", "agent", "写长文",
                    TurnPlan.NORMAL, history, 0, null, null,
                    new ArrayList<>(), "test-model", 0.0, 0,
                    "off", false, false, false, 10, 0, true, 0,
                    StreamSink.NullStreamSink.INSTANCE, () -> false, null);
            seed.autoContinueOnLength = autoContinue;
            seed.continueOnLengthMax = maxContinue;
            AttachmentPipeline attachments = new AttachmentPipeline(null);
            TurnDeps deps = new TurnDeps(null, null, provider, new FakeToolManager(), executor,
                    (hist, memory, roundStartIdx) -> new ArrayList<>(hist),
                    committer, new FakeObserver(), attachments,
                    new ToolResultAppender(attachments), null);
            // 模拟真实 withTruncationNotice（length/incomplete 加后缀）
            TurnDeps capturing = new TurnDeps(null, null, provider, new FakeToolManager(), executor,
                    (hist, memory, roundStartIdx) -> new ArrayList<>(hist),
                    committer, new FakeObserverWithTruncation(), attachments,
                    new ToolResultAppender(attachments), null);
            new ChatTurn("turn:test:lengthContinue", seed, capturing).run();
        }
    }

    static TLMsg finalResponse(String text, String finishReason) {
        return new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, text)
                .setParam(AI_P_FINISH_REASON, finishReason);
    }

    static class QueueProvider extends TLBaseModule {
        private final List<TLMsg> responses = new ArrayList<>();
        int idx;
        QueueProvider() { super("lenContProvider"); }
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
        FakeToolManager() { super("lenContToolManager"); }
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
        FakeToolExecutor() { super("lenContToolExecutor"); }
        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            @SuppressWarnings("unchecked")
            List<TLToolExecutor.ToolTask> tasks =
                    (List<TLToolExecutor.ToolTask>) msg.getListParam("tasks", List.of());
            List<TLToolExecutor.ToolResult> results = new ArrayList<>();
            for (TLToolExecutor.ToolTask t : tasks) {
                executed++;
                TLToolExecutor.ToolResult tr =
                        new TLToolExecutor.ToolResult(t.toolCallId, "工具输出");
                tr.finalStatus = TOOL_STATUS_DONE;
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

    /** 与真实 TLAiAgent.withTruncationNoticeText 同口径：length/incomplete 加 [TRUNC] 后缀。 */
    static class FakeObserverWithTruncation extends FakeObserver {
        @Override public String withTruncationNotice(String text, String finishReason) {
            String t = text == null ? "" : text;
            if ("length".equals(finishReason) || "incomplete".equals(finishReason))
                return t + "[TRUNC]";
            return t;
        }
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) passed++; else failed++;
    }
}
