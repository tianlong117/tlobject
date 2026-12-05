package cn.tianlong.tlobject.aiagent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话断点恢复 → 工作流恢复注入的纯逻辑自测（runnable main，无 JUnit）。
 *
 * <p>守：原始 toolId 精确配对（已有 tool 结果→跳过；仅 assistant→只补 tool；
 * 都没有→成对补）；RUNNING 阻断本次恢复；无 toolId / callerAgent 不符跳过；
 * content 含产出与"不要重复调用"且超长截断；消息角色/配对结构正确。
 */
public class TLWorkflowResumeInjectorSelfTest {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        planSkipsNonToolRun();
        planSkipsCallerMismatch();
        planSkipsRecordedResult();
        planToolOnlyVsPair();
        planRunningBlocks();
        resumableSet();
        pairMessageShape();
        toolOnlyMessageShape();
        contentIncludesSummaryAndTruncates();

        System.out.println("\n结果: 通过=" + passed + ", 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    private static void planSkipsNonToolRun() {
        List<Map<String, Object>> runs = List.of(run("t1", "INTERRUPTED", "", "", "poemWorkflow", "u"));
        TLWorkflowResumeInjector.PlanResult pr =
                TLWorkflowResumeInjector.plan(runs, new ArrayList<>(), "aiagent_master");
        check("无 toolId 的 run 跳过", pr.plans.size() == 1
                && pr.plans.get(0).mode == TLWorkflowResumeInjector.Mode.SKIP
                && "not-tool-call".equals(pr.plans.get(0).skipReason));
    }

    private static void planSkipsCallerMismatch() {
        List<Map<String, Object>> runs = List.of(run("t2", "INTERRUPTED", "tc-2", "aiagent_master", "poemWorkflow", "u"));
        TLWorkflowResumeInjector.PlanResult pr =
                TLWorkflowResumeInjector.plan(runs, new ArrayList<>(), "otherAgent");
        check("callerAgent 不符跳过", pr.plans.get(0).mode == TLWorkflowResumeInjector.Mode.SKIP
                && "caller-mismatch".equals(pr.plans.get(0).skipReason));
    }

    private static void planSkipsRecordedResult() {
        List<TLConversationHistory> history = new ArrayList<>();
        history.add(new TLConversationHistory("tc-3", "poemWorkflow", "已记录的结果"));
        TLWorkflowResumeInjector.PlanResult pr = TLWorkflowResumeInjector.plan(
                List.of(run("t3", "INTERRUPTED", "tc-3", "", "poemWorkflow", "u")), history, "aiagent_master");
        check("已有同 toolId 结果→跳过（幂等）", pr.plans.get(0).mode == TLWorkflowResumeInjector.Mode.SKIP
                && "result-recorded".equals(pr.plans.get(0).skipReason));
    }

    private static void planToolOnlyVsPair() {
        List<TLConversationHistory> withAssistant = new ArrayList<>();
        List<TLToolCall> tcs = new ArrayList<>();
        tcs.add(new TLToolCall("tc-4", "poemWorkflow", new LinkedHashMap<>()));
        withAssistant.add(new TLConversationHistory(TLConversationHistory.Role.assistant, tcs));

        TLWorkflowResumeInjector.PlanResult only = TLWorkflowResumeInjector.plan(
                List.of(run("t4", "INTERRUPTED", "tc-4", "", "poemWorkflow", "u")),
                withAssistant, "aiagent_master");
        check("已有 assistant(tool_calls) → 只补 tool", only.plans.get(0).mode
                == TLWorkflowResumeInjector.Mode.TOOL_ONLY);

        TLWorkflowResumeInjector.PlanResult pair = TLWorkflowResumeInjector.plan(
                List.of(run("t5", "INTERRUPTED", "tc-5", "", "poemWorkflow", "u")),
                new ArrayList<>(), "aiagent_master");
        check("断点里没有这次调用 → 成对补", pair.plans.get(0).mode
                == TLWorkflowResumeInjector.Mode.PAIR);
    }

    private static void planRunningBlocks() {
        TLWorkflowResumeInjector.PlanResult pr = TLWorkflowResumeInjector.plan(
                List.of(run("t6", "RUNNING", "tc-6", "", "poemWorkflow", "u")),
                new ArrayList<>(), "aiagent_master");
        check("RUNNING 阻断本次恢复", pr.blockingError != null
                && pr.blockingError.contains("运行"));
    }

