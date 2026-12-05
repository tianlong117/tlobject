package cn.tianlong.tlobject.aiagent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 会话断点恢复时，把"本轮被中断的工作流"补成 <b>assistant(tool_calls) + tool 结果</b>
 * 消息对的纯逻辑部分（决策 + 构造 + 文案），不做 IO——真正的 run 查询/恢复由
 * TLAiAgent 经 {@code TLWorkflowRunSupport} 执行。
 *
 * <p>配对依据是<b>原始 tool_call id</b>（run.input_json 里的 args.toolId）：
 * 崩溃发生在工具执行中时，会话断点里没有这次调用的 assistant(tool_calls)，
 * 只补 tool 消息会被 sanitizeToolPairs 当孤儿删除，必须成对补齐；
 * 而历史里已有该 id 的结果时则跳过（幂等）。
 *
 * @author tianlong
 * @since 2026/12/5
 */
public final class TLWorkflowResumeInjector {

    /** 可 resume 的工作流状态 */
    public static final Set<String> RESUMABLE = Set.of("INTERRUPTED", "TIMEOUT", "PARTIAL", "FAILED");
    /** 注入到 tool 结果里的正文上限（头尾保留；完整产出见快照） */
    public static final int CONTENT_MAX = 8000;

    public enum Mode { SKIP, TOOL_ONLY, PAIR }

    /** 一轮工作流 run 的恢复视角 */
    public static final class RunInfo {
        public String threadId;
        public String workflowName;
        public String status;
        public String toolCallId;
        public String callerAgent;
        public Map<String, Object> toolArgs;
        public long createdAt;

        public static RunInfo fromMap(Map<String, Object> m) {
            RunInfo r = new RunInfo();
            if (m == null) return r;
            r.threadId = str(m.get("threadId"));
            r.workflowName = str(m.get("workflowName"));
            r.status = str(m.get("status"));
            r.toolCallId = str(m.get("toolCallId"));
            r.callerAgent = str(m.get("callerAgent"));
            Object args = m.get("toolArgs");
            if (args instanceof Map) {
                //noinspection unchecked
                r.toolArgs = (Map<String, Object>) args;
            }
            Object ct = m.get("createdAt");
            if (ct instanceof Number) r.createdAt = ((Number) ct).longValue();
            return r;
        }

        private static String str(Object o) {
            return o == null ? "" : String.valueOf(o);
        }
    }

    public static final class Plan {
        public RunInfo run;
        public Mode mode = Mode.SKIP;
        public String skipReason = "";
    }

    public static final class PlanResult {
        public final List<Plan> plans = new ArrayList<>();
        /** 非空 = 本次恢复应直接失败（如该轮工作流仍在运行/恢复中） */
        public String blockingError;
    }

    private TLWorkflowResumeInjector() {}

    /**
     * 决策：每个 run 是跳过（非工具调用/调用方不符/结果已记录）、只补 tool、还是补成对消息。
     * 遇到 RUNNING（本进程正在执行/恢复中）→ blockingError，调用方应失败本次恢复。
     */
    public static PlanResult plan(List<Map<String, Object>> runs,
                                  List<TLConversationHistory> history, String agentName) {
        PlanResult res = new PlanResult();
        if (runs == null) return res;
        for (Map<String, Object> m : runs) {
            RunInfo run = RunInfo.fromMap(m);
            Plan p = new Plan();
            p.run = run;
            if (run.toolCallId.isEmpty()) {
                p.skipReason = "not-tool-call";
                res.plans.add(p);
                continue;
            }
            if (!run.callerAgent.isEmpty() && agentName != null && !run.callerAgent.equals(agentName)) {
                p.skipReason = "caller-mismatch";
                res.plans.add(p);
                continue;
            }
            if (hasToolResult(history, run.toolCallId)) {
                p.skipReason = "result-recorded";
                res.plans.add(p);
                continue;
            }
            if ("RUNNING".equals(run.status)) {
                p.skipReason = "running";
                res.plans.add(p);
                res.blockingError = "该轮有一个工作流正在运行/恢复中（" + run.workflowName
                        + "），请等待其结束或稍后重试";
                return res;
            }
            p.mode = hasAssistantCall(history, run.toolCallId) ? Mode.TOOL_ONLY : Mode.PAIR;
            res.plans.add(p);
        }
        return res;
    }

