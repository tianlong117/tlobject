package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内置结果处理函数 submit_result 自测（runnable main，无 JUnit——仓库惯例）。
 *
 * <p>覆盖：默认参数校验（summary 必填 / data 必须对象）、自定义 schema、子类钩子；
 * 合法提交收尾并产出提交载荷；非法回喂重试；混批拒绝；required 模式未调用门禁
 * （提醒续跑/用尽失败 submit_result_missing）；optional 模式不拦；直出不要求提交。</p>
 *
 * <p>失败退出码 1。</p>
 */
public class SubmitResultSelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    public static void main(String[] args) {
        testValidation();
        testCustomSchema();
        testHookRejection();
        testValidSubmitCompletes();
        testInvalidThenValid();
        testMixedBatchRejected();
        testRequiredMissingExhausted();
        testRequiredMissingReminderThenSubmit();
        testOptionalPlainCompletes();
        testDirectAnswerSkipsSubmitGate();
        testClarificationSkipsSubmitGate();
        testSubmitAllowedWhenBudgetExhausted();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    // ==================== TLAiAgent 校验逻辑 ====================

    static void testValidation() {
        ProbeAgent a = new ProbeAgent();
        check("缺 summary 失败", !a.validate(new LinkedHashMap<>()).ok);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("summary", "   ");
        check("空白 summary 失败", !a.validate(m).ok);
        m.put("summary", "ok");
        m.put("data", "not-object");
        check("data 非对象失败", !a.validate(m).ok && a.validate(m).error.contains("data"));
        Map<String, Object> good = new LinkedHashMap<>();
        good.put("summary", " 摘要 ");
        good.put("content", " 正文 ");
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("x", 1);
        good.put("data", d);
        SubmitResultController.Validation v = a.validate(good);
        check("合法提交通过并规范化 payload",
                v.ok && "摘要".equals(v.payload.get("summary"))
                        && " 正文 ".equals(v.payload.get("content"))
                        && d.equals(v.payload.get("data")));
        Map<String, Object> noData = new LinkedHashMap<>();
        noData.put("summary", "只有摘要");
        SubmitResultController.Validation v2 = a.validate(noData);
        check("仅 summary 合法", v2.ok && v2.payload.get("summary").equals("只有摘要")
                && !v2.payload.containsKey("data"));
        check("content 非字符串失败", !a.validate(Map.of("summary", "s", "content", 123)).ok);
    }

    static void testCustomSchema() {
        ProbeAgent a = new ProbeAgent();
        a.submitResultSchema = "{\"type\":\"object\",\"properties\":{"
                + "\"items\":{\"type\":\"array\"},\"price\":{\"type\":\"number\"},"
                + "\"level\":{\"type\":\"string\",\"enum\":[\"high\",\"low\"]}},"
                + "\"required\":[\"items\"]}";
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("summary", "s");
        args.put("data", new LinkedHashMap<>(Map.of("price", 1.5)));
        SubmitResultController.Validation v1 = a.validate(args);
        check("自定义 schema：缺 required items 失败", !v1.ok && v1.error.contains("items"));
        Map<String, Object> d2 = new LinkedHashMap<>();
        d2.put("items", List.of("a"));
        d2.put("price", "not-number");
        Map<String, Object> args2 = new LinkedHashMap<>();
        args2.put("summary", "s");
        args2.put("data", d2);
        SubmitResultController.Validation v2 = a.validate(args2);
        check("自定义 schema：price 类型不符失败", !v2.ok && v2.error.contains("price"));
        Map<String, Object> d3 = new LinkedHashMap<>();
        d3.put("items", List.of("a"));
        d3.put("price", 2);
        d3.put("level", "high");
        Map<String, Object> args3 = new LinkedHashMap<>();
        args3.put("summary", "s");
        args3.put("data", d3);
        check("自定义 schema：合法 data 通过", a.validate(args3).ok);
        d3.put("level", "middle");
        check("自定义 schema：enum 外取值失败", !a.validate(args3).ok);
    }

