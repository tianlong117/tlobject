package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.aiagent.TLAgentEvent;
import cn.tianlong.tlobject.aiagent.TLAgentReport;
import cn.tianlong.tlobject.aiagent.workflow.TLAgentWorkflow;
import cn.tianlong.tlobject.aiagent.workflow.TLWorkflowEngine;
import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * dynamic_agent 异步投递自测（runnable main，无 JUnit）。
 *
 * <p>覆盖：异步/同步完全由技能内部决定（asyncMode=off|auto|on + 规模/嵌套/端点守卫；
 * LLM 调用参数里的 async 被忽略——schema 不暴露，传 async=false 也无法绕过自动异步）；
 * 立即返回 asyncHandle+派发文案；后台工作流完成后回写计划、发进展（合并）与终态
 * 【异步任务完成/失败/已取消】事件（含 files/deletedFiles 结构化数据）；取消（通用动作
 * cancelAsync 与输入 cancelAsync=true）→ 后台中断、计划保持 pending、终态取消事件、可 resume
 * 续跑；同会话运行中守卫（新 dispatch 被拒）；失败计划发 failed 终态事件。</p>
 */
public class DynamicAgentAsyncSelfTest extends TLDynamicAgentSkill {

    private static int passed = 0, failed = 0;

    private final FakeBus bus = new FakeBus();
    private final List<TLMsg> workflowRequests = Collections.synchronizedList(new ArrayList<>());
    private volatile WorkflowScript workflowHandler;

    private interface WorkflowScript {
        TLMsg respond(TLMsg wfMsg);
    }

    public DynamicAgentAsyncSelfTest() {
        super("dynamicAgentSkill");
    }

