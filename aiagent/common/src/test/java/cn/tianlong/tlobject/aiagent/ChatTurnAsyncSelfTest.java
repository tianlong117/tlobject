package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ChatTurn 异步工具（asyncHandle 协议）自测（runnable main，无 JUnit）。
 *
 * <p>守：① 工具结果带 asyncHandle → 登记 pending；模型无工具调用打算终答时不落终答，
 * 阻塞等待异步事件；终态事件注入历史（user 消息【异步任务完成】）后继续 LLM 并最终 Completed；
 * ② 进展事件（terminal=false）注入后 pending 仍在 → 继续等待，不提前收尾；
 * ③ pending 期间 submit_result 被拒（回喂工具消息，不提交）；事件到齐后可正常提交；
 * ④ 等待中取消 → 向工具模块发 cancelAsync（参数 asyncHandle）并 Aborted；
 * ⑤ 等待超时（seed.asyncWaitTimeoutMs）→ 取消 pending、注入超时说明、让模型继续收尾；
 * ⑥ 事件驱动追加迭代预算：maxIterations 用尽后终态事件注入仍允许下一轮 LLM 终答；
 * ⑦ 终态事件 files/deletedFiles 计入本轮文件归集（下载框）。</p>
 */
public class ChatTurnAsyncSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        testWaitAndInjectTerminalEvent();
        testProgressEventWaitsAgainThenTerminal();
        testSubmitResultBlockedWhilePending();
        testCancelDuringWaitCancelsHandle();
        testWaitTimeoutCancelsAndContinues();
        testEventBonusIterationBeyondMax();
        testPendingApprovalAnnotatesAsyncCancelled();
        testClarifiedAnnotatesAsyncCancelled();
        testProgressOnlyDoesNotInflateBonus();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    /** ① 等待 → 终态事件注入 → 下一轮 LLM 汇总 → Completed；文件归集进 report。 */
    static void testWaitAndInjectTerminalEvent() throws Exception {
        FakeAsyncSkill skill = new FakeAsyncSkill();
        List<TLMsg> requests = new ArrayList<>();
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests,
                ChatTurnMixedBatchSelfTest.toolCallResponse("dynamic_agent"),
                ChatTurnMixedBatchSelfTest.ok("任务已派发，等待完成…"),
                ChatTurnMixedBatchSelfTest.ok("汇总完成"));
        FakeAsyncEvents events = new FakeAsyncEvents();
        ScriptedExecutor exec = new ScriptedExecutor(asyncDispatch("call_1", "plan1"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        TurnSeed seed = seed(10, StreamSink.NullStreamSink.INSTANCE);
        Thread t = new Thread(() -> {
            sleepQuiet(120);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("planId", "plan1");
            data.put("files", new ArrayList<>(List.of("workspace/u1/report.md")));
            events.push(new TLAgentEvent.Event("plan1", TLAgentEvent.KIND_DONE,
                    "动态任务计划 plan1（已完成）：结果 X", true, data));
        });
        t.start();
        new ChatTurn("turn:test:asyncWait", seed,
                deps(provider, committer, new FakeToolManager(skill), exec, events)).run();
        t.join(2000);
        check("等待注入：终态 Completed", committer.lastOutcome instanceof TurnOutcome.Completed);
        check("等待注入：终答=事件后模型汇总", committer.lastOutcome != null
                && "汇总完成".equals(committer.lastOutcome.response()));
        check("等待注入：共 3 次 LLM 请求", requests.size() == 3);
        check("等待注入：第 3 次请求带【异步任务完成】事件与结果",
                requests.size() >= 3 && historyHas(requests.get(2), TLConversationHistory.Role.user,
                        "【异步任务完成】", "结果 X", "handle=plan1"));
        check("等待注入：事件消息进本轮历史",
                committer.lastRecord != null && historyHas(committer.lastRecord.history,
                        TLConversationHistory.Role.user, "【异步任务完成】"));
        check("等待注入：终态后不误发取消", skill.cancels.isEmpty());
        check("等待注入：事件 files 计入本轮文件归集",
                committer.lastRecord != null && committer.lastRecord.fileTracker != null
                        && String.join("|", committer.lastRecord.fileTracker.report("", "u1").files)
                        .replace('\\', '/').contains("workspace/u1/report.md"));
    }

    /** ② 进展事件只记入历史、不唤醒 LLM（继续等待）；终态到达才唤醒并汇总收尾。 */
    static void testProgressEventWaitsAgainThenTerminal() throws Exception {
        FakeAsyncSkill skill = new FakeAsyncSkill();
        List<TLMsg> requests = new ArrayList<>();
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests,
                ChatTurnMixedBatchSelfTest.toolCallResponse("dynamic_agent"),
                ChatTurnMixedBatchSelfTest.ok("等"),
                ChatTurnMixedBatchSelfTest.ok("最终汇总"));
        FakeAsyncEvents events = new FakeAsyncEvents();
        ScriptedExecutor exec = new ScriptedExecutor(asyncDispatch("call_1", "plan2"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        TurnSeed seed = seed(10, StreamSink.NullStreamSink.INSTANCE);
        Thread t = new Thread(() -> {
            sleepQuiet(100);
            events.push(new TLAgentEvent.Event("plan2", TLAgentEvent.KIND_PROGRESS,
                    "已完成 1/3", false, null));
            sleepQuiet(250);
            events.push(new TLAgentEvent.Event("plan2", TLAgentEvent.KIND_DONE,
                    "动态任务计划 plan2（已完成）：全部结果", true, null));
        });
        t.start();
        new ChatTurn("turn:test:asyncProgress", seed,
                deps(provider, committer, new FakeToolManager(skill), exec, events)).run();
        t.join(2000);
        check("进展事件：终态 Completed 且终答正确", committer.lastOutcome instanceof TurnOutcome.Completed
                && "最终汇总".equals(committer.lastOutcome.response()));
        check("进展事件：不唤醒模型（共 3 次 LLM 请求：派发 + 等待文本 + 终态后汇总；旧行为会是 4 次）",
                requests.size() == 3);
        check("进展事件：记录保留在终态后的请求历史（【异步任务进展】）",
                requests.size() >= 3 && historyHas(requests.get(2), TLConversationHistory.Role.user,
                        "【异步任务进展】", "已完成 1/3"));
        check("进展事件：同次请求历史带【异步任务完成】",
                requests.size() >= 3 && historyHas(requests.get(2), TLConversationHistory.Role.user,
                        "【异步任务完成】", "全部结果"));
        check("进展事件：未发取消", skill.cancels.isEmpty());
    }

    /** ③ pending 期间 submit_result 被拒（不提交、回喂工具消息），事件到齐后提交成功。 */
    static void testSubmitResultBlockedWhilePending() throws Exception {
        FakeAsyncSkill skill = new FakeAsyncSkill();
        List<TLMsg> requests = new ArrayList<>();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("summary", "提交的结果");
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests,
                ChatTurnMixedBatchSelfTest.toolCallResponse("dynamic_agent"),
                SubmitResultSelfTest.submitCallMsg("call_s1", payload),
                ChatTurnMixedBatchSelfTest.ok("等待中"),
                SubmitResultSelfTest.submitCallMsg("call_s2", payload));
        FakeAsyncEvents events = new FakeAsyncEvents();
        ScriptedExecutor exec = new ScriptedExecutor(asyncDispatch("call_1", "plan3"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        TurnSeed seed = seed(10, StreamSink.NullStreamSink.INSTANCE);
        SubmitResultController ctl = new SubmitResultController(true, false, 2, "desc",
                new LinkedHashMap<>(), args -> SubmitResultController.Validation.ok(args));
        Thread t = new Thread(() -> {
            sleepQuiet(120);
            events.push(new TLAgentEvent.Event("plan3", TLAgentEvent.KIND_DONE,
                    "动态任务计划 plan3（已完成）：结果", true, null));
        });
        t.start();
        new ChatTurn("turn:test:asyncSubmit", seed,
                deps(provider, committer, new FakeToolManager(skill), exec, events, ctl)).run();
        t.join(2000);
        check("submit 拦截：终态 Completed", committer.lastOutcome instanceof TurnOutcome.Completed);
        check("submit 拦截：最终 payload 已提交", committer.lastRecord != null
                && committer.lastRecord.submitPayload != null
                && "提交的结果".equals(committer.lastRecord.submitPayload.get("summary")));
        check("submit 拦截：共 4 次 LLM 请求", requests.size() == 4);
        check("submit 拦截：等待中调用 submit_result 被拒并回喂提示",
                requests.size() >= 3 && historyHas(requests.get(2),
                        TLConversationHistory.Role.tool, "暂不能提交最终结果"));
    }

    /** ④ 等待中取消 → 发 cancelAsync（带 asyncHandle）→ Aborted。 */
    static void testCancelDuringWaitCancelsHandle() throws Exception {
        FakeAsyncSkill skill = new FakeAsyncSkill();
        List<TLMsg> requests = new ArrayList<>();
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests,
                ChatTurnMixedBatchSelfTest.toolCallResponse("dynamic_agent"),
                ChatTurnMixedBatchSelfTest.ok("等待…"));
        FakeAsyncEvents events = new FakeAsyncEvents();
        ScriptedExecutor exec = new ScriptedExecutor(asyncDispatch("call_1", "plan4"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        AtomicBoolean cancel = new AtomicBoolean(false);
        TurnSeed seed = seedWithCancel(10, StreamSink.NullStreamSink.INSTANCE, cancel);
        Thread t = new Thread(() -> {
            sleepQuiet(120);
            cancel.set(true);
        });
        t.start();
        new ChatTurn("turn:test:asyncCancel", seed,
                deps(provider, committer, new FakeToolManager(skill), exec, events)).run();
        t.join(2000);
        check("等待取消：终态 Aborted(byUser)", committer.lastOutcome instanceof TurnOutcome.Aborted a
                && a.byUser());
        check("等待取消：向工具模块发 cancelAsync 且带 asyncHandle",
                skill.cancels.size() == 1
                        && "cancelAsync".equals(skill.cancels.get(0).getAction())
                        && "plan4".equals(skill.cancels.get(0).getStringParam("asyncHandle", "")));
        check("等待取消：取消消息带会话上下文",
                !skill.cancels.isEmpty()
                        && "s1".equals(skill.cancels.get(0).getSystemParam(AI_P_SESSIONID, ""))
                        && "u1".equals(skill.cancels.get(0).getSystemParam("userId", "")));
    }

    /** ⑤ 等待超时（seed.asyncWaitTimeoutMs）：取消 pending、注入超时说明、模型继续收尾。 */
    static void testWaitTimeoutCancelsAndContinues() throws Exception {
        FakeAsyncSkill skill = new FakeAsyncSkill();
        List<TLMsg> requests = new ArrayList<>();
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests,
                ChatTurnMixedBatchSelfTest.toolCallResponse("dynamic_agent"),
                ChatTurnMixedBatchSelfTest.ok("等待…"),
                ChatTurnMixedBatchSelfTest.ok("超时后收尾"));
        FakeAsyncEvents events = new FakeAsyncEvents();
        ScriptedExecutor exec = new ScriptedExecutor(asyncDispatch("call_1", "plan5"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        TurnSeed seed = seed(10, StreamSink.NullStreamSink.INSTANCE);
        seed.asyncWaitTimeoutMs = 150;
        new ChatTurn("turn:test:asyncTimeout", seed,
                deps(provider, committer, new FakeToolManager(skill), exec, events)).run();
        check("等待超时：终态 Completed 且模型基于超时说明收尾",
                committer.lastOutcome instanceof TurnOutcome.Completed
                        && "超时后收尾".equals(committer.lastOutcome.response()));
        check("等待超时：已取消未完成 handle", skill.cancels.size() == 1
                && "plan5".equals(skill.cancels.get(0).getStringParam("asyncHandle", "")));
        check("等待超时：超时说明注入历史后第 3 次请求可见",
                requests.size() == 3 && historyHas(requests.get(2),
                        TLConversationHistory.Role.user, "等待异步任务超时"));
        check("等待超时：排队事件已丢弃", !events.discarded.isEmpty());
    }

    /** ⑥ 事件注入追加迭代预算：maxIterations=2，事件驱动第 3 次 LLM 终答仍被允许。 */
    static void testEventBonusIterationBeyondMax() throws Exception {
        FakeAsyncSkill skill = new FakeAsyncSkill();
        List<TLMsg> requests = new ArrayList<>();
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests,
                ChatTurnMixedBatchSelfTest.toolCallResponse("dynamic_agent"),
                ChatTurnMixedBatchSelfTest.ok("等"),
                ChatTurnMixedBatchSelfTest.ok("事件后终答"));
        FakeAsyncEvents events = new FakeAsyncEvents();
        ScriptedExecutor exec = new ScriptedExecutor(asyncDispatch("call_1", "plan6"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        TurnSeed seed = seed(2, StreamSink.NullStreamSink.INSTANCE);
        Thread t = new Thread(() -> {
            sleepQuiet(100);
            events.push(new TLAgentEvent.Event("plan6", TLAgentEvent.KIND_DONE,
                    "动态任务计划 plan6 完成", true, null));
        });
        t.start();
        new ChatTurn("turn:test:asyncBonus", seed,
                deps(provider, committer, new FakeToolManager(skill), exec, events)).run();
        t.join(2000);
        check("迭代预算：终态 Completed（不是 Truncated）",
                committer.lastOutcome instanceof TurnOutcome.Completed);
        check("迭代预算：3 次 LLM 请求（基 2 + 事件驱动 1）", requests.size() == 3);
        check("迭代预算：终答=事件后回复", committer.lastOutcome != null
                && "事件后终答".equals(committer.lastOutcome.response()));
    }

    /** ⑧ N-02：审批暂停收口会取消在飞异步计划，并在断点历史里写入明确取消说明（含 handle/resume 提示）。 */
    static void testPendingApprovalAnnotatesAsyncCancelled() throws Exception {
        FakeAsyncSkill skill = new FakeAsyncSkill();
        List<TLMsg> requests = new ArrayList<>();
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests, ChatTurnMixedBatchSelfTest.toolCallResponse("dynamic_agent"));
        ScriptedExecutor exec = new ScriptedExecutor(pendingWithAsyncDispatch("call_1", "planP"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        TurnSeed seed = seed(10, StreamSink.NullStreamSink.INSTANCE);
        new ChatTurn("turn:test:asyncPendingAppr", seed,
                deps(provider, committer, new FakeToolManager(skill), exec, new FakeAsyncEvents())).run();
        check("N-02 待批暂停：终态 PendingApproval", committer.lastOutcome instanceof TurnOutcome.PendingApproval);
        check("N-02 待批暂停：已向工具模块发取消（planP）", skill.cancels.size() == 1
                && "planP".equals(skill.cancels.get(0).getStringParam("asyncHandle", "")));
        check("N-02 待批暂停：断点历史含取消说明（handle + resume 提示）",
                committer.pending != null && historyHas(committer.lastRecord.history,
                        TLConversationHistory.Role.user, "【异步任务已取消】", "planP", "resume=true"));
    }

    /** ⑧b N-02：澄清收口同样写取消说明（终答前注入历史）。 */
    static void testClarifiedAnnotatesAsyncCancelled() throws Exception {
        FakeAsyncSkill skill = new FakeAsyncSkill();
        List<TLMsg> requests = new ArrayList<>();
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests, ChatTurnMixedBatchSelfTest.toolCallResponse("dynamic_agent"));
        ScriptedExecutor exec = new ScriptedExecutor(clarifiedWithAsyncDispatch("call_1", "planC"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        TurnSeed seed = seed(10, StreamSink.NullStreamSink.INSTANCE);
        new ChatTurn("turn:test:asyncClarified", seed,
                deps(provider, committer, new FakeToolManager(skill), exec, new FakeAsyncEvents())).run();
        check("N-02 澄清收口：终态 Clarified", committer.lastOutcome instanceof TurnOutcome.Clarified);
        check("N-02 澄清收口：已向工具模块发取消（planC）", skill.cancels.size() == 1
                && "planC".equals(skill.cancels.get(0).getStringParam("asyncHandle", "")));
        check("N-02 澄清收口：历史含取消说明（handle + resume 提示）",
                committer.lastRecord != null && historyHas(committer.lastRecord.history,
                        TLConversationHistory.Role.user, "【异步任务已取消】", "planC", "resume=true"));
    }

    /** ⑨ N-08：等待期纯进展批次静默注入不计迭代预算（仅终态事件 +1）。 */
    static void testProgressOnlyDoesNotInflateBonus() throws Exception {
        FakeAsyncSkill skill = new FakeAsyncSkill();
        List<TLMsg> requests = new ArrayList<>();
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests,
                ChatTurnMixedBatchSelfTest.toolCallResponse("dynamic_agent"),
                ChatTurnMixedBatchSelfTest.ok("等"),
                ChatTurnMixedBatchSelfTest.toolCallResponse("dynamic_agent"),
                ChatTurnMixedBatchSelfTest.ok("不应到达（预算被进展事件虚增）"));
        FakeAsyncEvents events = new FakeAsyncEvents();
        ScriptedExecutor exec = new ScriptedExecutor(asyncDispatch("call_1", "planB"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        TurnSeed seed = seed(2, StreamSink.NullStreamSink.INSTANCE);
        Thread t = new Thread(() -> {
            sleepQuiet(100);
            events.push(new TLAgentEvent.Event("planB", TLAgentEvent.KIND_PROGRESS, "1/2", false, null));
            sleepQuiet(250);
            events.push(new TLAgentEvent.Event("planB", TLAgentEvent.KIND_DONE, "完成", true, null));
        });
        t.start();
        new ChatTurn("turn:test:asyncBonusNotInflated", seed,
                deps(provider, committer, new FakeToolManager(skill), exec, events)).run();
        t.join(2000);
        check("N-08 进展事件不虚增预算：终态事件后仅多 1 轮（limit=2+1）→ Truncated",
                committer.lastOutcome instanceof TurnOutcome.Truncated);
        check("N-08 进展事件不虚增预算：共 3 次 LLM 请求（旧实现进展+终态各 +1 会是 4 次）",
                requests.size() == 3);
    }

    static TLMsg pendingWithAsyncDispatch(String toolCallId, String handle) {
        TLToolExecutor.ToolResult tr = new TLToolExecutor.ToolResult(toolCallId,
                "已异步派发动态任务计划 " + handle);
        tr.finalStatus = "done";
        tr.asyncHandle = handle;
        tr.asyncCancelAction = "cancelAsync";
        List<TLToolExecutor.ToolResult> rs = new ArrayList<>();
        rs.add(tr);
        return new TLMsg().setParam(RESULT, true).setParam("results", rs)
                .setParam("pendingApproval", true)
                .setParam("approvalId", "appr1")
                .setParam("pendingToolCallId", toolCallId)
                .setParam("finalResponse", "需要审批");
    }

    static TLMsg clarifiedWithAsyncDispatch(String toolCallId, String handle) {
        TLToolExecutor.ToolResult tr = new TLToolExecutor.ToolResult(toolCallId,
                "已异步派发动态任务计划 " + handle);
        tr.finalStatus = "done";
        tr.asyncHandle = handle;
        tr.asyncCancelAction = "cancelAsync";
        List<TLToolExecutor.ToolResult> rs = new ArrayList<>();
        rs.add(tr);
        return new TLMsg().setParam(RESULT, true).setParam("results", rs)
                .setParam("clarified", true)
                .setParam("finalResponse", "需要确认：用哪版？")
                .setParam("clarificationQuestion", "用哪版？");
    }

    // ==================== 夹具 ====================

    static TurnSeed seed(int maxIter, StreamSink sink) {
        return seedWithCancel(maxIter, sink, new AtomicBoolean(false));
    }

    static TurnSeed seedWithCancel(int maxIter, StreamSink sink, AtomicBoolean cancel) {
        TLMsg req = new TLMsg().setParam(AI_P_USERMESSAGE, "hi");
        return new TurnSeed(req, "s1", "s1", "r1", "u1", "agent", "hi",
                TurnPlan.NORMAL, new ArrayList<>(), 0, null, null,
                List.of(), "test-model", 0.0, 0,
                "off", false, false, false, maxIter, 0, true, 2,
                sink, cancel::get, null);
    }

    static TurnDeps deps(ChatTurnMixedBatchSelfTest.QueueProvider provider,
                         ChatTurnMixedBatchSelfTest.FakeCommitter committer,
                         TLBaseModule toolManager, TLBaseModule executor,
                         TurnAsyncEvents asyncEvents) {
        return deps(provider, committer, toolManager, executor, asyncEvents, null);
    }

    static TurnDeps deps(ChatTurnMixedBatchSelfTest.QueueProvider provider,
                         ChatTurnMixedBatchSelfTest.FakeCommitter committer,
                         TLBaseModule toolManager, TLBaseModule executor,
                         TurnAsyncEvents asyncEvents, SubmitResultController ctl) {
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
                new ChatTurnMixedBatchSelfTest.FakeSteering(List.of()), ctl, asyncEvents);
    }

    static TLMsg asyncDispatch(String toolCallId, String handle) {
        TLToolExecutor.ToolResult tr = new TLToolExecutor.ToolResult(toolCallId,
                "已异步派发动态任务计划 " + handle + "（3 项子任务）");
        tr.finalStatus = "done";
        tr.asyncHandle = handle;
        tr.asyncCancelAction = "cancelAsync";
        List<TLToolExecutor.ToolResult> results = new ArrayList<>();
        results.add(tr);
        return new TLMsg().setParam(RESULT, true).setParam("results", results);
    }

    static class FakeToolManager extends TLBaseModule {
        private final TLBaseModule skill;

        FakeToolManager(TLBaseModule skill) {
            super("fakeAsyncToolManager");
            this.skill = skill;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            @SuppressWarnings("unchecked")
            List<TLToolCall> calls = (List<TLToolCall>) msg.getListParam(AI_P_TOOLCALLS, List.of());
            List<TLToolExecutor.ToolTask> tasks = new ArrayList<>();
            for (TLToolCall c : calls) {
                TLToolExecutor.ToolTask t = new TLToolExecutor.ToolTask();
                t.toolCallId = c.getId();
                t.module = skill;
                t.moduleName = skill.getName();
                t.functionName = c.getFunctionName();
                t.action = SKILL_EXECUTE;
                t.args = c.getArguments();
                tasks.add(t);
            }
            return createMsg().setParam("tasks", tasks);
        }
    }

    static class FakeAsyncSkill extends TLBaseModule {
        final List<TLMsg> cancels = new ArrayList<>();

        FakeAsyncSkill() { super("fakeAsyncSkill"); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if ("cancelAsync".equals(msg.getAction())) {
                cancels.add(msg);
                return createMsg().setParam(RESULT, true);
            }
            return createMsg().setParam(RESULT, true);
        }
    }

    /** 单脚本执行器：第一次返回预置异步派发结果；后续返回空结果。 */
    static class ScriptedExecutor extends TLBaseModule {
        private final TLMsg first;
        private boolean used;

        ScriptedExecutor(TLMsg first) {
            super("scriptedAsyncExecutor");
            this.first = first;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if (!used) {
                used = true;
                return first;
            }
            return createMsg().setParam(RESULT, true)
                    .setParam("results", new ArrayList<>());
        }
    }

    static class FakeAsyncEvents implements TurnAsyncEvents {
        final Object lock = new Object();
        final List<TLAgentEvent.Event> q = new ArrayList<>();
        final List<Set<String>> discarded = new ArrayList<>();

        @Override public List<TLAgentEvent.Event> drain(String sessionId) {
            synchronized (lock) {
                List<TLAgentEvent.Event> out = new ArrayList<>(q);
                q.clear();
                return out;
            }
        }

        @Override public boolean await(String sessionId, long timeoutMs) throws InterruptedException {
            synchronized (lock) {
                if (!q.isEmpty()) return true;
                lock.wait(timeoutMs > 0 ? timeoutMs : 50);
                return !q.isEmpty();
            }
        }

        @Override public void discard(String sessionId, Set<String> handles) {
            synchronized (lock) {
                discarded.add(new HashSet<>(handles));
                q.removeIf(e -> e != null && handles.contains(e.handle));
            }
        }

        void push(TLAgentEvent.Event e) {
            synchronized (lock) {
                q.add(e);
                lock.notifyAll();
            }
        }
    }

    static boolean historyContains(List<TLMsg> requests, TLConversationHistory.Role role, String text) {
        if (requests == null) return false;
        for (TLMsg req : requests) {
            if (historyHas(req, role, text)) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    static boolean historyHas(TLMsg req, TLConversationHistory.Role role, String... texts) {
        if (req == null) return false;
        Object h = req.getParam(AI_P_MESSAGEHISTORY);
        return h instanceof List && historyHas((List<TLConversationHistory>) h, role, texts);
    }

    static boolean historyHas(List<TLConversationHistory> history, TLConversationHistory.Role role,
                              String... texts) {
        if (history == null) return false;
        for (TLConversationHistory m : history) {
            if (m == null || m.getRole() != role) continue;
            String c = m.getContent();
            if (c == null) continue;
            boolean all = true;
            for (String t : texts) {
                if (t != null && !c.contains(t)) { all = false; break; }
            }
            if (all) return true;
        }
        return false;
    }

    static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  ✓ " + name); }
        else { failed++; System.out.println("  ✗ " + name); }
    }
}
