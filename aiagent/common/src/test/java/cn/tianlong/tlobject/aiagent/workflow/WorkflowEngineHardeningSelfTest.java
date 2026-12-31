package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.TLMsg;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 工作流引擎加固自测（runnable main，无 JUnit）。
 *
 * <p>背景：2026-12-12 工作流分析（14 条）核实后的修复守护：
 * <ul>
 *   <li>#1 fallback：先激活再传播死边 + 降级目标未激活不参与就绪（下游不再被 skipped 卡死、
 *       无入边降级节点不再开局就跑）；</li>
 *   <li>#4 合流 RESULT = 上游 RESULT 的"与"（(A && B) || C 的 C 能执行）；</li>
 *   <li>#5 普通 fail 也传播死边（下游标 SKIPPED，不再悬空）；</li>
 *   <li>#6 审批暂停 reason 归一化为 APPROVAL_REQUIRED，自定义原因进 pauseDetail；</li>
 *   <li>#2 自定义 Reducer 与断点共存（图编码按类名、解码反射还原）；</li>
 *   <li>#8 节点线程异常补成失败结果（原因 + 占位正文）；</li>
 *   <li>#9 告警去重；#11 数值策略保整数类型；#12 空属主退化为会话绑定；#13 条件表达式
 *       保留引号内空格并对静默 false 记告警；#3 审批续跑异常唤醒工具等待者。</li>
 * </ul>
 *
 * <p>失败退出码 1。
 */
public class WorkflowEngineHardeningSelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        fallbackDownstreamRuns();
        fallbackNotStartedBeforeActivation();
        fallbackNotTriggeredExclusiveDownstreamSkipped();
        fallbackNotTriggeredJoinDownstreamRuns();
        fallbackRevivesDescendantSkippedByOtherFailure();
        plainFailCascadesDeadEdges();
        groupedJoinOrFallback();
        joinResultAggregatesUpstreamFailure();
        mergeNodeResultAggregatesUpstreamFailure();
        approvalPauseReasonNormalized();
        warningsDeduplicated();
        conditionQuotedWhitespacePreserved();
        conditionInvalidExpressionWarns();
        reducersPreserveIntegralType();
        graphCodecRoundTripsCustomReducer();
        nodeExceptionBecomesFailureResult();
        ownerMatchFallsBackToSession();
        resumeExceptionWakesApprovalWaiter();
        pausedDrainHonorsWorkflowTimeout();
        approvalTruncateBoundary();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    // ==================== #1 fallback ====================

    /** 失败节点 A 的降级目标 fb：fb 执行后，fb 的下游必须能继续执行。 */
    static void fallbackDownstreamRuns() {
        Map<String, TLWorkflowNode> nodes = nodes(agent("A"), agent("fb"), agent("D"));
        nodes.get("A").setFallbackNodeId("fb");
        CountingRunner r = new CountingRunner();
        r.failNodes.add("A");
        engine(nodes, edges(new TLWorkflowEdge("A", "fb", null),
                new TLWorkflowEdge("fb", "D", null)), r).execute();
        check("fallback：fb 被激活执行", r.count("fb") == 1);
        check("fallback：fb 的下游 D 也执行（旧实现被 skipped 卡死）", r.count("D") == 1);
    }

    /** 无入边的降级节点未激活前不参与就绪（不能开局就和主节点一起跑）。 */
    static void fallbackNotStartedBeforeActivation() {
        Map<String, TLWorkflowNode> nodes = nodes(agent("A"), agent("fb"));
        nodes.get("A").setFallbackNodeId("fb");
        CountingRunner r = new CountingRunner();
        TLMsg ret = engine(nodes, new ArrayList<>(), r).execute();
        check("fallback：主节点成功时降级节点不执行", r.count("A") == 1 && r.count("fb") == 0);
        // 2026-12-31 审计1231-3 A：未激活的降级目标收口为 SKIPPED——主路径成功时整体必须
        // completed（旧实现 fb 永远无终态 → allDone=false → RESULT=false/partial）
        Map<?, ?> status = ret.getParam("nodeStatus") instanceof Map
                ? (Map<?, ?>) ret.getParam("nodeStatus") : Map.of();
        check("fallback：未触发时整体 RESULT=true / completed",
                ret.parseBoolean(RESULT, false)
                        && "completed".equals(ret.getStringParam("message", "")));
        check("fallback：未激活的降级目标标 SKIPPED",
                "SKIPPED".equals(String.valueOf(status.get("fb"))));
    }

    /** 主节点成功、fallback 未触发：降级目标的独占下游也应级联 SKIPPED，整体 completed。 */
    static void fallbackNotTriggeredExclusiveDownstreamSkipped() {
        Map<String, TLWorkflowNode> nodes = nodes(agent("A"), agent("fb"), agent("D"));
        nodes.get("A").setFallbackNodeId("fb");
        CountingRunner r = new CountingRunner();
        TLMsg ret = engine(nodes, edges(new TLWorkflowEdge("A", "fb", null),
                new TLWorkflowEdge("fb", "D", null)), r).execute();
        Map<?, ?> status = ret.getParam("nodeStatus") instanceof Map
                ? (Map<?, ?>) ret.getParam("nodeStatus") : Map.of();
        check("fallback 未触发：独占下游不执行且 SKIPPED，整体 completed",
                r.count("A") == 1 && r.count("fb") == 0 && r.count("D") == 0
                        && ret.parseBoolean(RESULT, false)
                        && "SKIPPED".equals(String.valueOf(status.get("D"))));
    }

    /** 主节点成功、fallback 未触发：下游合流若有主路径活入边，降级边按死边后合流仍应执行。 */
    static void fallbackNotTriggeredJoinDownstreamRuns() {
        Map<String, TLWorkflowNode> nodes = nodes(agent("A"), agent("fb"), join("J"));
        nodes.get("A").setFallbackNodeId("fb");
        CountingRunner r = new CountingRunner();
        TLMsg ret = engine(nodes, edges(new TLWorkflowEdge("A", "fb", null),
                new TLWorkflowEdge("A", "J", null),
                new TLWorkflowEdge("fb", "J", null)), r).execute();
        Map<?, ?> status = ret.getParam("nodeStatus") instanceof Map
                ? (Map<?, ?>) ret.getParam("nodeStatus") : Map.of();
        check("fallback 未触发：带活上游的合流下游照常执行（JOIN DONE）、整体 completed",
                r.count("fb") == 0
                        && "DONE".equals(String.valueOf(status.get("J")))
                        && ret.parseBoolean(RESULT, false));
    }

    /**
     * 2026-12-31 审计1231-3 D：降级目标被其他失败上游（X）先级联跳过，随后 A 失败激活它时，
     * 沿死边被级联跳过的下游 D 必须复活并执行（旧实现只移出 fb 自己，D 永久 skipped）。
     * 拓扑：R/X 为根；A 依赖 R(成功)+X(失败) 两个上游保证 X 的级联先发生；X→fb、fb→D；A.fallbackNodeId=fb。
     */
    static void fallbackRevivesDescendantSkippedByOtherFailure() {
        Map<String, TLWorkflowNode> nodes = nodes(agent("R"), agent("X"), agent("A"),
                agent("fb"), agent("D"));
        nodes.get("A").setFallbackNodeId("fb");
        CountingRunner r = new CountingRunner();
        r.failNodes.add("X");
        r.failNodes.add("A");
        TLMsg ret = engine(nodes, edges(new TLWorkflowEdge("R", "A", null),
                new TLWorkflowEdge("X", "A", null),
                new TLWorkflowEdge("X", "fb", null),
                new TLWorkflowEdge("fb", "D", null)), r).execute();
        Map<?, ?> status = ret.getParam("nodeStatus") instanceof Map
                ? (Map<?, ?>) ret.getParam("nodeStatus") : Map.of();
        check("D 降级复活：fb 被激活执行", r.count("fb") == 1);
        check("D 降级复活：先被级联跳过的下游 D 复活执行且 DONE",
                r.count("D") == 1 && "DONE".equals(String.valueOf(status.get("D"))));
    }

    // ==================== #5 普通失败死边 ====================

    /** 普通 fail（无 fallback）：失败节点的下游标 SKIPPED，不再悬空。 */
    static void plainFailCascadesDeadEdges() {
        Map<String, TLWorkflowNode> nodes = nodes(agent("A"), agent("D"));
        CountingRunner r = new CountingRunner();
        r.failNodes.add("A");
        TLMsg ret = engine(nodes, edges(new TLWorkflowEdge("A", "D", null)), r).execute();
        Map<?, ?> status = ret.getParam("nodeStatus") instanceof Map
                ? (Map<?, ?>) ret.getParam("nodeStatus") : Map.of();
        check("普通失败：下游不执行", r.count("D") == 0);
        check("普通失败：下游标 SKIPPED（不再无终态悬空）",
                "SKIPPED".equals(String.valueOf(status.get("D"))));
    }

    // ==================== #4 合流 RESULT ====================

    /** 表达式 (A && B) || C：A 失败 → 合流 RESULT=false → 回退分支 C 执行。 */
    static void groupedJoinOrFallback() {
        TLWorkflowExprParser.Compiled c = TLWorkflowExprParser.compile("(A && B) as m || C");
        CountingRunner r = new CountingRunner();
        r.failNodes.add("A");
        engine(c.nodes, c.edges, r).execute();
        check("(A && B) || C：A 失败后 C 执行", r.count("C") == 1);

        TLWorkflowExprParser.Compiled c2 = TLWorkflowExprParser.compile("(A && B) as m || C");
        CountingRunner ok = new CountingRunner();
        engine(c2.nodes, c2.edges, ok).execute();
        check("(A && B) || C：全体成功时 C 被跳过", ok.count("C") == 0);
    }

    /** 引擎内置合流：上游有失败时合流 RESULT=false，且 join-aware 仍执行（有活上游）。 */
    static void joinResultAggregatesUpstreamFailure() {
        Map<String, TLWorkflowNode> nodes = nodes(agent("A"), agent("B"), join("J"));
        CountingRunner r = new CountingRunner();
        r.failNodes.add("A");
        TLMsg ret = engine(nodes, edges(new TLWorkflowEdge("A", "J", null),
                new TLWorkflowEdge("B", "J", null)), r).execute();
        Map<?, ?> outputs = ret.getParam("nodeOutputs") instanceof Map
                ? (Map<?, ?>) ret.getParam("nodeOutputs") : Map.of();
        Object j = outputs.get("J");
        check("合流 RESULT 聚合上游失败（false）", j instanceof TLMsg
                && !((TLMsg) j).parseBoolean(RESULT, true));
        Map<?, ?> status = ret.getParam("nodeStatus") instanceof Map
                ? (Map<?, ?>) ret.getParam("nodeStatus") : Map.of();
        check("join-aware：有其他活上游时合流仍执行", "DONE".equals(String.valueOf(status.get("J"))));
    }

    /** mergeNode 模块合并：RESULT = 上游 RESULT 的"与"（旧实现恒 true）。 */
    static void mergeNodeResultAggregatesUpstreamFailure() {
        ExposedMergeNode merge = new ExposedMergeNode("m");
        TLMsg ok = merge.merge(new TLMsg().setParam("upstream",
                List.of(up("a", true), up("b", true))));
        TLMsg bad = merge.merge(new TLMsg().setParam("upstream",
                List.of(up("a", false), up("b", true))));
        check("mergeNode：全部成功 → RESULT=true", ok.parseBoolean(RESULT, false));
        check("mergeNode：有失败 → RESULT=false", !bad.parseBoolean(RESULT, true));
    }

    // ==================== #6 审批暂停原因 ====================

    static void approvalPauseReasonNormalized() {
        Map<String, TLWorkflowNode> nodes = nodes(approval("gate"));
        TLWorkflowEngine.NodeRunner r = new TLWorkflowEngine.NodeRunner() {
            @Override public TLWorkflowEngine.NodeTask runAgentNode(TLWorkflowNode node, TLMsg in) {
                return null;
            }
            @Override public TLMsg runControlNode(TLWorkflowNode node, TLMsg in) {
                return new TLMsg().setParam("pauseReason", "CUSTOM_REASON")
                        .setParam("approvalMessage", "确认？");
            }
        };
        TLMsg ret = engine(nodes, new ArrayList<>(), r).execute();
        check("审批暂停：pauseReason 归一化为 APPROVAL_REQUIRED",
                TLAgentWorkflow.PAUSE_APPROVAL_REQUIRED.equals(ret.getStringParam("pauseReason", "")));
        check("审批暂停：自定义原因进 pauseDetail 仅作展示",
                "CUSTOM_REASON".equals(ret.getStringParam("pauseDetail", "")));
    }

    // ==================== #9 告警去重 ====================

    static void warningsDeduplicated() {
        Map<String, TLWorkflowNode> nodes = nodes(agent("A"));
        nodes.get("A").setOnFailure("retry");
        nodes.get("A").setMaxRetries(3);
        CountingRunner r = new CountingRunner();
        r.failNodes.add("A");
        TLWorkflowEngine eng = engine(nodes, new ArrayList<>(), r);
        eng.setCheckpointSink(s -> { throw new RuntimeException("db down"); });
        eng.execute();
        long n = eng.drainWarnings().stream()
                .filter(w -> w != null && w.startsWith("checkpoint 失败 [RETRY/A]"))
                .count();
        check("checkpoint 持续失败：同一告警去重（只留一条）", n == 1);
    }

    // ==================== #13 条件表达式 ====================

    static void conditionQuotedWhitespacePreserved() {
        Map<String, TLWorkflowNode> nodes = nodes(agent("A"), condition("C", "A.conf == 'x  y'"),
                agent("T"), agent("F"));
        CountingRunner r = new CountingRunner();
        r.outputs.put("A", new TLMsg().setParam(RESULT, true)
                .setParam("aiResponse", "a-out").setParam("conf", "x  y"));
        engine(nodes, edges(new TLWorkflowEdge("A", "C", null),
                new TLWorkflowEdge("C", "T", "true"),
                new TLWorkflowEdge("C", "F", "false")), r).execute();
        check("条件：引号内连续空格不再被压缩（命中 true 分支）",
                r.count("T") == 1 && r.count("F") == 0);
    }

    static void conditionInvalidExpressionWarns() {
        Map<String, TLWorkflowNode> nodes = nodes(agent("A"), condition("C", "A.conf"),
                agent("T"));
        CountingRunner r = new CountingRunner();
        r.outputs.put("A", new TLMsg().setParam(RESULT, true).setParam("conf", "v"));
        TLWorkflowEngine eng = engine(nodes, edges(new TLWorkflowEdge("A", "C", null),
                new TLWorkflowEdge("C", "T", "true")), r);
        eng.execute();
        check("条件：格式错误不再静默（记告警）",
                eng.drainWarnings().stream().anyMatch(w -> w != null && w.contains("格式不支持")));

        Map<String, TLWorkflowNode> nodes2 = nodes(agent("A"), condition("C", "A.missing == 1"),
                agent("T"));
        CountingRunner r2 = new CountingRunner();
        r2.outputs.put("A", new TLMsg().setParam(RESULT, true).setParam("conf", "v"));
        TLWorkflowEngine eng2 = engine(nodes2, edges(new TLWorkflowEdge("A", "C", null),
                new TLWorkflowEdge("C", "T", "true")), r2);
        eng2.execute();
        check("条件：路径无值记告警（不再静默 false）",
                eng2.drainWarnings().stream().anyMatch(w -> w != null && w.contains("无值")));
    }

    // ==================== #11 数值类型 ====================

    static void reducersPreserveIntegralType() {
        Object min = TLReducers.MIN.reduce(60, 42);
        Object sum = TLReducers.SUM.reduce(60, 42);
        Object mixed = TLReducers.MIN.reduce(60.5, 42);
        Object single = TLReducers.MIN.reduce(null, 60);
        check("min 双整数归并返回 Long（60/42 → 42）",
                min instanceof Long && ((Long) min) == 42L);
        check("sum 双整数归并返回 Long（60+42 → 102）",
                sum instanceof Long && ((Long) sum) == 102L);
        check("有小数时仍 Double", mixed instanceof Double && ((Double) mixed) == 42.0);
        check("单值透传保持原类型", single instanceof Integer && ((Integer) single) == 60);
    }

    // ==================== #2 自定义 Reducer 与断点 ====================

    static void graphCodecRoundTripsCustomReducer() {
        Map<String, TLWorkflowNode> nodes = nodes(join("m"));
        nodes.get("m").getFieldReducers().put("x", new SwapReducer());
        String json = TLWorkflowGraphCodec.encode(nodes, new ArrayList<>());
        check("自定义 Reducer 编码为类全限定名", json.contains(SwapReducer.class.getName()));
        TLWorkflowGraphCodec.Graph back = TLWorkflowGraphCodec.decode(json);
        TLStateReducer reducer = back.nodes.get("m").getFieldReducers().get("x");
        check("解码反射还原自定义 Reducer", reducer instanceof SwapReducer);
        boolean rejected = false;
        try {
            TLWorkflowGraphCodec.decode(json.replace(SwapReducer.class.getName(), "no.such.Reducer"));
        } catch (IllegalArgumentException e) {
            rejected = true;
        }
        check("未知 reducer 仍拒绝恢复", rejected);
    }

    // ==================== #8 节点异常 ====================

    static void nodeExceptionBecomesFailureResult() {
        TLAgentWorkflow wf = new TLAgentWorkflow("wf-hardening-probe");
        wf.handleNodeException(wf.createMsg().setAction(TLAgentWorkflow.NODE_ERROR_ACTION)
                .setParam("nodeId", "n1").setParam("exception", "boom"));
        TLMsg r = wf.nodeResultOrError(null, "n1");
        check("节点异常补成失败结果（带原因与占位正文）",
                r != null && !r.parseBoolean(RESULT, true)
                        && r.getStringParam("aiResponse", "").contains("节点异常：boom"));
        check("节点异常原因只消费一次", wf.nodeResultOrError(null, "n1") == null);

        // 2026-12-28：errToken 隔离（同节点并发多 run 的异常不串）
        TLAgentWorkflow wf2 = new TLAgentWorkflow("wf-hardening-probe2");
        wf2.handleNodeException(wf2.createMsg().setAction(TLAgentWorkflow.NODE_ERROR_ACTION)
                .setParam("nodeId", "n1").setParam("errToken", "tokA").setParam("exception", "boomA"));
        check("errToken 隔离：其它 token 取不到该异常", wf2.nodeResultOrError(null, "tokB") == null);
        TLMsg rA = wf2.nodeResultOrError(null, "tokA");
        check("errToken 隔离：对应 token 取到异常且只消费一次",
                rA != null && rA.getStringParam(AI_P_RESPONSE, "").contains("boomA")
                        && wf2.nodeResultOrError(null, "tokA") == null);

        // 2026-12-31 审计1231-3 F：超时/取消后迟到的异常回调其 token 永不被消费 → nodeErrors 有界
        TLAgentWorkflow wf3 = new TLAgentWorkflow("wf-hardening-probe3");
        for (int i = 0; i < 3000; i++) {
            wf3.handleNodeException(wf3.createMsg().setAction(TLAgentWorkflow.NODE_ERROR_ACTION)
                    .setParam("nodeId", "n").setParam("errToken", "leak-" + i)
                    .setParam("exception", "late-" + i));
        }
        int size = -1;
        try {
            size = ((Map<?, ?>) field(wf3, "nodeErrors")).size();
        } catch (Exception ignored) { }
        check("F nodeErrors 有界（<=2048；旧实现无界累积）", size <= 2048 && size > 0);
    }

    // ==================== #12 空属主 ====================

    static void ownerMatchFallsBackToSession() throws Exception {
        Method m = TLAgentWorkflow.class.getDeclaredMethod("ownerMatches",
                WorkflowCheckpointStore.RunRecord.class, TLMsg.class);
        m.setAccessible(true);
        WorkflowCheckpointStore.RunRecord run = new WorkflowCheckpointStore.RunRecord();
        run.ownerUserId = "";
        run.sessionId = "s1";

        TLMsg sameSid = new TLMsg().setSystemParam("userId", "")
                .setSystemParam(AI_P_SESSIONID, "s1");
        TLMsg otherSid = new TLMsg().setSystemParam("userId", "")
                .setSystemParam(AI_P_SESSIONID, "s2");
        TLMsg named = new TLMsg().setSystemParam("userId", "u1")
                .setSystemParam(AI_P_SESSIONID, "s1");
        check("空属主：同会话放行", (Boolean) m.invoke(null, run, sameSid));
        check("空属主：异会话拒绝", !(Boolean) m.invoke(null, run, otherSid));
        check("空属主：带用户标识的调用方拒绝", !(Boolean) m.invoke(null, run, named));
        run.ownerUserId = "u1";
        check("有属主：仍按 userId 校验", (Boolean) m.invoke(null, run, named));
    }

    // ==================== #3 审批续跑异常唤醒等待者 ====================

    static void resumeExceptionWakesApprovalWaiter() throws Exception {
        WorkflowCheckpointHostSelfTest.InMemoryStore store =
                new WorkflowCheckpointHostSelfTest.InMemoryStore();
        ThrowingWorkflow wf = new ThrowingWorkflow("wf-hardening", store);
        String tid = "wf_hardening_resume";

        Map<String, TLWorkflowNode> graph = nodes(join("j"));
        String graphJson = TLWorkflowGraphCodec.encode(graph, new ArrayList<>());
        store.beginRun(tid, "wf-hardening", "u1", "s1", "s1", "r1",
                graphJson, TLWorkflowGraphCodec.hashJson(graphJson), "{}", 5, 0);
        TLWorkflowSnapshot snap = new TLWorkflowSnapshot();
        snap.reason = TLAgentWorkflow.PAUSE_APPROVAL_REQUIRED;
        snap.nodeId = "j";
        store.appendSnapshot(tid, snap);
        store.finishRun(tid, "INTERRUPTED", "paused");

        // 模拟工具线程注册的审批等待者
        @SuppressWarnings("unchecked")
        Map<String, Object> waiters = (Map<String, Object>) field(wf, "approvalWaiters");
        Class<?> waiterCls = Class.forName(
                "cn.tianlong.tlobject.aiagent.workflow.TLAgentWorkflow$ApprovalWaiter");
        Constructor<?> ctor = waiterCls.getDeclaredConstructor(String.class);
        ctor.setAccessible(true);
        Object waiter = ctor.newInstance("j");
        waiters.put(tid, waiter);
        Field latchF = waiterCls.getDeclaredField("latch");
        latchF.setAccessible(true);
        CountDownLatch latch = (CountDownLatch) latchF.get(waiter);
        Field resultF = waiterCls.getDeclaredField("result");
        resultF.setAccessible(true);

        boolean threw = false;
        try {
            wf.doWorkflowApprove(wf.createMsg().setSystemParam("userId", "u1")
                    .setSystemParam("workflowThreadId", tid));
        } catch (RuntimeException e) {
            threw = true;
        }
        check("审批续跑异常沿原语义向上抛出", threw);
        check("等待者被唤醒（approvalWaitMs=0 不再永久挂起）",
                latch.await(1, TimeUnit.SECONDS));
        TLMsg delivered = (TLMsg) resultF.get(waiter);
        check("等待者收到失败结果（含原因）", delivered != null
                && !delivered.parseBoolean(RESULT, true)
                && delivered.getStringParam(AI_P_RESPONSE, "").contains("续跑失败"));
    }

    // ==================== 1214-3 暂停排空超时 ====================

    /** 审批暂停时仍在跑的卡死节点不能无限 poll（必须受 workflowTimeout 约束并取消）。 */
    static void pausedDrainHonorsWorkflowTimeout() {
        Map<String, TLWorkflowNode> nodes = nodes(agent("A"), approval("G"));
        final boolean[] cancelled = {false};
        TLWorkflowEngine.NodeTask neverOver = new TLWorkflowEngine.NodeTask() {
            @Override public boolean isOver() { return false; }
            @Override public TLMsg getResult() { return null; }
            @Override public void cancel() { cancelled[0] = true; }
        };
        TLWorkflowEngine.NodeRunner runner = new TLWorkflowEngine.NodeRunner() {
            @Override public TLWorkflowEngine.NodeTask runAgentNode(TLWorkflowNode node, TLMsg nodeInput) {
                return neverOver;
            }
        };
        TLWorkflowEngine eng = engine(nodes, new ArrayList<>(), runner);
        eng.setWorkflowTimeout(250);
        long t0 = System.currentTimeMillis();
        TLMsg r = eng.execute();
        long elapsed = System.currentTimeMillis() - t0;
        check("暂停排空在 workflowTimeout 内返回（不再无限跑）", elapsed < 3000);
        check("暂停排空超时取消在跑节点", cancelled[0]);
        Object statusObj = r.getParam("nodeStatus");
        Map<?, ?> status = statusObj instanceof Map ? (Map<?, ?>) statusObj : Map.of();
        check("超时在跑节点标 WORKFLOW_TIMEOUT",
                "WORKFLOW_TIMEOUT".equals(String.valueOf(status.get("A"))));
        // 2026-12-28：超时终态不得被循环外的暂停收口覆写（旧实现覆写 INTERRUPTED + 返回 pausedNode，
        // 宿主据此当可恢复暂停、超时结果丢失）
        check("暂停排空超时后 _workflow 保持 WORKFLOW_TIMEOUT（不被暂停收口覆写）",
                "WORKFLOW_TIMEOUT".equals(String.valueOf(status.get("_workflow"))));
        check("暂停排空超时结果不带 pausedNode（宿主不会当可恢复暂停）",
                r.getParam("pausedNode") == null);
    }

    /** 2026-12-28：审批截断预算 41~80 时旧实现 tail 为负、substring 越界；总量裁剪不再抛异常。 */
    static void approvalTruncateBoundary() {
        String big = "x".repeat(1000);
        boolean ok = true;
        for (int max : new int[]{41, 45, 47, 60, 76, 77, 80, 81, 120, 2000}) {
            try {
                String t = TLWorkflowApprovalNode.truncate(big, max);
                if (t == null || t.length() > max) ok = false;
            } catch (Throwable e) {
                ok = false;
                System.out.println("  truncate max=" + max + " threw " + e);
            }
        }
        check("审批截断边界 41~80 不越界且不超长", ok);

        List<String> secs = java.util.Arrays.asList(
                "a".repeat(1985), "b".repeat(1985), "c".repeat(1985), "d".repeat(1985), "e".repeat(1985));
        boolean capOk = true;
        try {
            List<String> capped = TLWorkflowApprovalNode.capApprovalSections(secs);
            int total = 0;
            for (String s : capped) total += s.length();
            // 4×1985 后预算剩 60（旧实现 truncate(s,60) 直接越界抛异常 / 超预算收录整段）
            capOk = total <= 8000 && capped.size() == 5;
        } catch (Throwable e) {
            capOk = false;
            System.out.println("  capApprovalSections threw " + e);
        }
        check("审批依据总量裁剪预算落入 41~80 不抛越界且不超 8000", capOk);
    }

    // ==================== 夹具 ====================

    static Map<String, TLWorkflowNode> nodes(TLWorkflowNode... ns) {
        Map<String, TLWorkflowNode> m = new LinkedHashMap<>();
        for (TLWorkflowNode n : ns) m.put(n.getId(), n);
        return m;
    }

    static List<TLWorkflowEdge> edges(TLWorkflowEdge... es) {
        List<TLWorkflowEdge> l = new ArrayList<>();
        for (TLWorkflowEdge e : es) l.add(e);
        return l;
    }

    static TLWorkflowNode agent(String id) {
        return new TLWorkflowNode(id, TLWorkflowNodeType.AGENT);
    }

    static TLWorkflowNode approval(String id) {
        return new TLWorkflowNode(id, TLWorkflowNodeType.APPROVAL);
    }

    static TLWorkflowNode join(String id) {
        return new TLWorkflowNode(id, TLWorkflowNodeType.JOIN);
    }

    static TLWorkflowNode condition(String id, String expr) {
        TLWorkflowNode n = new TLWorkflowNode(id, TLWorkflowNodeType.CONDITION);
        n.getParams().put("expression", expr);
        return n;
    }

    static Map<String, Object> up(String id, boolean ok) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("nodeId", id);
        item.put("output", new TLMsg().setParam(RESULT, ok)
                .setParam("aiResponse", "resp-" + id));
        return item;
    }

    static TLWorkflowEngine engine(Map<String, TLWorkflowNode> nodes,
                                   List<TLWorkflowEdge> edges,
                                   TLWorkflowEngine.NodeRunner runner) {
        return new TLWorkflowEngine(nodes, edges, new TLWorkflowContext(new TLMsg()), runner);
    }

    static Object field(Object target, String name) throws Exception {
        Field f = TLAgentWorkflow.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  ✓ " + name); }
        else { failed++; System.out.println("  ✗ " + name); }
    }

    /** 即时完成的任务（结果预置）。 */
    static final class ImmediateTask implements TLWorkflowEngine.NodeTask {
        private final TLMsg result;
        ImmediateTask(TLMsg result) { this.result = result; }
        @Override public boolean isOver() { return true; }
        @Override public TLMsg getResult() { return result; }
        @Override public void cancel() { }
    }

    /** 按节点 id 返回预置结果；failNodes 里的节点返回 RESULT=false。 */
    static final class CountingRunner implements TLWorkflowEngine.NodeRunner {
        final Map<String, Integer> counts = new HashMap<>();
        final Map<String, TLMsg> outputs = new HashMap<>();
        final Set<String> failNodes = new HashSet<>();

        @Override public TLWorkflowEngine.NodeTask runAgentNode(TLWorkflowNode node, TLMsg nodeInput) {
            counts.merge(node.getId(), 1, Integer::sum);
            TLMsg out = outputs.get(node.getId());
            if (out == null) {
                out = new TLMsg().setParam(RESULT, !failNodes.contains(node.getId()))
                        .setParam("aiResponse",
                                (failNodes.contains(node.getId()) ? "fail-" : "out-") + node.getId());
            }
            return new ImmediateTask(out);
        }

        @Override public TLMsg runControlNode(TLWorkflowNode node, TLMsg nodeInput) {
            return null;
        }

        int count(String id) { return counts.getOrDefault(id, 0); }
    }

    /** 暴露 merge 动作（checkMsgAction 是 protected）。 */
    static final class ExposedMergeNode extends TLWorkflowMergeNode {
        ExposedMergeNode(String name) { super(name); }
        TLMsg merge(TLMsg input) { return checkMsgAction(null, input.setAction("merge")); }
    }

    /** 自定义 Reducer（public 无参构造，供反射还原）。 */
    public static final class SwapReducer implements TLStateReducer {
        public SwapReducer() { }
        @Override public Object reduce(Object existing, Object incoming) { return incoming; }
    }

    /** 宿主测试桩：控制节点执行必抛异常，用于验证续跑异常时等待者被唤醒。 */
    static final class ThrowingWorkflow extends TLAgentWorkflow {
        final WorkflowCheckpointHostSelfTest.InMemoryStore store;

        ThrowingWorkflow(String name, WorkflowCheckpointHostSelfTest.InMemoryStore store) {
            super(name);
            this.store = store;
            this.checkpointEnabled = true;
        }

        @Override protected WorkflowCheckpointStore createCheckpointStore() { return store; }

        @Override public TLMsg runControlNode(TLWorkflowNode node, TLMsg nodeInput) {
            throw new RuntimeException("boom-control");
        }
    }
}
