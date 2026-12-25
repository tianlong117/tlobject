package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.TLMsg;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 工作流 || 回退 / SKIP 结果判定自测（runnable main，无 JUnit）。
 *
 * <p>背景（Agent 分析 1225-1 #3/#4）：
 * <ul>
 *   <li>onFailure=skip 的节点曾被计入 failed → 含跳过节点的图永远 allDone=false，
 *       A || B 回退成功也返回 RESULT=false / partial；</li>
 *   <li>合流 RESULT 聚合全部入边上游（含条件路由未命中的死边）→ route 的 RESULT=false
 *       （条件结果而非失败）污染合流，链式 (A || B) || C 回退语义错乱。</li>
 * </ul>
 * 修复后：skip 策略节点记 skipped（failedCount 只统计真正失败）；合流只聚合活入边
 * （失败上游的死边仍计失败）；整体成功 = 全部收口 && 终端节点 RESULT 为真（两支都失败不误报成功）。
 *
 * <p>失败退出码 1。
 */
public class WorkflowFallbackResultSelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    public static void main(String[] args) {
        orFallbackSuccessIsCompleted();
        orBothFailIsPartial();
        orChainSkipsFallbackWhenLeftSucceeds();
        orChainFallsBackToThird();
        andOrFallbackSuccessIsCompleted();
        staticJoinStillAggregatesFailedUpstream();
        System.out.println("\n[WorkflowFallbackResultSelfTest] 通过=" + passed + " 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    /** A || B：A 失败回退 B，B 成功 → 整体 completed、failedCount=0、A 状态如实 FAILED:skip。 */
    static void orFallbackSuccessIsCompleted() {
        TLWorkflowExprParser.Compiled c = TLWorkflowExprParser.compile("A || B");
        WorkflowEngineHardeningSelfTest.CountingRunner r = new WorkflowEngineHardeningSelfTest.CountingRunner();
        r.failNodes.add("A");
        TLMsg ret = WorkflowEngineHardeningSelfTest.engine(c.nodes, c.edges, r).execute();
        check("A || B（A 失败、B 成功）→ RESULT=true",
                ret.parseBoolean(RESULT, false));
        check("A || B → message=completed",
                "completed".equals(ret.getStringParam("message", "")));
        check("A || B → failedCount=0（skip 不计真正失败）",
                ret.getIntParam("failedCount", -1) == 0);
        check("A || B → A 状态 FAILED:skip（如实保留）",
                "FAILED:skip".equals(statusOf(ret, "A")));
        check("A || B → B 执行且 DONE", r.count("B") == 1
                && "DONE".equals(statusOf(ret, "B")));
        check("A || B → uncompleted 为空",
                ret.getListParam(UNCOMPLETEDMSGLIST, new java.util.ArrayList<>()).isEmpty());
    }

    /** A || B：两支都失败 → 整体必须 partial（不能因 skip 全计入 skipped 而误报成功）。 */
    static void orBothFailIsPartial() {
        TLWorkflowExprParser.Compiled c = TLWorkflowExprParser.compile("A || B");
        WorkflowEngineHardeningSelfTest.CountingRunner r = new WorkflowEngineHardeningSelfTest.CountingRunner();
        r.failNodes.add("A");
        r.failNodes.add("B");
        TLMsg ret = WorkflowEngineHardeningSelfTest.engine(c.nodes, c.edges, r).execute();
        check("A || B（都失败）→ RESULT=false", !ret.parseBoolean(RESULT, true));
        check("A || B（都失败）→ message=partial",
                "partial".equals(ret.getStringParam("message", "")));
        check("A || B（都失败）→ B 已执行", r.count("B") == 1);
    }

    /** (A || B) || C：A 失败、B 成功 → 外层路由读合流 RESULT=true，C 不执行、整体成功。 */
    static void orChainSkipsFallbackWhenLeftSucceeds() {
        TLWorkflowExprParser.Compiled c = TLWorkflowExprParser.compile("(A || B) || C");
        WorkflowEngineHardeningSelfTest.CountingRunner r = new WorkflowEngineHardeningSelfTest.CountingRunner();
        r.failNodes.add("A");
        TLMsg ret = WorkflowEngineHardeningSelfTest.engine(c.nodes, c.edges, r).execute();
        check("(A || B) || C（A 失败 B 成功）→ B 执行", r.count("B") == 1);
        check("(A || B) || C（A 失败 B 成功）→ C 不执行（合流未被死边污染）", r.count("C") == 0);
        check("(A || B) || C → 整体 completed", ret.parseBoolean(RESULT, false)
                && "completed".equals(ret.getStringParam("message", "")));
    }

    /** (A || B) || C：A、B 都失败 → 回退 C 执行，整体成功。 */
    static void orChainFallsBackToThird() {
        TLWorkflowExprParser.Compiled c = TLWorkflowExprParser.compile("(A || B) || C");
        WorkflowEngineHardeningSelfTest.CountingRunner r = new WorkflowEngineHardeningSelfTest.CountingRunner();
        r.failNodes.add("A");
        r.failNodes.add("B");
        TLMsg ret = WorkflowEngineHardeningSelfTest.engine(c.nodes, c.edges, r).execute();
        check("(A || B) || C（A、B 失败）→ C 执行", r.count("C") == 1);
        check("(A || B) || C（A、B 失败）→ 整体 completed", ret.parseBoolean(RESULT, false)
                && "completed".equals(ret.getStringParam("message", "")));
    }

    /** (A && B) as m || C：A 失败（skip）→ 合流 m RESULT=false → 回退 C；整体 completed。 */
    static void andOrFallbackSuccessIsCompleted() {
        TLWorkflowExprParser.Compiled c = TLWorkflowExprParser.compile("(A && B) as m || C");
        WorkflowEngineHardeningSelfTest.CountingRunner r = new WorkflowEngineHardeningSelfTest.CountingRunner();
        r.failNodes.add("A");
        TLMsg ret = WorkflowEngineHardeningSelfTest.engine(c.nodes, c.edges, r).execute();
        check("(A && B) || C（A 失败）→ C 回退执行", r.count("C") == 1);
        check("(A && B) || C（A 失败）→ 整体 completed", ret.parseBoolean(RESULT, false)
                && "completed".equals(ret.getStringParam("message", "")));
    }

    /** 静态合流：失败上游（默认 fail 策略）的死边仍计入失败——合流 RESULT=false 语义不回归。 */
    static void staticJoinStillAggregatesFailedUpstream() {
        Map<String, TLWorkflowNode> nodes = new LinkedHashMap<>();
        nodes.put("A", WorkflowEngineHardeningSelfTest.agent("A"));
        nodes.put("B", WorkflowEngineHardeningSelfTest.agent("B"));
        nodes.put("J", WorkflowEngineHardeningSelfTest.join("J"));
        WorkflowEngineHardeningSelfTest.CountingRunner r = new WorkflowEngineHardeningSelfTest.CountingRunner();
        r.failNodes.add("A");
        java.util.List<TLWorkflowEdge> edges = new java.util.ArrayList<>();
        edges.add(new TLWorkflowEdge("A", "J", null));
        edges.add(new TLWorkflowEdge("B", "J", null));
        TLMsg ret = WorkflowEngineHardeningSelfTest.engine(nodes, edges, r).execute();
        Map<?, ?> outputs = ret.getParam("nodeOutputs") instanceof Map
                ? (Map<?, ?>) ret.getParam("nodeOutputs") : java.util.Map.of();
        Object j = outputs.get("J");
        check("静态合流：失败上游仍使合流 RESULT=false",
                j instanceof TLMsg && !((TLMsg) j).parseBoolean(RESULT, true));
        check("静态合流：整体仍是 partial（失败节点计入）",
                !ret.parseBoolean(RESULT, true)
                        && "partial".equals(ret.getStringParam("message", "")));
    }

    static String statusOf(TLMsg ret, String nid) {
        Object v = ret.getParam("nodeStatus");
        if (!(v instanceof Map)) return "";
        Object s = ((Map<?, ?>) v).get(nid);
        return s == null ? "" : String.valueOf(s);
    }

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("[PASS] " + name); }
        else { failed++; System.out.println("[FAIL] " + name); }
    }
}
