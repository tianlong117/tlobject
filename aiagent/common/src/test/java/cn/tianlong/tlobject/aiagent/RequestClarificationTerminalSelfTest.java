package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * request_clarification 内建工具的 clarified 控制态自测（runnable main，无 JUnit）。
 *
 * <p>背景（2027-01-01 真机）：master（resultMode=required）发现已有旧报告后调用
 * request_clarification 询问用户；旧实现把它当普通预计算工具结果（skipped）回喂模型 →
 * 模型反复提问且不调 submit_result → 被 submit_result 门禁判 submit_result_missing 失败，
 * 问题也没传给用户。修复：任务打 clarify 标记 → 执行器按 clarified 控制态收口 →
 * ChatTurn TurnOutcome.Clarified（信封 input-required，问题交回调用方/用户）。</p>
 */
public class RequestClarificationTerminalSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        testResolveMarksClarify();
        testExecutorReturnsClarifiedState();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    /** TLToolManager.resolveToolCalls：request_clarification → clarify=true + 问题原文。 */
    private static void testResolveMarksClarify() throws Exception {
        TLToolManager tm = new TLToolManager("tmClarify") {
            @Override public void putLog(String content, LogLevel logLevel) { }
            @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        };
        Field ownerF = TLToolManager.class.getDeclaredField("owner");
        ownerF.setAccessible(true);
        ownerF.set(tm, new TLAiAgent("ownerStub"));

        Map<String, Object> args = new LinkedHashMap<>();
        args.put("question", "要继续吗？");
        TLToolCall tc = new TLToolCall("call_clarify", "request_clarification", args);
        Method m = TLToolManager.class.getDeclaredMethod("resolveToolCalls", List.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<TLToolExecutor.ToolTask> tasks = (List<TLToolExecutor.ToolTask>) m.invoke(tm, List.of(tc));

        check("resolve：生成 1 个任务", tasks != null && tasks.size() == 1);
        TLToolExecutor.ToolTask t = tasks == null || tasks.isEmpty() ? null : tasks.get(0);
        check("resolve：clarify=true", t != null && t.clarify);
        check("resolve：clarifyQuestion 原文", t != null && "要继续吗？".equals(t.clarifyQuestion));
        check("resolve：precomputedOutput 仍带确认提示", t != null
                && t.precomputedOutput != null && t.precomputedOutput.contains("⚠️ 需要确认"));
    }

    /** TLToolExecutor.doToolExec：clarify 任务按 clarified 控制态返回（不是 skipped 普通结果）。 */
    private static void testExecutorReturnsClarifiedState() throws Exception {
        TLToolExecutor ex = new TLToolExecutor("clarifyStateSelfTest");
        CountDownLatch latch = new CountDownLatch(1);
        Class<?> esCls = Class.forName("cn.tianlong.tlobject.aiagent.TLToolExecutor$ExecutionState");
        Constructor<?> ctor = esCls.getDeclaredConstructor(String.class, String.class, CountDownLatch.class);
        ctor.setAccessible(true);
        Object state = ctor.newInstance("execC", "sessC", latch);
        Field totalF = esCls.getDeclaredField("total");
        totalF.setAccessible(true);
        totalF.setInt(state, 1);
        Field statesF = TLToolExecutor.class.getDeclaredField("states");
        statesF.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> states = (Map<String, Object>) statesF.get(ex);
        states.put("execC", state);

        TLToolExecutor.ToolTask task = new TLToolExecutor.ToolTask(
                "call_c", null, "request_clarification", new LinkedHashMap<>());
        task.functionName = "request_clarification";
        task.precomputedOutput = "⚠️ 需要确认: 要继续吗？";
        task.clarify = true;
        task.clarifyQuestion = "要继续吗？";

        TLMsg execMsg = new TLMsg().setParam("_task", task).setParam("_idx", 0)
                .setSystemParam("executionId", "execC");
        Method doExec = TLToolExecutor.class.getDeclaredMethod("doToolExec", Object.class, TLMsg.class);
        doExec.setAccessible(true);
        doExec.invoke(ex, null, execMsg);

        Field resultsF = esCls.getDeclaredField("results");
        resultsF.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<Integer, TLToolExecutor.ToolResult> results =
                (Map<Integer, TLToolExecutor.ToolResult>) resultsF.get(state);
        TLToolExecutor.ToolResult r = results == null ? null : results.get(0);
        check("执行器：返回结果存在", r != null);
        check("执行器：state=clarified（不是 null/skipped）", r != null && "clarified".equals(r.state));
        check("执行器：stateExtra=问题原文", r != null && "要继续吗？".equals(r.stateExtra));
        check("执行器：output 保留确认提示", r != null && r.output != null && r.output.contains("⚠️ 需要确认"));
        check("执行器：latch 已释放", latch.getCount() == 0);
    }

    private static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("[PASS] " + name); }
        else { failed++; System.out.println("[FAIL] " + name); }
    }
}
