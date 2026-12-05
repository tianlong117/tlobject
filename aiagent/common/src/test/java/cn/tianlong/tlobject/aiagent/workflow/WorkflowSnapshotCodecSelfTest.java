package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.base.TLMsg;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * TLWorkflowSnapshot JSON 编解码自测（runnable main，无 JUnit）。
 *
 * <p>守护目标：快照落库（checkpoints.payload）前编码、恢复时解码必须无损：
 * 集合/Map 全量保真（含类型）、nodeOutputs 走 TLMsgCodec 类型保真、
 * fallbackActivated/edgeDecisions 等推导状态逐项保留；损坏 JSON 明确拒绝。
 */
public class WorkflowSnapshotCodecSelfTest {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        fullRoundTrip();
        degradedOutputsReported();
        corruptJsonRejected();

        System.out.println("\n结果: 通过=" + passed + ", 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ======================== 1. 全量往返 ========================

    private static void fullRoundTrip() {
        TLWorkflowSnapshot s = new TLWorkflowSnapshot();
        s.seq = 7;
        s.reason = "NODE_DONE";
        s.nodeId = "review";
        s.createdAt = 1796444618626L;
        s.completed.addAll(listOf("collect", "review"));
        s.skipped.add("dead-branch");
        s.failed.add("fallback-src");
        s.fallbackActivated.add("fb");
        s.runningNodes.add("judge");
        s.inDegree.put("judge", 1);
        s.inDegree.put("end", 2);
        s.liveIncoming.put("judge", 1);
        s.decidedIn.put("judge", 1);
        s.retryCounts.put("review", 2);
        s.edgeDecisions.put("review->judge[true]", "LIVE");
        s.edgeDecisions.put("review->fallback[false]", "DEAD");
        s.nodeStatus.put("collect", "DONE");
        s.nodeStatus.put("judge", "RUNNING");
        s.nodeStatus.put("_workflow", "RUNNING");
        s.nodeDuration.put("collect", 8120L);
        s.warnings.add("字段 'score' 类型不一致");

        TLMsg out = new TLMsg().setAction("chat")
                .setParam("aiResponse", "review text")
                .setParam("score", 88)
                .setParam("ratio", 0.5d)
                .setParam("ok", true)
                .setSystemParam("sessionId", "sid-1");
        s.nodeOutputs.put("review", out);

        List<String> degraded = new ArrayList<>();
        String json = s.toJson(degraded);
        check("无降级字段", degraded.isEmpty());

        TLWorkflowSnapshot back = TLWorkflowSnapshot.fromJson(json);
        check("元信息往返", back.seq == 7 && "NODE_DONE".equals(back.reason)
                && "review".equals(back.nodeId) && back.createdAt == 1796444618626L);
        check("集合往返", back.completed.equals(listOf("collect", "review"))
                && back.skipped.contains("dead-branch")
                && back.failed.contains("fallback-src")
                && back.fallbackActivated.contains("fb")
                && back.runningNodes.contains("judge"));
        check("入度/活边/判定/重试 Map 往返",
                back.inDegree.get("judge") == 1 && back.inDegree.get("end") == 2
                        && back.liveIncoming.get("judge") == 1
                        && back.decidedIn.get("judge") == 1
                        && back.retryCounts.get("review") == 2);
        check("边判定往返", "LIVE".equals(back.edgeDecisions.get("review->judge[true]"))
                && "DEAD".equals(back.edgeDecisions.get("review->fallback[false]")));
        check("节点状态/耗时往返", "DONE".equals(back.nodeStatus.get("collect"))
                && "RUNNING".equals(back.nodeStatus.get("_workflow"))
                && back.nodeDuration.get("collect") == 8120L);
        check("warnings 往返", back.warnings.contains("字段 'score' 类型不一致"));

        TLMsg bout = back.nodeOutputs.get("review");
        check("nodeOutputs 往返（TLMsg 类型保真）", bout != null
                && "chat".equals(bout.getAction())
                && "review text".equals(bout.getParam("aiResponse"))
                && bout.getParam("score") instanceof Integer
                && Integer.valueOf(88).equals(bout.getParam("score"))
                && bout.getParam("ratio") instanceof Double
                && Boolean.TRUE.equals(bout.getParam("ok"))
                && "sid-1".equals(bout.getSystemParam("sessionId", "")));
        check("uncertainNodes 从 runningNodes 推导",
                back.uncertainNodes().contains("judge") && !back.uncertainNodes().contains("collect"));
    }

    // ======================== 2. 降级上报 ========================

    private static void degradedOutputsReported() {
        TLWorkflowSnapshot s = new TLWorkflowSnapshot();
        s.seq = 1;
        s.reason = "NODE_DONE";
        TLMsg bad = new TLMsg().setAction("chat")
                .setParam("good", "x")
                .setParam("bad", new Object());
        s.nodeOutputs.put("n1", bad);

        List<String> degraded = new ArrayList<>();
        String json = s.toJson(degraded);
        check("降级字段上报", degraded.size() == 1 && degraded.get(0).contains("bad"));

        TLWorkflowSnapshot back = TLWorkflowSnapshot.fromJson(json);
        check("降级后其余字段保留", back.nodeOutputs.get("n1") != null
                && "x".equals(back.nodeOutputs.get("n1").getParam("good"))
                && !back.nodeOutputs.get("n1").getArgs().containsKey("bad"));
    }

    // ======================== 3. 损坏 JSON 拒绝 ========================

    private static void corruptJsonRejected() {
        boolean empty = false;
        try {
            TLWorkflowSnapshot.fromJson("");
        } catch (IllegalArgumentException e) {
            empty = true;
        }
        check("空 JSON 拒绝", empty);

        boolean malformed = false;
        try {
            TLWorkflowSnapshot.fromJson("{not-json");
        } catch (IllegalArgumentException e) {
            malformed = true;
        }
        check("非法 JSON 拒绝", malformed);
    }

    // ======================== 辅助 ========================

    private static List<String> listOf(String... items) {
        List<String> l = new ArrayList<>();
        java.util.Collections.addAll(l, items);
        return l;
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