    /** 轮内是否已有该 toolCallId 的 tool 结果（幂等：有则不再注入/不再续跑） */
    static boolean hasToolResult(List<TLConversationHistory> history, String toolCallId) {
        if (history == null || toolCallId == null || toolCallId.isEmpty()) return false;
        for (TLConversationHistory h : history) {
            if (h == null) continue;
            if (h.getRole() == TLConversationHistory.Role.tool
                    && toolCallId.equals(h.getToolCallId())) return true;
        }
        return false;
    }

    /** 轮内是否已有该 toolCallId 的 assistant(tool_calls)（有则只缺 tool 结果） */
    static boolean hasAssistantCall(List<TLConversationHistory> history, String toolCallId) {
        if (history == null || toolCallId == null || toolCallId.isEmpty()) return false;
        for (TLConversationHistory h : history) {
            if (h == null || h.getRole() != TLConversationHistory.Role.assistant) continue;
            if (h.getToolCalls() == null) continue;
            for (TLToolCall tc : h.getToolCalls()) {
                if (tc != null && toolCallId.equals(tc.getId())) return true;
            }
        }
        return false;
    }

    /** 根据决策构造消息（PAIR: assistant+tool；TOOL_ONLY: tool）。 */
    public static List<TLConversationHistory> buildMessages(Plan plan, String content) {
        List<TLConversationHistory> out = new ArrayList<>();
        if (plan == null || plan.mode == Mode.SKIP) return out;
        RunInfo run = plan.run;
        if (plan.mode == Mode.PAIR) {
            Map<String, Object> args = run.toolArgs == null
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(run.toolArgs);
            TLToolCall tc = new TLToolCall(run.toolCallId, run.workflowName, args);
            List<TLToolCall> single = new ArrayList<>();
            single.add(tc);
            out.add(new TLConversationHistory(TLConversationHistory.Role.assistant, single));
        }
        out.add(new TLConversationHistory(run.toolCallId, run.workflowName, content));
        return out;
    }

    /** 工具结果正文：状态 + 说明 + 产出（截断）+ "不要重复调用"约束。 */
    public static String buildContent(RunInfo run, boolean ok, String message,
                                      String response, Object uncertain) {
        StringBuilder sb = new StringBuilder();
        sb.append("[工作流断点恢复 threadId=").append(run.threadId)
                .append(" status=").append(run.status).append("]\n");
        sb.append("结果: ").append(ok ? "完成" : "未完成/失败").append('\n');
        if (message != null && !message.isEmpty()) {
            sb.append("消息: ").append(message).append('\n');
        }
        if (uncertain instanceof List && !((List<?>) uncertain).isEmpty()) {
            sb.append("UNCERTAIN（中断时在跑的节点已重跑，副作用可能重复）: ")
                    .append(uncertain).append('\n');
        }
        if (response != null && !response.isEmpty()) {
            sb.append('\n').append(truncate(response, CONTENT_MAX)).append('\n');
        }
        sb.append("\n以上是中断前该工作流调用的执行结果，已执行完毕；")
                .append("请基于以上结果继续完成用户请求，不要重复调用该工作流。");
        return sb.toString();
    }

    /** 头 3/4 + 尾 1/4 截断（长产出不撑爆上下文/DB；完整内容在工作流快照里）。 */
    static String truncate(String s, int max) {
        if (s == null || s.length() <= max) return s == null ? "" : s;
        int head = max * 3 / 4;
        int tail = max - head;
        return s.substring(0, head)
                + "\n……（已截断，完整产出见工作流快照 threadId=）\n"
                + s.substring(s.length() - tail);
    }

    public static boolean isResumable(String status) {
        return status != null && RESUMABLE.contains(status);
    }
}