    private static void resumableSet() {
        check("可恢复状态集合", TLWorkflowResumeInjector.isResumable("INTERRUPTED")
                && TLWorkflowResumeInjector.isResumable("PARTIAL")
                && TLWorkflowResumeInjector.isResumable("TIMEOUT")
                && TLWorkflowResumeInjector.isResumable("FAILED")
                && !TLWorkflowResumeInjector.isResumable("COMPLETED")
                && !TLWorkflowResumeInjector.isResumable("ABORTED")
                && !TLWorkflowResumeInjector.isResumable("RUNNING"));
    }

    private static void pairMessageShape() {
        TLWorkflowResumeInjector.PlanResult pr = TLWorkflowResumeInjector.plan(
                List.of(run("t7", "INTERRUPTED", "tc-7", "", "poemWorkflow", "u")),
                new ArrayList<>(), "aiagent_master");
        List<TLConversationHistory> msgs = TLWorkflowResumeInjector.buildMessages(pr.plans.get(0), "内容");
        check("成对消息：2 条", msgs.size() == 2);
        TLConversationHistory a = msgs.get(0);
        TLConversationHistory t = msgs.get(1);
        check("assistant 带唯一 tool_call（id/name/arguments）", a.getRole() == TLConversationHistory.Role.assistant
                && a.getToolCalls() != null && a.getToolCalls().size() == 1
                && "tc-7".equals(a.getToolCalls().get(0).getId())
                && "poemWorkflow".equals(a.getToolCalls().get(0).getFunctionName())
                && a.getToolCalls().get(0).getArguments() != null);
        check("tool 结果配对 toolCallId", t.getRole() == TLConversationHistory.Role.tool
                && "tc-7".equals(t.getToolCallId())
                && "poemWorkflow".equals(t.getName())
                && "内容".equals(t.getContent()));
    }

    private static void toolOnlyMessageShape() {
        List<TLConversationHistory> withAssistant = new ArrayList<>();
        List<TLToolCall> tcs = new ArrayList<>();
        tcs.add(new TLToolCall("tc-8", "poemWorkflow", new LinkedHashMap<>()));
        withAssistant.add(new TLConversationHistory(TLConversationHistory.Role.assistant, tcs));
        TLWorkflowResumeInjector.PlanResult pr = TLWorkflowResumeInjector.plan(
                List.of(run("t8", "INTERRUPTED", "tc-8", "", "poemWorkflow", "u")),
                withAssistant, "aiagent_master");
        List<TLConversationHistory> msgs = TLWorkflowResumeInjector.buildMessages(pr.plans.get(0), "内容");
        check("只补 tool 消息 1 条", msgs.size() == 1
                && msgs.get(0).getRole() == TLConversationHistory.Role.tool);
    }

    private static void contentIncludesSummaryAndTruncates() {
        TLWorkflowResumeInjector.RunInfo run = TLWorkflowResumeInjector.RunInfo.fromMap(
                run("t9", "INTERRUPTED", "tc-9", "", "poemWorkflow", "u"));
        String content = TLWorkflowResumeInjector.buildContent(run, true,
                "completed", "床前明月光", List.of("poetA"));
        check("content 含 threadId/状态/正文/UNCERTAIN/防重复指令",
                content.contains("t9") && content.contains("completed")
                        && content.contains("床前明月光") && content.contains("UNCERTAIN")
                        && content.contains("不要重复调用该工作流"));

        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 20000; i++) big.append("诗");
        String truncated = TLWorkflowResumeInjector.buildContent(run, true, "completed", big.toString(), null);
        check("超长产出截断且注明快照", truncated.contains("已截断")
                && truncated.length() < big.length());
    }

    private static Map<String, Object> run(String threadId, String status, String toolCallId,
                                           String callerAgent, String name, String owner) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("threadId", threadId);
        m.put("workflowName", name);
        m.put("status", status);
        m.put("toolCallId", toolCallId);
        m.put("callerAgent", callerAgent);
        m.put("toolArgs", new LinkedHashMap<String, Object>());
        m.put("createdAt", 1L);
        return m;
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