    static void testHookRejection() {
        ProbeAgent a = new ProbeAgent();
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("summary", "reject");
        SubmitResultController.Validation v = a.validate(args);
        check("子类钩子拒绝生效", !v.ok && v.error.contains("hook rejected"));
        args.put("summary", "accept");
        check("子类钩子放行", a.validate(args).ok);
    }

    // ==================== ChatTurn 集成 ====================

    static void testValidSubmitCompletes() {
        List<TLMsg> requests = new ArrayList<>();
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("summary", "完成了");
        args.put("content", "交付正文内容");
        args.put("data", new LinkedHashMap<>(Map.of("k", 1)));
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests, submitCallMsg("call_1", args));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        CountingExecutor executor = new CountingExecutor();
        ChatTurn turn = new ChatTurn("turn:test:submitOk",
                ChatTurnMixedBatchSelfTest.seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE),
                deps(provider, committer, executor, controller(true, 2)));
        turn.run();
        check("合法提交：终态 Completed", committer.lastOutcome instanceof TurnOutcome.Completed);
        check("合法提交：记录 submitPayload summary/content/data",
                committer.lastRecord != null && committer.lastRecord.submitPayload != null
                        && "完成了".equals(committer.lastRecord.submitPayload.get("summary"))
                        && "交付正文内容".equals(committer.lastRecord.submitPayload.get("content"))
                        && committer.lastRecord.submitPayload.get("data") instanceof Map);
        List<TLConversationHistory> h = committer.lastRecord.history;
        check("合法提交：工具执行器未被调用", executor.calls == 0);
        check("合法提交：history 含 tool ack + 终答正文",
                ChatTurnMixedBatchSelfTest.hasToolMsg(h, "call_1", "已接收")
                        && lastAssistantContent(h).equals("交付正文内容"));
        check("合法提交：只发起 1 次 LLM 请求（不再续跑）", requests.size() == 1);
    }

    static void testInvalidThenValid() {
        List<TLMsg> requests = new ArrayList<>();
        Map<String, Object> bad = new LinkedHashMap<>();
        bad.put("content", "缺摘要");
        Map<String, Object> good = new LinkedHashMap<>();
        good.put("summary", "修正后摘要");
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests, submitCallMsg("call_1", bad), submitCallMsg("call_2", good));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        CountingExecutor executor = new CountingExecutor();
        new ChatTurn("turn:test:submitInvalidRetry",
                ChatTurnMixedBatchSelfTest.seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE),
                deps(provider, committer, executor, controller(true, 2))).run();
        check("非法后修正：终态 Completed", committer.lastOutcome instanceof TurnOutcome.Completed);
        check("非法后修正：submitPayload 为第二次提交",
                committer.lastRecord.submitPayload != null
                        && "修正后摘要".equals(committer.lastRecord.submitPayload.get("summary")));
        List<TLConversationHistory> h = committer.lastRecord.history;
        check("非法后修正：首次错误回喂模型",
                ChatTurnMixedBatchSelfTest.hasToolMsg(h, "call_1", "参数不合法")
                        && ChatTurnMixedBatchSelfTest.hasToolMsg(h, "call_2", "已接收"));
        check("非法后修正：2 次 LLM 请求", requests.size() == 2);
        // 2026-12-31 审计1231-3 N3：非法回喂追加了 history 消息 → 置 historyDirty，下一个顶部安全点补写 checkpoint
        check("N3 非法回喂后顶部安全点补写 checkpoint（historyDirty）",
                committer.checkpointCount >= 1);
    }

    static void testMixedBatchRejected() {
        List<TLMsg> requests = new ArrayList<>();
        List<TLToolCall> calls = new ArrayList<>();
        calls.add(new TLToolCall("call_1", "fn_exec", new HashMap<>()));
        calls.add(new TLToolCall("call_2", "submit_result", new LinkedHashMap<>(Map.of("summary", "s"))));
        TLMsg mixed = new TLMsg().setParam(RESULT, true).setParam("hasToolCalls", true)
                .setParam(AI_P_TOOLCALLS, calls);
        Map<String, Object> good = new LinkedHashMap<>();
        good.put("summary", "单独提交");
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests, mixed, submitCallMsg("call_3", good));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        CountingExecutor executor = new CountingExecutor();
        new ChatTurn("turn:test:submitMixed",
                ChatTurnMixedBatchSelfTest.seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE),
                deps(provider, committer, executor, controller(true, 3))).run();
        check("混批：终态 Completed（第二次单独提交成功）",
                committer.lastOutcome instanceof TurnOutcome.Completed);
        check("混批：整批未执行工具", executor.calls == 0);
        List<TLConversationHistory> h = committer.lastRecord.history;
        check("混批：submit_result 收到“必须单独调用”错误",
                ChatTurnMixedBatchSelfTest.hasToolMsg(h, "call_2", "必须单独调用")
                        && ChatTurnMixedBatchSelfTest.hasToolMsg(h, "call_1", "未执行"));
        // 2026-12-31 审计1231-3 N5：混批 tool 消息 name 用各自工具名（call_1 应为 fn_exec，不是 submit_result）
        boolean call1NameOk = false;
        for (TLConversationHistory m : h) {
            if ("call_1".equals(m.getToolCallId()) && "fn_exec".equals(m.getName())) call1NameOk = true;
        }
        check("N5 混批非 submit 工具消息 name 为其自身函数名（fn_exec）", call1NameOk);
        check("混批：2 次 LLM 请求", requests.size() == 2);
    }

    static void testRequiredMissingExhausted() {
        List<TLMsg> requests = new ArrayList<>();
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests, plainMsg("第一版文本"), plainMsg("第二版文本"), plainMsg("第三版文本"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        CountingExecutor executor = new CountingExecutor();
        new ChatTurn("turn:test:submitMissing",
                ChatTurnMixedBatchSelfTest.seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE),
                deps(provider, committer, executor, controller(true, 2))).run();
        check("required 未调用：重试用尽 → Failed",
                committer.lastOutcome instanceof TurnOutcome.Failed);
        String code = committer.lastOutcome instanceof TurnOutcome.Failed f ? f.errorCode() : null;
        check("required 未调用：errorCode=submit_result_missing",
                ERRORCODE_SUBMIT_RESULT_MISSING.equals(code));
        check("required 未调用：共 3 次 LLM 请求（首次 + 2 次提醒）", requests.size() == 3);
        List<TLConversationHistory> h = committer.lastRecord.history;
        check("required 未调用：草稿已入 history", historyContainsAssistant(h, "第一版文本"));
    }

    static void testRequiredMissingReminderThenSubmit() {
        List<TLMsg> requests = new ArrayList<>();
        Map<String, Object> good = new LinkedHashMap<>();
        good.put("summary", "提醒后提交");
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests, plainMsg("draft text"), submitCallMsg("call_1", good));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        new ChatTurn("turn:test:submitRemindThenOk",
                ChatTurnMixedBatchSelfTest.seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE),
                deps(provider, committer, new CountingExecutor(), controller(true, 2))).run();
        check("提醒后续提交：终态 Completed 且 payload 正确",
                committer.lastOutcome instanceof TurnOutcome.Completed
                        && "提醒后提交".equals(committer.lastRecord.submitPayload.get("summary")));
        check("提醒后续提交：2 次 LLM 请求", requests.size() == 2);
    }

    static void testOptionalPlainCompletes() {
        List<TLMsg> requests = new ArrayList<>();
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests, plainMsg("普通回复"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        new ChatTurn("turn:test:submitOptional",
                ChatTurnMixedBatchSelfTest.seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE),
                deps(provider, committer, new CountingExecutor(), controller(false, 2))).run();
        check("optional：普通文本直接 Completed 且无 payload",
                committer.lastOutcome instanceof TurnOutcome.Completed
                        && committer.lastRecord.submitPayload == null);
        check("optional：1 次 LLM 请求", requests.size() == 1);
    }

    static void testDirectAnswerSkipsSubmitGate() {
        List<TLMsg> requests = new ArrayList<>();
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests, ChatTurnMixedBatchSelfTest.toolCallResponse("fn_exec"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        TLMsg direct = new TLMsg().setParam(RESULT, true)
                .setParam(AI_P_FINALANSWER, true)
                .setParam("finalResponse", "直出结果")
                .setParam("results", new ArrayList<>());
        ChatTurnMixedBatchSelfTest.FakeExecutor executor = new ChatTurnMixedBatchSelfTest.FakeExecutor(direct);
        new ChatTurn("turn:test:submitDirect",
                ChatTurnMixedBatchSelfTest.seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE),
                deps(provider, committer, executor, controller(true, 2))).run();
        check("直出：不要求 submit_result，终态 DirectAnswer",
                committer.lastOutcome instanceof TurnOutcome.DirectAnswer);
    }

    // ==================== 夹具 ====================

    static SubmitResultController controller(boolean required, int maxRetries) {
        ProbeAgent a = new ProbeAgent();
        return new SubmitResultController(true, required, maxRetries, "desc",
                new LinkedHashMap<>(), a::validate);
    }

    static TurnDeps deps(ChatTurnMixedBatchSelfTest.QueueProvider provider,
                         ChatTurnMixedBatchSelfTest.FakeCommitter committer,
                         TLBaseModule executor, SubmitResultController ctl) {
        AttachmentPipeline attachments = new AttachmentPipeline(null);
        return new TurnDeps(null, null, provider,
                new ChatTurnMixedBatchSelfTest.FakeToolManager(), executor,
                (history, memory, roundStartIdx) -> new ArrayList<>(history),
                committer, new ChatTurnMixedBatchSelfTest.FakeObserver(), attachments,
                new ToolResultAppender(attachments), null,
                new ChatTurnMixedBatchSelfTest.FakeSteering(List.of()), ctl);
    }

    /**
     * request_clarification 的 clarified 控制态：required 模式（master）直接以 Clarified 收口
     * （信封 input-required，问题交回调用方/用户），不能被 submit_result 门禁判成
     * submit_result_missing，也不进入提醒续跑（2027-01-01 真机修复）。
     */
    static void testClarificationSkipsSubmitGate() {
        List<TLMsg> requests = new ArrayList<>();
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("question", "要继续吗？");
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests, toolCallMsg("call_clarify", "request_clarification", q),
                plainMsg("如果走到这里说明门禁没拦（不应发生）"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        TLBaseModule clarifyExec = new TLBaseModule("clarifyExec") {
            @Override protected TLBaseModule init() { return this; }
            @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
                return createMsg().setParam(RESULT, true).setParam("results", new ArrayList<>())
                        .setParam("clarified", true)
                        .setParam("finalResponse", "⚠️ 需要确认: 要继续吗？")
                        .setParam("clarificationQuestion", "要继续吗？");
            }
        };
        new ChatTurn("turn:test:clarifyTerminal",
                ChatTurnMixedBatchSelfTest.seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE),
                deps(provider, committer, clarifyExec, controller(true, 2))).run();
        check("澄清：终态 Clarified（不是 Failed/submit_result_missing）",
                committer.lastOutcome instanceof TurnOutcome.Clarified);
        check("澄清：问题原文保留", committer.lastOutcome instanceof TurnOutcome.Clarified c
                && "要继续吗？".equals(c.question()));
        check("澄清：终答文本含确认提示", committer.lastOutcome != null
                && committer.lastOutcome.response().contains("需要确认"));
        check("澄清：不进入 submit_result 提醒续跑（只 1 次 LLM 请求）", requests.size() == 1);
    }

    /** token 预算耗尽后模型调 submit_result：应放行收尾提交（不被预算门禁截断成 Truncated）。 */
    static void testSubmitAllowedWhenBudgetExhausted() {
        List<TLMsg> requests = new ArrayList<>();
        TLMsg first = ChatTurnMixedBatchSelfTest.toolCallResponse("fn_exec");
        first.setParam(AI_P_PROMPTTOKENS, 1200);
        first.setParam(AI_P_COMPLETIONTOKENS, 100);
        first.setParam(AI_P_TOTALTOKENS, 1300);
        Map<String, Object> good = new LinkedHashMap<>();
        good.put("summary", "预算耗尽后提交");
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests, first, submitCallMsg("call_2", good));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        CountingExecutor executor = new CountingExecutor();
        TurnSeed seed = ChatTurnMixedBatchSelfTest.seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE);
        seed.maxTurnTokens = 1000;
        new ChatTurn("turn:test:submitBudgetExhausted", seed,
                deps(provider, committer, executor, controller(true, 2))).run();
        check("预算耗尽 + submit_result：终态 Completed",
                committer.lastOutcome instanceof TurnOutcome.Completed);
        check("预算耗尽 + submit_result：payload 已提交",
                committer.lastRecord.submitPayload != null
                        && "预算耗尽后提交".equals(committer.lastRecord.submitPayload.get("summary")));
        check("预算耗尽 + submit_result：只执行了预算内那批工具（1 次）+ 2 次 LLM 请求",
                executor.calls == 1 && requests.size() == 2);
    }

    static TLMsg toolCallMsg(String callId, String fn, Map<String, Object> args) {
        TLToolCall tc = new TLToolCall(callId, fn, args);
        List<TLToolCall> calls = new ArrayList<>();
        calls.add(tc);
        return new TLMsg().setParam(RESULT, true).setParam("hasToolCalls", true)
                .setParam(AI_P_TOOLCALLS, calls);
    }

    static TLMsg submitCallMsg(String callId, Map<String, Object> args) {
        TLToolCall tc = new TLToolCall(callId, SubmitResultController.FUNCTION_NAME, args);
        List<TLToolCall> calls = new ArrayList<>();
        calls.add(tc);
        return new TLMsg().setParam(RESULT, true).setParam("hasToolCalls", true)
                .setParam(AI_P_TOOLCALLS, calls);
    }

    static TLMsg plainMsg(String text) {
        return new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, text);
    }

    static String lastAssistantContent(List<TLConversationHistory> h) {
        for (int i = h.size() - 1; i >= 0; i--) {
            TLConversationHistory x = h.get(i);
            if (x.getRole() == TLConversationHistory.Role.assistant && !x.isAssistantWithToolCalls())
                return x.getContent();
        }
        return "";
    }

    static boolean historyContainsAssistant(List<TLConversationHistory> h, String text) {
        for (TLConversationHistory x : h) {
            if (x.getRole() == TLConversationHistory.Role.assistant
                    && x.getContent() != null && x.getContent().contains(text))
                return true;
        }
        return false;
    }

    static class ProbeAgent extends TLAiAgent {
        ProbeAgent() {
            super("submitProbe");
        }

        SubmitResultController.Validation validate(Map<String, Object> args) {
            return validateSubmitResultPayload(null, args);
        }

        @Override
        protected String handleSubmitResult(Map<String, Object> payload,
                                            Map<String, Object> turnInfo) {
            return "reject".equals(payload.get("summary")) ? "hook rejected" : null;
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override public void putLog(TLMsg msg, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag,
                                     Boolean ifWait, String threadPool, String module) { }
    }

    static class CountingExecutor extends TLBaseModule {
        int calls = 0;

        CountingExecutor() {
            super("countingExec");
        }

        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            calls++;
            return createMsg().setParam(RESULT, true).setParam("results", new ArrayList<>());
        }
    }

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  ✓ " + name); }
        else { failed++; System.out.println("  ✗ " + name); }
    }
}
