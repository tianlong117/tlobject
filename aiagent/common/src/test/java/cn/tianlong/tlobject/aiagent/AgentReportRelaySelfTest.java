package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 过程汇报逐级上传（TLAgentReport）自测（runnable main，无 JUnit）。
 *
 * <p>守：路由计算（父端点/路径/深度）；汇报构造与转发副本（hop/裁剪/发言策略）；
 * ChatTurn 无 sink 子 agent 把工具轮旁白作为汇报发给上级；ChatTurn 把汇报路由透传给工具执行消息；
 * TLAiAgent 中继转发（子 → 上级 → …，hop 递增、不丢内容、父端点缺失/超跳静默）；
 * 会话 agent（根）记工作态 + 按深度策略把过程说明推当前流式 sink（narration）；
 * 子 agent 的工具活动（handleToolProgress）作为 kind=tool 汇报上报。</p>
 */
public class AgentReportRelaySelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        runRouteForCases();
        runReportEnvelopeCases();
        runEndpointRegistryCases();
        runChatTurnSubAgentNarrationCase();
        runChatTurnRoutePropagationCase();
        runRelayCase();
        runRootStreamAndWorkStateCase();
        runToolProgressReportCase();
        runExecuteAsToolPropagationCase();
        runWorkflowInputPropagationCase();

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    // ======================== 1. 路由计算 ========================

    private static void runRouteForCases() {
        // 根（无 reportTo）：路径=自身名，深度 0
        TLMsg rootMsg = new TLMsg();
        TLAgentReport.Route root = TLAgentReport.routeFor("dialogAgent", rootMsg);
        check("根：reportTo 为空", root.reportTo.isEmpty());
        check("根：path=dialogAgent", "dialogAgent".equals(root.agentPath));
        check("根：depth=0", root.depth == 0);

        // 子 agent（master 被 dialogAgent 调用）：路径=父路径/自身名，深度 1
        TLMsg childMsg = new TLMsg()
                .setSystemParam(TLAgentReport.P_REPORT_TO, "ep-dialog")
                .setSystemParam(TLAgentReport.P_REPORT_PATH, "dialogAgent")
                .setSystemParam(TLAgentReport.P_REPORT_DEPTH, "0")
                .setSystemParam(AI_P_AGENTNAME, "dialogAgent");
        TLAgentReport.Route child = TLAgentReport.routeFor("aiagent_master", childMsg);
        check("子：reportTo=父端点", "ep-dialog".equals(child.reportTo));
        check("子：path=dialogAgent/aiagent_master", "dialogAgent/aiagent_master".equals(child.agentPath));
        check("子：depth=1", child.depth == 1);

        // 孙 agent（workflow 节点 worker）：深度 2
        TLMsg grandMsg = new TLMsg()
                .setSystemParam(TLAgentReport.P_REPORT_TO, "ep-master")
                .setSystemParam(TLAgentReport.P_REPORT_PATH, "dialogAgent/aiagent_master")
                .setSystemParam(TLAgentReport.P_REPORT_DEPTH, "1")
                .setSystemParam(AI_P_AGENTNAME, "aiagent_master");
        TLAgentReport.Route grand = TLAgentReport.routeFor("dp_t1", grandMsg);
        check("孙：path 累加", "dialogAgent/aiagent_master/dp_t1".equals(grand.agentPath));
        check("孙：depth=2", grand.depth == 2);

        // reportPath 缺失时回退调用方 agent 名；reportDepth 非法按 0
        TLMsg noPath = new TLMsg()
                .setSystemParam(TLAgentReport.P_REPORT_TO, "ep-x")
                .setSystemParam(TLAgentReport.P_REPORT_DEPTH, "bad")
                .setSystemParam(AI_P_AGENTNAME, "caller");
        TLAgentReport.Route r = TLAgentReport.routeFor("worker", noPath);
        check("缺 reportPath：回落 caller/worker", "caller/worker".equals(r.agentPath));
        check("非法 reportDepth：按 0 → 深度 1", r.depth == 1);
    }

    // ======================== 2. 汇报构造 / 转发 / 发言策略 ========================

    private static void runReportEnvelopeCases() {
        TLMsg m = TLAgentReport.build(TLAgentReport.KIND_NARRATION, "我打算先拆 5 个子任务",
                "aiagent_master", "dialogAgent/aiagent_master", 1, false,
                "biz:root1", "root1", "r1", "u1");
        check("build：action=agentReport", TLAgentReport.ACTION.equals(m.getAction()));
        check("build：kind/text/agent/path/depth",
                TLAgentReport.KIND_NARRATION.equals(m.getStringParam(TLAgentReport.F_KIND, ""))
                        && "我打算先拆 5 个子任务".equals(m.getStringParam(TLAgentReport.F_TEXT, ""))
                        && "aiagent_master".equals(m.getStringParam(TLAgentReport.F_AGENT, ""))
                        && "dialogAgent/aiagent_master".equals(m.getStringParam(TLAgentReport.F_AGENT_PATH, ""))
                        && m.getIntParam(TLAgentReport.F_DEPTH, -1) == 1);
        check("build：会话路由 systemArgs",
                "biz:root1".equals(m.getSystemParam(AI_P_SESSIONID, ""))
                        && "root1".equals(m.getSystemParam("rootSessionId", ""))
                        && "r1".equals(m.getSystemParam(AI_P_ROUNDID, ""))
                        && "u1".equals(m.getSystemParam("userId", "")));

        // hop 递增、内容保留
        TLMsg hop = TLAgentReport.relayCopy(m);
        check("relayCopy：hop=1", hop.getIntParam(TLAgentReport.F_HOP, 0) == 1);
        check("relayCopy：内容/路由保留",
                "我打算先拆 5 个子任务".equals(hop.getStringParam(TLAgentReport.F_TEXT, ""))
                        && "root1".equals(hop.getSystemParam("rootSessionId", ""))
                        && TLAgentReport.KIND_NARRATION.equals(hop.getStringParam(TLAgentReport.F_KIND, "")));

        // 发言策略：narration depth<=阈值；plan 默认发言；speak 强制；tool 不发言
        TLMsg d1 = TLAgentReport.build(TLAgentReport.KIND_NARRATION, "a", "x", "p/x", 1, false, "s", "s", "r", "u");
        TLMsg d2 = TLAgentReport.build(TLAgentReport.KIND_NARRATION, "b", "x", "p/x/y", 2, false, "s", "s", "r", "u");
        TLMsg plan = TLAgentReport.build(TLAgentReport.KIND_PLAN, "c", "x", "p/x", 3, false, "s", "s", "r", "u");
        TLMsg speak = TLAgentReport.build(TLAgentReport.KIND_NARRATION, "d", "x", "p/x/y/z", 3, true, "s", "s", "r", "u");
        TLMsg tool = TLAgentReport.build(TLAgentReport.KIND_TOOL, "e", "x", "p/x", 1, false, "s", "s", "r", "u");
        check("策略：depth1 narration 发言", TLAgentReport.isSpeakable(d1, 1));
        check("策略：depth2 narration 不发言（阈值 1）", !TLAgentReport.isSpeakable(d2, 1));
        check("策略：阈值放宽到 2 则发言", TLAgentReport.isSpeakable(d2, 2));
        check("策略：plan 默认发言", TLAgentReport.isSpeakable(plan, 0));
        check("策略：speak 强制发言", TLAgentReport.isSpeakable(speak, 0));
        check("策略：tool 不发言", !TLAgentReport.isSpeakable(tool, 9));

        // 超长裁剪
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < TLAgentReport.MAX_TEXT + 100; i++) big.append('x');
        TLMsg clipped = TLAgentReport.build(TLAgentReport.KIND_NARRATION, big.toString(),
                "a", "p/a", 1, false, "s", "s", "r", "u");
        check("clip：超长截到上限", clipped.getStringParam(TLAgentReport.F_TEXT, "").length()
                <= TLAgentReport.MAX_TEXT);
    }

    // ======================== 3. 端点注册表 ========================

    private static void runEndpointRegistryCases() {
        CollectingAgent a = new CollectingAgent("ep-target");
        TLAgentReport.registerEndpoint("ep-test-1", a);
        check("端点：注册后可解析", TLAgentReport.resolveEndpoint("ep-test-1") == a);
        TLAgentReport.unregisterEndpoint("ep-test-1");
        check("端点：注销后解析为空", TLAgentReport.resolveEndpoint("ep-test-1") == null);
        check("端点：未知 id 返回 null", TLAgentReport.resolveEndpoint("ep-missing") == null);
    }

    // ======================== 4. ChatTurn：无 sink 子 agent 旁白 → 汇报给上级 ========================

    private static void runChatTurnSubAgentNarrationCase() {
        CollectingAgent parent = new CollectingAgent("ep-parent");
        TLAgentReport.registerEndpoint("ep-parent-turn", parent);
        try {
            boolean[] toolExecuted = {false};
            TLToolCall tc = new TLToolCall("tc1", "file_operation",
                    new java.util.LinkedHashMap<>(Map.of("operation", "read", "path", "a.md")));
            TLMsg first = toolCallsResponse(tc);
            first.setParam(AI_P_RESPONSE, "我先读一下文件。");
            QueueProvider provider = new QueueProvider(first, finalResponse("读完了"));
            FakeCommitter committer = new FakeCommitter();
            FakeToolExecutor executor = new FakeToolExecutor(toolExecuted);
            TurnSeed seed = seed(StreamSink.NullStreamSink.INSTANCE, executor);
            seed.reportTo = "ep-parent-turn";
            seed.reportPath = "dialogAgent/aiagent_master/worker";
            seed.reportDepth = 2;
            seed.selfReportEndpoint = "ep-worker-self";

            new ChatTurn("turn:test:report1", seed, deps(provider, committer, executor)).run();

            check("子 agent 旁白：上级收到 1 条汇报", parent.reports.size() == 1);
            TLMsg r = parent.reports.isEmpty() ? new TLMsg() : parent.reports.get(0);
            check("子 agent 旁白：kind=narration", TLAgentReport.KIND_NARRATION.equals(
                    r.getStringParam(TLAgentReport.F_KIND, "")));
            check("子 agent 旁白：文本=模型正文", "我先读一下文件。".equals(
                    r.getStringParam(TLAgentReport.F_TEXT, "")));
            check("子 agent 旁白：归属 agent/path/depth",
                    "worker".equals(r.getStringParam(TLAgentReport.F_AGENT, ""))
                            && "dialogAgent/aiagent_master/worker".equals(
                                    r.getStringParam(TLAgentReport.F_AGENT_PATH, ""))
                            && r.getIntParam(TLAgentReport.F_DEPTH, -1) == 2);
            check("子 agent 旁白：会话路由带 root/round",
                    "root-sid".equals(r.getSystemParam("rootSessionId", ""))
                            && "r1".equals(r.getSystemParam(AI_P_ROUNDID, "")));
        } finally {
            TLAgentReport.unregisterEndpoint("ep-parent-turn");
        }
    }

    // ======================== 5. ChatTurn：汇报路由透传到工具执行消息 ========================

    private static void runChatTurnRoutePropagationCase() {
        boolean[] toolExecuted = {false};
        TLToolCall tc = new TLToolCall("tc2", "file_operation",
                new java.util.LinkedHashMap<>(Map.of("operation", "list", "path", "a")));
        QueueProvider provider = new QueueProvider(toolCallsResponse(tc), finalResponse("好"));
        FakeCommitter committer = new FakeCommitter();
        FakeToolExecutor executor = new FakeToolExecutor(toolExecuted);
        TurnSeed seed = seed(StreamSink.NullStreamSink.INSTANCE, executor);
        seed.reportTo = "ep-master";          // 本 agent（master）的上级
        seed.reportPath = "dialogAgent/aiagent_master";
        seed.reportDepth = 1;
        seed.selfReportEndpoint = "ep-master-self";

        new ChatTurn("turn:test:report2", seed, deps(provider, committer, executor)).run();

        check("透传：工具执行消息带 reportTo=本 agent 端点",
                "ep-master-self".equals(executor.lastReportTo));
        check("透传：工具执行消息带 reportPath=本 agent 路径",
                "dialogAgent/aiagent_master".equals(executor.lastReportPath));
        check("透传：工具执行消息带 reportDepth=本 agent 深度", "1".equals(executor.lastReportDepth));
        check("透传：agentName=本 agent 名", "worker".equals(executor.lastAgentName));
    }

    // ======================== 6. TLAiAgent：中继转发 ========================

    @SuppressWarnings("unchecked")
    private static void runRelayCase() throws Exception {
        CollectingAgent grand = new CollectingAgent("ep-grand");
        TLAgentReport.registerEndpoint("ep-grand-test", grand);
        try {
            TLAiAgent mid = newAgent("aiagent_master");
            Map<String, Object> routes = (Map<String, Object>) mapField(mid, "reportRoutes");
            routes.put("root1|r1", new TLAgentReport.Route("ep-grand-test",
                    "dialogAgent/aiagent_master", 1, "ep-mid-self"));

            TLMsg report = TLAgentReport.build(TLAgentReport.KIND_NARRATION, "正在读取文件：TLWebChatModule.java",
                    "dp_t_webui", "dialogAgent/aiagent_master/dp_t_webui", 2, false,
                    "wf:node-sid", "root1", "r1", "u1");
            mid.handleAgentReport(mid, report);

            check("中继：上级收到转发", grand.reports.size() == 1);
            TLMsg fwd = grand.reports.isEmpty() ? new TLMsg() : grand.reports.get(0);
            check("中继：hop 递增到 1", fwd.getIntParam(TLAgentReport.F_HOP, -1) == 1);
            check("中继：内容与归属原样",
                    "正在读取文件：TLWebChatModule.java".equals(fwd.getStringParam(TLAgentReport.F_TEXT, ""))
                            && "dp_t_webui".equals(fwd.getStringParam(TLAgentReport.F_AGENT, ""))
                            && "dialogAgent/aiagent_master/dp_t_webui".equals(
                                    fwd.getStringParam(TLAgentReport.F_AGENT_PATH, ""))
                            && fwd.getIntParam(TLAgentReport.F_DEPTH, -1) == 2);
            check("中继：会话路由保留",
                    "root1".equals(fwd.getSystemParam("rootSessionId", ""))
                            && "r1".equals(fwd.getSystemParam(AI_P_ROUNDID, "")));

            // 超过跳数上限：丢弃
            int before = grand.reports.size();
            TLMsg tooFar = TLAgentReport.relayCopy(report);
            tooFar.setParam(TLAgentReport.F_HOP, TLAgentReport.MAX_HOP + 1);
            mid.handleAgentReport(mid, tooFar);
            check("中继：hop 超限丢弃", grand.reports.size() == before);

            // 父端点不存在：静默丢弃不抛错
            routes.put("root2|r2", new TLAgentReport.Route("ep-not-exist",
                    "dialogAgent/aiagent_master", 1, "ep-mid-self2"));
            TLMsg orphan = TLAgentReport.build(TLAgentReport.KIND_NARRATION, "x", "w", "w", 2, false,
                    "sid", "root2", "r2", "u1");
            mid.handleAgentReport(mid, orphan);
            check("中继：父端点缺失不抛错", grand.reports.size() == before);
        } finally {
            TLAgentReport.unregisterEndpoint("ep-grand-test");
        }
    }

    // ======================== 7. TLAiAgent（会话根）：工作态 + 流式 narration 按深度 ========================

    @SuppressWarnings("unchecked")
    private static void runRootStreamAndWorkStateCase() throws Exception {
        TLAiAgent sessionAgent = newAgent("dialogAgent");
        RecordingSink sink = new RecordingSink();
        Map<String, Object> routes = (Map<String, Object>) mapField(sessionAgent, "reportRoutes");
        routes.put("root1|r1", new TLAgentReport.Route("", "dialogAgent", 0, "ep-session-self"));
        Map<String, Object> streams = (Map<String, Object>) mapField(sessionAgent, "activeStreams");
        streams.put("root1", newActiveStream(sink, "r1", "ep-session-self"));

        // depth=1 narration（master 的正文）→ 上聊天流 + 工作态
        TLMsg m1 = TLAgentReport.build(TLAgentReport.KIND_NARRATION, "我的做法：先派几个子任务并行处理",
                "aiagent_master", "dialogAgent/aiagent_master", 1, false,
                "biz:root1", "root1", "r1", "u1");
        sessionAgent.handleAgentReport(sessionAgent, m1);
        check("根：depth1 narration 推 sink", sink.narrations.size() == 1
                && "我的做法：先派几个子任务并行处理".equals(sink.narrations.get(0)));
        check("根：narration 标记非流式封印", Boolean.FALSE.equals(sink.streamed.get(0)));
        check("根：工作态已记录 1 条", reportsOf(sessionAgent, "root1").size() == 1);

        // depth=2 narration（worker 的正文）→ 只进工作态，不刷聊天流
        TLMsg m2 = TLAgentReport.build(TLAgentReport.KIND_NARRATION, "I'll start by exploring",
                "dp_t_webui", "dialogAgent/aiagent_master/dp_t_webui", 2, false,
                "wf:node-sid", "root1", "r1", "u1");
        sessionAgent.handleAgentReport(sessionAgent, m2);
        check("根：depth2 narration 不上聊天流", sink.narrations.size() == 1);
        check("根：工作态累积到 2 条", reportsOf(sessionAgent, "root1").size() == 2);

        // depth=2 但 speak=true（如计划说明）→ 强制上聊天流
        TLMsg m3 = TLAgentReport.build(TLAgentReport.KIND_PLAN, "任务已拆分为 2 项：t1 …；t2 ……",
                "aiagent_master", "dialogAgent/aiagent_master/dynamic_agent", 2, true,
                "biz:root1", "root1", "r1", "u1");
        sessionAgent.handleAgentReport(sessionAgent, m3);
        check("根：speak=true 强制上聊天流", sink.narrations.size() == 2
                && sink.narrations.get(1).startsWith("任务已拆分为 2 项"));

        // tool 汇报 → 不上聊天流，只进工作态
        TLMsg m4 = TLAgentReport.build(TLAgentReport.KIND_TOOL, "正在调用 文件读写",
                "dp_t_webui", "dialogAgent/aiagent_master/dp_t_webui", 2, false,
                "wf:node-sid", "root1", "r1", "u1");
        sessionAgent.handleAgentReport(sessionAgent, m4);
        check("根：tool 汇报不上聊天流", sink.narrations.size() == 2);
        check("根：工作态累积到 4 条", reportsOf(sessionAgent, "root1").size() == 4);

        // 工作态内容可取（kind/text/agent/path/depth）
        TLMsg q = sessionAgent.getAgentReports(new TLMsg().setParam(AI_P_SESSIONID, "root1"));
        List<?> list = q.getListParam("reports", null);
        check("工作态查询：返回 4 条", list != null && list.size() == 4);
        check("工作态查询：首条为 master 说明", list != null && !list.isEmpty()
                && "aiagent_master".equals(((Map<?, ?>) list.get(0)).get("agent")));

        // 无活跃流 + 有根路由（非流式入口）：只记工作态，不抛错
        TLAiAgent noStreamAgent = newAgent("dialogAgent2");
        Map<String, Object> routes2 = (Map<String, Object>) mapField(noStreamAgent, "reportRoutes");
        routes2.put("root9|r9", new TLAgentReport.Route("", "dialogAgent2", 0, "ep-ns"));
        TLMsg m5 = TLAgentReport.build(TLAgentReport.KIND_NARRATION, "非流式入口的说明",
                "aiagent_master", "dialogAgent2/aiagent_master", 1, false,
                "biz:root9", "root9", "r9", "u1");
        noStreamAgent.handleAgentReport(noStreamAgent, m5);
        check("根：无活跃流仅记工作态", reportsOf(noStreamAgent, "root9").size() == 1);

        // 未知归属（无路由且无活跃流）：丢弃不抛错
        TLAiAgent stranger = newAgent("stranger");
        stranger.handleAgentReport(stranger, m5);
        check("根：未知归属静默丢弃", reportsOf(stranger, "root9").isEmpty());
    }

    // ======================== 8. 子 agent 工具活动 → kind=tool 汇报 ========================

    @SuppressWarnings("unchecked")
    private static void runToolProgressReportCase() throws Exception {
        CollectingAgent parent = new CollectingAgent("ep-parent-tool");
        TLAgentReport.registerEndpoint("ep-parent-tool-id", parent);
        try {
            TLAiAgent worker = newAgent("dp_t_webui");
            Map<String, Object> routes = (Map<String, Object>) mapField(worker, "reportRoutes");
            routes.put("root1|r1", new TLAgentReport.Route("ep-parent-tool-id",
                    "dialogAgent/aiagent_master/dp_t_webui", 2, "ep-worker"));

            TLMsg start = new TLMsg().setAction(TOOL_PROGRESS)
                    .setParam("roundId", "r1")
                    .setParam("toolName", "file_operation")
                    .setParam("toolDisplayName", "文件读写")
                    .setParam("status", TOOL_STATUS_STARTING)
                    .setParam("durationMs", 0L)
                    .setSystemParam(AI_P_SESSIONID, "wf:node-sid")
                    .setSystemParam("rootSessionId", "root1")
                    .setSystemParam("userId", "u1");
            worker.handleToolProgress(worker, start);
            check("工具汇报：开始 → 1 条", parent.reports.size() == 1);
            TLMsg r1 = parent.reports.isEmpty() ? new TLMsg() : parent.reports.get(0);
            check("工具汇报：kind=tool / text=正在调用",
                    TLAgentReport.KIND_TOOL.equals(r1.getStringParam(TLAgentReport.F_KIND, ""))
                            && "正在调用 文件读写".equals(r1.getStringParam(TLAgentReport.F_TEXT, "")));
            check("工具汇报：归属与路由",
                    "dp_t_webui".equals(r1.getStringParam(TLAgentReport.F_AGENT, ""))
                            && "root1".equals(r1.getSystemParam("rootSessionId", ""))
                            && "r1".equals(r1.getSystemParam(AI_P_ROUNDID, "")));

            TLMsg done = new TLMsg().setAction(TOOL_PROGRESS)
                    .setParam("roundId", "r1")
                    .setParam("toolName", "file_operation")
                    .setParam("toolDisplayName", "文件读写")
                    .setParam("status", TOOL_STATUS_DONE)
                    .setParam("durationMs", 123L)
                    .setSystemParam(AI_P_SESSIONID, "wf:node-sid")
                    .setSystemParam("rootSessionId", "root1")
                    .setSystemParam("userId", "u1");
            worker.handleToolProgress(worker, done);
            check("工具汇报：完成 → 2 条", parent.reports.size() == 2);
            TLMsg r2 = parent.reports.size() < 2 ? new TLMsg() : parent.reports.get(1);
            check("工具汇报：完成文案含耗时", "文件读写 完成（123ms）".equals(
                    r2.getStringParam(TLAgentReport.F_TEXT, "")));
        } finally {
            TLAgentReport.unregisterEndpoint("ep-parent-tool-id");
        }
    }

    // ======================== 9. executeAsTool：汇报路由透传到子 agent 的 chat 消息 ========================

    private static void runExecuteAsToolPropagationCase() {
        CapturingAgent child = new CapturingAgent("aiagent_master_cap");
        TLMsg execMsg = new TLMsg().setAction(SKILL_EXECUTE)
                .setParam(AI_P_SKILLINPUT, new java.util.HashMap<String, Object>())
                .setParam(AI_P_USERMESSAGE, "hi")
                .setSystemParam(AI_P_AGENTNAME, "dialogAgent")
                .setSystemParam(TLAgentReport.P_REPORT_TO, "ep-dialog-cap")
                .setSystemParam(TLAgentReport.P_REPORT_PATH, "dialogAgent")
                .setSystemParam(TLAgentReport.P_REPORT_DEPTH, "0")
                .setSystemParam(AI_P_SESSIONID, "biz:root1")
                .setSystemParam("rootSessionId", "root1")
                .setSystemParam(AI_P_ROUNDID, "r1");
        child.executeAsTool(child, execMsg);
        check("executeAsTool：chat 消息带 reportTo", "ep-dialog-cap".equals(child.lastChatReportTo));
        check("executeAsTool：chat 消息带 reportPath", "dialogAgent".equals(child.lastChatReportPath));
        check("executeAsTool：chat 消息带 reportDepth", "0".equals(child.lastChatReportDepth));
        check("executeAsTool：会话/轮次仍透传", "biz:root1".equals(child.lastChatSessionId)
                && "r1".equals(child.lastChatRoundId));
    }

    static class CapturingAgent extends TLAiAgent {
        String lastChatReportTo, lastChatReportPath, lastChatReportDepth, lastChatSessionId, lastChatRoundId;

        CapturingAgent(String name) { super(name); }

        @Override protected TLMsg chat(Object fromWho, TLMsg msg) {
            lastChatReportTo = str(msg.getSystemParam(TLAgentReport.P_REPORT_TO, null));
            lastChatReportPath = str(msg.getSystemParam(TLAgentReport.P_REPORT_PATH, null));
            lastChatReportDepth = str(msg.getSystemParam(TLAgentReport.P_REPORT_DEPTH, null));
            lastChatSessionId = str(msg.getSystemParam(AI_P_SESSIONID, null));
            lastChatRoundId = str(msg.getSystemParam(AI_P_ROUNDID, null));
            return createMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "ok");
        }

        private static String str(Object o) { return o == null ? null : String.valueOf(o); }
    }

    // ======================== 10. 工作流输入透传汇报路由（buildWorkflowInput） ========================

    private static void runWorkflowInputPropagationCase() throws Exception {
        Object wf = Class.forName("cn.tianlong.tlobject.aiagent.workflow.TLAgentWorkflow")
                .getDeclaredConstructor(String.class).newInstance("wfReportTest");
        java.lang.reflect.Method m = wf.getClass().getDeclaredMethod("buildWorkflowInput", TLMsg.class);
        m.setAccessible(true);
        TLMsg in = new TLMsg().setParam("userMessage", "hi")
                .setSystemParam(AI_P_SESSIONID, "biz:root1")
                .setSystemParam("rootSessionId", "root1")
                .setSystemParam(AI_P_ROUNDID, "r1")
                .setSystemParam(AI_P_AGENTNAME, "aiagent_master")
                .setSystemParam(TLAgentReport.P_REPORT_TO, "ep-master-cap")
                .setSystemParam(TLAgentReport.P_REPORT_PATH, "dialogAgent/aiagent_master")
                .setSystemParam(TLAgentReport.P_REPORT_DEPTH, "1");
        TLMsg out = (TLMsg) m.invoke(wf, in);
        check("workflow input：带 reportTo", "ep-master-cap".equals(
                out.getSystemParam(TLAgentReport.P_REPORT_TO, null)));
        check("workflow input：带 reportPath", "dialogAgent/aiagent_master".equals(
                out.getSystemParam(TLAgentReport.P_REPORT_PATH, null)));
        check("workflow input：带 reportDepth", "1".equals(
                out.getSystemParam(TLAgentReport.P_REPORT_DEPTH, null)));
    }

    // ======================== 测试替身 / 工具 ========================

    private static List<?> reportsOf(TLAiAgent agent, String rootSid) {
        TLMsg q = agent.getAgentReports(new TLMsg().setParam(AI_P_SESSIONID, rootSid));
        List<?> list = q.getListParam("reports", null);
        return list == null ? Collections.emptyList() : list;
    }

    private static TLAiAgent newAgent(String name) {
        return new TLAiAgent(name) {
            @Override public void putLog(String content, LogLevel logLevel) { }
            @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        };
    }

    @SuppressWarnings("unchecked")
    private static Object mapField(TLAiAgent agent, String field) throws Exception {
        Field f = TLAiAgent.class.getDeclaredField(field);
        f.setAccessible(true);
        return f.get(agent);
    }

    private static Object newActiveStream(StreamSink sink, String roundId, String owner) throws Exception {
        Class<?> cls = Class.forName("cn.tianlong.tlobject.aiagent.TLAiAgent$ActiveStream");
        Constructor<?> ctor = cls.getDeclaredConstructor(StreamSink.class, String.class, String.class);
        ctor.setAccessible(true);
        return ctor.newInstance(sink, roundId, owner);
    }

    private static TLMsg seedMsg(String text) {
        return new TLMsg().setParam(AI_P_USERMESSAGE, text);
    }

    private static TurnSeed seed(StreamSink sink, FakeToolExecutor executor) {
        List<TLFunctionDefinition> toolDefs = new ArrayList<>();
        toolDefs.add(new TLFunctionDefinition("file_operation", "文件读写", null));
        return new TurnSeed(seedMsg("hi"), "child-sid", "root-sid", "r1", "u1", "worker",
                "hi", TurnPlan.NORMAL, new ArrayList<>(), 0, null, null,
                toolDefs, "test-model", 0.0, 0, "off", false, false, false, 10,
                0, true, 2, sink, () -> false, null);
    }

    private static TurnDeps deps(QueueProvider provider, FakeCommitter committer, FakeToolExecutor executor) {
        AttachmentPipeline attachments = new AttachmentPipeline(null);
        return new TurnDeps(null, null, provider, new FakeToolManager(), executor,
                (history, memory, roundStartIdx) -> new ArrayList<>(history),
                committer, new FakeObserver(), attachments,
                new ToolResultAppender(attachments), null);
    }

    private static TLMsg toolCallsResponse(TLToolCall tc) {
        List<TLToolCall> calls = new ArrayList<>();
        calls.add(tc);
        return new TLMsg().setParam(RESULT, true)
                .setParam("hasToolCalls", true)
                .setParam(AI_P_TOOLCALLS, calls);
    }

    private static TLMsg finalResponse(String text) {
        return new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, text);
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("  ✓ " + name);
        } else {
            failed++;
            System.out.println("  ✗ " + name);
        }
    }

    static class CollectingAgent extends TLBaseModule {
        final List<TLMsg> reports = Collections.synchronizedList(new ArrayList<>());

        CollectingAgent(String name) { super(name); }

        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if (msg != null && TLAgentReport.ACTION.equals(msg.getAction())) reports.add(msg);
            return null;
        }
    }

    static class QueueProvider extends TLBaseModule {
        private final List<TLMsg> responses;
        private int idx;

        QueueProvider(TLMsg... responses) {
            super("fakeReportProvider");
            this.responses = List.of(responses);
        }

        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if (idx >= responses.size())
                return createMsg().setParam(RESULT, false)
                        .setParam(AI_P_RESPONSE, "（测试 Provider 响应已耗尽）");
            return responses.get(idx++);
        }
    }

    static class FakeToolManager extends TLBaseModule {
        FakeToolManager() { super("fakeReportToolManager"); }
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
        final boolean[] executed;
        String lastReportTo, lastReportPath, lastReportDepth, lastAgentName;

        FakeToolExecutor(boolean[] executed) {
            super("fakeReportToolExecutor");
            this.executed = executed;
        }

        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            executed[0] = true;
            lastReportTo = str(msg.getSystemParam(TLAgentReport.P_REPORT_TO, null));
            lastReportPath = str(msg.getSystemParam(TLAgentReport.P_REPORT_PATH, null));
            lastReportDepth = str(msg.getSystemParam(TLAgentReport.P_REPORT_DEPTH, null));
            lastAgentName = str(msg.getSystemParam(AI_P_AGENTNAME, null));
            @SuppressWarnings("unchecked")
            List<TLToolExecutor.ToolTask> tasks =
                    (List<TLToolExecutor.ToolTask>) msg.getListParam("tasks", List.of());
            List<TLToolExecutor.ToolResult> results = new ArrayList<>();
            for (TLToolExecutor.ToolTask t : tasks)
                results.add(new TLToolExecutor.ToolResult(t.toolCallId, "工具输出"));
            return createMsg().setParam(RESULT, true).setParam("results", results);
        }

        private static String str(Object o) { return o == null ? null : String.valueOf(o); }
    }

    static class RecordingSink implements StreamSink {
        final List<String> narrations = new ArrayList<>();
        final List<Boolean> streamed = new ArrayList<>();

        @Override public void onChunk(String text) { }
        @Override public void onToolEvent(String toolName, String output) { }

        @Override public void onNarration(String text, boolean alreadyStreamed, int round) {
            narrations.add(text);
            streamed.add(alreadyStreamed);
        }

        @Override public void onFinalText(String answer, boolean alreadyStreamed) { }
        @Override public void onDone() { }
        @Override public void onError(String message) { }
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
}
