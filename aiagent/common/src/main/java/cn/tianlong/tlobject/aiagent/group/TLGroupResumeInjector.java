package cn.tianlong.tlobject.aiagent.group;

import cn.tianlong.tlobject.aiagent.TLConversationHistory;
import cn.tianlong.tlobject.aiagent.TLToolCall;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 会话断点恢复时，把"本轮被中断的 Agent 组调用"补成
 * <b>assistant(tool_calls) + tool 结果</b>消息对的纯逻辑部分（决策 + 构造 + 文案），
 * 不做 IO——真正的 run 查询/恢复由 TLAiAgent 经 {@link TLGroupRunSupport} 执行。
 *
 * <p>与 {@code TLWorkflowResumeInjector} 同构：配对依据是原始 tool_call id；
 * 历史已有该 id 的结果时跳过（幂等）；崩溃时没有 assistant(tool_calls) 则成对补齐。</p>
 *
 * @author tianlong
 * @since 2026/12/12
 */
public final class TLGroupResumeInjector {

    /** 可 resume 的组运行状态（RUNNING 由宿主再判活跃） */
    public static final Set<String> RESUMABLE = Set.of("INTERRUPTED", "RUNNING");
    /** 注入到 tool 结果里的正文上限（头尾保留；完整产出在快照里） */
    public static final int CONTENT_MAX = 8000;

    public enum Mode { SKIP, TOOL_ONLY, PAIR }

    public static final class RunInfo {
        public String threadId;
        public String groupName;
        public String toolName;
        public String status;
        public String toolCallId;
        public String callerAgent;
        public Map<String, Object> toolArgs;
        public long createdAt;
        public int degraded;

        public static RunInfo fromMap(Map<String, Object> m) {
            RunInfo r = new RunInfo();
            if (m == null) return r;
            r.threadId = str(m.get("threadId"));
            r.groupName = str(m.get("groupName"));
            r.toolName = str(m.get("toolName"));
            r.status = str(m.get("status"));
            r.toolCallId = str(m.get("toolCallId"));
            r.callerAgent = str(m.get("callerAgent"));
            r.createdAt = num(m.get("createdAt"));
            r.degraded = num(m.get("degraded"));
            Object args = m.get("toolArgs");
            if (args instanceof Map) {
                //noinspection unchecked
                r.toolArgs = (Map<String, Object>) args;
            }
            return r;
        }

        private static String str(Object o) {
            return o == null ? "" : String.valueOf(o);
        }

        private static int num(Object o) {
            return o instanceof Number ? ((Number) o).intValue() : 0;
        }
    }

    public static final class Plan {
        public RunInfo run;
        public Mode mode = Mode.SKIP;
        public String skipReason = "";
    }

    public static final class PlanResult {
        public final List<Plan> plans = new ArrayList<>();
        /** 非空 = 本次恢复应直接失败（保留字段；组的活跃判断在 resume 返回值里做） */
        public String blockingError;
    }

    private TLGroupResumeInjector() {}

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
            p.mode = hasAssistantCall(history, run.toolCallId) ? Mode.TOOL_ONLY : Mode.PAIR;
            res.plans.add(p);
        }
        return res;
    }

    static boolean hasToolResult(List<TLConversationHistory> history, String toolCallId) {
        if (history == null || toolCallId == null || toolCallId.isEmpty()) return false;
        for (TLConversationHistory h : history) {
            if (h != null && h.getRole() == TLConversationHistory.Role.tool
                    && toolCallId.equals(h.getToolCallId())) return true;
        }
        return false;
    }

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

    public static List<TLConversationHistory> buildMessages(Plan plan, String content) {
        List<TLConversationHistory> out = new ArrayList<>();
        if (plan == null || plan.mode == Mode.SKIP) return out;
        RunInfo run = plan.run;
        if (plan.mode == Mode.PAIR) {
            Map<String, Object> args = run.toolArgs == null
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(run.toolArgs);
            String name = run.toolName.isEmpty() ? run.groupName : run.toolName;
            TLToolCall tc = new TLToolCall(run.toolCallId, name, args);
            List<TLToolCall> single = new ArrayList<>();
            single.add(tc);
            out.add(new TLConversationHistory(TLConversationHistory.Role.assistant, single));
        }
        String name = run.toolName.isEmpty() ? run.groupName : run.toolName;
        out.add(new TLConversationHistory(run.toolCallId, name, content));
        return out;
    }

    public static String buildContent(RunInfo run, boolean ok, String message,
                                      String response, Object uncertain) {
        StringBuilder sb = new StringBuilder();
        sb.append("[Agent 组断点恢复 threadId=").append(run.threadId)
                .append(" status=").append(run.status).append("]\n");
        sb.append("结果: ").append(ok ? "完成" : "未完成/失败").append('\n');
        if (message != null && !message.isEmpty()) {
            sb.append("消息: ").append(message).append('\n');
        }
        if (uncertain instanceof List && !((List<?>) uncertain).isEmpty()) {
            sb.append("UNCERTAIN（中断时在跑的成员已重跑，副作用可能重复）: ")
                    .append(uncertain).append('\n');
        }
        if (response != null && !response.isEmpty()) {
            sb.append('\n').append(truncate(response, CONTENT_MAX)).append('\n');
        }
        sb.append("\n以上是中断前该组调用的执行结果，已执行完毕；")
                .append("请基于以上结果继续完成用户请求，不要重复调用该组。");
        return sb.toString();
    }

    /** 头 3/4 + 尾 1/4 截断（长产出不撑爆上下文/DB；完整内容在快照里）。 */
    private static final String TRUNCATE_MARKER = "\n……（已截断，完整产出见组快照 threadId=）\n";

    static String truncate(String s, int max) {
        if (s == null || s.length() <= max || max <= 0) return s == null ? "" : s;
        // M-W7：按标记实际长度扣预算（与 approvalNode 同口径）——旧实现直接 head+tail=max
        // 再加标记长度，结果恒超上限
        int budget = max - TRUNCATE_MARKER.length();
        if (budget <= 2) return s.substring(0, max);
        int head = budget * 3 / 4;
        int tail = budget - head;
        return s.substring(0, head) + TRUNCATE_MARKER + s.substring(s.length() - tail);
    }

    public static boolean isResumable(String status) {
        return status != null && RESUMABLE.contains(status);
    }

    /** 空列表常量（调用方占位用） */
    public static List<Map<String, Object>> emptyRuns() {
        return Collections.emptyList();
    }
}
