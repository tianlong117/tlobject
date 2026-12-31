package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 审批节点（APPROVAL）与工具内等待自测（runnable main，无 JUnit）。
 *
 * <p>守：
 * <ul>
 *   <li>引擎：审批节点就绪即暂停（APPROVAL_REQUIRED，节点保持 READY），不批准反复暂停，
 *       passApproval 后才完成、前序节点不重跑；</li>
 *   <li>宿主：type=approval（动态）、&lt;approvals&gt; 表达式覆盖；reject 不推进/不标失败，
 *       之后仍可 approve；</li>
 *   <li>工具路径：有人接收审批时 doWorkflowAsTool 阻塞等待，approve 后在同一 threadId 续跑完成、
 *       无第二个 run；reject 按 rejected 收口；无 ack 不阻塞；</li>
 *   <li>Fork 仍可从快照创建可恢复 run。</li>
 * </ul>
 */
public class WorkflowHitlSelfTest implements TLParamString, TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        engineApprovalPausesUntilExplicitApprove();
        hostDynamicApprovalRejectThenApprove();
        hostXmlApprovalsOverridesExpressionNode();
        hostToolWaitsThenApprovesInSameRun();
        hostToolRejectThenReapprove();
        hostToolTwoApprovalsContinueAfterApprove();
        rejectStaleWaiterMismatchReturnsRetryable();
        rejectRequiresApprovalPauseState();
        rejectIgnoresStaleWaiterOnNonApprovalRun();
        hostNoAckDoesNotBlockTool();
        hostRejectsDuplicateRunWhilePendingApproval();
        forkFromSnapshotCreatesResumableRun();

        System.out.println("\n结果: 通过=" + passed + ", 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ======================== 1. 引擎 ========================

    private static void engineApprovalPausesUntilExplicitApprove() {
        Map<String, TLWorkflowNode> nodes = new LinkedHashMap<>();
        nodes.put("a", new TLWorkflowNode("a", TLWorkflowNodeType.AGENT));
        TLWorkflowNode gate = new TLWorkflowNode("gate", TLWorkflowNodeType.APPROVAL);
        gate.getParams().put("message", "确认继续？");
        nodes.put("gate", gate);
        nodes.put("b", new TLWorkflowNode("b", TLWorkflowNodeType.AGENT));
        List<TLWorkflowEdge> edges = chainEdges("a", "gate", "b");
        Map<String, Integer> counts = new LinkedHashMap<>();
        RecordingSink sink = new RecordingSink();

        TLWorkflowEngine engine = engine(nodes, edges, approvalContextRunner(counts));
        engine.setCheckpointSink(sink);
        TLMsg r = engine.execute();

        check("审批节点暂停：partial + APPROVAL_REQUIRED",
                !r.parseBoolean(RESULT, true) && "partial".equals(r.getStringParam("message", ""))
                        && "gate".equals(r.getStringParam("pausedNode", ""))
                        && "APPROVAL_REQUIRED".equals(r.getStringParam("pauseReason", "")));
        Object approvalContext = r.getParam("approvalContext");
        check("审批暂停结果带审批模块生成的 approvalContext",
                approvalContext instanceof List
                        && String.valueOf(approvalContext).contains("out-a"));
        check("前序执行、审批及后续未执行",
                counts.get("a") == 1 && counts.getOrDefault("b", 0) == 0);
        check("审批节点保持 READY",
                "READY".equals(String.valueOf(nodeStatus(r).get("gate"))));
        TLWorkflowSnapshot last = sink.last();
        check("暂停快照 reason=APPROVAL_REQUIRED nodeId=gate",
                last != null && "APPROVAL_REQUIRED".equals(last.reason)
                        && "gate".equals(last.nodeId)
                        && last.completed.contains("a") && !last.completed.contains("gate"));

        TLWorkflowEngine again = engine(nodes, edges, allOkRunner(counts));
        again.restore(last);
        TLMsg r2 = again.execute();
        check("未批准恢复会再次暂停", "gate".equals(r2.getStringParam("pausedNode", ""))
                && counts.getOrDefault("gate", 0) == 0 && counts.get("a") == 1);

        TLWorkflowEngine resumed = engine(nodes, edges, allOkRunner(counts));
        resumed.restore(last);
        resumed.passApproval("gate");
        TLMsg r3 = resumed.execute();
        check("显式批准后完成且前序不重跑",
                r3.parseBoolean(RESULT, false) && counts.get("a") == 1 && counts.get("b") == 1);
        check("完成时审批节点 DONE", "DONE".equals(String.valueOf(nodeStatus(r3).get("gate"))));
        Object outputsObj = r3.getParam("nodeOutputs");
        TLMsg gateOut = outputsObj instanceof Map
                ? (TLMsg) ((Map<?, ?>) outputsObj).get("gate") : null;
        check("审批节点透传上游数据（下游不丢输入）", gateOut != null
                && "out-a".equals(gateOut.getStringParam("aiResponse", ""))
                && "approved".equals(gateOut.getStringParam("approvalDecision", "")));
    }

    // ======================== 2. 宿主：动态节点 reject/approve ========================

    private static void hostDynamicApprovalRejectThenApprove() {
        WorkflowCheckpointHostSelfTest.InMemoryStore store = new WorkflowCheckpointHostSelfTest.InMemoryStore();
        WorkflowCheckpointHostSelfTest.TestWorkflow wf =
                new WorkflowCheckpointHostSelfTest.TestWorkflow("wf-approval-host", store);

        TLMsg msg = wf.createMsg().setParam("userMessage", "hi");
        Map<String, Map<String, String>> nodes = new LinkedHashMap<>();
        Map<String, String> n1 = new LinkedHashMap<>();
        n1.put("type", "JOIN");
        nodes.put("n1", n1);
        Map<String, String> gate = new LinkedHashMap<>();
        gate.put("type", "APPROVAL");
        gate.put("message", "确认继续？");
        nodes.put("gate", gate);
        Map<String, String> n3 = new LinkedHashMap<>();
        n3.put("type", "JOIN");
        nodes.put("n3", n3);
        msg.setParam("nodes", nodes);
        msg.setParam("edges", dynamicEdges("n1", "gate", "n3"));
        msg.setSystemParam("userId", "u1");

        TLMsg first = wf.doWorkflow(msg);
        String tid = first.getStringParam("threadId", "");
        check("动态 APPROVAL 节点暂停",
                "gate".equals(first.getStringParam("pausedNode", ""))
                        && "APPROVAL_REQUIRED".equals(first.getStringParam("pauseReason", ""))
                        && "INTERRUPTED".equals(store.statusOf(tid)));

        TLMsg reject = wf.doWorkflowReject(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid));
        check("reject 成功但不改状态/不标失败", reject != null
                && reject.parseBoolean(RESULT, false)
                && "INTERRUPTED".equals(store.statusOf(tid)));
        check("reject 后前序完成、审批节点未完成",
                store.completedOf(tid).contains("n1")
                        && !store.completedOf(tid).contains("gate"));

        TLMsg approve = wf.doWorkflowApprove(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid));
        check("reject 之后仍可再次 approve 并完成", approve != null
                && approve.parseBoolean(RESULT, false)
                && "COMPLETED".equals(store.statusOf(tid))
                && store.completedOf(tid).contains("gate"));
    }

    // ======================== 3. workflow 块 + modules 审批模块 ========================

    private static void hostXmlApprovalsOverridesExpressionNode() {
        WorkflowCheckpointHostSelfTest.TestWorkflow wf =
                new WorkflowCheckpointHostSelfTest.TestWorkflow(
                        "wf-approval-expr",
                        new WorkflowCheckpointHostSelfTest.InMemoryStore());
        try {
            java.nio.file.Path tmp = java.nio.file.Files.createTempFile("wf-approvals-", ".xml");
            String xml = "<moduleConfig><modules>"
                    + "<module name=\"gate\" sameClassAs=\"approvalNode\""
                    + " message=\"确认生成总结？\"/>"
                    + "</modules><workflow><expression value=\"gate\"/></workflow>"
                    + "</moduleConfig>";
            java.nio.file.Files.write(tmp, xml.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            TLAgentWorkflow.myConfig cfg = wf.new myConfig(tmp.toString(), "");
            cfg.parse(tmp.toString());
            check("workflow 块解析 expression + modules 审批模块",
                    "gate".equals(cfg.getExpression())
                            && "approvalNode".equals(moduleAttr(cfg, "gate", "sameClassAs"))
                            && "确认生成总结？".equals(moduleAttr(cfg, "gate", "message")));
            wf.installConfig(cfg);
            wf.applyModuleParams();

            TLMsg r = wf.doWorkflow(wf.createMsg().setParam("userMessage", "hi")
                    .setSystemParam("userId", "u1"));
            String tid = r.getStringParam("threadId", "");
            check("approvalNode 模块把 expression 节点标为 APPROVAL",
                    "gate".equals(r.getStringParam("pausedNode", ""))
                            && "APPROVAL_REQUIRED".equals(r.getStringParam("pauseReason", ""))
                            && "确认生成总结？".equals(
                                    r.getStringParam("approvalMessage", "")));
            TLMsg approve = wf.doWorkflowApprove(wf.createMsg()
                    .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid));
            check("表达式审批节点 approve 后完成", approve != null
                    && approve.parseBoolean(RESULT, false));

            // 启动路径：workflow expression 在 setModuleParams 编译后立即应用控制模块
            WorkflowCheckpointHostSelfTest.TestWorkflow wf2 =
                    new WorkflowCheckpointHostSelfTest.TestWorkflow(
                            "wf-approval-expr-startup",
                            new WorkflowCheckpointHostSelfTest.InMemoryStore());
            java.nio.file.Path tmp2 = java.nio.file.Files.createTempFile("wf-approvals2-", ".xml");
            String xml2 = "<moduleConfig><modules>"
                    + "<module name=\"gate\" sameClassAs=\"approvalNode\" message=\"确认？\"/>"
                    + "</modules><workflow><expression value=\"gate\"/></workflow>"
                    + "</moduleConfig>";
            java.nio.file.Files.write(tmp2, xml2.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            TLAgentWorkflow.myConfig cfg2 = wf2.new myConfig(tmp2.toString(), "");
            cfg2.parse(tmp2.toString());
            wf2.installConfig(cfg2);
            wf2.applyModuleParams();
            TLMsg r2 = wf2.doWorkflow(wf2.createMsg().setParam("userMessage", "hi")
                    .setSystemParam("userId", "u1"));
            check("workflow expression 在启动路径被 approvalNode 打标",
                    "gate".equals(r2.getStringParam("pausedNode", ""))
                            && "APPROVAL_REQUIRED".equals(r2.getStringParam("pauseReason", "")));
            java.nio.file.Files.deleteIfExists(tmp2);
            java.nio.file.Files.deleteIfExists(tmp);
        } catch (Exception e) {
            check("approvals 表达式测试异常: " + e, false);
        }
    }

    // ======================== 4. 工具内等待：approve ========================

    private static void hostToolWaitsThenApprovesInSameRun() throws Exception {
        FakeBus bus = new FakeBus(true);
        BusTestWorkflow wf = new BusTestWorkflow("wf-approval-wait", bus);
        TLMsg msg = toolMsg(wf);
        AtomicReference<TLMsg> out = new AtomicReference<>();
        Thread worker = new Thread(() -> out.set(wf.doWorkflowAsTool(msg)), "wf-approval-wait");
        worker.start();

        TLMsg evt = waitForApprovalEvent(bus, 3000);
        check("工具路径发布审批事件（waiting=true）", evt != null
                && "gate".equals(evt.getStringParam("nodeId", ""))
                && evt.parseBoolean("waiting", false));
        String tid = evt != null ? evt.getStringParam("threadId", "") : "";

        TLMsg approve = wf.doWorkflowApprove(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid));
        check("approve 交付给等待中的工具线程（waiting=true）",
                approve != null && approve.parseBoolean("waiting", false));

        worker.join(5000);
        check("工具线程被唤醒并结束", !worker.isAlive());
        TLMsg toolRet = out.get();
        check("工具调用拿到完成结果、无 pausedNode", toolRet != null
                && !toolRet.containsParam("pausedNode")
                && toolRet.parseBoolean(RESULT, false));
        check("同一 threadId 完成、无第二个 run",
                tid.equals(wf.lastThreadId()) && "COMPLETED".equals(wf.statusOf(tid))
                        && wf.runCount() == 1);
    }

    // ======================== 5. 工具内等待：reject 后可再批 ========================

    private static void hostToolRejectThenReapprove() throws Exception {
        FakeBus bus = new FakeBus(true);
        BusTestWorkflow wf = new BusTestWorkflow("wf-approval-reject", bus);
        AtomicReference<TLMsg> out = new AtomicReference<>();
        Thread worker = new Thread(() -> out.set(wf.doWorkflowAsTool(toolMsg(wf))));
        worker.start();

        TLMsg evt = waitForApprovalEvent(bus, 3000);
        String tid = evt != null ? evt.getStringParam("threadId", "") : "";
        TLMsg reject = wf.doWorkflowReject(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid));
        check("reject 唤醒等待者", reject != null && reject.parseBoolean("waiting", false));

        worker.join(5000);
        TLMsg toolRet = out.get();
        check("工具调用按 rejected 收口", toolRet != null
                && toolRet.parseBoolean("rejected", false));
        check("reject 后 run 仍 INTERRUPTED（可再次批准）",
                "INTERRUPTED".equals(wf.statusOf(tid)));

        TLMsg approve = wf.doWorkflowApprove(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid));
        check("之后再次 approve 可完成（manual）", approve != null
                && approve.parseBoolean(RESULT, false)
                && "COMPLETED".equals(wf.statusOf(tid)));
    }

    // ======================== 5a. 多审批点（审计1231-3 B） ========================

    /** 两个审批点的工具等待：第一个 approve 续跑到第二个审批点后，新 waiter 不得被 finally 兜底
     *  误标 rejected（旧实现可能把第二个审批点未经用户操作自动拒绝）。 */
    private static void hostToolTwoApprovalsContinueAfterApprove() throws Exception {
        FakeBus bus = new FakeBus(true);
        BusTestWorkflow wf = new BusTestWorkflow("wf-two-gates", bus);
        AtomicReference<TLMsg> out = new AtomicReference<>();
        Thread worker = new Thread(() -> out.set(wf.doWorkflowAsTool(toolMsgTwoGates(wf))), "wf-two-gates");
        worker.start();
        TLMsg evt1 = waitForApprovalEvent(bus, 3000);
        String tid = evt1 != null ? evt1.getStringParam("threadId", "") : "";
        check("B 首个审批事件 gate1", evt1 != null && "gate1".equals(evt1.getStringParam("nodeId", "")));
        TLMsg a1 = wf.doWorkflowApprove(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid));
        check("B 第一次 approve 交付（waiting=true）", a1 != null && a1.parseBoolean("waiting", false));

        TLMsg evt2 = waitForApprovalEventAt(bus, 1, 3000);
        check("B 第二个审批点事件 gate2 发布",
                evt2 != null && "gate2".equals(evt2.getStringParam("nodeId", "")));
        Thread.sleep(150);
        check("B 工具线程仍在等待第二个审批（未被自动拒绝）", worker.isAlive());
        if (!worker.isAlive()) {
            TLMsg early = out.get();
            System.out.println("    early return: " + (early == null ? "null"
                    : early.getStringParam("rejectReason", early.getStringParam("message", ""))));
        }
        TLMsg a2 = wf.doWorkflowApprove(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid));
        check("B 第二次 approve 交付（waiting=true）", a2 != null && a2.parseBoolean("waiting", false));
        worker.join(5000);
        TLMsg toolRet = out.get();
        check("B 两个审批点批准后完成（同 run、无重复 run）",
                toolRet != null && toolRet.parseBoolean(RESULT, false)
                        && "COMPLETED".equals(wf.statusOf(tid)) && wf.runCount() == 1);
    }

    /** 2026-12-31 审计1231-3 N2：waiter 属于别的审批点（过期 waiter）时 reject 回可重试错误，
     *  不能静默返回"已拒绝"成功（旧实现空转、工作流实际卡住等新 waiter）。 */
    @SuppressWarnings("unchecked")
    private static void rejectStaleWaiterMismatchReturnsRetryable() throws Exception {
        FakeBus bus = new FakeBus(true);
        BusTestWorkflow wf = new BusTestWorkflow("wf-reject-stale-node", bus);
        TLMsg first = wf.doWorkflow(toolMsg(wf));   // 非工具路径：停在 gate
        String tid = first.getStringParam("threadId", "");
        java.lang.reflect.Field wfField = TLAgentWorkflow.class.getDeclaredField("approvalWaiters");
        wfField.setAccessible(true);
        Map<String, Object> waiters = (Map<String, Object>) wfField.get(wf);
        Class<?> waiterCls = Class.forName(
                "cn.tianlong.tlobject.aiagent.workflow.TLAgentWorkflow$ApprovalWaiter");
        java.lang.reflect.Constructor<?> ctor = waiterCls.getDeclaredConstructor(String.class);
        ctor.setAccessible(true);
        Object stale = ctor.newInstance("other_gate");
        waiters.put(tid, stale);
        TLMsg reject = wf.doWorkflowReject(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid));
        java.lang.reflect.Field rejF = waiterCls.getDeclaredField("rejected");
        rejF.setAccessible(true);
        check("N2 过期 waiter（nodeId 不匹配）reject 回可重试错误且不置 rejected",
                !reject.parseBoolean(RESULT, true)
                        && reject.getStringParam("error", "").contains("审批点已变化")
                        && reject.parseBoolean("retryable", false)
                        && !rejF.getBoolean(stale));
        waiters.remove(tid);
        TLMsg reject2 = wf.doWorkflowReject(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid));
        check("N2 移除过期 waiter 后正常 manual reject 成功",
                reject2.parseBoolean(RESULT, false) && !reject2.parseBoolean("waiting", true));
    }

    // ======================== 5b. reject 状态校验（审计1231-2） ========================

    /** reject 只对审批暂停态有效：RUNNING（并发恢复中）与终态必须拒绝 */
    private static void rejectRequiresApprovalPauseState() {
        WorkflowCheckpointHostSelfTest.InMemoryStore store = new WorkflowCheckpointHostSelfTest.InMemoryStore();
        WorkflowCheckpointHostSelfTest.TestWorkflow wf =
                new WorkflowCheckpointHostSelfTest.TestWorkflow("wf-reject-state", store);
        TLMsg msg = toolMsg(wf);
        TLMsg first = wf.doWorkflow(msg);
        String tid = first.getStringParam("threadId", "");
        check("审批暂停 run 初始 INTERRUPTED", "INTERRUPTED".equals(store.statusOf(tid)));

        store.runs.get(tid).status = "RUNNING";   // 模拟并发恢复中（快照仍是 APPROVAL_REQUIRED）
        TLMsg rejectRunning = wf.doWorkflowReject(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid));
        check("RUNNING 状态 reject 被拒（旧实现按快照放行）",
                !rejectRunning.parseBoolean(RESULT, true)
                        && rejectRunning.getStringParam("error", "").contains("status=RUNNING"));

        store.runs.get(tid).status = "INTERRUPTED";
        TLMsg approve = wf.doWorkflowApprove(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid));
        check("批准后完成", approve != null && approve.parseBoolean(RESULT, false)
                && "COMPLETED".equals(store.statusOf(tid)));
        TLMsg rejectDone = wf.doWorkflowReject(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid));
        check("终态 COMPLETED reject 被拒", !rejectDone.parseBoolean(RESULT, true));
    }

    /** 非审批态 run 即使残留 waiter（approve 已交付、工具线程尚未摘除的窗口），reject 也必须拒绝且不置 rejected */
    @SuppressWarnings("unchecked")
    private static void rejectIgnoresStaleWaiterOnNonApprovalRun() throws Exception {
        WorkflowCheckpointHostSelfTest.InMemoryStore store = new WorkflowCheckpointHostSelfTest.InMemoryStore();
        WorkflowCheckpointHostSelfTest.TestWorkflow wf =
                new WorkflowCheckpointHostSelfTest.TestWorkflow("wf-reject-stale-waiter", store);
        TLMsg msg = wf.createMsg().setParam("userMessage", "hi");
        Map<String, Map<String, String>> nodes = new LinkedHashMap<>();
        Map<String, String> n1 = new LinkedHashMap<>();
        n1.put("type", "JOIN");
        nodes.put("n1", n1);
        msg.setParam("nodes", nodes);
        msg.setParam("edges", new ArrayList<>());
        msg.setSystemParam("userId", "u1");
        String tid = wf.doWorkflow(msg).getStringParam("threadId", "");
        check("单 JOIN 图 COMPLETED", "COMPLETED".equals(store.statusOf(tid)));

        java.lang.reflect.Field wfField = TLAgentWorkflow.class.getDeclaredField("approvalWaiters");
        wfField.setAccessible(true);
        Map<String, Object> waiters = (Map<String, Object>) wfField.get(wf);
        Class<?> waiterCls = Class.forName(
                "cn.tianlong.tlobject.aiagent.workflow.TLAgentWorkflow$ApprovalWaiter");
        java.lang.reflect.Constructor<?> ctor = waiterCls.getDeclaredConstructor(String.class);
        ctor.setAccessible(true);
        Object waiter = ctor.newInstance("");
        waiters.put(tid, waiter);
        TLMsg reject = wf.doWorkflowReject(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid));
        java.lang.reflect.Field rejField = waiterCls.getDeclaredField("rejected");
        rejField.setAccessible(true);
        check("非审批态 run 残留 waiter 时 reject 被拒且不置 rejected（旧实现直接接受）",
                !reject.parseBoolean(RESULT, true)
                        && !rejField.getBoolean(waiter));
        waiters.remove(tid);
    }

    // ======================== 6. 无接收者不阻塞 ========================

    private static void hostNoAckDoesNotBlockTool() {
        FakeBus bus = new FakeBus(false);
        BusTestWorkflow wf = new BusTestWorkflow("wf-approval-noack", bus);
        long t0 = System.currentTimeMillis();
        TLMsg ret = wf.doWorkflowAsTool(toolMsg(wf));
        long elapsed = System.currentTimeMillis() - t0;
        check("无 ack 不阻塞、返回暂停说明", elapsed < 2000
                && ret != null && ret.getStringParam(AI_P_SKILLOUTPUT, "").contains("暂停"));
        check("无 ack 的 run 仍 INTERRUPTED",
                "INTERRUPTED".equals(wf.statusOf(wf.lastThreadId())));
    }

    // ======================== 7. 同轮重复发起被拒 ========================

    private static void hostRejectsDuplicateRunWhilePendingApproval() {
        BusTestWorkflow wf = new BusTestWorkflow("wf-approval-dup", new FakeBus(true));
        TLMsg msg = toolMsg(wf);
        TLMsg first = wf.doWorkflow(msg);
        String tid = first.getStringParam("threadId", "");
        check("首个调用暂停", "gate".equals(first.getStringParam("pausedNode", "")));
        TLMsg second = wf.doWorkflow(msg);
        check("待批期间重复调用被拒", "pending-approval".equals(
                second.getStringParam("pausedNode", ""))
                && tid.equals(second.getStringParam("existingThreadId", "")));
        check("未产生第二个 run", wf.runCount() == 1);
    }

    // ======================== 8. Fork ========================

    private static void forkFromSnapshotCreatesResumableRun() {
        WorkflowCheckpointHostSelfTest.TestWorkflow wf =
                new WorkflowCheckpointHostSelfTest.TestWorkflow(
                        "wf-fork-selftest",
                        new WorkflowCheckpointHostSelfTest.InMemoryStore());
        WorkflowCheckpointHostSelfTest.InMemoryStore store =
                (WorkflowCheckpointHostSelfTest.InMemoryStore) wf.store;

        TLMsg msg = wf.createMsg().setParam("userMessage", "hi");
        Map<String, Map<String, String>> nodes = new LinkedHashMap<>();
        Map<String, String> n1 = new LinkedHashMap<>();
        n1.put("type", "JOIN");
        nodes.put("n1", n1);
        Map<String, String> n2 = new LinkedHashMap<>();
        n2.put("type", "JOIN");
        nodes.put("n2", n2);
        msg.setParam("nodes", nodes);
        msg.setParam("edges", dynamicEdges("n1", "n2"));
        msg.setSystemParam("userId", "u1");

        String tid = wf.doWorkflow(msg).getStringParam("threadId", "");
        List<String> payloads = store.payloads.get(tid);
        int forkSeq = -1;
        for (int i = 0; payloads != null && i < payloads.size(); i++) {
            TLWorkflowSnapshot s = TLWorkflowSnapshot.fromJson(payloads.get(i));
            if (s.completed.contains("n1") && !s.completed.contains("n2")) {
                forkSeq = i + 1;
                break;
            }
        }
        check("找到 n1 完成/n2 未完成的中途快照", forkSeq > 0);

        TLMsg fork = wf.doWorkflowFork(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid)
                .setParam("seq", forkSeq));
        String newId = fork.getStringParam("threadId", "");
        check("fork 成功并返回新 threadId", fork.parseBoolean(RESULT, false)
                && !newId.isEmpty() && !newId.equals(tid));
        check("新 run 为 INTERRUPTED、原 run 仍 COMPLETED",
                "INTERRUPTED".equals(store.statusOf(newId))
                        && "COMPLETED".equals(store.statusOf(tid)));
        check("新 run 已带一份快照", store.snapshotCount(newId) == 1);

        TLMsg resumed = wf.doWorkflowResume(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", newId));
        check("新 run 可恢复完成且原 run 不受影响", resumed != null
                && resumed.parseBoolean(RESULT, false)
                && "COMPLETED".equals(store.statusOf(newId))
                && "COMPLETED".equals(store.statusOf(tid)));
    }

    // ======================== 辅助 ========================

    /** 动态图：prev(JOIN) -> gate(APPROVAL) -> done(JOIN)，带会话/轮次上下文。 */
    static TLMsg toolMsg(TLAgentWorkflow wf) {
        TLMsg msg = wf.createMsg().setParam("userMessage", "hi")
                .setSystemParam("userId", "u1")
                .setSystemParam("sessionId", "s1")
                .setSystemParam("roundId", "r1");
        Map<String, Map<String, String>> nodes = new LinkedHashMap<>();
        Map<String, String> n1 = new LinkedHashMap<>();
        n1.put("type", "JOIN");
        nodes.put("n1", n1);
        Map<String, String> gate = new LinkedHashMap<>();
        gate.put("type", "APPROVAL");
        gate.put("message", "确认继续？");
        nodes.put("gate", gate);
        Map<String, String> n3 = new LinkedHashMap<>();
        n3.put("type", "JOIN");
        nodes.put("n3", n3);
        msg.setParam("nodes", nodes);
        msg.setParam("edges", dynamicEdges("n1", "gate", "n3"));
        return msg;
    }

    /** 动态图：prev(JOIN) -> gate1(APPROVAL) -> gate2(APPROVAL) -> done(JOIN)（多审批点）。 */
    static TLMsg toolMsgTwoGates(TLAgentWorkflow wf) {
        TLMsg msg = wf.createMsg().setParam("userMessage", "hi")
                .setSystemParam("userId", "u1")
                .setSystemParam("sessionId", "s1")
                .setSystemParam("roundId", "r1");
        Map<String, Map<String, String>> nodes = new LinkedHashMap<>();
        Map<String, String> n1 = new LinkedHashMap<>();
        n1.put("type", "JOIN");
        nodes.put("n1", n1);
        for (String g : new String[]{"gate1", "gate2"}) {
            Map<String, String> gate = new LinkedHashMap<>();
            gate.put("type", "APPROVAL");
            gate.put("message", "确认继续？");
            nodes.put(g, gate);
        }
        Map<String, String> n3 = new LinkedHashMap<>();
        n3.put("type", "JOIN");
        nodes.put("n3", n3);
        msg.setParam("nodes", nodes);
        msg.setParam("edges", dynamicEdges("n1", "gate1", "gate2", "n3"));
        return msg;
    }

    private static List<Map<String, String>> dynamicEdges(String... ids) {
        List<Map<String, String>> edges = new ArrayList<>();
        for (int i = 0; i + 1 < ids.length; i++) {
            Map<String, String> e = new LinkedHashMap<>();
            e.put("from", ids[i]);
            e.put("to", ids[i + 1]);
            edges.add(e);
        }
        return edges;
    }

    /** 等 FakeBus 收到第 index（0 基）个审批事件（多审批点用）。 */
    static TLMsg waitForApprovalEventAt(FakeBus bus, int index, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (bus.approvals.size() > index) return bus.approvals.get(index);
            Thread.sleep(20);
        }
        return bus.approvals.size() > index ? bus.approvals.get(index) : null;
    }

    /** 等 FakeBus 收到审批事件（工具线程已注册 waiter 并发布）。 */
    static TLMsg waitForApprovalEvent(FakeBus bus, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            TLMsg e = bus.lastApproval;
            if (e != null) return e;
            Thread.sleep(20);
        }
        return null;
    }

    private static Map<String, TLWorkflowNode> chain(String... ids) {
        Map<String, TLWorkflowNode> nodes = new LinkedHashMap<>();
        for (String id : ids) nodes.put(id, new TLWorkflowNode(id, TLWorkflowNodeType.AGENT));
        return nodes;
    }

    private static List<TLWorkflowEdge> chainEdges(String... ids) {
        List<TLWorkflowEdge> edges = new ArrayList<>();
        for (int i = 0; i + 1 < ids.length; i++) {
            edges.add(new TLWorkflowEdge(ids[i], ids[i + 1]));
        }
        return edges;
    }

    private static TLWorkflowEngine.NodeRunner allOkRunner(Map<String, Integer> counts) {
        return (node, input) -> {
            counts.merge(node.getId(), 1, Integer::sum);
            return new ImmediateTask(
                    new TLMsg().setParam(RESULT, true).setParam("aiResponse", "out-" + node.getId()));
        };
    }

    /** 审批控制节点返回一段 approvalContext，模拟 approvalNode 模块生成审批依据。 */
    private static TLWorkflowEngine.NodeRunner approvalContextRunner(Map<String, Integer> counts) {
        TLWorkflowEngine.NodeRunner base = allOkRunner(counts);
        return new TLWorkflowEngine.NodeRunner() {
            @Override
            public TLWorkflowEngine.NodeTask runAgentNode(TLWorkflowNode node, TLMsg nodeInput) {
                return base.runAgentNode(node, nodeInput);
            }
            @Override
            public TLMsg runControlNode(TLWorkflowNode node, TLMsg nodeInput) {
                if (node.getType() == TLWorkflowNodeType.APPROVAL) {
                    return new TLMsg().setParam("approvalContext", List.of("【a】\nout-a"));
                }
                return null;
            }
        };
    }

    static final class ImmediateTask implements TLWorkflowEngine.NodeTask {
        private final TLMsg result;

        ImmediateTask(TLMsg result) { this.result = result; }

        @Override public boolean isOver() { return true; }
        @Override public TLMsg getResult() { return result; }
        @Override public void cancel() { }
    }

    private static TLWorkflowEngine engine(Map<String, TLWorkflowNode> nodes,
                                           List<TLWorkflowEdge> edges,
                                           TLWorkflowEngine.NodeRunner runner) {
        return new TLWorkflowEngine(nodes, edges, new TLWorkflowContext(new TLMsg()), runner);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> nodeStatus(TLMsg ret) {
        Object v = ret != null ? ret.getParam("nodeStatus") : null;
        return v instanceof Map ? (Map<String, Object>) v : java.util.Collections.emptyMap();
    }

    static final class RecordingSink implements TLWorkflowEngine.CheckpointSink {
        final List<TLWorkflowSnapshot> snapshots = new ArrayList<>();

        @Override public void onSnapshot(TLWorkflowSnapshot snapshot) { snapshots.add(snapshot); }

        TLWorkflowSnapshot last() {
            return snapshots.isEmpty() ? null : snapshots.get(snapshots.size() - 1);
        }
    }

    /** 可 ack 的假消息总线：记录最后一条审批事件 + 全部事件列表（多审批点用）。 */
    static final class FakeBus implements cn.tianlong.tlobject.base.IObject {
        private final boolean ack;
        volatile TLMsg lastApproval;
        final List<TLMsg> approvals = new java.util.concurrent.CopyOnWriteArrayList<>();

        FakeBus(boolean ack) { this.ack = ack; }

        @Override public String getName() { return "msgBus"; }

        @Override
        public TLMsg putMsg(cn.tianlong.tlobject.base.IObject fromWho, TLMsg msg) {
            return getMsg(fromWho, msg);
        }

        @Override
        public TLMsg getMsg(Object fromWho, TLMsg msg) {
            if (msg != null && WORKFLOW_APPROVAL_TOPIC.equals(msg.getAction())) {
                lastApproval = msg;
                approvals.add(msg);
            }
            return ack ? new TLMsg().setParam(TLParamString.RESULT, true) : null;
        }
    }

    /** 带内存 checkpoint + 假总线的宿主。 */
    static final class BusTestWorkflow extends TLAgentWorkflow {
        final Object bus;
        final WorkflowCheckpointHostSelfTest.InMemoryStore store =
                new WorkflowCheckpointHostSelfTest.InMemoryStore();
        volatile String lastThreadId;

        BusTestWorkflow(String name, Object bus) {
            super(name);
            this.bus = bus;
            this.checkpointEnabled = true;
        }

        @Override
        protected Object getModuleInFactory(String moduleName) {
            if ("msgBus".equals(moduleName)) return bus;
            return super.getModuleInFactory(moduleName);
        }

        @Override
        protected WorkflowCheckpointStore createCheckpointStore() {
            return store;
        }

        @Override
        TLMsg doWorkflow(TLMsg msg, boolean toolWait) {
            TLMsg ret = super.doWorkflow(msg, toolWait);
            if (ret != null) lastThreadId = ret.getStringParam("threadId", lastThreadId);
            return ret;
        }

        String lastThreadId() { return lastThreadId; }
        int runCount() { return store.runs.size(); }
        String statusOf(String tid) { return store.statusOf(tid); }
    }

    @SuppressWarnings("unchecked")
    private static String moduleAttr(TLAgentWorkflow.myConfig cfg, String id, String key) {
        Object v = cfg.getModulesClass().get(id);
        return v instanceof Map ? ((Map<String, String>) v).get(key) : null;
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
}
