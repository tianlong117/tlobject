package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 工作流快照与恢复自测（runnable main，无 JUnit）。
 *
 * <p>守护目标：
 * <ol>
 *   <li>原子转移不变量：每份快照中「已完成节点的全部出边必然已判定」——杜绝
 *       v1.0 事件粒度方案「DONE 已落、出边未落」导致 resume 永久悬挂的窗口；</li>
 *   <li>崩溃恢复：已完成节点不重跑（调用计数=1），未完成节点重跑，最终输出与
 *       「不中断」等价；</li>
 *   <li>UNCERTAIN：崩溃瞬间在跑的节点进 uncertainNodes 并产生 WARN；</li>
 *   <li>fallback 激活状态可跨恢复；D3 回归：fallback 激活后到达的死边不再误杀
 *       已激活的 fallback 节点（多组节点 id 置换，覆盖 HashMap 迭代顺序差异）；</li>
 *   <li>D1：RuntimeException 路径必须收尾（cancel + 终态快照 + 原样抛出）。</li>
 * </ol>
 */
public class WorkflowSnapshotResumeSelfTest implements TLParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        snapshotInvariantsHoldDuringNormalRun();
        crashThenResumeDoesNotRerunCompleted();
        resumeEquivalence();
        uncertainNodeDetectedAndWarned();
        exceptionPathHasTerminalSnapshot();
        fallbackActivatedSurvivesResume();
        fallbackNotReskippedByDeadEdge_unit();
        deadEdgeAfterFallbackDoesNotReskip_fixed();
        resumeDoesNotInheritStaleTimeouts();

        System.out.println("\n结果: 通过=" + passed + ", 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ======================== 1. 原子转移不变量 ========================

    private static void snapshotInvariantsHoldDuringNormalRun() {
        Map<String, TLWorkflowNode> nodes = new LinkedHashMap<>();
        nodes.put("start", agent("start"));
        TLWorkflowNode cond = new TLWorkflowNode("cond", TLWorkflowNodeType.CONDITION);
        cond.getParams().put("expression", "start.score > 0");
        nodes.put("cond", cond);
        nodes.put("t", agent("t"));
        nodes.put("f", agent("f"));
        nodes.put("join", agent("join"));

        List<TLWorkflowEdge> edges = new ArrayList<>();
        edges.add(new TLWorkflowEdge("start", "cond"));
        edges.add(new TLWorkflowEdge("cond", "t", "true"));
        edges.add(new TLWorkflowEdge("cond", "f", "false"));
        edges.add(new TLWorkflowEdge("t", "join"));
        edges.add(new TLWorkflowEdge("f", "join"));

        Map<String, Integer> counts = new LinkedHashMap<>();
        TLWorkflowEngine.NodeRunner runner = (node, input) -> {
            counts.merge(node.getId(), 1, Integer::sum);
            TLMsg out = new TLMsg().setParam(RESULT, true)
                    .setParam("aiResponse", "out-" + node.getId());
            if ("start".equals(node.getId())) out.setParam("score", 1);
            return new ImmediateTask(out);
        };

        RecordingSink sink = new RecordingSink();
        TLWorkflowEngine engine = engine(nodes, edges, runner);
        engine.setCheckpointSink(sink);
        TLMsg result = engine.execute();

        check("正常菱形图完成", result.parseBoolean(RESULT, false));
        check("收到多份快照（" + sink.snapshots.size() + "）", sink.snapshots.size() >= 6);

        int violations = 0;
        for (TLWorkflowSnapshot s : sink.snapshots) {
            for (String c : s.completed) {
                for (TLWorkflowEdge e : edges) {
                    if (!e.getFrom().equals(c)) continue;
                    String key = edgeKey(e.getFrom(), e);
                    if (!s.edgeDecisions.containsKey(key)) violations++;
                }
            }
            // decidedIn 不得超过该节点入边数
            for (Map.Entry<String, Integer> e : s.decidedIn.entrySet()) {
                int inSize = 0;
                for (TLWorkflowEdge edge : edges) if (edge.getTo().equals(e.getKey())) inSize++;
                if (e.getValue() > inSize) violations++;
            }
        }
        check("所有快照满足原子转移不变量（违规 " + violations + "）", violations == 0);

        TLWorkflowSnapshot last = sink.last();
        check("终态快照 reason=WORKFLOW_TERMINAL",
                last != null && "WORKFLOW_TERMINAL".equals(last.reason));
        check("终态快照 completed 含 join", last != null && last.completed.contains("join"));
        check("终态快照 _workflow=DONE（终态回写，不再显示 RUNNING）",
                last != null && "DONE".equals(last.nodeStatus.get("_workflow")));
        check("死边记录为 DEAD", last != null
                && "DEAD".equals(last.edgeDecisions.get("cond->f[false]")));
        check("活边记录为 LIVE", last != null
                && "LIVE".equals(last.edgeDecisions.get("cond->t[true]")));
        check("f 被跳过、t 与 join 完成",
                last != null && last.skipped.contains("f")
                        && last.completed.contains("t") && last.completed.contains("join"));
    }

    // ======================== 2. 崩溃恢复不重跑 ========================

    private static void crashThenResumeDoesNotRerunCompleted() {
        Map<String, TLWorkflowNode> nodes = chain("a", "b", "c", "d");
        List<TLWorkflowEdge> edges = chainEdges("a", "b", "c", "d");

        Map<String, Integer> counts = new LinkedHashMap<>();
        RecordingSink sink = new RecordingSink();
        TLWorkflowEngine engine = engine(nodes, edges, runnerWithCrashAt("c", counts));
        engine.setCheckpointSink(sink);

        boolean crashed = false;
        try {
            engine.execute();
        } catch (RuntimeException e) {
            crashed = String.valueOf(e.getMessage()).contains("crash-submit:c");
        }
        check("第 3 个节点崩溃时异常原样抛出（D1）", crashed);
        check("崩溃前跑过 a/b/c", counts.getOrDefault("a", 0) == 1
                && counts.getOrDefault("b", 0) == 1 && counts.getOrDefault("c", 0) == 1);
        check("崩溃前未跑 d", counts.getOrDefault("d", 0) == 0);

        TLWorkflowSnapshot last = sink.last();
        check("崩溃时有终态快照（reason=WORKFLOW_ERROR）",
                last != null && "WORKFLOW_ERROR".equals(last.reason));
        check("崩溃快照 completed 只有 a/b",
                last != null && last.completed.contains("a") && last.completed.contains("b")
                        && !last.completed.contains("c"));

        // 恢复：从最后快照重建，all-ok 继续
        TLWorkflowEngine resumed = engine(nodes, edges, allOkRunner(counts));
        resumed.restore(last);
        resumed.setCheckpointSink(new RecordingSink());
        TLMsg result = resumed.execute();

        check("恢复后工作流完成", result.parseBoolean(RESULT, false));
        check("a/b 不重跑（各 1 次）", counts.get("a") == 1 && counts.get("b") == 1);
        check("c 重跑（共 2 次）", counts.get("c") == 2);
        check("d 首次运行", counts.get("d") == 1);
        check("结果带 resumed=true", Boolean.TRUE.equals(result.getParam("resumed")));
    }

    // ======================== 3. 中断+恢复等价性 ========================

    private static void resumeEquivalence() {
        Map<String, TLWorkflowNode> nodes = chain("a", "b", "c", "d");
        List<TLWorkflowEdge> edges = chainEdges("a", "b", "c", "d");

        Map<String, Integer> baseCounts = new LinkedHashMap<>();
        TLMsg baseline = engine(nodes, edges, allOkRunner(baseCounts)).execute();
        Map<String, TLMsg> baseOutputs = outputsOf(baseline);

        Map<String, Integer> counts = new LinkedHashMap<>();
        RecordingSink sink = new RecordingSink();
        TLWorkflowEngine engine = engine(nodes, edges, runnerWithCrashAt("c", counts));
        engine.setCheckpointSink(sink);
        try {
            engine.execute();
        } catch (RuntimeException ignored) {
            // 预期的崩溃
        }
        TLWorkflowEngine resumed = engine(nodes, edges, allOkRunner(counts));
        resumed.restore(sink.last());
        TLMsg result = resumed.execute();

        Map<String, TLMsg> resumedOutputs = outputsOf(result);
        boolean equal = baseOutputs.keySet().equals(resumedOutputs.keySet());
        if (equal) {
            for (String id : baseOutputs.keySet()) {
                TLMsg b = baseOutputs.get(id);
                TLMsg r = resumedOutputs.get(id);
                if (!String.valueOf(b.getParam("aiResponse"))
                        .equals(String.valueOf(r.getParam("aiResponse")))) {
                    equal = false;
                    break;
                }
            }
        }
        check("中断+恢复的最终 nodeOutputs 与不中断等价", equal);
        check("两条路径 message 均为 completed",
                "completed".equals(baseline.getStringParam("message", ""))
                        && "completed".equals(result.getStringParam("message", "")));
    }

    // ======================== 4. UNCERTAIN 推导与告警 ========================

    private static void uncertainNodeDetectedAndWarned() {
        Map<String, TLWorkflowNode> nodes = chain("a", "b", "c");
        List<TLWorkflowEdge> edges = chainEdges("a", "b", "c");

        Map<String, Integer> counts = new LinkedHashMap<>();
        TLWorkflowEngine.NodeRunner runner = (node, input) -> {
            counts.merge(node.getId(), 1, Integer::sum);
            if ("b".equals(node.getId())) {
                // 任务完成时取结果抛异常：模拟"节点执行中进程出问题"
                return new TLWorkflowEngine.NodeTask() {
                    @Override public boolean isOver() { return true; }
                    @Override public TLMsg getResult() { throw new RuntimeException("boom-result"); }
                    @Override public void cancel() { }
                };
            }
            return new ImmediateTask(new TLMsg().setParam(RESULT, true)
                    .setParam("aiResponse", "out-" + node.getId()));
        };
        RecordingSink sink = new RecordingSink();
        TLWorkflowEngine engine = engine(nodes, edges, runner);
        engine.setCheckpointSink(sink);
        try {
            engine.execute();
        } catch (RuntimeException expected) {
            // 预期
        }

        TLWorkflowSnapshot last = sink.last();
        check("崩溃快照记录了 runningNodes", last != null
                && last.runningNodes.contains("b"));
        check("uncertainNodes 推导含 b", last != null && last.uncertainNodes().contains("b"));

        TLWorkflowEngine resumed = engine(nodes, edges, allOkRunner(counts));
        resumed.restore(last);
        TLMsg result = resumed.execute();
        List<String> warnings = resumed.drainWarnings();
        check("恢复结果带 uncertainNodes=[b]",
                result.getParam("uncertainNodes") instanceof List
                        && ((List<?>) result.getParam("uncertainNodes")).contains("b"));
        check("恢复产生 UNCERTAIN 告警", warnings.stream().anyMatch(w -> w.contains("不确定")));
        check("b 重跑后工作流完成", result.parseBoolean(RESULT, false) && counts.get("b") == 2);
    }

    // ======================== 5. D1 异常收尾 ========================

    private static void exceptionPathHasTerminalSnapshot() {
        Map<String, TLWorkflowNode> nodes = chain("a", "b");
        List<TLWorkflowEdge> edges = chainEdges("a", "b");
        Map<String, Integer> counts = new LinkedHashMap<>();
        RecordingSink sink = new RecordingSink();
        TLWorkflowEngine engine = engine(nodes, edges, runnerWithCrashAt("b", counts));
        engine.setCheckpointSink(sink);
        try {
            engine.execute();
        } catch (RuntimeException expected) {
            // 预期
        }
        TLWorkflowSnapshot last = sink.last();
        check("异常路径有终态快照", last != null && "WORKFLOW_ERROR".equals(last.reason));
        check("异常终态 _workflow=ERROR",
                last != null && "ERROR".equals(last.nodeStatus.get("_workflow")));
    }

    // ======================== 6. fallback 状态跨恢复 ========================

    private static void fallbackActivatedSurvivesResume() {
        // 引擎的 fallback 语义（见 TLWorkflowNodeTimeoutSelfTest.fallbackReleasesDownstream）：
        // fb 是独立同级节点，fallback 激活 = skipped.remove(fb) + inDegree.put(fb,0)。
        // 用 g→fb 给 fb 一个"正常依赖"，保证 fb 不会在 x 失败前被调度。
        Map<String, TLWorkflowNode> nodes = new LinkedHashMap<>();
        TLWorkflowNode x = agent("x");
        x.setFallbackNodeId("fb");
        nodes.put("x", x);
        nodes.put("g", agent("g"));
        nodes.put("fb", agent("fb"));
        nodes.put("end", agent("end"));
        List<TLWorkflowEdge> edges = new ArrayList<>();
        edges.add(new TLWorkflowEdge("g", "fb"));
        edges.add(new TLWorkflowEdge("fb", "end"));

        Map<String, Integer> counts = new LinkedHashMap<>();
        TLWorkflowEngine.NodeRunner runner = (node, input) -> {
            counts.merge(node.getId(), 1, Integer::sum);
            if ("x".equals(node.getId())) {
                return null;   // 提交失败 → 同步走 handleNodeFailure + fallback 激活
            }
            if ("fb".equals(node.getId()) && counts.get("fb") == 1) {
                throw new RuntimeException("crash-submit:fb");
            }
            return new ImmediateTask(new TLMsg().setParam(RESULT, true)
                    .setParam("aiResponse", "out-" + node.getId()));
        };
        RecordingSink sink = new RecordingSink();
        TLWorkflowEngine engine = engine(nodes, edges, runner);
        engine.setCheckpointSink(sink);
        try {
            engine.execute();
        } catch (RuntimeException expected) {
            // 预期：fb 首次提交时崩溃
        }

        TLWorkflowSnapshot last = sink.last();
        check("fallback 已激活（fb 不在 failed/skipped）", last != null
                && !last.skipped.contains("fb") && !last.failed.contains("fb")
                && !last.completed.contains("fb"));
        check("x 已失败", last != null && last.failed.contains("x"));
        check("快照保留了 fallback 的强制入度（fb inDegree=0）",
                last != null && last.inDegree.getOrDefault("fb", -1) == 0);

        TLWorkflowEngine resumed = engine(nodes, edges, runner);
        resumed.restore(last);
        TLMsg result = resumed.execute();
        // 注意：failed 节点（x）使整体 message=partial（引擎既有语义：失败节点不算 completed），
        // 此处断言的是 fallback 分支的正确性而非全局 RESULT。
        check("恢复后 fallback 节点与下游完成",
                "DONE".equals(String.valueOf(nodeStatus(result).get("fb")))
                        && "DONE".equals(String.valueOf(nodeStatus(result).get("end"))));
        check("失败节点 x 不重跑", counts.get("x") == 1);
        check("fb 共跑 2 次（崩溃 + 恢复）", counts.get("fb") == 2);
    }

    // ======================== 7a. D3 确定性单测：fallback 节点不被后续死边误杀 ========================

    @SuppressWarnings("unchecked")
    private static void fallbackNotReskippedByDeadEdge_unit() {
        // 确定性复现 D3：fb 已被 fallback 强制激活（inDegree=0，但入边判定一条都没发生），
        // 此时到达一条来自 CONDITION c 的死边。旧实现 resolved=in.size()-inDegree=1-0=1
        // 会误判「全部入边已判定」并把 fb 跳过；新实现 decidedIn(0)<in.size(1) 直接返回。
        // 图级构造受 ConcurrentHashMap 迭代顺序影响无法稳定命中该顺序，这里直接驱动
        // cascadeSkip 语义（反射，仅测试用）。
        Map<String, TLWorkflowNode> nodes = new LinkedHashMap<>();
        TLWorkflowNode c = new TLWorkflowNode("c", TLWorkflowNodeType.CONDITION);
        c.getParams().put("expression", "missing.score > 0");
        nodes.put("c", c);
        nodes.put("fb", agent("fb"));
        List<TLWorkflowEdge> edges = new ArrayList<>();
        edges.add(new TLWorkflowEdge("c", "fb", "true"));

        TLWorkflowEngine engine = engine(nodes, edges, (node, input) ->
                new ImmediateTask(new TLMsg().setParam(RESULT, true)));
        TLWorkflowSnapshot snap = new TLWorkflowSnapshot();
        snap.nodeStatus.put("c", "");                 // c 尚未判定
        snap.nodeStatus.put("fb", "FALLBACK_READY");  // fb 已被 fallback 激活
        snap.fallbackActivated.add("fb");             // 粘性标记随快照持久化
        snap.inDegree.put("c", 0);
        snap.inDegree.put("fb", 0);                   // 强制置 0 的代价：in.size()-inDegree 失真
        snap.decidedIn.put("c", 0);
        snap.decidedIn.put("fb", 0);
        snap.liveIncoming.put("c", 0);
        snap.liveIncoming.put("fb", 0);
        engine.restore(snap);

        try {
            java.lang.reflect.Method m = TLWorkflowEngine.class.getDeclaredMethod(
                    "cascadeSkip", String.class, TLWorkflowEdge.class);
            m.setAccessible(true);
            m.invoke(engine, "c", new TLWorkflowEdge("c", "fb", "true"));

            java.lang.reflect.Field f = TLWorkflowEngine.class.getDeclaredField("skipped");
            f.setAccessible(true);
            java.util.Set<String> skipped = (java.util.Set<String>) f.get(engine);
            check("fallback 已激活时，单条死边不足以把 fb 跳过", !skipped.contains("fb"));

            java.lang.reflect.Field d = TLWorkflowEngine.class.getDeclaredField("decidedIn");
            d.setAccessible(true);
            Map<String, Integer> decided = (Map<String, Integer>) d.get(engine);
            check("死边计入 decidedIn", decided.getOrDefault("fb", 0) == 1);
        } catch (ReflectiveOperationException e) {
            check("反射驱动 cascadeSkip 失败: " + e, false);
        }
    }

    // ======================== 7b. D3 图级行为冒烟 ========================

    private static void deadEdgeAfterFallbackDoesNotReskip_fixed() {
        // 场景：X（AGENT 提交失败带 fallback=fb）与 C（CONDITION 恒 false，其未命中的
        // "true" 边指向 fb）**同批就绪**，且 fb 还有一条正常依赖 g→fb。
        // 若 X 先处理：fb 被 fallback 强制激活（inDegree.put(fb,0)）；随后 C 的死边到达——
        // 修复前 cascadeSkip 的 resolved=in.size()-inDegree 会误判「全部入边已判定」并把
        // fb 重新跳过（fb 永不执行、下游 end 也级联跳过）；修复后 decidedIn(0)<in.size(2)
        // 直接返回，不误杀，fb 照常执行。
        // HashMap 迭代顺序随节点 id 变化，用多组 id 覆盖两种处理顺序。
        String[][] variants = {
                {"x", "c", "g", "fb", "end"},
                {"a1", "b1", "g1", "fb", "end"},
                {"z9", "y8", "g9", "fb", "end"},
                {"m5", "n6", "g5", "fb", "end"},
                {"p2", "q3", "g2", "fb", "end"},
                {"k7", "j4", "g7", "fb", "end"},
        };
        int completedRuns = 0;
        for (String[] v : variants) {
            String xId = v[0], cId = v[1], gId = v[2], fb = v[3], end = v[4];
            Map<String, TLWorkflowNode> nodes = new LinkedHashMap<>();
            TLWorkflowNode x = agent(xId);
            x.setFallbackNodeId(fb);
            nodes.put(xId, x);
            TLWorkflowNode c = new TLWorkflowNode(cId, TLWorkflowNodeType.CONDITION);
            c.getParams().put("expression", "missing.score > 0");   // null → false
            nodes.put(cId, c);
            nodes.put(gId, agent(gId));
            nodes.put(fb, agent(fb));
            nodes.put(end, agent(end));

            List<TLWorkflowEdge> edges = new ArrayList<>();
            // CONDITION 求值为 false，"true" 边未命中 → 对 fb 而言是一条**死边**
            edges.add(new TLWorkflowEdge(cId, fb, "true"));
            edges.add(new TLWorkflowEdge(gId, fb));   // 正常依赖（活边）
            edges.add(new TLWorkflowEdge(fb, end));

            Map<String, Integer> counts = new LinkedHashMap<>();
            TLWorkflowEngine.NodeRunner runner = (node, input) -> {
                counts.merge(node.getId(), 1, Integer::sum);
                if (xId.equals(node.getId())) {
                    // 提交失败（返回 null）→ handleNodeFailure 在**同一批就绪循环内同步执行**，
                    // fallback 激活与 C 的死边传播的先后顺序才可能触发 D3 场景
                    return null;
                }
                return new ImmediateTask(new TLMsg().setParam(RESULT, true)
                        .setParam("aiResponse", "out-" + node.getId()));
            };
            TLMsg result = engine(nodes, edges, runner).execute();
            // 失败节点 x 使全局 RESULT=partial（既有语义）；核心断言是 fb/end 必须 DONE、
            // fb 只执行一次（修复前在 x 先处理的顺序下 fb 会被死边误杀成 SKIPPED）。
            boolean ok = "DONE".equals(String.valueOf(nodeStatus(result).get(fb)))
                    && "DONE".equals(String.valueOf(nodeStatus(result).get(end)))
                    && counts.getOrDefault(fb, 0) == 1;
            if (ok) completedRuns++;
            else System.out.println("    变体失败: x=" + xId + " c=" + cId);
        }
        check("6 组 id 置换下 fallback 节点均不被死边误杀（" + completedRuns + "/6）",
                completedRuns == 6);
    }

    // ======================== 8. 恢复不继承旧时间戳 ========================

    private static void resumeDoesNotInheritStaleTimeouts() {
        Map<String, TLWorkflowNode> nodes = new LinkedHashMap<>();
        TLWorkflowNode a = agent("a");
        a.setTimeout(2000);
        nodes.put("a", a);
        TLWorkflowNode b = agent("b");
        b.setTimeout(500);
        nodes.put("b", b);

        List<TLWorkflowEdge> edges = new ArrayList<>();
        edges.add(new TLWorkflowEdge("a", "b"));

        Map<String, Integer> counts = new LinkedHashMap<>();
        TLWorkflowEngine.NodeRunner runner = (node, input) -> {
            counts.merge(node.getId(), 1, Integer::sum);
            if ("b".equals(node.getId())) {
                return new ImmediateTask(new TLMsg().setParam(RESULT, true)
                        .setParam("aiResponse", "out-b"));
            }
            return new ImmediateTask(new TLMsg().setParam(RESULT, true)
                    .setParam("aiResponse", "out-a"));
        };
        // 构造一个"b 上次以 RUNNING 状态中断"的快照（模拟崩溃前 b 在跑）
        RecordingSink sink = new RecordingSink();
        TLWorkflowEngine first = engine(nodes, edges, runner);
        first.setCheckpointSink(sink);
        first.execute();
        TLWorkflowSnapshot snap = snapshotWithRunning(sink.last(), "b");

        TLWorkflowEngine resumed = engine(nodes, edges, runner);
        resumed.restore(snap);
        TLMsg result = resumed.execute();
        check("恢复后 b 不因旧时间戳被立即判超时",
                "DONE".equals(String.valueOf(nodeStatus(result).get("b"))));
    }

    /** 把快照中 b 标为 RUNNING（从 completed 摘出），模拟崩溃瞬间在跑。 */
    private static TLWorkflowSnapshot snapshotWithRunning(TLWorkflowSnapshot s, String nid) {
        s.completed.remove(nid);
        s.nodeStatus.put(nid, "RUNNING");
        s.runningNodes.add(nid);
        return s;
    }

    // ======================== 构图与任务辅助 ========================

    private static TLWorkflowNode agent(String id) {
        return new TLWorkflowNode(id, TLWorkflowNodeType.AGENT);
    }

    private static Map<String, TLWorkflowNode> chain(String... ids) {
        Map<String, TLWorkflowNode> nodes = new LinkedHashMap<>();
        for (String id : ids) nodes.put(id, agent(id));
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
            return new ImmediateTask(new TLMsg().setParam(RESULT, true)
                    .setParam("aiResponse", "out-" + node.getId()));
        };
    }

    /** crashId 首次提交抛异常，之后正常完成（同一 counts 跨多次 engine 共享）。 */
    private static TLWorkflowEngine.NodeRunner runnerWithCrashAt(String crashId, Map<String, Integer> counts) {
        return (node, input) -> {
            int n = counts.merge(node.getId(), 1, Integer::sum);
            if (crashId.equals(node.getId()) && n == 1) {
                throw new RuntimeException("crash-submit:" + node.getId());
            }
            return new ImmediateTask(new TLMsg().setParam(RESULT, true)
                    .setParam("aiResponse", "out-" + node.getId()));
        };
    }

    private static TLWorkflowEngine engine(Map<String, TLWorkflowNode> nodes,
                                           List<TLWorkflowEdge> edges,
                                           TLWorkflowEngine.NodeRunner runner) {
        return new TLWorkflowEngine(nodes, edges, new TLWorkflowContext(new TLMsg()), runner);
    }

    private static String edgeKey(String from, TLWorkflowEdge e) {
        return from + "->" + e.getTo() + "[" + (e.getCondition() == null ? "" : e.getCondition()) + "]";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, TLMsg> outputsOf(TLMsg result) {
        Object v = result.getParam("nodeOutputs");
        return v instanceof Map ? (Map<String, TLMsg>) v : Collections.emptyMap();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> nodeStatus(TLMsg result) {
        Object v = result.getParam("nodeStatus");
        return v instanceof Map ? (Map<String, Object>) v : Collections.emptyMap();
    }

    // ======================== 测试替身 ========================

    /** 收集快照的 sink 替身（真实 DB 写入由 TLDatabaseWorkflowCheckpointer 承担）。 */
    static final class RecordingSink implements TLWorkflowEngine.CheckpointSink {
        final List<TLWorkflowSnapshot> snapshots = new ArrayList<>();

        @Override
        public void onSnapshot(TLWorkflowSnapshot snapshot) {
            snapshots.add(snapshot);
        }

        TLWorkflowSnapshot last() {
            return snapshots.isEmpty() ? null : snapshots.get(snapshots.size() - 1);
        }
    }

    static final class ImmediateTask implements TLWorkflowEngine.NodeTask {
        private final TLMsg result;

        ImmediateTask(TLMsg result) { this.result = result; }

        @Override public boolean isOver() { return true; }
        @Override public TLMsg getResult() { return result; }
        @Override public void cancel() { }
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
