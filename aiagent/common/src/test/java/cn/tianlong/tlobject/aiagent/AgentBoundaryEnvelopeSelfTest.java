package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.workflow.TLAgentWorkflow;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * Agent 边界信封自测（runnable main，无 JUnit——仓库惯例）：
 * TLToolExecutor 对 agent 类型工具只校验/透传标准信封（非法判 invalid_agent_result）、
 * 输入信封构造、files/direct/pending 映射；ChatTurn 多子结果聚合（children + 框架聚合摘要）；
 * TLAiAgent attachAgentResult 直出信封透传与 children 挂载。
 * 失败退出码 1。
 */
public class AgentBoundaryEnvelopeSelfTest implements TLAiAgentParamString {

    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testExecutorValidEnvelope();
        testExecutorInvalidEnvelopeFails();
        testExecutorDirectAnswer();
        testExecutorPendingApproval();
        testExecutorInputEnvelope();
        testSessionScopeIsolation();
        testDerivedApprovalResumeVerify();
        testGroupAndWorkflowEnvelopeBuild();
        testChatTurnChildrenAggregation();
        testAttachAgentResultDirectAndChildren();
        System.out.println("\n结果: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    // ==================== TLToolExecutor ====================

    static class ReplyAgent extends TLBaseModule {
        final TLMsg reply;
        TLMsg lastExecMsg;
        ReplyAgent(TLMsg reply) {
            super("replyAgent");
            this.reply = reply;
        }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            lastExecMsg = msg;
            return reply;
        }
    }

