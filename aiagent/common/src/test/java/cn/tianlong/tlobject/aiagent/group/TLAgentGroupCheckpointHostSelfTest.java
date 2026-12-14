package cn.tianlong.tlobject.aiagent.group;

import cn.tianlong.tlobject.aiagent.TLAgentGroup;
import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.aiagent.TLConversationHistory;
import cn.tianlong.tlobject.aiagent.TLToolCall;
import cn.tianlong.tlobject.aiagent.TLToolManager;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;

import java.lang.reflect.Method;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 父会话恢复接入的纯逻辑自测（runnable main，无 JUnit）：
 * 配对决策（无 toolId/caller 不符/结果已记录）、PAIR/TOOL_ONLY 构造、文案截断、
 * 组的 outcome/findRuns action 与 owner 校验。
 */
public class TLAgentGroupCheckpointHostSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        planSkipsAndPairs();
        buildMessagesPairAndToolOnly();
        contentNotesUncertainAndTruncates();
        groupOutcomeAndFindRuns();
        groupSchemaExposesResumeParamOnlyWhenEnabled();
        purgeHandlesRuntimePhaseOnly();

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    private static void planSkipsAndPairs() {
        Map<String, Object> tc1 = runMap("th-1", "tc-1", "master", "INTERRUPTED", "task-1");
        Map<String, Object> noTool = runMap("th-2", "", "master", "INTERRUPTED", "task-2");
        Map<String, Object> otherCaller = runMap("th-3", "tc-3", "other", "INTERRUPTED", "task-3");
        Map<String, Object> recorded = runMap("th-4", "tc-4", "master", "INTERRUPTED", "task-4");
        List<TLConversationHistory> history = new ArrayList<>();
        TLToolCall recordedTc = new TLToolCall("tc-4", "g", new LinkedHashMap<>());
        List<TLToolCall> one = new ArrayList<>();
        one.add(recordedTc);
        history.add(new TLConversationHistory(TLConversationHistory.Role.assistant, one));
        history.add(new TLConversationHistory("tc-4", "g", "already done"));

        TLGroupResumeInjector.PlanResult pr = TLGroupResumeInjector.plan(
                List.of(tc1, noTool, otherCaller, recorded), history, "master");

        check("toolId 缺失 SKIP", pr.plans.get(1).mode == TLGroupResumeInjector.Mode.SKIP);
        check("caller 不符 SKIP", pr.plans.get(2).mode == TLGroupResumeInjector.Mode.SKIP);
        check("已有 tool 结果 SKIP", pr.plans.get(3).mode == TLGroupResumeInjector.Mode.SKIP);
        check("正常 run 默认 PAIR", pr.plans.get(0).mode == TLGroupResumeInjector.Mode.PAIR);

        // 历史已有 assistant(tool_calls)、只缺 tool → TOOL_ONLY
        List<TLConversationHistory> partial = new ArrayList<>();
        TLToolCall tc = new TLToolCall("tc-1", "g", new LinkedHashMap<>());
        List<TLToolCall> calls = new ArrayList<>();
        calls.add(tc);
        partial.add(new TLConversationHistory(TLConversationHistory.Role.assistant, calls));
        TLGroupResumeInjector.PlanResult pr2 = TLGroupResumeInjector.plan(
                List.of(tc1), partial, "master");
        check("已有 assistant 调用 → TOOL_ONLY",
                pr2.plans.get(0).mode == TLGroupResumeInjector.Mode.TOOL_ONLY);
    }

    private static void buildMessagesPairAndToolOnly() {
        Map<String, Object> m = runMap("th-5", "tc-5", "master", "INTERRUPTED", "task-5");
        TLGroupResumeInjector.PlanResult pr = TLGroupResumeInjector.plan(
                List.of(m), new ArrayList<>(), "master");
        List<TLConversationHistory> pair =
                TLGroupResumeInjector.buildMessages(pr.plans.get(0), "结果正文");
        check("PAIR 补 assistant+tool", pair.size() == 2);
        check("assistant toolCallId/name", pair.get(0).getToolCalls() != null
                && "tc-5".equals(pair.get(0).getToolCalls().get(0).getId())
                && "priceTeam".equals(pair.get(0).getToolCalls().get(0).getFunctionName()));
        check("tool 结果配对", "tc-5".equals(pair.get(1).getToolCallId())
                && "结果正文".equals(pair.get(1).getContent()));

        pr.plans.get(0).mode = TLGroupResumeInjector.Mode.TOOL_ONLY;
        List<TLConversationHistory> only =
                TLGroupResumeInjector.buildMessages(pr.plans.get(0), "only");
        check("TOOL_ONLY 只补 tool", only.size() == 1
                && only.get(0).getRole() == TLConversationHistory.Role.tool);
    }

    private static void contentNotesUncertainAndTruncates() {
        Map<String, Object> m = runMap("th-6", "tc-6", "master", "INTERRUPTED", "task-6");
        TLGroupResumeInjector.RunInfo run = TLGroupResumeInjector.RunInfo.fromMap(m);
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 9000; i++) longText.append("字");
        String content = TLGroupResumeInjector.buildContent(
                run, true, "", longText.toString(), List.of("b"));
        check("文案带 threadId", content.contains("th-6"));
        check("文案带 UNCERTAIN", content.contains("UNCERTAIN") && content.contains("b"));
        check("长正文截断", content.contains("已截断"));
        check("文案带不要重复调用约束", content.contains("不要重复调用该组"));
    }

    private static void groupOutcomeAndFindRuns() {
        TLGroupStopContinueSelfTest.TestGroup g =
                new TLGroupStopContinueSelfTest.TestGroup("g");
        g.configure(new String[]{"a"}, "sequential", true);
        GroupCheckpointStore.RunRecord r = new GroupCheckpointStore.RunRecord();
        r.threadId = "th-out";
        r.groupName = "g";
        r.ownerUserId = "u1";
        r.sessionId = "sid";
        r.roundId = "round-o";
        r.toolId = "tc-o";
        r.toolName = "g";
        r.callerAgent = "master";
        r.inputJson = "{\"task\":\"out-task\"}";
        r.status = "COMPLETED";
        r.finalOutput = "最终产出";
        g.store.runs.put("th-out", r);

        TLMsg out = g.getMsg(g, new TLMsg().setAction(TLAgentGroup.GROUP_OUTCOME)
                .setParam("threadId", "th-out")
                .setSystemParam(AI_P_USERID, "u1")
                .setSystemParam(AI_P_SESSIONID, "sid"));
        check("outcome 返回终答", out.parseBoolean(RESULT, false)
                && "最终产出".equals(out.getStringParam(AI_P_RESPONSE, "")));

        TLMsg forbidden = g.getMsg(g, new TLMsg().setAction(TLAgentGroup.GROUP_OUTCOME)
                .setParam("threadId", "th-out")
                .setSystemParam(AI_P_USERID, "u2")
                .setSystemParam(AI_P_SESSIONID, "sid"));
        check("outcome owner 不符拒绝", !forbidden.parseBoolean(RESULT, true)
                && "forbidden".equals(forbidden.getStringParam("errorCode", "")));

        TLMsg runs = g.getMsg(g, new TLMsg().setAction(TLAgentGroup.GROUP_FINDRUNS)
                .setParam("roundId", "round-o")
                .setSystemParam(AI_P_USERID, "u1"));
        List<Map<String, Object>> rows = runs.getListParam("runs", new ArrayList<>());
        check("findRuns 返回 run", runs.parseBoolean(RESULT, false) && rows.size() == 1);
        Object args = rows.get(0).get("toolArgs");
        check("findRuns 解码原始 toolArgs", args instanceof Map
                && "out-task".equals(((Map<?, ?>) args).get("task")));

        // 1214-3：空 owner fail-closed（不得按 owner_user_id='' 列出无主 run）
        TLMsg noOwner = g.getMsg(g, new TLMsg().setAction(TLAgentGroup.GROUP_FINDRUNS)
                .setParam("roundId", "round-o"));
        check("findRuns 空 owner 拒绝", !noOwner.parseBoolean(RESULT, true)
                && "owner_required".equals(noOwner.getStringParam("errorCode", "")));
    }

    private static void groupSchemaExposesResumeParamOnlyWhenEnabled() {
        try {
            Method m = TLToolManager.class.getDeclaredMethod(
                    "buildAgentParamSchema", TLBaseModule.class);
            m.setAccessible(true);
            TLToolManager tm = new TLToolManager("tm-group-probe");
            TLGroupStopContinueSelfTest.TestGroup enabled =
                    new TLGroupStopContinueSelfTest.TestGroup("g-enabled");
            enabled.configure(new String[]{"a"}, "sequential", true);
            TLGroupStopContinueSelfTest.TestGroup disabled =
                    new TLGroupStopContinueSelfTest.TestGroup("g-disabled");
            disabled.configure(new String[]{"a"}, "sequential", false);

            @SuppressWarnings("unchecked")
            Map<String, Object> enabledSchema = (Map<String, Object>) m.invoke(tm, enabled);
            @SuppressWarnings("unchecked")
            Map<String, Object> disabledSchema = (Map<String, Object>) m.invoke(tm, disabled);
            check("启用 checkpoint 的组 schema 暴露 resumeStoppedRound",
                    enabledSchema != null && enabledSchema.containsKey("resumeStoppedRound"));
            check("未启用 checkpoint 的组不暴露该参数",
                    disabledSchema != null && !disabledSchema.containsKey("resumeStoppedRound"));
        } catch (Exception e) {
            check("组 schema 反射调用失败: " + e, false);
        }
    }

    private static void purgeHandlesRuntimePhaseOnly() {
        TLGroupStopContinueSelfTest.TestGroup g =
                new TLGroupStopContinueSelfTest.TestGroup("g-purge");
        g.configure(new String[]{"a"}, "sequential", true);
        TLMsg skip = g.purgeUserData(new TLMsg()
                .setParam("phase", "memory").setParam("userId", "u1"));
        check("非 runtime 阶段 skipped", skip.parseBoolean("skipped", false));
        TLMsg ok = g.purgeUserData(new TLMsg()
                .setParam("phase", "runtime").setParam("userId", "u1"));
        check("runtime 阶段执行清理", ok.parseBoolean(RESULT, false)
                && "u1".equals(g.store.purged));
    }

    // ======================== 辅助 ========================

    private static Map<String, Object> runMap(String tid, String toolId, String caller,
                                              String status, String task) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("threadId", tid);
        m.put("groupName", "priceTeam");
        m.put("toolName", "priceTeam");
        m.put("toolCallId", toolId);
        m.put("callerAgent", caller);
        m.put("status", status);
        m.put("createdAt", 1L);
        m.put("degraded", 0);
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("task", task);
        m.put("toolArgs", args);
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
