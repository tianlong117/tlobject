package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 控制台 `/wf` 命令解析与结果渲染自测（runnable main，无 JUnit）。
 *
 * <p>解析：/wf list|resume|trace|abort 的子命令/threadId/模块/status/full 映射；
 * 渲染：运行列表、快照序列、恢复结果（节点状态/UNCERTAIN）。
 */
public class TLChatConsoleWorkflowCommandSelfTest {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        parseList();
        parseResume();
        parseApproveReject();
        parseTrace();
        parseAbort();
        parseFork();
        parseRejectsBadInput();
        formatList();
        formatTrace();
        formatResume();
        formatEmpty();

        System.out.println("\n结果: 通过=" + passed + ", 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ======================== 解析 ========================

    private static void parseList() {
        TLMsg m = TLChatConsole.parseWorkflowCommand(
                new String[]{"wf", "list", "aiagent_master:poemWorkflow", "COMPLETED"}, new TLMsg());
        check("list 解析", m != null && "workflow".equals(m.getAction())
                && "list".equals(m.getStringParam("sub", ""))
                && "aiagent_master:poemWorkflow".equals(m.getStringParam("module", ""))
                && "COMPLETED".equals(m.getStringParam("status", "")));

        TLMsg bare = TLChatConsole.parseWorkflowCommand(new String[]{"wf", "list"}, new TLMsg());
        check("list 无模块参数", bare != null && bare.getStringParam("module", "").isEmpty());
    }

    private static void parseResume() {
        TLMsg m = TLChatConsole.parseWorkflowCommand(
                new String[]{"wf", "resume", "th-1", "aiagent_master:poemWorkflow"}, new TLMsg());
        check("resume 解析", m != null && "resume".equals(m.getStringParam("sub", ""))
                && "th-1".equals(m.getStringParam("threadId", ""))
                && "aiagent_master:poemWorkflow".equals(m.getStringParam("module", "")));
    }

    private static void parseApproveReject() {
        TLMsg a = TLChatConsole.parseWorkflowCommand(
                new String[]{"wf", "approve", "th-1", "aiagent_master:poemWorkflow"}, new TLMsg());
        check("approve 解析", a != null && "approve".equals(a.getStringParam("sub", ""))
                && "th-1".equals(a.getStringParam("threadId", ""))
                && "aiagent_master:poemWorkflow".equals(a.getStringParam("module", "")));
        TLMsg r = TLChatConsole.parseWorkflowCommand(
                new String[]{"wf", "reject", "th-1"}, new TLMsg());
        check("reject 解析", r != null && "reject".equals(r.getStringParam("sub", ""))
                && "th-1".equals(r.getStringParam("threadId", "")));
    }

    private static void parseTrace() {
        TLMsg m = TLChatConsole.parseWorkflowCommand(
                new String[]{"wf", "trace", "th-2", "mod", "full"}, new TLMsg());
        check("trace 解析（full）", m != null && "trace".equals(m.getStringParam("sub", ""))
                && "th-2".equals(m.getStringParam("threadId", ""))
                && "mod".equals(m.getStringParam("module", ""))
                && m.parseBoolean("full", false));
    }

    private static void parseAbort() {
        TLMsg m = TLChatConsole.parseWorkflowCommand(
                new String[]{"wf", "abort", "th-3"}, new TLMsg());
        check("abort 解析", m != null && "abort".equals(m.getStringParam("sub", ""))
                && "th-3".equals(m.getStringParam("threadId", "")));
    }

    private static void parseFork() {
        TLMsg m = TLChatConsole.parseWorkflowCommand(
                new String[]{"wf", "fork", "th-9", "7", "aiagent_master:poemWorkflow"}, new TLMsg());
        check("fork 解析（seq+模块）", m != null && "workflow".equals(m.getAction())
                && "fork".equals(m.getStringParam("sub", ""))
                && "th-9".equals(m.getStringParam("threadId", ""))
                && m.getIntParam("seq", 0) == 7
                && "aiagent_master:poemWorkflow".equals(m.getStringParam("module", "")));

        TLMsg bare = TLChatConsole.parseWorkflowCommand(
                new String[]{"wf", "fork", "th-9"}, new TLMsg());
        check("fork 无 seq/模块（缺省最后一份快照）", bare != null
                && bare.getIntParam("seq", -1) == -1
                && bare.getStringParam("module", "").isEmpty());
    }

    private static void parseRejectsBadInput() {
        check("缺子命令拒绝", TLChatConsole.parseWorkflowCommand(
                new String[]{"wf"}, new TLMsg()) == null);
        check("未知子命令拒绝", TLChatConsole.parseWorkflowCommand(
                new String[]{"wf", "explode"}, new TLMsg()) == null);
        check("resume 缺 threadId 拒绝", TLChatConsole.parseWorkflowCommand(
                new String[]{"wf", "resume"}, new TLMsg()) == null);
        check("trace 缺 threadId 拒绝", TLChatConsole.parseWorkflowCommand(
                new String[]{"wf", "trace"}, new TLMsg()) == null);
    }

    // ======================== 渲染 ========================

    private static void formatList() {
        List<Map<String, Object>> runs = new ArrayList<>();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("thread_id", "wf_poemWorkflow_u1_1");
        row.put("status", "INTERRUPTED");
        row.put("last_seq", 5);
        row.put("updated_at", 1796444618626L);
        row.put("workflow_name", "poemWorkflow");
        runs.add(row);
        String out = TLChatConsole.formatWorkflowCommand("list", "工作流运行记录（1 条）", runs);
        check("list 渲染线程/状态", out.contains("wf_poemWorkflow_u1_1") && out.contains("INTERRUPTED"));
        check("list 渲染恢复提示", out.contains("resume"));
    }

    private static void formatTrace() {
        List<Map<String, Object>> entries = new ArrayList<>();
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("seq", 3);
        e.put("reason", "NODE_DONE");
        e.put("node_id", "poetA");
        entries.add(e);
        String out = TLChatConsole.formatWorkflowCommand("trace", "工作流快照序列（1 条）", entries);
        check("trace 渲染 seq/reason/node", out.contains("3")
                && out.contains("NODE_DONE") && out.contains("poetA"));
    }

    private static void formatResume() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("threadId", "th-9");
        data.put("message", "completed");
        data.put("nodeStatus", Map.of("poetA", "DONE", "poetB", "DONE"));
        data.put("uncertainNodes", List.of("poetB"));
        String out = TLChatConsole.formatWorkflowCommand("resume", "工作流已恢复: completed", data);
        check("resume 渲染消息", out.contains("completed"));
        check("resume 渲染节点状态", out.contains("poetA=DONE"));
        check("resume 渲染 UNCERTAIN", out.contains("UNCERTAIN") && out.contains("poetB"));
    }

    private static void formatEmpty() {
        String list = TLChatConsole.formatWorkflowCommand("list", "", null);
        String trace = TLChatConsole.formatWorkflowCommand("trace", "", new ArrayList<>());
        check("空列表提示", list.contains("无") && trace.contains("无"));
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
