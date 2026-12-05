package cn.tianlong.tlobject.aiagent.workflow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TLWorkflowGraphCodec 自测（runnable main，无 JUnit）。
 *
 * <p>守护目标：checkpoint 的 graphSnapshot / graphHash 必须
 * ① 对同构图稳定（不受 Map 插入顺序影响）；② 对节点/边任一字段修改敏感；
 * ③ 可无损解码回图（resume 用快照重建，不依赖当前配置）；
 * ④ 未知 reducer 名拒绝解码（fail-closed，不静默降级）。
 */
public class WorkflowGraphCodecSelfTest {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        hashStableAcrossInsertionOrder();
        hashChangesOnNodeField();
        hashChangesOnEdgesAndReducers();
        approvalNodeTypeRoundTripAndHash();
        decodeRoundTrip();
        decodeRejectsUnknownReducer();

        System.out.println("\n结果: 通过=" + passed + ", 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ======================== 1. 同构图哈希稳定 ========================

    private static void hashStableAcrossInsertionOrder() {
        String h1 = TLWorkflowGraphCodec.hash(baseNodes(), baseEdges());

        // 同图，节点与 params 的插入顺序颠倒
        Map<String, TLWorkflowNode> reversed = new LinkedHashMap<>();
        List<String> ids = new ArrayList<>(baseNodes().keySet());
        for (int i = ids.size() - 1; i >= 0; i--) {
            String id = ids.get(i);
            reversed.put(id, baseNodes().get(id));
        }
        TLWorkflowNode writer = reversed.get("writer");
        Map<String, String> params = writer.getParams();
        Map<String, String> reordered = new LinkedHashMap<>();
        List<String> keys = new ArrayList<>(params.keySet());
        for (int i = keys.size() - 1; i >= 0; i--) reordered.put(keys.get(i), params.get(keys.get(i)));
        writer.setParams(reordered);

        String h2 = TLWorkflowGraphCodec.hash(reversed, baseEdges());
        check("同构图哈希稳定（与插入顺序无关）", h1.equals(h2));
        check("哈希为 64 位十六进制 SHA-256", h1.matches("[0-9a-f]{64}"));
    }

    // ======================== 2. 节点字段敏感性 ========================

    private static void hashChangesOnNodeField() {
        String base = TLWorkflowGraphCodec.hash(baseNodes(), baseEdges());

        Map<String, TLWorkflowNode> n = baseNodes();
        n.get("writer").setTimeout(5001L);
        check("timeout 变化改变哈希", !base.equals(TLWorkflowGraphCodec.hash(n, baseEdges())));

        n = baseNodes();
        n.get("writer").setOnFailure("skip");
        check("onFailure 变化改变哈希", !base.equals(TLWorkflowGraphCodec.hash(n, baseEdges())));

        n = baseNodes();
        n.get("writer").setMaxRetries(3);
        check("maxRetries 变化改变哈希", !base.equals(TLWorkflowGraphCodec.hash(n, baseEdges())));

        n = baseNodes();
        n.get("writer").setOnTimeout("fail");
        check("onTimeout 变化改变哈希", !base.equals(TLWorkflowGraphCodec.hash(n, baseEdges())));

        n = baseNodes();
        n.get("writer").setFallbackNodeId("join");
        check("fallbackNodeId 变化改变哈希", !base.equals(TLWorkflowGraphCodec.hash(n, baseEdges())));

        n = baseNodes();
        n.get("plan").setAction("chat2");
        check("action 变化改变哈希", !base.equals(TLWorkflowGraphCodec.hash(n, baseEdges())));

        n = baseNodes();
        n.get("plan").setModule("planner2");
        check("module 变化改变哈希", !base.equals(TLWorkflowGraphCodec.hash(n, baseEdges())));

        n = baseNodes();
        n.get("plan").setSameClassAs("aiagent2");
        check("sameClassAs 变化改变哈希", !base.equals(TLWorkflowGraphCodec.hash(n, baseEdges())));

        n = baseNodes();
        n.get("plan").setClassfile("a.b.C2");
        check("classfile 变化改变哈希", !base.equals(TLWorkflowGraphCodec.hash(n, baseEdges())));

        n = baseNodes();
        n.get("writer").getParams().put("extra", "v");
        check("params 新增键改变哈希", !base.equals(TLWorkflowGraphCodec.hash(n, baseEdges())));

        n = baseNodes();
        n.get("writer").getParams().put("temperature", "0.9");
        check("params 改值改变哈希", !base.equals(TLWorkflowGraphCodec.hash(n, baseEdges())));

        n = baseNodes();
        n.get("plan").setType(TLWorkflowNodeType.JOIN);
        check("节点类型变化改变哈希", !base.equals(TLWorkflowGraphCodec.hash(n, baseEdges())));
    }

    // ======================== 3. 边与 reducer 敏感性 ========================

    private static void hashChangesOnEdgesAndReducers() {
        String base = TLWorkflowGraphCodec.hash(baseNodes(), baseEdges());

        List<TLWorkflowEdge> es = baseEdges();
        es.get(2).setCondition("true");   // false → true
        check("边 condition 变化改变哈希", !base.equals(TLWorkflowGraphCodec.hash(baseNodes(), es)));

        es = baseEdges();
        es.add(new TLWorkflowEdge("plan", "join"));
        check("新增边改变哈希", !base.equals(TLWorkflowGraphCodec.hash(baseNodes(), es)));

        Map<String, TLWorkflowNode> n = baseNodes();
        n.get("writer").getFieldReducers().put("score", TLReducers.MAX);
        check("reducer 策略变化改变哈希", !base.equals(TLWorkflowGraphCodec.hash(n, baseEdges())));

        n = baseNodes();
        n.get("writer").getFieldReducers().put("extra", TLReducers.SUM);
        check("reducer 新增字段改变哈希", !base.equals(TLWorkflowGraphCodec.hash(n, baseEdges())));
    }

    // ======================== 3b. 审批节点类型 ========================

    private static void approvalNodeTypeRoundTripAndHash() {
        String base = TLWorkflowGraphCodec.hash(baseNodes(), baseEdges());
        Map<String, TLWorkflowNode> flagged = baseNodes();
        flagged.get("writer").setType(TLWorkflowNodeType.APPROVAL);
        flagged.get("writer").getParams().put("message", "确认继续？");
        check("APPROVAL 类型变化改变哈希",
                !base.equals(TLWorkflowGraphCodec.hash(flagged, baseEdges())));

        TLWorkflowGraphCodec.Graph g = TLWorkflowGraphCodec.decode(
                TLWorkflowGraphCodec.encode(flagged, baseEdges()));
        check("APPROVAL 类型与参数往返",
                g.nodes.get("writer").getType() == TLWorkflowNodeType.APPROVAL
                        && "确认继续？".equals(g.nodes.get("writer").getParams().get("message"))
                        && g.nodes.get("plan").getType() != TLWorkflowNodeType.APPROVAL);
    }

    // ======================== 4. 解码往返 ========================

    private static void decodeRoundTrip() {
        String json = TLWorkflowGraphCodec.encode(baseNodes(), baseEdges());
        TLWorkflowGraphCodec.Graph g = TLWorkflowGraphCodec.decode(json);

        check("节点数一致", g.nodes.size() == 4);
        TLWorkflowNode writer = g.nodes.get("writer");
        check("节点字段完整", writer != null
                && writer.getType() == TLWorkflowNodeType.AGENT
                && "aiagent".equals(writer.getSameClassAs())
                && "chat".equals(writer.getAction())
                && writer.getTimeout() == 5000L
                && "retry".equals(writer.getOnFailure())
                && writer.getMaxRetries() == 2
                && "skip".equals(writer.getOnTimeout())
                && "plan".equals(writer.getFallbackNodeId()));
        check("params 往返", writer != null
                && "0.7".equals(writer.getParams().get("temperature")));
        check("reducer 往返（sum）", writer != null
                && writer.getFieldReducers().get("score") == TLReducers.SUM);

        TLWorkflowNode cond = g.nodes.get("cond");
        check("CONDITION 表达式往返", cond != null
                && cond.getType() == TLWorkflowNodeType.CONDITION
                && "plan.score > 60".equals(cond.getParams().get("expression")));

        check("边数一致", g.edges.size() == 4);
        boolean found = false;
        for (TLWorkflowEdge e : g.edges) {
            if ("cond".equals(e.getFrom()) && "writer".equals(e.getTo()) && "true".equals(e.getCondition())) {
                found = true;
            }
        }
        check("边 condition 往返", found);
        check("解码后再编码同哈希",
                TLWorkflowGraphCodec.hash(g.nodes, g.edges)
                        .equals(TLWorkflowGraphCodec.hash(baseNodes(), baseEdges())));
    }

    // ======================== 5. 未知 reducer 拒绝 ========================

    private static void decodeRejectsUnknownReducer() {
        String json = TLWorkflowGraphCodec.encode(baseNodes(), baseEdges());
        String tampered = json.replace("\"sum\"", "\"nope\"");
        check("篡改生效（测试前提）", !tampered.equals(json));
        boolean thrown = false;
        try {
            TLWorkflowGraphCodec.decode(tampered);
        } catch (IllegalArgumentException e) {
            thrown = e.getMessage() != null && e.getMessage().contains("nope");
        }
        check("未知 reducer 名拒绝解码", thrown);
    }

    // ======================== 构图辅助 ========================

    private static Map<String, TLWorkflowNode> baseNodes() {
        Map<String, TLWorkflowNode> nodes = new LinkedHashMap<>();

        TLWorkflowNode plan = new TLWorkflowNode("plan", TLWorkflowNodeType.AGENT);
        plan.setModule("planner");
        plan.setSameClassAs("aiagent");
        plan.setAction("chat");
        plan.getParams().put("instruction", "make a plan");
        nodes.put("plan", plan);

        TLWorkflowNode cond = new TLWorkflowNode("cond", TLWorkflowNodeType.CONDITION);
        cond.getParams().put("expression", "plan.score > 60");
        nodes.put("cond", cond);

        TLWorkflowNode writer = new TLWorkflowNode("writer", TLWorkflowNodeType.AGENT);
        writer.setSameClassAs("aiagent");
        writer.setAction("chat");
        writer.getParams().put("temperature", "0.7");
        writer.setTimeout(5000L);
        writer.setOnFailure("retry");
        writer.setMaxRetries(2);
        writer.setOnTimeout("skip");
        writer.setFallbackNodeId("plan");
        writer.getFieldReducers().put("score", TLReducers.SUM);
        nodes.put("writer", writer);

        TLWorkflowNode join = new TLWorkflowNode("join", TLWorkflowNodeType.JOIN);
        nodes.put("join", join);

        return nodes;
    }

    private static List<TLWorkflowEdge> baseEdges() {
        List<TLWorkflowEdge> edges = new ArrayList<>();
        edges.add(new TLWorkflowEdge("plan", "cond"));
        edges.add(new TLWorkflowEdge("cond", "writer", "true"));
        edges.add(new TLWorkflowEdge("cond", "join", "false"));
        edges.add(new TLWorkflowEdge("writer", "join"));
        return edges;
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
