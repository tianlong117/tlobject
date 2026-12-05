package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.TLToolExecutor.ToolResult;

import java.util.List;

/**
 * 图级 HITL：工具批次出现"工作流暂停等待批准"时，ChatTurn 本轮立即收口。
 * 守：暂停结果必须被识别（pausedNode），普通结果不误触发；否则模型会在同一轮重试
 * 工作流，产生第二个 run（2026-12-05 实测）。
 */
public class ChatTurnWorkflowPauseSelfTest {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        check("空批次不触发收口", ChatTurn.firstPausedNode(null) == null);
        check("普通工具结果不触发收口",
                ChatTurn.firstPausedNode(List.of(new ToolResult("c1", "done"))) == null);

        ToolResult paused = new ToolResult("c2", "【poetA】诗稿");
        paused.pausedNode = "poetc";
        paused.pauseReason = "INTERRUPT_BEFORE";
        ToolResult other = new ToolResult("c3", "ok");
        check("暂停标记识别节点", "poetc".equals(
                ChatTurn.firstPausedNode(List.of(other, paused))));

        ToolResult emptyNode = new ToolResult("c4", "x");
        emptyNode.pausedNode = "";
        check("空节点标记不触发", ChatTurn.firstPausedNode(List.of(emptyNode)) == null);

        System.out.println("\n结果: 通过=" + passed + ", 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("[PASS] " + name);
        } else {
            failed++;
            System.out.println("[FAIL] " + name);
        }
    }
}