    static Map<String, Object> mkEnvelope(String status, String summary, String content,
                                          String direct) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("agent", "replyAgent");
        if (direct != null) meta.put("directAnswer", Boolean.parseBoolean(direct));
        return TLAgentResult.build(status, summary, content, null,
                TLAgentResult.artifactsFromFiles(List.of("/w/out.txt"), List.of("/w/old.txt")),
                null, meta, null);
    }

    static TLToolExecutor.ToolResult runExecutor(TLBaseModule module, String type,
                                                 Map<String, Object> args) throws Exception {
        TLToolExecutor ex = executor(type);
        return runTask(ex, module, "agentFn", args, type, null);
    }

    static TLToolExecutor executor(String type) throws Exception {
        TLToolExecutor ex = new TLToolExecutor("execBoundary");
        Field ifLog = TLBaseModule.class.getDeclaredField("ifLog");
        ifLog.setAccessible(true);
        ifLog.set(ex, false);
        return ex;
    }

    static TLToolExecutor.ToolResult runTask(TLToolExecutor ex, TLBaseModule module,
                                             String functionName, Map<String, Object> args,
                                             String type, String sessionScope) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        Class<?> esCls = Class.forName("cn.tianlong.tlobject.aiagent.TLToolExecutor$ExecutionState");
        Constructor<?> ctor = esCls.getDeclaredConstructor(String.class, String.class, CountDownLatch.class);
        ctor.setAccessible(true);
        String execId = "exec-" + System.nanoTime();
        Object state = ctor.newInstance(execId, "sess1", latch);
        Field totalF = esCls.getDeclaredField("total");
        totalF.setAccessible(true);
        totalF.setInt(state, 1);
        @SuppressWarnings("unchecked")
        Map<String, Object> states = (Map<String, Object>) getField(ex, "states");
        states.put(execId, state);

        TLToolExecutor.ToolTask task = new TLToolExecutor.ToolTask(
                "call1", module, SKILL_EXECUTE, args);
        task.functionName = functionName;
        task.moduleName = module.getName();
        task.type = type;
        task.sessionScope = sessionScope;

        TLMsg execMsg = new TLMsg()
                .setParam("_task", task)
                .setParam("_idx", 0)
                .setParam("_idx", 0)
                .setSystemParam("executionId", execId)
                .setSystemParam(AI_P_SESSIONID, "sess1")
                .setSystemParam("userId", "alice")
                .setSystemParam("rootSessionId", "sess1")
                .setSystemParam(AI_P_ROUNDID, "round1")
                .setSystemParam(AI_P_AGENTNAME, "parentAgent");

        Method doExec = TLToolExecutor.class.getDeclaredMethod("doToolExec", Object.class, TLMsg.class);
        doExec.setAccessible(true);
        doExec.invoke(ex, null, execMsg);

        @SuppressWarnings("unchecked")
        Map<Integer, TLToolExecutor.ToolResult> results =
                (Map<Integer, TLToolExecutor.ToolResult>) getField(state, "results");
        return results.get(0);
    }

    static void testExecutorValidEnvelope() throws Exception {
        Map<String, Object> env = mkEnvelope("completed", "摘要", "正文", null);
        ReplyAgent agent = new ReplyAgent(new TLMsg().setParam(RESULT, true)
                .setParam(AI_P_AGENTRESULT, env));
        TLToolExecutor.ToolResult tr = runExecutor(agent, "agent",
                new LinkedHashMap<>(Map.of("task", "做点事")));
        check("executor 合法信封：envelope 原样保留", tr.envelope == env);
        check("executor 合法信封：LLM 输出为信封 JSON（无 meta）",
                tr.output != null && tr.output.contains("\"status\":\"completed\"")
                        && tr.output.contains("\"summary\":\"摘要\"")
                        && tr.output.contains("\"content\":\"正文\"")
                        && !tr.output.contains("\"meta\""));
        check("executor 合法信封：finalStatus=done 无 errorCode",
                "done".equals(tr.finalStatus) && (tr.errorCode == null || tr.errorCode.isEmpty()));
        check("executor 合法信封：artifacts 映射 files/deletedFiles",
                tr.files != null && tr.files.contains("/w/out.txt")
                        && tr.deletedFiles != null && tr.deletedFiles.contains("/w/old.txt"));
    }

    static void testExecutorInvalidEnvelopeFails() throws Exception {
        ReplyAgent legacy = new ReplyAgent(new TLMsg().setParam(RESULT, true)
                .setParam(AI_P_SKILLOUTPUT, "legacy text without envelope"));
        TLToolExecutor.ToolResult tr = runExecutor(legacy, "agent",
                new LinkedHashMap<>(Map.of("task", "做点事")));
        check("executor 非法信封：finalStatus=error / errorCode=invalid_agent_result",
                "error".equals(tr.finalStatus)
                        && ERRORCODE_INVALID_AGENT_RESULT.equals(tr.errorCode));
        Map<String, Object> failEnv = TLAgentResult.parseJsonMap(tr.output);
        check("executor 非法信封：回给 LLM 的是标准失败信封",
                failEnv != null && "failed".equals(failEnv.get("status"))
                        && TLAgentResult.validate(failEnv)
                        && failEnv.get("error") instanceof Map
                        && ERRORCODE_INVALID_AGENT_RESULT.equals(
                                ((Map<?, ?>) failEnv.get("error")).get("code")));
        // 非 agent 类型工具保持旧文本行为（不强制信封）
        ReplyAgent skill = new ReplyAgent(new TLMsg().setParam(RESULT, true)
                .setParam(AI_P_SKILLOUTPUT, "plain skill output"));
        TLToolExecutor.ToolResult skillTr = runExecutor(skill, "skill",
                new LinkedHashMap<>(Map.of("task", "x")));
        check("非 agent 工具：输出保持不变", "plain skill output".equals(skillTr.output)
                && skillTr.envelope == null);
    }

    static void testExecutorDirectAnswer() throws Exception {
        Map<String, Object> env = mkEnvelope("completed", "诗摘要", "原诗正文", "true");
        ReplyAgent agent = new ReplyAgent(new TLMsg().setParam(RESULT, true)
                .setParam(AI_P_AGENTRESULT, env));
        TLToolExecutor.ToolResult tr = runExecutor(agent, "agent",
                new LinkedHashMap<>(Map.of("task", "写诗")));
        check("directAnswer 信封：state=final 且输出为 content 原文",
                "final".equals(tr.state) && "原诗正文".equals(tr.output));
        check("directAnswer 信封：envelope 仍保留", tr.envelope == env);
    }

    static void testExecutorPendingApproval() throws Exception {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("agent", "workflow");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("approvalId", "ap_123");
        Map<String, Object> env = TLAgentResult.build("pending-approval", "等待批准", null,
                data, null, TLAgentResult.error("pending_approval", "wait", false), meta, null);
        ReplyAgent agent = new ReplyAgent(new TLMsg().setParam(RESULT, true)
                .setParam(AI_P_AGENTRESULT, env));
        TLToolExecutor.ToolResult tr = runExecutor(agent, "agent",
                new LinkedHashMap<>(Map.of("task", "审批")));
        check("pending-approval 信封：state=pending + approvalId 上浮",
                "pending".equals(tr.state) && "ap_123".equals(tr.approvalId));
        // 工作流 pausedNode 保留既有暂停语义（优先于 state=pending）
        Map<String, Object> data2 = new LinkedHashMap<>();
        data2.put("pausedNode", "confirm");
        Map<String, Object> env2 = TLAgentResult.build("pending-approval", "等待批准", null,
                data2, null, null, meta, null);
        ReplyAgent agent2 = new ReplyAgent(new TLMsg().setParam(RESULT, true)
                .setParam(AI_P_AGENTRESULT, env2).setParam("pausedNode", "confirm"));
        TLToolExecutor.ToolResult tr2 = runExecutor(agent2, "agent",
                new LinkedHashMap<>(Map.of("task", "审批")));
        check("pausedNode 保留工作流暂停语义", "confirm".equals(tr2.pausedNode)
                && tr2.state == null);
    }

    static void testExecutorInputEnvelope() throws Exception {
        Map<String, Object> env = mkEnvelope("completed", "ok", "ok", null);
        ReplyAgent agent = new ReplyAgent(new TLMsg().setParam(RESULT, true)
                .setParam(AI_P_AGENTRESULT, env));
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("task", "处理数据");
        args.put("data", new LinkedHashMap<>(Map.of("k", 1)));
        args.put("artifacts", List.of("/w/in.txt"));
        runExecutor(agent, "agent", args);
        Object inObj = agent.lastExecMsg.getParam(AI_P_AGENTINPUT);
        check("executor 输入信封：agent 工具下发 agentInput", inObj instanceof Map);
        @SuppressWarnings("unchecked")
        Map<String, Object> in = (Map<String, Object>) inObj;
        check("executor 输入信封：合法且含 task/data/artifacts/meta.from=agent",
                TLAgentInput.validate(in, new ArrayList<>())
                        && "处理数据".equals(in.get("task"))
                        && in.get("data") instanceof Map
                        && in.get("artifacts") instanceof List
                        && "agent".equals(((Map<?, ?>) in.get("meta")).get("from"))
                        && "parentAgent".equals(((Map<?, ?>) in.get("meta")).get("fromAgent")));
        // 非 agent 工具不下发 agentInput
        ReplyAgent skill = new ReplyAgent(new TLMsg().setParam(RESULT, true)
                .setParam(AI_P_SKILLOUTPUT, "ok"));
        runExecutor(skill, "skill", args);
        check("非 agent 工具：不下发 agentInput",
                skill.lastExecMsg.getParam(AI_P_AGENTINPUT) == null);
    }

    static void testSessionScopeIsolation() throws Exception {
        Map<String, Object> env = mkEnvelope("completed", "ok", "ok", null);
        ReplyAgent agent = new ReplyAgent(new TLMsg().setParam(RESULT, true)
                .setParam(AI_P_AGENTRESULT, env));
        TLToolExecutor ex = executor("agent");
        Map<String, Object> args = new LinkedHashMap<>(Map.of("task", "业务任务"));
        runTask(ex, agent, "aiagent_master", args, "agent", "isolated");
        check("sessionScope=isolated：会话派生 biz:<sid>、rootSessionId 保持人类会话",
                "biz:sess1".equals(String.valueOf(
                        agent.lastExecMsg.getSystemParam(AI_P_SESSIONID, "")))
                        && "sess1".equals(String.valueOf(
                        agent.lastExecMsg.getSystemParam("rootSessionId", ""))));
        ReplyAgent agent2 = new ReplyAgent(new TLMsg().setParam(RESULT, true)
                .setParam(AI_P_AGENTRESULT, env));
        runTask(executor("agent"), agent2, "otherAgent", args, "agent", null);
        check("无 sessionScope：会话保持原 sid",
                "sess1".equals(String.valueOf(
                        agent2.lastExecMsg.getSystemParam(AI_P_SESSIONID, ""))));
    }

    static void testDerivedApprovalResumeVerify() {
        TLMsg approval = new TLMsg()
                .setParam("sessionId", "biz:s1")
                .setParam("rootSessionId", "s1")
                .setParam(AI_P_APPROVAL_TOOLNAME, "file_operation")
                .setParam("toolCallId", "inner_call")
                .setParam("userId", "u1");
        TLToolCall outerTc = new TLToolCall("outer_call", "aiagent_master", new HashMap<>());
        String r1 = TLAiAgent.verifyApprovalResume(approval, outerTc, "s1", "s1", "u1");
        check("派生会话审批上浮：父层恢复校验接受（toolCallId/toolName 由子层严格校验）",
                r1 == null);
        String r2 = TLAiAgent.verifyApprovalResume(approval, outerTc, "s1", "s1", "otherUser");
        check("派生会话审批上浮：跨用户仍拒绝", r2 != null && r2.contains("uidOk=false"));
        TLMsg approvalSameSid = new TLMsg()
                .setParam("sessionId", "s1")
                .setParam("rootSessionId", "s1")
                .setParam(AI_P_APPROVAL_TOOLNAME, "file_operation")
                .setParam("toolCallId", "inner_call")
                .setParam("userId", "u1");
        String r3 = TLAiAgent.verifyApprovalResume(approvalSameSid, outerTc, "s1", "s1", "u1");
        check("同会话审批：toolCallId 不匹配仍拒绝", r3 != null && r3.contains("tcOk=false"));
    }

    @SuppressWarnings("unchecked")
    static void testGroupAndWorkflowEnvelopeBuild() throws Exception {
        Map<String, Object> childEnv = TLAgentResult.build("completed", "成员一",
                null, null, TLAgentResult.artifactsFromFiles(List.of("/w/a.txt"), null),
                null, new LinkedHashMap<>(Map.of("agent", "m1")), null);

        // 组：buildGroupEnvelope(ctx, result)
        TLAgentGroup g = new TLAgentGroup("priceTeam");
        TLAgentGroup.RunContext gctx = new TLAgentGroup.RunContext("s1", "s1", "r1", "u1", null);
        gctx.memberEnvelopes.put("m1", childEnv);
        TLMsg gres = new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "组汇总");
        Method gm = TLAgentGroup.class.getDeclaredMethod("buildGroupEnvelope",
                TLAgentGroup.RunContext.class, TLMsg.class);
        gm.setAccessible(true);
        Map<String, Object> genv = (Map<String, Object>) gm.invoke(g, gctx, gres);
        check("组信封：合法 / completed / content=组汇总",
                TLAgentResult.validate(genv) && "completed".equals(genv.get("status"))
                        && "组汇总".equals(genv.get("content")));
        List<Map<String, Object>> gchildren = (List<Map<String, Object>>) genv.get("children");
        check("组信封：children 聚合成员信封 + artifacts 合并",
                gchildren != null && gchildren.size() == 1
                        && "m1".equals(gchildren.get(0).get("callId"))
                        && ((List<?>) genv.get("artifacts")).size() == 1);
        TLMsg gfail = new TLMsg().setParam(RESULT, false).setParam(AI_P_RESPONSE, "失败")
                .setParam(AI_P_ERRORCODE, "group_x");
        Map<String, Object> genvFail = (Map<String, Object>) gm.invoke(g, gctx, gfail);
        check("组失败信封：failed + error.code=group_x",
                "failed".equals(genvFail.get("status"))
                        && genvFail.get("error") instanceof Map
                        && "group_x".equals(((Map<?, ?>) genvFail.get("error")).get("code")));

        // 工作流：buildWorkflowEnvelope(ret, result, context, nodes, elapsed)
        TLAgentWorkflow wf = new TLAgentWorkflow("poemWorkflow");
        cn.tianlong.tlobject.aiagent.workflow.TLWorkflowContext wctx =
                new cn.tianlong.tlobject.aiagent.workflow.TLWorkflowContext();
        TLMsg nodeOut = new TLMsg().setParam(RESULT, true).setParam(AI_P_AGENTRESULT, childEnv);
        wctx.putOutput("poetA", nodeOut);
        Map<String, cn.tianlong.tlobject.aiagent.workflow.TLWorkflowNode> nodes = new LinkedHashMap<>();
        nodes.put("poetA", new cn.tianlong.tlobject.aiagent.workflow.TLWorkflowNode("poetA",
                cn.tianlong.tlobject.aiagent.workflow.TLWorkflowNodeType.AGENT));
        TLMsg wret = new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "工作流汇总");
        TLMsg wresult = new TLMsg().setParam(RESULT, true)
                .setParam("completedCount", 1).setParam("failedCount", 0).setParam("skippedCount", 0);
        Method wm = TLAgentWorkflow.class.getDeclaredMethod("buildWorkflowEnvelope",
                TLMsg.class, TLMsg.class,
                cn.tianlong.tlobject.aiagent.workflow.TLWorkflowContext.class,
                Map.class, long.class);
        wm.setAccessible(true);
        Map<String, Object> wenv = (Map<String, Object>) wm.invoke(wf, wret, wresult, wctx, nodes, 50L);
        check("工作流信封：合法 / completed / content=汇总文本",
                TLAgentResult.validate(wenv) && "completed".equals(wenv.get("status"))
                        && "工作流汇总".equals(wenv.get("content")));
        List<Map<String, Object>> wchildren = (List<Map<String, Object>>) wenv.get("children");
        check("工作流信封：children 聚合节点信封 + data 计数",
                wchildren != null && wchildren.size() == 1
                        && "poetA".equals(wchildren.get(0).get("callId"))
                        && wenv.get("data") instanceof Map
                        && Integer.valueOf(1).equals(((Map<?, ?>) wenv.get("data")).get("completedNodes")));
        // 2026-12-31 审计1231-3 E：引擎 RESULT=true 且 skippedCount>0（条件分支正常跳过/回退成功
        // 的 skip 是图语义）→ 信封 completed（旧实现一律 partial + partial_failure 错误）
        TLMsg wskip = new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "回退成功");
        TLMsg wresultSkip = new TLMsg().setParam(RESULT, true)
                .setParam("completedCount", 2).setParam("failedCount", 0).setParam("skippedCount", 1);
        Map<String, Object> wenvSkip = (Map<String, Object>) wm.invoke(wf, wskip, wresultSkip, wctx, nodes, 50L);
        check("工作流信封：RESULT=true + skipped>0 → completed（非 partial_failure）",
                "completed".equals(wenvSkip.get("status")) && wenvSkip.get("error") == null);
        TLMsg wfail = new TLMsg().setParam(RESULT, false).setParam(AI_P_RESPONSE, "节点失败");
        TLMsg wresultFail = new TLMsg().setParam(RESULT, false).setParam("completedCount", 0)
                .setParam("failedCount", 1).setParam("skippedCount", 0);
        Map<String, Object> wenvFail = (Map<String, Object>) wm.invoke(wf, wfail, wresultFail, wctx, nodes, 50L);
        check("工作流失败信封：failed + error.code=workflow_error",
                "failed".equals(wenvFail.get("status"))
                        && wenvFail.get("error") instanceof Map
                        && "workflow_error".equals(((Map<?, ?>) wenvFail.get("error")).get("code")));
    }

    // ==================== ChatTurn 多子结果聚合 ====================

    static void testChatTurnChildrenAggregation() {
        List<TLMsg> requests = new ArrayList<>();
        ChatTurnMixedBatchSelfTest.QueueProvider provider = new ChatTurnMixedBatchSelfTest.QueueProvider(
                requests, ChatTurnMixedBatchSelfTest.toolCallResponse("subA", "subB"),
                ChatTurnMixedBatchSelfTest.ok("done"));
        ChatTurnMixedBatchSelfTest.FakeCommitter committer = new ChatTurnMixedBatchSelfTest.FakeCommitter();
        Map<String, Object> e1 = TLAgentResult.build("completed", "子一完成", null, null,
                TLAgentResult.artifactsFromFiles(List.of("/w/a.txt"), null), null,
                Map.of("agent", "subA"), null);
        Map<String, Object> e2 = TLAgentResult.build("failed", "子二失败", null, null, null,
                TLAgentResult.error("x", "boom", false), Map.of("agent", "subB"), null);
        List<TLToolExecutor.ToolResult> results = new ArrayList<>();
        TLToolExecutor.ToolResult r1 = new TLToolExecutor.ToolResult("call_1", TLAgentResult.toJson(e1));
        r1.envelope = e1;
        r1.finalStatus = "done";
        TLToolExecutor.ToolResult r2 = new TLToolExecutor.ToolResult("call_2", TLAgentResult.toJson(e2));
        r2.envelope = e2;
        r2.finalStatus = "error";
        results.add(r1);
        results.add(r2);
        TLMsg execMsg = new TLMsg().setParam(RESULT, true).setParam("results", results);
        AttachmentPipeline attachments = new AttachmentPipeline(null);
        TurnViewBuilder viewBuilder = new TurnViewBuilder() {
            @Override
            public List<TLConversationHistory> build(List<TLConversationHistory> history,
                                                     String memoryContext, int roundStartIdx) {
                return new ArrayList<>(history);
            }
            @Override
            public List<TLConversationHistory> build(List<TLConversationHistory> history,
                                                     String memoryContext, int roundStartIdx,
                                                     List<TLConversationHistory> transientSystem) {
                List<TLConversationHistory> out = new ArrayList<>(history);
                if (transientSystem != null) out.addAll(transientSystem);
                return out;
            }
        };
        TurnDeps deps = new TurnDeps(null, null, provider,
                new ChatTurnMixedBatchSelfTest.FakeToolManager(),
                new ChatTurnMixedBatchSelfTest.FakeExecutor(execMsg),
                viewBuilder,
                committer, new ChatTurnMixedBatchSelfTest.FakeObserver(), attachments,
                new ToolResultAppender(attachments), null,
                new ChatTurnMixedBatchSelfTest.FakeSteering(List.of()));
        new ChatTurn("turn:test:children",
                ChatTurnMixedBatchSelfTest.seed(List.of(), "hi", StreamSink.NullStreamSink.INSTANCE),
                deps).run();
        check("ChatTurn children：记录 2 个子信封",
                committer.lastRecord.children.size() == 2
                        && "subA".equals(committer.lastRecord.children.get(0).get("tool"))
                        && "subB".equals(committer.lastRecord.children.get(1).get("tool")));
        check("ChatTurn children：终态 Completed", committer.lastOutcome instanceof TurnOutcome.Completed);
        check("ChatTurn 并行批次：给父 LLM 的发送视图带框架聚合摘要",
                requests.size() == 2 && viewContains(requests.get(1), "【子任务结果汇总（框架生成"));
        check("ChatTurn 聚合摘要含 status/summary",
                requests.size() == 2 && viewContains(requests.get(1), "\"partial\"")
                        && viewContains(requests.get(1), "子任务 2 个"));
    }

    /** 2xx/部分结果聚合测试：两个 completed → 聚合 completed。 */
    static void testAttachAgentResultDirectAndChildren() throws Exception {
        ProbeAgent agent = new ProbeAgent();
        Method attach = TLAiAgent.class.getDeclaredMethod("attachAgentResult",
                TLMsg.class, TurnOutcome.class, String.class, TurnRecord.class,
                TLTurnFileTracker.Report.class);
        attach.setAccessible(true);

        Map<String, Object> childMeta = new LinkedHashMap<>();
        childMeta.put("agent", "poemWorkflow");
        childMeta.put("directAnswer", true);
        Map<String, Object> childEnv = TLAgentResult.build("completed", "诗摘要", "原诗",
                new LinkedHashMap<>(Map.of("verse", 1)), null, null, childMeta, null);
        List<Map<String, Object>> children = new ArrayList<>();
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("callId", "call_1");
        entry.put("tool", "poemWorkflow");
        entry.put("result", childEnv);
        children.add(entry);
        TurnOutcome.Tokens tk = new TurnOutcome.Tokens(1, 2, 3, 0, 0, 0);
        TurnOutcome.DirectAnswer outcome = new TurnOutcome.DirectAnswer("原诗", 2, tk, 0);
        TurnRecord rec = new TurnRecord(new TurnIdentity("s1", "s1", "r1", "u1", "master"),
                TurnPlan.NORMAL, "hi", new ArrayList<>(), 0, null, true,
                "m", 0.0, 0, "off", false, 2, tk, 0, null, 5, 0, 1,
                new TLTurnFileTracker(), null, children);
        TLMsg ret = new TLMsg();
        attach.invoke(agent, ret, outcome, "原诗", rec, TLTurnFileTracker.Report.empty());
        @SuppressWarnings("unchecked")
        Map<String, Object> env = (Map<String, Object>) ret.getParam(AI_P_AGENTRESULT);
        check("attachAgentResult 直出：子信封 content/data 原样透传",
                env != null && "completed".equals(env.get("status"))
                        && "原诗".equals(env.get("content"))
                        && env.get("data") instanceof Map);
        Map<String, Object> meta = env == null ? null : TLAgentResult.asMap(env.get("meta"));
        check("attachAgentResult 直出：meta 合并父层 agent/roundId + 保留 directAnswer",
                meta != null && "boundaryProbe".equals(meta.get("agent"))
                        && "r1".equals(meta.get("roundId"))
                        && Boolean.TRUE.equals(meta.get("directAnswer")));

        // 非直出 Completed + children → 信封带 children + 聚合 artifacts
        Map<String, Object> fileEnv = TLAgentResult.build("completed", "写好了", null, null,
                TLAgentResult.artifactsFromFiles(List.of("/w/f.txt"), null), null,
                Map.of("agent", "fileAgent"), null);
        List<Map<String, Object>> children2 = new ArrayList<>();
        Map<String, Object> e2 = new LinkedHashMap<>();
        e2.put("callId", "call_2");
        e2.put("tool", "fileAgent");
        e2.put("result", fileEnv);
        children2.add(e2);
        TurnOutcome.Completed done = new TurnOutcome.Completed("done text", 2, tk, null, 0);
        TurnRecord rec2 = new TurnRecord(new TurnIdentity("s1", "s1", "r2", "u1", "master"),
                TurnPlan.NORMAL, "hi", new ArrayList<>(), 0, null, true,
                "m", 0.0, 0, "off", false, 2, tk, 0, null, 5, 0, 1,
                new TLTurnFileTracker(), null, children2);
        TLMsg ret2 = new TLMsg();
        attach.invoke(agent, ret2, done, "done text", rec2, TLTurnFileTracker.Report.empty());
        @SuppressWarnings("unchecked")
        Map<String, Object> env2 = (Map<String, Object>) ret2.getParam(AI_P_AGENTRESULT);
        check("attachAgentResult 普通：信封带 children 且验证通过",
                env2 != null && TLAgentResult.validate(env2)
                        && env2.get("children") instanceof List
                        && ((List<?>) env2.get("children")).size() == 1);
        check("attachAgentResult 普通：summary/content 为响应文本",
                env2 != null && "done text".equals(env2.get("summary"))
                        && "done text".equals(env2.get("content")));
    }

    static boolean viewContains(TLMsg request, String text) {
        Object hist = request.getParam(AI_P_MESSAGEHISTORY);
        if (!(hist instanceof List)) return false;
        for (Object o : (List<?>) hist) {
            if (o instanceof TLConversationHistory h && h.getContent() != null
                    && h.getContent().contains(text)) return true;
        }
        return false;
    }

    static class ProbeAgent extends TLAiAgent {
        ProbeAgent() {
            super("boundaryProbe");
        }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override public void putLog(TLMsg msg, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag,
                                     Boolean ifWait, String threadPool, String module) { }
    }

    static Object getField(Object o, String name) throws Exception {
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("  ✓ " + name); }
        else { fail++; System.out.println("  ✗ " + name); }
    }
}