    @Override public void putLog(String content, LogLevel logLevel) { }
    @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }

    @Override
    protected Object getModuleInFactory(String moduleName) {
        return "msgBus".equals(moduleName) ? bus : null;
    }

    @Override
    protected TLMsg invokeWorkflow(TLMsg wfMsg) {
        workflowRequests.add(wfMsg);
        WorkflowScript h = workflowHandler;
        if (h != null) return h.respond(wfMsg);
        return defaultWorkflowOk(wfMsg);
    }

    static class FakeBus implements IObject {
        final List<TLMsg> events = Collections.synchronizedList(new ArrayList<>());
        @Override public String getName() { return "msgBus"; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) {
            events.add(msg);
            return new TLMsg().setParam(RESULT, true);
        }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            events.add(msg);
            return new TLMsg().setParam(RESULT, true);
        }
    }

    /** 模拟调用方 agent 端点（reportTo 解析目标）：收集异步事件（agentEvent）/过程汇报。 */
    static class FakeParent implements IObject {
        final String name;
        final List<TLMsg> events = Collections.synchronizedList(new ArrayList<>());
        FakeParent(String name) { this.name = name; }
        @Override public String getName() { return name; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) {
            events.add(msg);
            return new TLMsg().setParam(RESULT, true);
        }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            events.add(msg);
            return new TLMsg().setParam(RESULT, true);
        }
    }

    public static void main(String[] args) throws Exception {
        testAutoAsyncAndEvents();
        testSyncFallbacks();
        testCancelActionAndResume();
        testSameSessionGuardAndInputCancel();
        testFailedPlanEvent();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    // ======================== 用例 ========================

    /** ① auto：3 叶子 → 异步派发（立即返回 handle）；进展/终态事件、计划回写、todo 事件齐全。 */
    private static void testAutoAsyncAndEvents() throws Exception {
        System.out.println("\n== 1. auto 异步派发 + 进展/终态事件 + 计划回写");
        Path dir = Files.createTempDirectory("dynasync-1");
        DynamicAgentAsyncSelfTest s = newSkillWith(dir, "asyncProgressIntervalMs", "1");
        FakeParent parent = new FakeParent("parent1");
        String ep = "ep-async-test-1";
        TLAgentReport.registerEndpoint(ep, parent);
        // 工作流：逐节点触发进度钩子（带间隔确保合并窗口放行），最后返回全部 DONE
        s.workflowHandler = wfMsg -> {
            TLWorkflowEngine.NodeProgressListener hook =
                    wfMsg.getParam(TLAgentWorkflow.P_NODE_STATUS_HOOK) instanceof TLWorkflowEngine.NodeProgressListener
                            ? (TLWorkflowEngine.NodeProgressListener) wfMsg.getParam(TLAgentWorkflow.P_NODE_STATUS_HOOK)
                            : null;
            Map<String, Map<String, String>> nodes = wfNodes(wfMsg);
            if (hook != null && nodes != null) {
                for (String nid : nodes.keySet()) {
                    try { Thread.sleep(5); } catch (InterruptedException ignored) { }
                    hook.onNodeStatus(nid, "DONE", 1234, "");
                }
            }
            return defaultWorkflowOk(wfMsg);
        };
        TLMsg r = call(s, "biz:webchat_u1_1", "webchat_u1_1", "u1", threeParallelInput(), ep);
        check("RESULT=true", r.parseBoolean(RESULT, false));
        String out = r.getStringParam(AI_P_SKILLOUTPUT, "");
        String handle = r.getStringParam("asyncHandle", "");
        check("立即返回『已异步派发』+ asyncHandle", out.contains("已异步派发") && !handle.isEmpty());
        check("asyncCancelAction=cancelAsync", "cancelAsync".equals(r.getStringParam("asyncCancelAction", "")));
        TLMsg term = awaitEvent(parent, handle, true, 5000);
        check("收到终态事件", term != null
                && TLAgentEvent.KIND_DONE.equals(term.getStringParam(TLAgentEvent.F_KIND, "")));
        String termText = term == null ? "" : term.getStringParam(TLAgentEvent.F_TEXT, "");
        check("终态事件含完整输出（完成 3 + 各任务结果）",
                termText.contains("完成 3") && termText.contains("结果-t1")
                        && termText.contains("结果-t2") && termText.contains("结果-t3"));
        check("终态事件带系统参数（会话/用户/round）", term != null
                && "biz:webchat_u1_1".equals(term.getSystemParam(AI_P_SESSIONID, ""))
                && "webchat_u1_1".equals(term.getSystemParam("rootSessionId", ""))
                && "u1".equals(term.getSystemParam("userId", ""))
                && "r1".equals(term.getSystemParam(AI_P_ROUNDID, "")));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = term == null ? null : (Map<String, Object>) term.getParam(TLAgentEvent.F_DATA);
        check("终态事件 data 含结构化 files/deletedFiles", data != null
                && String.valueOf(data.get("files")).contains("workspace/u1/t1.txt")
                && String.valueOf(data.get("deletedFiles")).contains("workspace/u1/old.txt")
                && "done".equals(data.get("status")));
        TLMsg prog = awaitEvent(parent, handle, false, 1000);
        check("收到进展事件（progress，非终态）", prog != null
                && TLAgentEvent.KIND_PROGRESS.equals(prog.getStringParam(TLAgentEvent.F_KIND, ""))
                && prog.getStringParam(TLAgentEvent.F_TEXT, "").contains("进展"));
        // 事件顺序：进展在终态之前
        int progIdx = -1, termIdx = -1;
        synchronized (parent.events) {
            for (int i = 0; i < parent.events.size(); i++) {
                TLMsg e = parent.events.get(i);
                if (!TLAgentEvent.ACTION.equals(e.getAction())) continue;
                if (prog != null && e == prog) progIdx = i;
                if (term != null && e == term) termIdx = i;
            }
        }
        check("进展事件先于终态事件（同步有序投递）", progIdx >= 0 && termIdx > progIdx);
        // 计划回写
        JsonObject pj = readPlan(dir, "u1", "webchat_u1_1");
        check("计划 status=done 且任务结果回写", "done".equals(pj.get("status").getAsString())
                && "done".equals(taskStatus(pj, "t1"))
                && taskString(pj, "t1", "result").contains("结果-t1"));
        check("todo 事件已推送（完成 3）", !s.bus.events.isEmpty()
                && s.bus.events.get(s.bus.events.size() - 1).getIntParam("completedCount", -1) == 3);
        TLAgentReport.unregisterEndpoint(ep);
    }

    /** ② 内部决策 + 同步回落：调用参数 async 被忽略 / asyncMode=off / on / 嵌套深度>0 / 无可用事件端点。 */
    private static void testSyncFallbacks() throws Exception {
        System.out.println("\n== 2. 内部 asyncMode 决策 + 调用参数 async 被忽略 + 同步回落");
        Path dir = Files.createTempDirectory("dynasync-2");
        FakeParent parent = new FakeParent("parent2");
        String ep = "ep-async-test-2";
        TLAgentReport.registerEndpoint(ep, parent);
        try {
            // a) 回归：模型自传 async=false 被忽略——默认 auto + 3 叶子 + 端点 → 仍异步派发
            DynamicAgentAsyncSelfTest s = newSkillWith(dir);
            Map<String, Object> in = threeParallelInput();
            in.put("async", false);
            TLMsg r = call(s, "webchat_u1_2a", "webchat_u1_2a", "u1", in, ep);
            String handle = r.getStringParam("asyncHandle", "");
            check("调用参数 async=false 被忽略：仍异步派发（asyncHandle + 已异步派发）",
                    !handle.isEmpty()
                            && r.getStringParam(AI_P_SKILLOUTPUT, "").contains("已异步派发"));
            TLMsg term = awaitEvent(parent, handle, true, 5000);
            check("调用参数 async=false 被忽略：后台完成后收到终态事件",
                    term != null && term.getStringParam(TLAgentEvent.F_TEXT, "").contains("完成 3"));

            // b) asyncMode=off：即使 3 叶子 + 端点也同步；调用参数 async=true 也被忽略
            DynamicAgentAsyncSelfTest sOff = newSkillWith(dir, "asyncMode", "off");
            Map<String, Object> inOff = threeParallelInput();
            inOff.put("async", true);
            TLMsg rOff = call(sOff, "webchat_u1_2b", "webchat_u1_2b", "u1", inOff, ep);
            check("asyncMode=off：同步返回完成 3、无 asyncHandle（调用参数 async=true 被忽略）",
                    rOff.parseBoolean(RESULT, false)
                            && rOff.getStringParam(AI_P_SKILLOUTPUT, "").contains("完成 3")
                            && rOff.getStringParam("asyncHandle", "").isEmpty());

            // c) asyncMode=on：1 叶子（auto 本会同步）也异步
            DynamicAgentAsyncSelfTest sOn = newSkillWith(dir, "asyncMode", "on");
            TLMsg rOn = call(sOn, "webchat_u1_2c", "webchat_u1_2c", "u1", oneTaskInput(), ep);
            String handleOn = rOn.getStringParam("asyncHandle", "");
            check("asyncMode=on：单叶子也异步派发", !handleOn.isEmpty()
                    && rOn.getStringParam(AI_P_SKILLOUTPUT, "").contains("已异步派发"));
            TLMsg termOn = awaitEvent(parent, handleOn, true, 5000);
            check("asyncMode=on：收到终态事件（完成 1）", termOn != null
                    && termOn.getStringParam(TLAgentEvent.F_TEXT, "").contains("完成 1"));

            // d) 嵌套深度>0：asyncMode=on 也强制同步（工作流节点内不能挂起等事件）
            DynamicAgentAsyncSelfTest sNested = newSkillWith(dir, "asyncMode", "on", "maxNestedDepth", "2");
            TLMsg rNested = callWithDepth(sNested, "webchat_u1_2d", "u1", oneTaskInput(), ep, "1");
            check("嵌套深度>0：强制同步（完成 1、无 asyncHandle）",
                    rNested.parseBoolean(RESULT, false)
                            && rNested.getStringParam(AI_P_SKILLOUTPUT, "").contains("完成 1")
                            && rNested.getStringParam("asyncHandle", "").isEmpty());

            // e) 端点不存在（reportTo 指向未注册 id）：异步无事件通道 → 同步回落
            DynamicAgentAsyncSelfTest sNoEp = newSkillWith(dir);
            TLMsg rNoEp = call(sNoEp, "webchat_u1_2e", "webchat_u1_2e", "u1", threeParallelInput(),
                    "ep-not-registered-xyz");
            check("无事件端点：同步回落（完成 3、无 asyncHandle）",
                    rNoEp.parseBoolean(RESULT, false)
                            && rNoEp.getStringParam(AI_P_SKILLOUTPUT, "").contains("完成 3")
                            && rNoEp.getStringParam("asyncHandle", "").isEmpty());
        } finally {
            TLAgentReport.unregisterEndpoint(ep);
        }
    }

    /** ③ 通用取消动作：中断后台线程 → 终态 cancelled 事件 → 计划 pending → resume 同步续跑成功。 */
    private static void testCancelActionAndResume() throws Exception {
        System.out.println("\n== 3. 取消异步计划（cancelAsync 动作）+ 取消后 resume 续跑");
        Path dir = Files.createTempDirectory("dynasync-3");
        DynamicAgentAsyncSelfTest s = newSkillWith(dir);
        FakeParent parent = new FakeParent("parent3");
        String ep = "ep-async-test-3";
        TLAgentReport.registerEndpoint(ep, parent);
        try {
            CountDownLatch started = new CountDownLatch(1);
            s.workflowHandler = wfMsg -> {
                started.countDown();
                try {
                    Thread.sleep(10000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return new TLMsg().setParam(RESULT, false)
                            .setParam("nodeStatus", new LinkedHashMap<>())
                            .setParam("nodeOutputs", new LinkedHashMap<>())
                            .setParam("error", "interrupted");
                }
                return defaultWorkflowOk(wfMsg);
            };
            TLMsg r = call(s, "webchat_u1_3", "webchat_u1_3", "u1", threeParallelInput(), ep);
            String handle = r.getStringParam("asyncHandle", "");
            check("异步已派发", !handle.isEmpty());
            check("后台工作流已开始", started.await(3, TimeUnit.SECONDS));
            // 通用取消动作（ChatTurn 收尾/取消时发的就是它）
            TLMsg cancelRet = s.checkMsgAction(null, new TLMsg().setAction("cancelAsync")
                    .setParam("asyncHandle", handle));
            check("cancelAsync 动作返回 RESULT=true",
                    cancelRet != null && cancelRet.parseBoolean(RESULT, false));
            TLMsg term = awaitEvent(parent, handle, true, 5000);
            check("收到终态取消事件", term != null
                    && TLAgentEvent.KIND_CANCELLED.equals(term.getStringParam(TLAgentEvent.F_KIND, ""))
                    && term.getStringParam(TLAgentEvent.F_TEXT, "").contains("已取消"));
            JsonObject pj = readPlan(dir, "u1", "webchat_u1_3");
            check("取消后计划回到可续跑状态（active/pending，不残留 running）",
                    "active".equals(pj.get("status").getAsString())
                            && "pending".equals(taskStatus(pj, "t1"))
                            && "pending".equals(taskStatus(pj, "t2")));
            // 再取消已结束的 handle → 失败
            TLMsg cancelAgain = s.checkMsgAction(null, new TLMsg().setAction("cancelAsync")
                    .setParam("asyncHandle", handle));
            check("已结束 handle 再取消返回 RESULT=false",
                    cancelAgain != null && !cancelAgain.parseBoolean(RESULT, true));
            // 续跑：用 asyncMode=off 的技能配置走同步（同 dataDir/会话计划文件）
            DynamicAgentAsyncSelfTest sResume = newSkillWith(dir, "asyncMode", "off");
            sResume.workflowHandler = null;
            Map<String, Object> resumeIn = new LinkedHashMap<>();
            resumeIn.put("resume", true);
            TLMsg resumed = call(sResume, "webchat_u1_3", "webchat_u1_3", "u1", resumeIn, ep);
            check("取消后 resume 续跑成功（完成 3）", resumed.parseBoolean(RESULT, false)
                    && resumed.getStringParam(AI_P_SKILLOUTPUT, "").contains("完成 3"));
            JsonObject pj2 = readPlan(dir, "u1", "webchat_u1_3");
            check("续跑后计划 done", "done".equals(pj2.get("status").getAsString()));
        } finally {
            TLAgentReport.unregisterEndpoint(ep);
        }
    }

    /** ④ 同会话运行中守卫 + 输入 cancelAsync=true 取消 + 取消后可再派发。 */
    private static void testSameSessionGuardAndInputCancel() throws Exception {
        System.out.println("\n== 4. 同会话异步守卫 + 输入 cancelAsync=true");
        Path dir = Files.createTempDirectory("dynasync-4");
        DynamicAgentAsyncSelfTest s = newSkillWith(dir, "asyncMaxConcurrent", "1");
        FakeParent parent = new FakeParent("parent4");
        String ep = "ep-async-test-4";
        TLAgentReport.registerEndpoint(ep, parent);
        try {
            CountDownLatch started = new CountDownLatch(1);
            s.workflowHandler = wfMsg -> {
                started.countDown();
                try {
                    Thread.sleep(10000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return new TLMsg().setParam(RESULT, false)
                            .setParam("nodeStatus", new LinkedHashMap<>())
                            .setParam("nodeOutputs", new LinkedHashMap<>());
                }
                return defaultWorkflowOk(wfMsg);
            };
            TLMsg r1 = call(s, "webchat_u1_4", "webchat_u1_4", "u1", threeParallelInput(), ep);
            String handle = r1.getStringParam("asyncHandle", "");
            check("首次异步派发成功", !handle.isEmpty() && started.await(3, TimeUnit.SECONDS));
            TLMsg r2 = call(s, "webchat_u1_4", "webchat_u1_4", "u1", threeParallelInput(), ep);
            check("运行中同会话再 dispatch 被拒（提示 planId 与取消方式）",
                    !r2.parseBoolean(RESULT, true)
                            && r2.getStringParam(AI_P_SKILLOUTPUT, "").contains("正在后台异步执行")
                            && r2.getStringParam(AI_P_SKILLOUTPUT, "").contains(handle));
            Map<String, Object> cancelIn = new LinkedHashMap<>();
            cancelIn.put("cancelAsync", true);
            TLMsg rc = call(s, "webchat_u1_4", "webchat_u1_4", "u1", cancelIn, ep);
            check("输入 cancelAsync=true 请求取消成功", rc.parseBoolean(RESULT, false)
                    && rc.getStringParam(AI_P_SKILLOUTPUT, "").contains("已请求取消"));
            TLMsg term = awaitEvent(parent, handle, true, 5000);
            check("取消后收到 cancelled 终态事件", term != null
                    && TLAgentEvent.KIND_CANCELLED.equals(term.getStringParam(TLAgentEvent.F_KIND, "")));
            // N-03 回归：取消 A 后同一池线程（asyncMaxConcurrent=1）立即派发 B → 必须正常 DONE，
            // 不得因 stale interrupt 标志把 B 误报为「已取消」
            s.workflowHandler = null;
            TLMsg r3 = call(s, "webchat_u1_4", "webchat_u1_4", "u1", threeParallelInput(), ep);
            String handleB = r3.getStringParam("asyncHandle", "");
            check("取消结束后同会话可再派发（异步 B）", !handleB.isEmpty()
                    && r3.getStringParam(AI_P_SKILLOUTPUT, "").contains("已异步派发"));
            TLMsg termB = awaitEvent(parent, handleB, true, 5000);
            check("N-03 取消后同池复用：新计划 B 正常完成（DONE，非 CANCELLED）",
                    termB != null
                            && TLAgentEvent.KIND_DONE.equals(termB.getStringParam(TLAgentEvent.F_KIND, ""))
                            && termB.getStringParam(TLAgentEvent.F_TEXT, "").contains("完成 3"));
            Map<String, Object> cancelNoRun = new LinkedHashMap<>();
            cancelNoRun.put("cancelAsync", true);
            TLMsg rNo = call(s, "webchat_u1_4", "webchat_u1_4", "u1", cancelNoRun, ep);
            check("无运行中计划时 cancelAsync 返回失败", !rNo.parseBoolean(RESULT, true));
        } finally {
            TLAgentReport.unregisterEndpoint(ep);
        }
    }

    /** ⑤ 失败计划：发 failed 终态事件（带失败原因）。 */
    private static void testFailedPlanEvent() throws Exception {
        System.out.println("\n== 5. 失败计划 → failed 终态事件");
        Path dir = Files.createTempDirectory("dynasync-5");
        DynamicAgentAsyncSelfTest s = newSkillWith(dir, "asyncMode", "on");
        FakeParent parent = new FakeParent("parent5");
        String ep = "ep-async-test-5";
        TLAgentReport.registerEndpoint(ep, parent);
        try {
            s.workflowHandler = wfMsg -> {
                Map<String, Map<String, String>> nodes = wfNodes(wfMsg);
                Map<String, String> status = new LinkedHashMap<>();
                Map<String, TLMsg> outputs = new LinkedHashMap<>();
                if (nodes != null) {
                    for (String nid : nodes.keySet()) {
                        status.put(nid, "FAILED:fail");
                        outputs.put(nid, new TLMsg().setParam("aiResponse", "boom-错误详情"));
                    }
                }
                return new TLMsg().setParam(RESULT, false)
                        .setParam("nodeStatus", status).setParam("nodeOutputs", outputs);
            };
            TLMsg r = call(s, "webchat_u1_5", "webchat_u1_5", "u1", oneTaskInput(), ep);
            String handle = r.getStringParam("asyncHandle", "");
            check("异步派发", !handle.isEmpty());
            TLMsg term = awaitEvent(parent, handle, true, 5000);
            check("收到 failed 终态事件", term != null
                    && TLAgentEvent.KIND_FAILED.equals(term.getStringParam(TLAgentEvent.F_KIND, "")));
            String text = term == null ? "" : term.getStringParam(TLAgentEvent.F_TEXT, "");
            check("终态事件含失败计数与失败详情", text.contains("失败 1") && text.contains("boom-错误详情"));
            JsonObject pj = readPlan(dir, "u1", "webchat_u1_5");
            check("计划 status=failed 且任务 error 回写", "failed".equals(pj.get("status").getAsString())
                    && taskString(pj, "t1", "error").contains("boom-错误详情"));
        } finally {
            TLAgentReport.unregisterEndpoint(ep);
        }
    }

    // ======================== 夹具 / 工具 ========================

    private static DynamicAgentAsyncSelfTest newSkillWith(Path dir, String... kv) {
        DynamicAgentAsyncSelfTest s = new DynamicAgentAsyncSelfTest();
        s.params = new HashMap<>();
        s.params.put("dataDir", dir.toString());
        s.params.put("providerAgent", "aiagent_master");
        s.params.put("workflowModule", "fakeWorkflow");
        s.params.put("maxTasks", "8");
        s.params.put("nodeTimeoutMs", "600000");
        s.params.put("agentCatalog", "worker|aiagent|dynamicWorker_config.xml|通用执行助手;"
                + "file|aiagent|fileAgent_config.xml|文件操作专家");
        for (int i = 0; i + 1 < kv.length; i += 2) s.params.put(kv[i], kv[i + 1]);
        s.setModuleParams();
        return s;
    }

    private static Map<String, Object> oneTaskInput() {
        List<Map<String, Object>> tasks = new ArrayList<>();
        Map<String, Object> t1 = new LinkedHashMap<>();
        t1.put("id", "t1");
        t1.put("title", "单任务");
        t1.put("instruction", "直接完成单任务");
        t1.put("deps", new ArrayList<>());
        t1.put("agent", "worker");
        tasks.add(t1);
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("task", "单任务目标");
        input.put("tasks", tasks);
        return input;
    }

    private static Map<String, Object> threeParallelInput() {
        List<Map<String, Object>> tasks = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("id", "t" + i);
            t.put("title", "任务" + i);
            t.put("instruction", "子任务" + i + "：独立完成");
            t.put("deps", new ArrayList<>());
            t.put("agent", i == 1 ? "file" : "worker");
            tasks.add(t);
        }
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("task", "三并行任务目标");
        input.put("tasks", tasks);
        return input;
    }

    private static TLMsg call(DynamicAgentAsyncSelfTest s, String sid, String root, String uid,
                              Map<String, Object> input, String reportTo) {
        return callWithDepth(s, sid, uid, input, reportTo, null);
    }

    private static TLMsg callWithDepth(DynamicAgentAsyncSelfTest s, String sid, String uid,
                                       Map<String, Object> input, String reportTo, String depth) {
        TLMsg msg = new TLMsg().setParam(AI_P_SKILLINPUT, input)
                .setSystemParam("sessionId", sid)
                .setSystemParam("rootSessionId", sid.replaceFirst("^biz:", ""))
                .setSystemParam("userId", uid)
                .setSystemParam("roundId", "r1")
                .setSystemParam("agentName", "aiagent_master");
        if (reportTo != null) {
            msg.setSystemParam(TLAgentReport.P_REPORT_TO, reportTo);
            msg.setSystemParam(TLAgentReport.P_REPORT_PATH, "aiagent_master");
            msg.setSystemParam(TLAgentReport.P_REPORT_DEPTH, "0");
        }
        if (depth != null) {
            msg.setSystemParam(AI_P_DYNAMIC_DEPTH, depth);
            msg.setSystemParam(AI_P_PARENT_PLAN_ID, "parentPlan");
            msg.setSystemParam(AI_P_PARENT_TASK_ID, "parentTask");
        }
        return s.execute(null, msg);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, String>> wfNodes(TLMsg wf) {
        Object n = wf.getParam("nodes");
        return n instanceof Map ? (Map<String, Map<String, String>>) n : new LinkedHashMap<>();
    }

    private static String taskIdOf(String nodeId) {
        int i = nodeId.indexOf('_');
        return i >= 0 ? nodeId.substring(i + 1) : nodeId;
    }

    @SuppressWarnings("unchecked")
    private static TLMsg defaultWorkflowOk(TLMsg wfMsg) {
        Map<String, Map<String, String>> nodes = (Map<String, Map<String, String>>) wfMsg.getParam("nodes");
        Map<String, String> status = new LinkedHashMap<>();
        Map<String, TLMsg> outputs = new LinkedHashMap<>();
        if (nodes != null) {
            for (String nid : nodes.keySet()) {
                String tid = taskIdOf(nid);
                status.put(nid, "DONE");
                TLMsg out = new TLMsg().setParam("aiResponse", "结果-" + tid);
                if ("t1".equals(tid))
                    out.setParam("files", new ArrayList<>(List.of("workspace/u1/t1.txt")));
                if ("t2".equals(tid))
                    out.setParam("deletedFiles", new ArrayList<>(List.of("workspace/u1/old.txt")));
                outputs.put(nid, out);
            }
        }
        return new TLMsg().setParam(RESULT, true)
                .setParam("nodeStatus", status).setParam("nodeOutputs", outputs);
    }

    private static TLMsg awaitEvent(FakeParent parent, String handle, boolean terminal,
                                    long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        do {
            synchronized (parent.events) {
                for (TLMsg e : parent.events) {
                    if (e == null || !TLAgentEvent.ACTION.equals(e.getAction())) continue;
                    if (handle != null && !handle.equals(e.getStringParam(TLAgentEvent.F_HANDLE, "")))
                        continue;
                    boolean t = e.parseBoolean(TLAgentEvent.F_TERMINAL, false);
                    if (t == terminal) return e;
                }
            }
            if (timeoutMs <= 0) return null;
            Thread.sleep(20);
        } while (System.currentTimeMillis() < deadline);
        return null;
    }

    private static int countAgentEvents(FakeParent parent) {
        int n = 0;
        synchronized (parent.events) {
            for (TLMsg e : parent.events)
                if (e != null && TLAgentEvent.ACTION.equals(e.getAction())) n++;
        }
        return n;
    }

    private static JsonObject readPlan(Path dir, String user, String sid) throws Exception {
        Path f = dir.resolve(user).resolve("tasks").resolve(sid + ".json");
        return JsonParser.parseString(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static String taskStatus(JsonObject plan, String id) {
        for (JsonElement el : plan.getAsJsonArray("tasks")) {
            JsonObject t = el.getAsJsonObject();
            if (id.equals(t.get("id").getAsString())) return t.get("status").getAsString();
        }
        return null;
    }

    private static String taskString(JsonObject plan, String id, String field) {
        for (JsonElement el : plan.getAsJsonArray("tasks")) {
            JsonObject t = el.getAsJsonObject();
            if (id.equals(t.get("id").getAsString()) && t.get(field) != null && !t.get(field).isJsonNull())
                return t.get(field).getAsString();
        }
        return "";
    }

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  ✓ " + name); }
        else { failed++; System.out.println("  ✗ " + name); }
    }
}
