package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.aiagent.TLConversationHistory;
import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * dynamic_agent 技能自测（runnable main，无 JUnit——仓库惯例）。
 *
 * <p>覆盖：LLM 分解（合法/不合法重试/两次不合法失败/未知 agent 校验）、plan JSON+md 落盘与
 * todoEvent、节点/边生成（agent 配置映射、deps→edges、task 指令/标题/noHistory/timeout）、
 * 工作流结果映射（DONE/FAILED/SKIPPED/未完成）、文件产物透传、中断后续跑（done 跳过、
 * 已完成上游结果并入下游指令、running 重置重跑）、续跑边界（无计划/已完成）、
 * Provider/工作流缺失与失败处理、task 必填。</p>
 */
public class TLDynamicAgentSkillSelfTest extends TLDynamicAgentSkill {

    private static int passed = 0, failed = 0;

    private final Deque<String> llmScript = new ArrayDeque<>();
    private final List<TLMsg> llmRequests = new ArrayList<>();
    private final List<TLMsg> workflowRequests = new ArrayList<>();
    private final List<String> unregisteredKeys = new ArrayList<>();
    private final FakeBus bus = new FakeBus();
    private boolean llmFail;
    private String llmFailError = "";
    private boolean providerMissing;
    private WorkflowScript workflowHandler;

    private interface WorkflowScript {
        TLMsg respond(TLMsg wfMsg);
    }

    public TLDynamicAgentSkillSelfTest() {
        super("dynamicAgentSkill");
    }

    @Override public void putLog(String content, LogLevel logLevel) { }
    @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }

    @Override
    protected Object getModuleInFactory(String moduleName) {
        return "msgBus".equals(moduleName) ? bus : null;
    }

    /** 捕获注销动态节点实例时发往控制中心的 unregister 消息（不漏到真实模块解析）。 */
    @Override
    public TLMsg putMsg(String moduleName, TLMsg msg) {
        if ("controlCenter".equals(moduleName) && msg != null
                && REGISTRY_UNREGISTER.equals(msg.getAction())) {
            unregisteredKeys.add(msg.getStringParam(REGISTRY_P_KEY, ""));
            return new TLMsg().setParam(RESULT, true);
        }
        return super.putMsg(moduleName, msg);
    }

    private final IObject fakeProvider = new IObject() {
        @Override public String getName() { return "fakeProvider"; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) { return handleLlmRequest(msg); }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) { return handleLlmRequest(msg); }
    };

    @Override
    protected Object resolveProviderModule() {
        return providerMissing ? null : fakeProvider;
    }

    @Override
    protected TLMsg invokeWorkflow(TLMsg wfMsg) {
        workflowRequests.add(wfMsg);
        if (workflowHandler != null) return workflowHandler.respond(wfMsg);
        return defaultWorkflowOk(wfMsg);
    }

    private TLMsg handleLlmRequest(TLMsg msg) {
        llmRequests.add(msg);
        if (llmFail) {
            return new TLMsg().setParam(RESULT, false).setParam("error", llmFailError)
                    .setParam("aiResponse", llmFailError);
        }
        String script = llmScript.poll();
        if (script == null)
            return new TLMsg().setParam(RESULT, false).setParam("error", "no scripted llm response");
        return new TLMsg().setParam(RESULT, true).setParam("aiResponse", script);
    }

    static class FakeBus implements IObject {
        final List<TLMsg> events = new ArrayList<>();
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

    public static void main(String[] args) throws Exception {
        freshDecomposeAndRun();
        invalidRetryThenSuccess();
        invalidTwiceFails();
        unknownAgentRetry();
        partialFailureMapping();
        workflowMissing();
        resumeNoPlan();
        resumeAfterInterrupt();
        resumeRunningReset();
        resumeCompletedPlan();
        missingProvider();
        providerError();
        taskEmptyWithoutResume();
        envelopeNonCompletedMapsFailed();
        providedTasksSkipsDecomposeLlm();
        providedTasksInvalid();
        maxTasksParamTunable();
        hierarchicalPlanAndExecution();
        hierarchicalValidation();
        recursiveDepthGuardAndLinkage();
        schemaDepthBounded();
        v1PlanMigrationAndValidation();
        fromTodoMode();
        nodeMaxIterationsAttr();
        retryFailedReset();
        leafScopeValidation();
        planArchiveOnOverwrite();
        partialOutputAndRetryHint();

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    // ======================== 用例 ========================

    private static void freshDecomposeAndRun() throws Exception {
        section("1. 动态分解 + 落盘 + 工作流调度 + 结果回写");
        Path dir = Files.createTempDirectory("dynagent-1");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        s.llmScript.add(threeTasksJson());
        TLMsg r = call(s, "biz:webchat_u1_123", "webchat_u1_123", "u1", taskInput("检查 foo.java 代码"));

        check("RESULT=true", r.parseBoolean(RESULT, false));
        String out = r.getStringParam(AI_P_SKILLOUTPUT, "");
        check("输出含完成计数", out.contains("完成 3"));
        check("输出含各任务结果", out.contains("结果-t1") && out.contains("结果-t2") && out.contains("结果-t3"));
        check("只调用一次 LLM", s.llmRequests.size() == 1);
        check("LLM 调用关闭推理", "disabled".equals(s.llmRequests.get(0).getStringParam("reasoningMode", "")));
        List<?> hist = (List<?>) s.llmRequests.get(0).getParam("messageHistory");
        check("LLM 请求为 system+user", hist != null && hist.size() == 2);
        String sysPrompt = ((TLConversationHistory) hist.get(0)).getContent();
        String userPrompt = ((TLConversationHistory) hist.get(1)).getContent();
        check("system 提示含可用代理", sysPrompt.contains("worker") && sysPrompt.contains("file") && sysPrompt.contains("code"));
        check("user 提示含原始任务", userPrompt.contains("检查 foo.java 代码"));

        check("调用一次工作流", s.workflowRequests.size() == 1);
        TLMsg wf = s.workflowRequests.get(0);
        check("工作流动作为 doWorkflow", WORKFLOW_EXECUTE.equals(wf.getAction()));
        Map<String, Map<String, String>> nodes = wfNodes(wf);
        String k1 = keyOf(nodes, "t1"), k2 = keyOf(nodes, "t2"), k3 = keyOf(nodes, "t3");
        check("生成 3 个节点（id=planId_taskId）", nodes.size() == 3 && k1 != null && k2 != null && k3 != null
                && k1.endsWith("_t1") && k1.length() > 3);
        check("t1 用 fileAgent 配置", "aiagent".equals(nodes.get(k1).get("sameClassAs"))
                && "fileAgent_config.xml".equals(nodes.get(k1).get("configfile")));
        check("t2/t3 用通用 worker 配置", "dynamicWorker_config.xml".equals(nodes.get(k2).get("configfile"))
                && "dynamicWorker_config.xml".equals(nodes.get(k3).get("configfile")));
        check("节点 task=任务指令", nodes.get(k1).get("task").contains("读取 workspace/foo.java"));
        check("节点 displayName=标题", "读取代码".equals(nodes.get(k1).get("displayName")));
        check("节点 noHistory/timeout", "true".equals(nodes.get(k1).get("noHistory"))
                && "600000".equals(nodes.get(k1).get("timeout")));
        check("节点注入 toolManagerClass=userToolManager（子任务可用个人工具）",
                "userToolManager".equals(nodes.get(k1).get("toolManagerClass"))
                        && "userToolManager".equals(nodes.get(k2).get("toolManagerClass")));
        List<Map<String, String>> edges = wfEdges(wf);
        boolean e1 = false, e2 = false;
        for (Map<String, String> e : edges) {
            if (k1.equals(e.get("from")) && k3.equals(e.get("to"))) e1 = true;
            if (k2.equals(e.get("from")) && k3.equals(e.get("to"))) e2 = true;
        }
        check("依赖边 t1→t3、t2→t3", edges.size() == 2 && e1 && e2);
        check("透传会话/用户/root/round/agent", "biz:webchat_u1_123".equals(wf.getSystemParam("sessionId", ""))
                && "webchat_u1_123".equals(wf.getSystemParam("rootSessionId", ""))
                && "u1".equals(wf.getSystemParam("userId", ""))
                && "r1".equals(wf.getSystemParam("roundId", ""))
                && "aiagent_master".equals(wf.getSystemParam("agentName", "")));

        Path json = dir.resolve("u1").resolve("tasks").resolve("webchat_u1_123.json");
        Path md = dir.resolve("u1").resolve("tasks").resolve("webchat_u1_123.md");
        check("计划 JSON 落盘", Files.exists(json));
        check("清单 md 落盘", Files.exists(md));
        String mdText = new String(Files.readAllBytes(md), StandardCharsets.UTF_8);
        check("md 渲染完成态", mdText.contains("- [x] 读取代码") && mdText.contains("- [x] 汇总报告"));
        JsonObject pj = readPlan(dir, "u1", "webchat_u1_123");
        check("计划 status=done", "done".equals(pj.get("status").getAsString()));
        check("任务结果已回写", "done".equals(taskStatus(pj, "t1"))
                && taskString(pj, "t1", "result").contains("结果-t1"));

        check("发出 todo 事件（起始/执行中/完成）", s.bus.events.size() >= 2);
        TLMsg lastEvt = s.bus.events.get(s.bus.events.size() - 1);
        check("事件归到人类会话", "webchat_u1_123".equals(lastEvt.getStringParam("sessionId", ""))
                && "webchat_u1_123".equals(lastEvt.getStringParam("rootSessionId", ""))
                && "u1".equals(lastEvt.getStringParam("userId", "")));
        check("事件计数完成 3", lastEvt.getIntParam("completedCount", -1) == 3
                && lastEvt.getIntParam("pendingCount", -1) == 0);
        check("事件 text 含清单行", lastEvt.getStringParam("text", "").contains("- [x] 读取代码"));

        Object files = r.getParam("files");
        check("节点文件产物透传", files instanceof List && ((List<?>) files).contains("workspace/u1/t1.txt"));
        Object deleted = r.getParam("deletedFiles");
        check("节点删除文件透传", deleted instanceof List && ((List<?>) deleted).contains("workspace/u1/old.txt"));
    }

    private static void invalidRetryThenSuccess() throws Exception {
        section("2. 分解输出不合法 → 带错误重试一次成功");
        Path dir = Files.createTempDirectory("dynagent-2");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        s.llmScript.add("抱歉，这不是 JSON");
        s.llmScript.add(twoTasksJson());
        TLMsg r = call(s, "webchat_u1_2", "webchat_u1_2", "u1", taskInput("读 a.txt 并总结"));
        check("重试后成功", r.parseBoolean(RESULT, false));
        check("LLM 调用两次", s.llmRequests.size() == 2);
        List<?> hist2 = (List<?>) s.llmRequests.get(1).getParam("messageHistory");
        String prompt2 = ((TLConversationHistory) hist2.get(1)).getContent();
        check("第二次提示带上次错误", prompt2.contains("上一次的输出不合法"));
        check("重试成功生成 2 个节点", wfNodes(s.workflowRequests.get(0)).size() == 2);
    }

    private static void invalidTwiceFails() throws Exception {
        section("3. 两次分解输出都不合法 → 失败且不执行");
        Path dir = Files.createTempDirectory("dynagent-3");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        String dup = "{\"tasks\":[{\"id\":\"t1\",\"instruction\":\"a\"},{\"id\":\"t1\",\"instruction\":\"b\"}]}";
        String cycle = "{\"tasks\":[{\"id\":\"t1\",\"instruction\":\"a\",\"deps\":[\"t2\"]},"
                + "{\"id\":\"t2\",\"instruction\":\"b\",\"deps\":[\"t1\"]}]}";
        s.llmScript.add(dup);
        s.llmScript.add(cycle);
        TLMsg r = call(s, "webchat_u1_3", "webchat_u1_3", "u1", taskInput("坏任务"));
        check("RESULT=false", !r.parseBoolean(RESULT, true));
        check("输出含任务分解输出不合法", r.getStringParam(AI_P_SKILLOUTPUT, "").contains("任务分解输出不合法"));
        check("错误信息指明环", r.getStringParam(AI_P_SKILLOUTPUT, "").contains("环"));
        check("未调用工作流", s.workflowRequests.isEmpty());
        check("未落盘计划", !Files.exists(dir.resolve("u1").resolve("tasks").resolve("webchat_u1_3.json")));
        List<?> hist2 = (List<?>) s.llmRequests.get(1).getParam("messageHistory");
        String prompt2 = ((TLConversationHistory) hist2.get(1)).getContent();
        check("第二次提示带回首次错误（重复 id）", prompt2.contains("任务 id 重复"));
    }

    private static void unknownAgentRetry() throws Exception {
        section("4. agent 不在可用列表 → 报错重试成功");
        Path dir = Files.createTempDirectory("dynagent-4");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        s.llmScript.add("{\"tasks\":[{\"id\":\"t1\",\"instruction\":\"做\",\"agent\":\"nope\"}]}");
        s.llmScript.add("{\"tasks\":[{\"id\":\"t1\",\"instruction\":\"做\",\"agent\":\"worker\"}]}");
        TLMsg r = call(s, "webchat_u1_4", "webchat_u1_4", "u1", taskInput("任务"));
        check("重试后成功", r.parseBoolean(RESULT, false));
        check("LLM 两次", s.llmRequests.size() == 2);
        List<?> hist2 = (List<?>) s.llmRequests.get(1).getParam("messageHistory");
        check("提示含 agent 不在可用列表", ((TLConversationHistory) hist2.get(1)).getContent().contains("agent 不在可用列表"));
    }

    private static void partialFailureMapping() throws Exception {
        section("5. 节点失败/跳过映射 + 部分完成状态");
        Path dir = Files.createTempDirectory("dynagent-5");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        s.llmScript.add(threeTasksJson());
        s.workflowHandler = wf -> {
            Map<String, Map<String, String>> nodes = wfNodes(wf);
            String k1 = keyOf(nodes, "t1"), k2 = keyOf(nodes, "t2"), k3 = keyOf(nodes, "t3");
            Map<String, String> st = new LinkedHashMap<>();
            st.put(k1, "DONE");
            st.put(k2, "FAILED:fail");
            st.put(k3, "SKIPPED");
            Map<String, TLMsg> outs = new LinkedHashMap<>();
            outs.put(k1, new TLMsg().setParam("aiResponse", "ok1"));
            outs.put(k2, new TLMsg().setParam("aiResponse", "出错了"));
            return new TLMsg().setParam(RESULT, false).setParam("nodeStatus", st).setParam("nodeOutputs", outs);
        };
        TLMsg r = call(s, "webchat_u1_5", "webchat_u1_5", "u1", taskInput("检查代码"));
        check("有完成任务时 RESULT=true", r.parseBoolean(RESULT, false));
        String out = r.getStringParam(AI_P_SKILLOUTPUT, "");
        check("输出含 完成1/失败1/跳过1", out.contains("完成 1") && out.contains("失败 1") && out.contains("跳过 1"));
        check("输出含失败原因", out.contains("出错了"));
        JsonObject pj = readPlan(dir, "u1", "webchat_u1_5");
        check("计划状态 partial", "partial".equals(pj.get("status").getAsString()));
        check("任务状态 done/failed/skipped", "done".equals(taskStatus(pj, "t1"))
                && "failed".equals(taskStatus(pj, "t2")) && "skipped".equals(taskStatus(pj, "t3")));
        String mdText = new String(Files.readAllBytes(dir.resolve("u1").resolve("tasks").resolve("webchat_u1_5.md")),
                StandardCharsets.UTF_8);
        check("md 含 [✗] 失败项", mdText.contains("- [✗] 安全检查") && mdText.contains("- [✗] 汇总报告"));

        // 再 resume：没有待执行任务，返回已完成/状态说明，不调用工作流
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("resume", true);
        TLMsg r2 = call(s, "webchat_u1_5", "webchat_u1_5", "u1", in);
        check("无待执行任务 resume 直接返回", r2.parseBoolean(RESULT, false)
                && r2.getStringParam(AI_P_SKILLOUTPUT, "").contains("没有待执行的任务")
                && s.workflowRequests.size() == 1);
    }

    private static void workflowMissing() throws Exception {
        section("6. 工作流模块无响应 → 失败且任务回退 pending");
        Path dir = Files.createTempDirectory("dynagent-6");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        s.llmScript.add(twoTasksJson());
        s.workflowHandler = wf -> null;
        TLMsg r = call(s, "webchat_u1_6", "webchat_u1_6", "u1", taskInput("读 a.txt 并总结"));
        check("RESULT=false", !r.parseBoolean(RESULT, true));
        check("输出含工作流模块无响应", r.getStringParam(AI_P_SKILLOUTPUT, "").contains("工作流模块无响应"));
        JsonObject pj = readPlan(dir, "u1", "webchat_u1_6");
        check("任务回退 pending、计划 active", "active".equals(pj.get("status").getAsString())
                && "pending".equals(taskStatus(pj, "t1")) && "pending".equals(taskStatus(pj, "t2")));
        TLMsg lastEvt = s.bus.events.get(s.bus.events.size() - 1);
        check("最后一次事件 pending=2", lastEvt.getIntParam("pendingCount", -1) == 2
                && lastEvt.getIntParam("inProgressCount", -1) == 0);
    }

    private static void resumeNoPlan() throws Exception {
        section("7. resume 无计划 → 明确失败");
        Path dir = Files.createTempDirectory("dynagent-7");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("resume", true);
        TLMsg r = call(s, "webchat_u1_7", "webchat_u1_7", "u1", in);
        check("RESULT=false", !r.parseBoolean(RESULT, true));
        check("输出含没有可继续的计划", r.getStringParam(AI_P_SKILLOUTPUT, "").contains("没有可继续的计划"));
        check("未调用 LLM/工作流", s.llmRequests.isEmpty() && s.workflowRequests.isEmpty());
    }

    private static void resumeAfterInterrupt() throws Exception {
        section("8. 中断后续跑：done 跳过、已完成上游结果并入下游指令");
        Path dir = Files.createTempDirectory("dynagent-8");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        s.llmScript.add(twoTasksJson());
        s.workflowHandler = wf -> {
            Map<String, Map<String, String>> nodes = wfNodes(wf);
            String k1 = keyOf(nodes, "t1"), k2 = keyOf(nodes, "t2");
            Map<String, String> st = new LinkedHashMap<>();
            st.put(k1, "DONE");
            st.put(k2, "INTERRUPTED");
            Map<String, TLMsg> outs = new LinkedHashMap<>();
            outs.put(k1, new TLMsg().setParam("aiResponse", "上游内容"));
            return new TLMsg().setParam(RESULT, false).setParam("nodeStatus", st).setParam("nodeOutputs", outs);
        };
        TLMsg r1 = call(s, "webchat_u1_8", "webchat_u1_8", "u1", taskInput("读 a.txt 并总结"));
        check("首轮 RESULT=true（有完成任务）", r1.parseBoolean(RESULT, false));
        check("输出提示未完成可续跑", r1.getStringParam(AI_P_SKILLOUTPUT, "").contains("resume=true"));
        JsonObject pj = readPlan(dir, "u1", "webchat_u1_8");
        check("计划 active、t1 done、t2 pending", "active".equals(pj.get("status").getAsString())
                && "done".equals(taskStatus(pj, "t1")) && "pending".equals(taskStatus(pj, "t2")));

        s.workflowHandler = null;
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("resume", true);
        TLMsg r2 = call(s, "webchat_u1_8", "webchat_u1_8", "u1", in);
        check("续跑成功 RESULT=true", r2.parseBoolean(RESULT, false));
        check("续跑不重复调 LLM", s.llmRequests.size() == 1);
        check("第二次工作流调用", s.workflowRequests.size() == 2);
        TLMsg wf2 = s.workflowRequests.get(1);
        Map<String, Map<String, String>> nodes2 = wfNodes(wf2);
        check("只重跑 t2（t1 不再建节点）", nodes2.size() == 1 && keyOf(nodes2, "t2") != null && keyOf(nodes2, "t1") == null);
        String t2Task = nodes2.get(keyOf(nodes2, "t2")).get("task");
        check("t2 指令并入 t1 结果", t2Task.contains("【上游任务 t1 的结果】") && t2Task.contains("上游内容"));
        check("t2 成源节点无边", wfEdges(wf2).isEmpty());
        check("输出完成 2", r2.getStringParam(AI_P_SKILLOUTPUT, "").contains("完成 2"));
        JsonObject pj2 = readPlan(dir, "u1", "webchat_u1_8");
        check("计划变 done", "done".equals(pj2.get("status").getAsString()));
    }

    private static void resumeRunningReset() throws Exception {
        section("9. 上次停在 running 的任务：续跑重置为 pending 重跑");
        Path dir = Files.createTempDirectory("dynagent-9");
        Path tasksDir = dir.resolve("u9").resolve("tasks");
        Files.createDirectories(tasksDir);
        String planJson = "{\"schemaVersion\":1,\"planId\":\"dptestrun\",\"goal\":\"测试续跑\","
                + "\"status\":\"active\",\"revision\":2,\"sessionId\":\"sid9\",\"rootSessionId\":\"sid9\",\"userId\":\"u9\","
                + "\"tasks\":["
                + "{\"id\":\"t1\",\"title\":\"a\",\"instruction\":\"do a\",\"deps\":[],\"agent\":\"worker\",\"status\":\"done\",\"result\":\"A完成\",\"error\":\"\"},"
                + "{\"id\":\"t2\",\"title\":\"b\",\"instruction\":\"do b\",\"deps\":[\"t1\"],\"agent\":\"worker\",\"status\":\"running\",\"result\":\"\",\"error\":\"\"}"
                + "]}";
        Files.write(tasksDir.resolve("sid9.json"), planJson.getBytes(StandardCharsets.UTF_8));

        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("resume", true);
        TLMsg r = call(s, "sid9", "sid9", "u9", in);
        check("续跑成功", r.parseBoolean(RESULT, false));
        check("工作流调用一次", s.workflowRequests.size() == 1);
        Map<String, Map<String, String>> nodes = wfNodes(s.workflowRequests.get(0));
        check("running 的 t2 被重跑（含 t1 结果上下文）", nodes.size() == 1
                && nodes.get(keyOf(nodes, "t2")).get("task").contains("do b")
                && nodes.get(keyOf(nodes, "t2")).get("task").contains("A完成"));
        JsonObject pj = readPlan(dir, "u9", "sid9");
        check("计划完成", "done".equals(pj.get("status").getAsString()) && "done".equals(taskStatus(pj, "t2")));
    }

    private static void resumeCompletedPlan() throws Exception {
        section("10. 计划全部完成后 resume 直接返回");
        Path dir = Files.createTempDirectory("dynagent-10");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        s.llmScript.add(twoTasksJson());
        TLMsg r1 = call(s, "webchat_u1_10", "webchat_u1_10", "u1", taskInput("读 a.txt 并总结"));
        check("首轮成功", r1.parseBoolean(RESULT, false));
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("resume", true);
        TLMsg r2 = call(s, "webchat_u1_10", "webchat_u1_10", "u1", in);
        check("resume 返回 true 且提示无待执行任务", r2.parseBoolean(RESULT, false)
                && r2.getStringParam(AI_P_SKILLOUTPUT, "").contains("没有待执行的任务"));
        check("未再调用工作流/LLM", s.workflowRequests.size() == 1 && s.llmRequests.size() == 1);
    }

    private static void missingProvider() throws Exception {
        section("11. Provider 未就绪 → 失败不执行");
        Path dir = Files.createTempDirectory("dynagent-11");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        s.providerMissing = true;
        TLMsg r = call(s, "webchat_u1_11", "webchat_u1_11", "u1", taskInput("任务"));
        check("RESULT=false", !r.parseBoolean(RESULT, true));
        check("输出含 Provider 未就绪", r.getStringParam(AI_P_SKILLOUTPUT, "").contains("Provider 未就绪"));
        check("未调用工作流、未落盘", s.workflowRequests.isEmpty()
                && !Files.exists(dir.resolve("u1").resolve("tasks").resolve("webchat_u1_11.json")));
    }

    private static void providerError() throws Exception {
        section("12. LLM 调用失败 → 失败信息透出");
        Path dir = Files.createTempDirectory("dynagent-12");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        s.llmFail = true;
        s.llmFailError = "LLM 认证失败（HTTP 401）";
        TLMsg r = call(s, "webchat_u1_12", "webchat_u1_12", "u1", taskInput("任务"));
        check("RESULT=false", !r.parseBoolean(RESULT, true));
        String out = r.getStringParam(AI_P_SKILLOUTPUT, "");
        check("输出含任务分解失败与原因", out.contains("任务分解失败") && out.contains("认证失败"));
        check("未调用工作流", s.workflowRequests.isEmpty());
    }

    private static void taskEmptyWithoutResume() throws Exception {
        section("13. task 为空且非 resume → 明确失败");
        Path dir = Files.createTempDirectory("dynagent-13");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        TLMsg r = call(s, "webchat_u1_13", "webchat_u1_13", "u1", new LinkedHashMap<>());
        check("RESULT=false", !r.parseBoolean(RESULT, true));
        check("输出提示 task 必填", r.getStringParam(AI_P_SKILLOUTPUT, "").contains("task 必填"));
        check("未调用 LLM/工作流", s.llmRequests.isEmpty() && s.workflowRequests.isEmpty());
    }

    private static void envelopeNonCompletedMapsFailed() throws Exception {
        section("14. 节点信封非 completed（截断/请求澄清）→ 任务判失败");
        Path dir = Files.createTempDirectory("dynagent-14");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        String json = "{\"tasks\":["
                + "{\"id\":\"t1\",\"title\":\"正常任务\",\"instruction\":\"做一\",\"deps\":[],\"agent\":\"worker\"},"
                + "{\"id\":\"t2\",\"title\":\"截断任务\",\"instruction\":\"做二\",\"deps\":[],\"agent\":\"worker\"},"
                + "{\"id\":\"t3\",\"title\":\"请求确认任务\",\"instruction\":\"做三\",\"deps\":[],\"agent\":\"worker\"}"
                + "]}";
        s.llmScript.add(json);
        s.workflowHandler = wf -> {
            Map<String, Map<String, String>> nodes = wfNodes(wf);
            Map<String, String> st = new LinkedHashMap<>();
            Map<String, TLMsg> outs = new LinkedHashMap<>();
            for (String nid : nodes.keySet()) {
                st.put(nid, "DONE");
                TLMsg out = new TLMsg().setParam("aiResponse", "输出-" + taskIdOf(nid));
                Map<String, Object> env = new LinkedHashMap<>();
                if (nid.endsWith("_t1")) {
                    env.put("status", "completed");
                    env.put("summary", "完成");
                } else if (nid.endsWith("_t2")) {
                    env.put("status", "partial");
                    Map<String, Object> err = new LinkedHashMap<>();
                    err.put("code", "max_iterations");
                    err.put("message", "（已达最大迭代次数 15，可能未完成）");
                    env.put("error", err);
                } else if (nid.endsWith("_t3")) {
                    env.put("status", "input-required");
                    env.put("summary", "请确认用哪版");
                }
                out.setParam("agentResult", env);
                outs.put(nid, out);
            }
            return new TLMsg().setParam(RESULT, true).setParam("nodeStatus", st).setParam("nodeOutputs", outs);
        };
        TLMsg r = call(s, "webchat_u1_14", "webchat_u1_14", "u1", taskInput("三任务"));
        check("有完成任务 RESULT=true", r.parseBoolean(RESULT, false));
        String out = r.getStringParam(AI_P_SKILLOUTPUT, "");
        check("输出统计完成 1 失败 2", out.contains("完成 1") && out.contains("失败 2"));
        JsonObject pj = readPlan(dir, "u1", "webchat_u1_14");
        check("t1 done", "done".equals(taskStatus(pj, "t1")));
        check("t2 截断判 failed", "failed".equals(taskStatus(pj, "t2"))
                && taskString(pj, "t2", "error").contains("最大迭代次数"));
        check("t3 请求确认判 failed", "failed".equals(taskStatus(pj, "t3"))
                && taskString(pj, "t3", "error").contains("请求确认"));
        check("计划 partial", "partial".equals(pj.get("status").getAsString()));
    }

    private static void providedTasksSkipsDecomposeLlm() throws Exception {
        section("15. 主控直传 tasks：跳过内部拆解 LLM，直接校验/落盘/建图/执行");
        Path dir = Files.createTempDirectory("dynagent-15");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        s.params.put("controlCenterName", "controlCenter");
        s.setModuleParams();
        List<Map<String, Object>> tasks = new ArrayList<>();
        Map<String, Object> t1 = new LinkedHashMap<>();
        t1.put("id", "t1");
        t1.put("title", "第一步");
        t1.put("instruction", "读取 workspace/a.java 概述结构");
        t1.put("agent", "file");
        Map<String, Object> t2 = new LinkedHashMap<>();
        t2.put("id", "t2");
        t2.put("title", "第二步");
        t2.put("instruction", "基于上游结果写总结");
        t2.put("deps", Arrays.asList("t1"));
        t2.put("agent", "worker");
        tasks.add(t1);
        tasks.add(t2);
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("task", "检查 a.java 并总结");
        input.put("tasks", tasks);
        TLMsg r = call(s, "webchat_u1_15", "webchat_u1_15", "u1", input);
        check("直传 tasks：RESULT=true", r.parseBoolean(RESULT, false));
        check("直传 tasks：未调用分解 LLM", s.llmRequests.isEmpty());
        check("直传 tasks：调用一次工作流", s.workflowRequests.size() == 1);
        Map<String, Map<String, String>> nodes = wfNodes(s.workflowRequests.get(0));
        String k1 = keyOf(nodes, "t1"), k2 = keyOf(nodes, "t2");
        check("直传 tasks：两节点按 catalog 映射配置", nodes.size() == 2 && k1 != null && k2 != null
                && "fileAgent_config.xml".equals(nodes.get(k1).get("configfile"))
                && "dynamicWorker_config.xml".equals(nodes.get(k2).get("configfile")));
        check("直传 tasks：节点 task=instruction", "读取 workspace/a.java 概述结构".equals(nodes.get(k1).get("task")));
        List<Map<String, String>> edges = wfEdges(s.workflowRequests.get(0));
        check("直传 tasks：依赖边 t1→t2", edges.size() == 1
                && k1.equals(edges.get(0).get("from")) && k2.equals(edges.get(0).get("to")));
        JsonObject pj = readPlan(dir, "u1", "webchat_u1_15");
        check("直传 tasks：goal=task、任务状态与结果回写", "检查 a.java 并总结".equals(pj.get("goal").getAsString())
                && "done".equals(taskStatus(pj, "t1")) && "done".equals(taskStatus(pj, "t2")));
        check("直传 tasks：输出含完成 2", r.getStringParam(AI_P_SKILLOUTPUT, "").contains("完成 2"));
        check("直传 tasks：结束后注销动态节点实例（防控制中心注册表永久持有）",
                s.unregisteredKeys.size() == 2
                        && s.unregisteredKeys.stream().anyMatch(k -> k.startsWith("fakeWorkflow:") && k.endsWith("_t1"))
                        && s.unregisteredKeys.stream().anyMatch(k -> k.startsWith("fakeWorkflow:") && k.endsWith("_t2")));
    }

    private static void providedTasksInvalid() throws Exception {
        section("16. 主控直传 tasks 不合法 → 明确失败不执行（主控可修正重试）");
        Object[][] cases = {
                {"重复 id", Arrays.asList(taskMap("t1", "做一", null, null), taskMap("t1", "做二", null, null)),
                        "任务 id 重复"},
                {"未知 agent", Arrays.asList(taskMap("t1", "做一", null, "nope")), "agent 不在可用列表"},
                {"依赖成环", Arrays.asList(taskMap("t1", "做一", Arrays.asList("t2"), null),
                        taskMap("t2", "做二", Arrays.asList("t1"), null)), "环"}
        };
        for (Object[] c : cases) {
            String name = (String) c[0];
            @SuppressWarnings("unchecked")
            List<Object> tasks = (List<Object>) c[1];
            String expect = (String) c[2];
            Path dir = Files.createTempDirectory("dynagent-16");
            TLDynamicAgentSkillSelfTest s = newSkill(dir);
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("task", "目标");
            input.put("tasks", tasks);
            TLMsg r = call(s, "webchat_u1_16", "webchat_u1_16", "u1", input);
            String out = r.getStringParam(AI_P_SKILLOUTPUT, "");
            check("非法 tasks（" + name + "）：RESULT=false 且指明原因",
                    !r.parseBoolean(RESULT, true) && out.contains("tasks 不合法") && out.contains(expect));
            check("非法 tasks（" + name + "）：不调 LLM/工作流、不落盘",
                    s.llmRequests.isEmpty() && s.workflowRequests.isEmpty()
                            && !Files.exists(dir.resolve("u1").resolve("tasks").resolve("webchat_u1_16.json")));
        }
    }

    private static Map<String, Object> taskMap(String id, String instruction, List<String> deps, String agent) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("instruction", instruction);
        if (deps != null) m.put("deps", deps);
        if (agent != null) m.put("agent", agent);
        return m;
    }

    private static void maxTasksParamTunable() throws Exception {
        section("17. maxTasks 由参数控制（无硬上限）");
        Path dir1 = Files.createTempDirectory("dynagent-17a");
        TLDynamicAgentSkillSelfTest s1 = newSkill(dir1);
        Map<String, Object> in1 = new LinkedHashMap<>();
        in1.put("task", "超限");
        in1.put("tasks", manyTasks(9));
        TLMsg r1 = call(s1, "webchat_u1_17a", "webchat_u1_17a", "u1", in1);
        check("默认 maxTasks=8：9 个任务被拒", !r1.parseBoolean(RESULT, true)
                && r1.getStringParam(AI_P_SKILLOUTPUT, "").contains("超过上限 8"));

        Path dir2 = Files.createTempDirectory("dynagent-17b");
        TLDynamicAgentSkillSelfTest s2 = newSkill(dir2);
        s2.params.put("maxTasks", "20");
        s2.setModuleParams();
        Map<String, Object> in2 = new LinkedHashMap<>();
        in2.put("task", "大计划");
        in2.put("tasks", manyTasks(18));
        TLMsg r2 = call(s2, "webchat_u1_17b", "webchat_u1_17b", "u1", in2);
        check("maxTasks=20 参数生效：18 个任务通过且建 18 节点",
                r2.parseBoolean(RESULT, false) && s2.workflowRequests.size() == 1
                        && wfNodes(s2.workflowRequests.get(0)).size() == 18 && s2.llmRequests.isEmpty());
        JsonObject pj = readPlan(dir2, "u1", "webchat_u1_17b");
        check("大计划 18 个任务落盘", pj.getAsJsonArray("tasks").size() == 18);
    }

    private static List<Map<String, Object>> manyTasks(int n) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("id", "t" + i);
            t.put("title", "任务" + i);
            t.put("instruction", "做" + i);
            t.put("agent", "worker");
            out.add(t);
        }
        return out;
    }

    // ======================== 18. 层级计划：解析/依赖归一化/叶子执行/派生状态/展示 ========================

    private static Map<String, Object> group(String id, String title, Object... subtasks) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("title", title);
        m.put("subtasks", Arrays.asList(subtasks));
        return m;
    }

    private static void hierarchicalPlanAndExecution() throws Exception {
        section("18. 层级计划：容器不执行/叶子执行/依赖归一化/派生状态/plan 事件树");
        Path dir = Files.createTempDirectory("dynagent-18");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        Map<String, Object> t1 = taskMap("t1", "读A", null, "worker");
        t1.put("title", "模块A");
        Map<String, Object> t2 = taskMap("t2", "读B", Arrays.asList("t1"), "file");
        t2.put("title", "模块B");
        Map<String, Object> g1 = group("g1", "检查模块", t1, t2);
        Map<String, Object> t3 = taskMap("t3", "汇总", Arrays.asList("g1"), "worker");
        t3.put("title", "汇总报告");
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("task", "检查两个模块并汇总");
        in.put("tasks", Arrays.asList(g1, t3));
        TLMsg r = call(s, "webchat_u1_18", "webchat_u1_18", "u1", in);
        check("层级 tasks 执行成功", r.parseBoolean(RESULT, false)
                && r.getStringParam(AI_P_SKILLOUTPUT, "").contains("完成 3"));

        TLMsg wf = s.workflowRequests.get(0);
        Map<String, Map<String, String>> nodes = wfNodes(wf);
        check("工作流不向叶子注入原始任务全文（无 userMessage；节点 task 不含 plan.goal）",
                wf.getParam("userMessage") == null
                        && !nodes.get(keyOf(nodes, "t1")).get("task").contains("检查两个模块并汇总")
                        && !nodes.get(keyOf(nodes, "t3")).get("task").contains("检查两个模块并汇总")
                        && "检查两个模块并汇总".equals(readPlan(dir, "u1", "webchat_u1_18")
                        .get("goal").getAsString()));
        String k1 = keyOf(nodes, "t1"), k2 = keyOf(nodes, "t2"), k3 = keyOf(nodes, "t3");
        check("只给叶子建节点（容器 g1 不执行；3 个叶子 3 节点）",
                nodes.size() == 3 && k1 != null && k2 != null && k3 != null
                        && keyOf(nodes, "g1") == null);
        List<Map<String, String>> edges = wfEdges(wf);
        boolean e12 = false, e13 = false, e23 = false;
        for (Map<String, String> e : edges) {
            if (k1.equals(e.get("from")) && k2.equals(e.get("to"))) e12 = true;
            if (k1.equals(e.get("from")) && k3.equals(e.get("to"))) e13 = true;
            if (k2.equals(e.get("from")) && k3.equals(e.get("to"))) e23 = true;
        }
        check("依赖边：兄弟 t1→t2；容器 g1→t3 展开为 t1→t3 与 t2→t3",
                edges.size() == 3 && e12 && e13 && e23);

        // 节点 _ui.* 元数据（可视化用；runAgentNode 负责过滤不传给 worker）
        Map<String, String> n1 = nodes.get(k1), n3 = nodes.get(k3);
        check("叶子节点带 _ui.* 元数据（taskId/groupId/groupTitle/groupPath/groupTotal/depth/agentLabel）",
                "t1".equals(n1.get("_ui.taskId")) && "g1".equals(n1.get("_ui.groupId"))
                        && "检查模块".equals(n1.get("_ui.groupTitle"))
                        && "检查模块".equals(n1.get("_ui.groupPath"))
                        && "2".equals(n1.get("_ui.groupTotal"))
                        && "g1".equals(n1.get("_ui.parentId"))
                        && "2".equals(n1.get("_ui.depth"))
                        && n1.get("_ui.agentLabel") != null && !n1.get("_ui.agentLabel").isEmpty());
        check("根叶子无分组元数据（groupId/groupPath 空、depth=1）",
                "".equals(n3.get("_ui.groupId")) && "".equals(n3.get("_ui.groupPath"))
                        && "1".equals(n3.get("_ui.depth")) && "t3".equals(n3.get("_ui.taskId")));

        JsonObject pj = readPlan(dir, "u1", "webchat_u1_18");
        check("计划 schemaVersion=2", pj.has("schemaVersion") && pj.get("schemaVersion").getAsInt() == 2);
        check("扁平存储 + parentId（g1 根、t1/t2 父 g1、t3 根）",
                parentIdOf(pj, "g1").equals("") && "g1".equals(parentIdOf(pj, "t1"))
                        && "g1".equals(parentIdOf(pj, "t2")) && "".equals(parentIdOf(pj, "t3")));
        check("持久化只存归一化后的叶子 deps（容器 g1 deps 清空；t3 deps=[t1,t2]）",
                taskDepsOf(pj, "g1").isEmpty()
                        && taskDepsOf(pj, "t3").contains("t1") && taskDepsOf(pj, "t3").contains("t2")
                        && taskDepsOf(pj, "t2").contains("t1"));
        check("叶子状态 done；容器状态派生为 done",
                "done".equals(taskStatus(pj, "t1")) && "done".equals(taskStatus(pj, "t2"))
                        && "done".equals(taskStatus(pj, "t3")) && "done".equals(taskStatus(pj, "g1")));
        String mdText = new String(Files.readAllBytes(
                dir.resolve("u1").resolve("tasks").resolve("webchat_u1_18.md")), StandardCharsets.UTF_8);
        check("md 层级缩进 + 容器计数 (2/2)",
                mdText.contains("- [x] 检查模块 (2/2)") && mdText.contains("  - [x] 模块A")
                        && mdText.contains("  - [x] 模块B") && mdText.contains("- [x] 汇总报告"));
        String out = r.getStringParam(AI_P_SKILLOUTPUT, "");
        check("输出文本含层级与结果", out.contains("检查模块 (2/2)") && out.contains("结果-t1")
                && out.contains("结果-t3") && out.contains("共 3 项"));

        TLMsg lastEvt = s.bus.events.get(s.bus.events.size() - 1);
        Object planObj = lastEvt.getParam("plan");
        check("todoEvent 带结构化 plan 树", planObj instanceof Map && lastEvt.containsParam("planId"));
        Map<?, ?> plan = (Map<?, ?>) planObj;
        check("plan 载荷：planId/revision/topCounts/items",
                plan != null && plan.get("planId") != null && plan.get("topCounts") instanceof Map
                        && plan.get("items") instanceof List);
        Map<?, ?> tc = plan != null && plan.get("topCounts") instanceof Map
                ? (Map<?, ?>) plan.get("topCounts") : null;
        check("plan topCounts completed=3", tc != null
                && String.valueOf(tc.get("completed")).equals("3"));
        List<?> items = plan != null && plan.get("items") instanceof List
                ? (List<?>) plan.get("items") : new ArrayList<>();
        Map<?, ?> gi = items.size() >= 1 && items.get(0) instanceof Map ? (Map<?, ?>) items.get(0) : null;
        check("plan 树：g1 为 group 带 children（2 个 task），不含 instruction/result 之外未泄漏 instruction",
                gi != null && "group".equals(gi.get("kind")) && "g1".equals(gi.get("id"))
                        && gi.get("children") instanceof List
                        && ((List<?>) gi.get("children")).size() == 2
                        && !gi.containsKey("instruction"));
    }

    private static String parentIdOf(JsonObject plan, String id) {
        String v = taskString(plan, id, "parentId");
        return v == null ? "" : v;
    }

    private static List<String> taskDepsOf(JsonObject plan, String id) {
        List<String> out = new ArrayList<>();
        for (JsonElement el : plan.getAsJsonArray("tasks")) {
            JsonObject t = el.getAsJsonObject();
            if (id.equals(t.get("id").getAsString()) && t.has("deps") && t.get("deps").isJsonArray()) {
                for (JsonElement d : t.getAsJsonArray("deps")) out.add(d.getAsString());
            }
        }
        return out;
    }

    private static void hierarchicalValidation() throws Exception {
        section("19. 层级校验：深度上限/叶子预算/条目预算/环/缺 instruction/容器自依赖");
        Path dir = Files.createTempDirectory("dynagent-19");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);

        // 深度超限：maxDepth=2 传 3 级
        Map<String, Object> leaf = taskMap("t1", "做", null, "worker");
        Map<String, Object> g2 = group("g2", "二级组", leaf);
        Map<String, Object> g1 = group("g1", "一级组", g2);
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("task", "x");
        in.put("tasks", Arrays.asList(g1));
        TLDynamicAgentSkillSelfTest s2 = newSkillWith(dir, "maxDepth", "2");
        TLMsg r = call(s2, "webchat_u1_19a", "webchat_u1_19a", "u1", in);
        check("超过 maxDepth 拒绝（tasks 不合法：层级超过上限）",
                !r.parseBoolean(RESULT, true)
                        && r.getStringParam(AI_P_SKILLOUTPUT, "").contains("tasks 不合法")
                        && r.getStringParam(AI_P_SKILLOUTPUT, "").contains("层级超过上限"));

        // 叶子预算：maxTasks=3 但 4 个叶子
        TLDynamicAgentSkillSelfTest s3 = newSkillWith(dir, "maxTasks", "3", "maxItems", "10");
        List<Object> gs = new ArrayList<>();
        gs.add(group("g1", "组1", taskMap("t1", "a", null, "worker"), taskMap("t2", "b", null, "worker")));
        gs.add(group("g2", "组2", taskMap("t3", "c", null, "worker"), taskMap("t4", "d", null, "worker")));
        Map<String, Object> in3 = new LinkedHashMap<>();
        in3.put("task", "x");
        in3.put("tasks", gs);
        TLMsg r3 = call(s3, "webchat_u1_19b", "webchat_u1_19b", "u1", in3);
        check("叶子数超 maxTasks 拒绝（含 '超过上限 3'）", !r3.parseBoolean(RESULT, true)
                && r3.getStringParam(AI_P_SKILLOUTPUT, "").contains("超过上限 3"));

        // 条目预算：maxItems=3 但 1 组 + 3 叶子 = 4 条目
        TLDynamicAgentSkillSelfTest s4 = newSkillWith(dir, "maxTasks", "2", "maxItems", "3");
        Map<String, Object> in4 = new LinkedHashMap<>();
        in4.put("task", "x");
        in4.put("tasks", Arrays.asList(group("g1", "组1",
                taskMap("t1", "a", null, "worker"), taskMap("t2", "b", null, "worker"),
                taskMap("t3", "c", null, "worker"))));
        TLMsg r4 = call(s4, "webchat_u1_19c", "webchat_u1_19c", "u1", in4);
        check("条目数超 maxItems 拒绝", !r4.parseBoolean(RESULT, true)
                && r4.getStringParam(AI_P_SKILLOUTPUT, "").contains("条目"));

        // 叶子依赖含自身所在分组 → 不能依赖自己
        Map<String, Object> selfLeaf = taskMap("t1", "读", Arrays.asList("g1"), "worker");
        Map<String, Object> in5 = new LinkedHashMap<>();
        in5.put("task", "x");
        in5.put("tasks", Arrays.asList(group("g1", "组", selfLeaf)));
        TLMsg r5 = call(s, "webchat_u1_19d", "webchat_u1_19d", "u1", in5);
        check("叶子依赖包含自己的分组 → 拒绝（不能依赖自己）",
                !r5.parseBoolean(RESULT, true)
                        && r5.getStringParam(AI_P_SKILLOUTPUT, "").contains("不能依赖自己"));

        // 叶子缺 instruction
        Map<String, Object> noInstr = new LinkedHashMap<>();
        noInstr.put("id", "t1");
        noInstr.put("title", "缺指令");
        Map<String, Object> in6 = new LinkedHashMap<>();
        in6.put("task", "x");
        in6.put("tasks", Arrays.asList(noInstr));
        TLMsg r6 = call(s, "webchat_u1_19e", "webchat_u1_19e", "u1", in6);
        check("叶子缺 instruction 拒绝", !r6.parseBoolean(RESULT, true)
                && r6.getStringParam(AI_P_SKILLOUTPUT, "").contains("缺少 instruction"));

        // 组间环：g1 依赖 g2 且 g2 依赖 g1
        Map<String, Object> gA = group("ga", "A", taskMap("t1", "a", null, "worker"));
        gA.put("deps", Arrays.asList("gb"));
        Map<String, Object> gB = group("gb", "B", taskMap("t2", "b", null, "worker"));
        gB.put("deps", Arrays.asList("ga"));
        Map<String, Object> in7 = new LinkedHashMap<>();
        in7.put("task", "x");
        in7.put("tasks", Arrays.asList(gA, gB));
        TLMsg r7 = call(s, "webchat_u1_19f", "webchat_u1_19f", "u1", in7);
        check("容器间依赖成环拒绝（含 环）", !r7.parseBoolean(RESULT, true)
                && r7.getStringParam(AI_P_SKILLOUTPUT, "").contains("环"));

        // maxDepth=1 时不允许 subtasks
        TLDynamicAgentSkillSelfTest s8 = newSkillWith(dir, "maxDepth", "1");
        Map<String, Object> in8 = new LinkedHashMap<>();
        in8.put("task", "x");
        in8.put("tasks", Arrays.asList(group("g1", "组", taskMap("t1", "a", null, "worker"))));
        TLMsg r8 = call(s8, "webchat_u1_19g", "webchat_u1_19g", "u1", in8);
        check("maxDepth=1 禁止分组（层级超过上限 1）", !r8.parseBoolean(RESULT, true)
                && r8.getStringParam(AI_P_SKILLOUTPUT, "").contains("层级超过上限 1"));
        // maxDepth=1 时扁平 tasks 正常（直传单叶子）
        Map<String, Object> in9 = new LinkedHashMap<>();
        in9.put("task", "x");
        in9.put("tasks", Arrays.asList(taskMap("t1", "做", null, "worker")));
        TLMsg r9 = call(s8, "webchat_u1_19h", "webchat_u1_19h", "u1", in9);
        check("maxDepth=1 扁平 tasks 正常执行", r9.parseBoolean(RESULT, false)
                && wfNodes(s8.workflowRequests.get(0)).size() == 1);
    }

    // ======================== 20. 递归分解深度守卫与嵌套关联 ========================

    private static void recursiveDepthGuardAndLinkage() throws Exception {
        section("20. 递归分解：深度守卫/父计划链接/nestedMaxParallel");
        Path dir = Files.createTempDirectory("dynagent-20");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        Map<String, Object> tasks = new LinkedHashMap<>();
        tasks.put("task", "嵌套子任务");
        tasks.put("tasks", Arrays.asList(taskMap("t1", "做", null, "worker")));

        // depth=1（worker 再调）：默认 maxNestedDepth=3 允许；计划 depth=1 关联父计划；workflow 深度+1=2
        TLMsg msg = new TLMsg().setParam(AI_P_SKILLINPUT, tasks)
                .setSystemParam("sessionId", "wf_g1:u1s")
                .setSystemParam("rootSessionId", "u1root")
                .setSystemParam("userId", "u1")
                .setSystemParam("roundId", "r1")
                .setSystemParam("agentName", "dynamicWorker")
                .setSystemParam(AI_P_DYNAMIC_DEPTH, "1")
                .setSystemParam(AI_P_PARENT_PLAN_ID, "parentPlan1")
                .setSystemParam(AI_P_PARENT_TASK_ID, "ptask1");
        TLMsg r = s.execute(null, msg);
        check("depth=1（<maxNestedDepth=3）允许递归分解执行", r.parseBoolean(RESULT, false));
        JsonObject pj = readPlan(dir, "u1", TLTodoSkill.sanitizeId("wf_g1:u1s", "default"));
        check("嵌套计划落盘 depth=1/parentPlanId/parentTaskId",
                pj.get("depth").getAsInt() == 1
                        && "parentPlan1".equals(pj.get("parentPlanId").getAsString())
                        && "ptask1".equals(pj.get("parentTaskId").getAsString()));
        TLMsg wf = s.workflowRequests.get(0);
        check("workflow 输入：dynamicDepth=depth+1=2、plan 元数据、parent 链接",
                "2".equals(String.valueOf(wf.getSystemParam(AI_P_DYNAMIC_DEPTH, "")))
                        && pj.get("planId").getAsString().equals(
                                String.valueOf(wf.getSystemParam(AI_P_PLAN_ID, "")))
                        && "1".equals(String.valueOf(wf.getSystemParam(AI_P_PLAN_DEPTH, "")))
                        && "parentPlan1".equals(String.valueOf(wf.getSystemParam(AI_P_PARENT_PLAN_ID, "")))
                        && "ptask1".equals(String.valueOf(wf.getSystemParam(AI_P_PARENT_TASK_ID, ""))));
        check("嵌套调用钳制 workflow 并发（maxParallel=nestedMaxParallel 默认 4）",
                String.valueOf(wf.getParam("maxParallel")).equals("4"));

        // depth=2 在 maxNestedDepth=2 时拒绝
        TLDynamicAgentSkillSelfTest s2 = newSkillWith(dir, "maxNestedDepth", "2");
        TLMsg deepMsg = new TLMsg().setParam(AI_P_SKILLINPUT, tasks)
                .setSystemParam("sessionId", "wf_deep:s")
                .setSystemParam("rootSessionId", "root2")
                .setSystemParam("userId", "u2")
                .setSystemParam("roundId", "r1")
                .setSystemParam(AI_P_DYNAMIC_DEPTH, "2");
        TLMsg rDeep = s2.execute(null, deepMsg);
        check("depth=2 >= maxNestedDepth=2 → 拒绝（dynamic_depth_exceeded，不调工作流不落盘）",
                !rDeep.parseBoolean(RESULT, true)
                        && "dynamic_depth_exceeded".equals(rDeep.getStringParam(AI_P_ERRORCODE, ""))
                        && rDeep.getStringParam(AI_P_SKILLOUTPUT, "").contains("嵌套深度超限")
                        && s2.workflowRequests.isEmpty()
                        && !Files.exists(dir.resolve("u2").resolve("tasks").resolve(
                                TLTodoSkill.sanitizeId("wf_deep:s", "default") + ".json")));

        // maxNestedDepth=1（等同龙小智 1 级）：depth=1 拒绝
        TLDynamicAgentSkillSelfTest s3 = newSkillWith(dir, "maxNestedDepth", "1");
        TLMsg r3 = s3.execute(null, msg);
        check("maxNestedDepth=1 时 worker(depth=1) 被拒（只允许主控 depth=0）",
                !r3.parseBoolean(RESULT, true)
                        && "dynamic_depth_exceeded".equals(r3.getStringParam(AI_P_ERRORCODE, "")));
        TLMsg rTop = s3.execute(null, new TLMsg().setParam(AI_P_SKILLINPUT, tasks)
                .setSystemParam("sessionId", "webchat_u3_top")
                .setSystemParam("rootSessionId", "webchat_u3_top")
                .setSystemParam("userId", "u3")
                .setSystemParam("roundId", "r1"));
        check("maxNestedDepth=1 时主控(depth=0) 正常执行", rTop.parseBoolean(RESULT, false));

        // 顶层（无 dynamicDepth）默认允许；workflow 深度=1；不设 maxParallel 覆盖
        TLMsg wfTop = s3.workflowRequests.get(s3.workflowRequests.size() - 1);
        check("顶层 workflow dynamicDepth=1 且不钳制 maxParallel（用配置 8）",
                "1".equals(String.valueOf(wfTop.getSystemParam(AI_P_DYNAMIC_DEPTH, "")))
                        && wfTop.getParam("maxParallel") == null);

        // maxNestedDepth=0 钳到 1：顶层允许、depth=1 拒
        TLDynamicAgentSkillSelfTest s4 = newSkillWith(dir, "maxNestedDepth", "0");
        TLMsg r4 = s4.execute(null, new TLMsg().setParam(AI_P_SKILLINPUT, tasks)
                .setSystemParam("sessionId", "webchat_u4_top")
                .setSystemParam("rootSessionId", "webchat_u4_top")
                .setSystemParam("userId", "u4")
                .setSystemParam("roundId", "r1"));
        check("maxNestedDepth=0 钳制为 1（顶层仍可执行）", r4.parseBoolean(RESULT, false));
    }

    // ======================== 21. 按 maxDepth 展开的 schema ========================

    @SuppressWarnings("unchecked")
    private static void schemaDepthBounded() throws Exception {
        section("21. tasks 参数 schema 按 maxDepth 逐层展开且有界");
        Path dir = Files.createTempDirectory("dynagent-21");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);   // maxDepth 默认 3
        java.lang.reflect.Method m = TLDynamicAgentSkill.class.getDeclaredMethod("buildTasksParamSchema");
        m.setAccessible(true);
        Map<String, Object> schema = (Map<String, Object>) m.invoke(s);
        Map<String, Object> item1 = (Map<String, Object>) schema.get("items");
        Map<String, Object> props1 = (Map<String, Object>) item1.get("properties");
        Map<String, Object> sub1 = (Map<String, Object>) props1.get("subtasks");
        Map<String, Object> item2 = sub1 != null ? (Map<String, Object>) sub1.get("items") : null;
        Map<String, Object> props2 = item2 != null ? (Map<String, Object>) item2.get("properties") : null;
        Map<String, Object> sub2 = props2 != null ? (Map<String, Object>) props2.get("subtasks") : null;
        Map<String, Object> item3 = sub2 != null ? (Map<String, Object>) sub2.get("items") : null;
        Map<String, Object> props3 = item3 != null ? (Map<String, Object>) item3.get("properties") : null;
        check("默认 maxDepth=3：1/2 级有 subtasks，第 3 级不再带 subtasks（有界无递归）",
                sub1 != null && sub2 != null && props3 != null && !props3.containsKey("subtasks"));
        check("1 级 description 含自适应层级/预算规则",
                String.valueOf(schema.get("description")).contains("自适应层级")
                        && String.valueOf(schema.get("description")).contains("16"));   // maxItems=8*2

        TLDynamicAgentSkillSelfTest s2 = newSkillWith(dir, "maxDepth", "1");
        Map<String, Object> schema2 = (Map<String, Object>) m.invoke(s2);
        Map<String, Object> i1 = (Map<String, Object>) schema2.get("items");
        Map<String, Object> p1 = (Map<String, Object>) i1.get("properties");
        check("maxDepth=1：顶层 item 无 subtasks 属性", !p1.containsKey("subtasks"));
    }

    // ======================== 22. v1 迁移与加载校验 ========================

    private static void v1PlanMigrationAndValidation() throws Exception {
        section("22. v1 计划自动迁移 + 加载结构校验（父存在/父子环/不受当前预算限制）");
        Path dir = Files.createTempDirectory("dynagent-22");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        // v1 计划（无 schemaVersion/parentId）resume：迁移为 v2 并正常运行 pending 叶子
        Path tasksDir = dir.resolve("u1").resolve("tasks");
        Files.createDirectories(tasksDir);
        String v1 = "{\"schemaVersion\":1,\"planId\":\"dpv1\",\"goal\":\"旧计划\",\"status\":\"active\","
                + "\"revision\":2,\"sessionId\":\"webchat_u1_22\",\"rootSessionId\":\"webchat_u1_22\","
                + "\"userId\":\"u1\",\"tasks\":["
                + "{\"id\":\"t1\",\"title\":\"旧一\",\"instruction\":\"做一\",\"deps\":[],\"agent\":\"worker\","
                + "\"status\":\"done\",\"result\":\"R1\",\"error\":\"\"},"
                + "{\"id\":\"t2\",\"title\":\"旧二\",\"instruction\":\"做二\",\"deps\":[\"t1\"],\"agent\":\"worker\","
                + "\"status\":\"pending\",\"result\":\"\",\"error\":\"\"}]}";
        Files.write(tasksDir.resolve("webchat_u1_22.json"), v1.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> resumeIn = new LinkedHashMap<>();
        resumeIn.put("resume", true);
        TLMsg r = call(s, "webchat_u1_22", "webchat_u1_22", "u1", resumeIn);
        check("v1 计划 resume 成功且只跑 pending 叶子 t2", r.parseBoolean(RESULT, false)
                && wfNodes(s.workflowRequests.get(0)).size() == 1
                && keyOf(wfNodes(s.workflowRequests.get(0)), "t2") != null);
        JsonObject migrated = readPlan(dir, "u1", "webchat_u1_22");
        check("加载后迁移 schemaVersion=2 且 parentId 为空",
                migrated.get("schemaVersion").getAsInt() == 2
                        && "".equals(parentIdOf(migrated, "t1")) && "".equals(parentIdOf(migrated, "t2")));
        check("旧计划叶子依赖保留（t2 仍依赖 t1）", taskDepsOf(migrated, "t2").contains("t1"));

        // 损坏 parentId（父不存在）
        String badParent = v1.replace("\"schemaVersion\":1", "\"schemaVersion\":2")
                .replace("\"id\":\"t2\",\"title\":\"旧二\"", "\"id\":\"t2\",\"parentId\":\"nope\",\"title\":\"旧二\"")
                .replace("webchat_u1_22", "webchat_u1_22b");
        Files.write(tasksDir.resolve("webchat_u1_22b.json"), badParent.getBytes(StandardCharsets.UTF_8));
        TLMsg rb = call(s, "webchat_u1_22b", "webchat_u1_22b", "u1", resumeIn);
        check("损坏 parentId（父不存在）→ resume 拒绝并报父任务不存在",
                !rb.parseBoolean(RESULT, true)
                        && rb.getStringParam(AI_P_SKILLOUTPUT, "").contains("父任务不存在"));

        // 父子环
        String cycle = "{\"schemaVersion\":2,\"planId\":\"dpc\",\"goal\":\"g\",\"status\":\"active\","
                + "\"revision\":1,\"sessionId\":\"webchat_u1_22c\",\"rootSessionId\":\"webchat_u1_22c\","
                + "\"userId\":\"u1\",\"tasks\":["
                + "{\"id\":\"t1\",\"parentId\":\"t2\",\"title\":\"a\",\"instruction\":\"a\",\"deps\":[],\"agent\":\"worker\",\"status\":\"pending\"},"
                + "{\"id\":\"t2\",\"parentId\":\"t1\",\"title\":\"b\",\"instruction\":\"b\",\"deps\":[],\"agent\":\"worker\",\"status\":\"pending\"}]}";
        Files.write(tasksDir.resolve("webchat_u1_22c.json"), cycle.getBytes(StandardCharsets.UTF_8));
        TLMsg rc = call(s, "webchat_u1_22c", "webchat_u1_22c", "u1", resumeIn);
        check("父子关系成环 → resume 拒绝", !rc.parseBoolean(RESULT, true)
                && rc.getStringParam(AI_P_SKILLOUTPUT, "").contains("父子关系存在环"));

        // 旧计划不受当前 maxDepth=1 限制（3 级树照常加载续跑）
        TLDynamicAgentSkillSelfTest sLimit = newSkillWith(dir, "maxDepth", "1", "maxTasks", "1");
        String deepPlan = "{\"schemaVersion\":2,\"planId\":\"dpd\",\"goal\":\"g\",\"status\":\"active\","
                + "\"revision\":1,\"sessionId\":\"webchat_u1_22d\",\"rootSessionId\":\"webchat_u1_22d\","
                + "\"userId\":\"u1\",\"tasks\":["
                + "{\"id\":\"g1\",\"parentId\":\"\",\"title\":\"组\",\"instruction\":\"\",\"deps\":[],\"agent\":\"worker\",\"status\":\"pending\"},"
                + "{\"id\":\"g2\",\"parentId\":\"g1\",\"title\":\"子组\",\"instruction\":\"\",\"deps\":[],\"agent\":\"worker\",\"status\":\"pending\"},"
                + "{\"id\":\"t1\",\"parentId\":\"g2\",\"title\":\"叶\",\"instruction\":\"做\",\"deps\":[],\"agent\":\"worker\",\"status\":\"pending\"}]}";
        Files.write(tasksDir.resolve("webchat_u1_22d.json"), deepPlan.getBytes(StandardCharsets.UTF_8));
        TLMsg rd = call(sLimit, "webchat_u1_22d", "webchat_u1_22d", "u1", resumeIn);
        check("旧嵌套计划不受当前 maxDepth=1/maxTasks=1 限制（照常续跑叶子）",
                rd.parseBoolean(RESULT, false)
                        && sLimit.workflowRequests.size() >= 1
                        && wfNodes(sLimit.workflowRequests.get(0)).size() == 1);
    }

    // ======================== 23. fromTodo：按现有 todo 清单执行 ========================

    private static void fromTodoMode() throws Exception {
        section("23. fromTodo：直接按当前会话未完成 todo 清单执行");
        Path dir = Files.createTempDirectory("dynagent-23");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        Path tasksDir = dir.resolve("u1").resolve("tasks");
        Files.createDirectories(tasksDir);
        String todoMd = "任务清单（3 项：1 完成 / 1 进行中 / 1 待执行）：\n"
                + "- [x] 已完成事项\n- [~] 进行中事项\n- [ ] 待执行事项\n";
        Files.write(tasksDir.resolve("webchat_u1_23.md"), todoMd.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("fromTodo", true);
        TLMsg r = call(s, "webchat_u1_23", "webchat_u1_23", "u1", in);
        check("fromTodo 成功：未完成 2 条生成 2 个节点（不含已完成项）",
                r.parseBoolean(RESULT, false) && wfNodes(s.workflowRequests.get(0)).size() == 2);
        Map<String, Map<String, String>> nodes = wfNodes(s.workflowRequests.get(0));
        boolean hasRun = false, hasPend = false, hasDone = false;
        for (String k : nodes.keySet()) {
            String task = nodes.get(k).get("task");
            if (task.contains("进行中事项")) hasRun = true;
            if (task.contains("待执行事项")) hasPend = true;
            if (task.contains("已完成事项")) hasDone = true;
        }
        check("fromTodo 节点 task=清单条目文本（含进行中/待执行，不含已完成）",
                hasRun && hasPend && !hasDone);
        JsonObject pj = readPlan(dir, "u1", "webchat_u1_23");
        check("fromTodo 计划落盘：goal=执行当前 todo 清单 + 2 个叶子",
                "执行当前 todo 清单".equals(pj.get("goal").getAsString())
                        && pj.getAsJsonArray("tasks").size() == 2);
        check("fromTodo 计划已回写完成", "done".equals(pj.get("status").getAsString()));

        // 无 todo 清单 → 明确失败
        Map<String, Object> in2 = new LinkedHashMap<>();
        in2.put("fromTodo", true);
        TLMsg r2 = call(s, "webchat_u1_23b", "webchat_u1_23b", "u1", in2);
        check("fromTodo 无清单 → 明确失败（不调工作流）",
                !r2.parseBoolean(RESULT, true)
                        && r2.getStringParam(AI_P_SKILLOUTPUT, "").contains("没有未完成的 todo 清单")
                        && s.workflowRequests.size() == 1);

        // tasks 优先于 fromTodo
        Map<String, Object> in3 = new LinkedHashMap<>();
        in3.put("fromTodo", true);
        in3.put("task", "显式任务");
        in3.put("tasks", Arrays.asList(taskMap("x1", "显式拆解", null, "worker")));
        TLMsg r3 = call(s, "webchat_u1_23", "webchat_u1_23", "u1", in3);
        check("tasks 存在时优先用 tasks（忽略 fromTodo）", r3.parseBoolean(RESULT, false)
                && wfNodes(s.workflowRequests.get(1)).size() == 1
                && keyOf(wfNodes(s.workflowRequests.get(1)), "x1") != null);
    }

    // ======================== 工具 ========================

    /** 每节点迭代预算覆盖 nodeMaxToolCallIterations：>0 写进节点 attrs（runAgentNode 透传 → TLAiAgent 按请求覆盖）；默认不写。 */
    private static void nodeMaxIterationsAttr() throws Exception {
        section("每节点迭代预算覆盖 nodeMaxToolCallIterations");
        Path dir = Files.createTempDirectory("dynagent-nodeiter");
        TLDynamicAgentSkillSelfTest s = newSkillWith(dir, "nodeMaxToolCallIterations", "50");
        s.llmScript.add(threeTasksJson());
        TLMsg r = call(s, "biz:webchat_u1_iter", "webchat_u1_iter", "u1", taskInput("检查 foo.java 代码"));
        check("覆盖：RESULT=true", r.parseBoolean(RESULT, false));
        Map<String, Map<String, String>> nodes = wfNodes(s.workflowRequests.get(0));
        boolean all50 = !nodes.isEmpty();
        for (Map<String, String> attrs : nodes.values())
            if (!"50".equals(attrs.get("maxToolCallIterations"))) all50 = false;
        check("覆盖：节点 attrs maxToolCallIterations=50", all50);

        TLDynamicAgentSkillSelfTest s2 = newSkill(dir);
        s2.llmScript.add(threeTasksJson());
        call(s2, "biz:webchat_u1_iter2", "webchat_u1_iter2", "u1", taskInput("检查 foo.java 代码"));
        Map<String, Map<String, String>> nodes2 = wfNodes(s2.workflowRequests.get(0));
        boolean none = !nodes2.isEmpty();
        for (Map<String, String> attrs : nodes2.values())
            if (attrs.get("maxToolCallIterations") != null) none = false;
        check("默认：不写 maxToolCallIterations（沿用目标 agent 配置）", none);
    }

    /** resume+retryFailed：只把失败（及因依赖失败被跳过的）任务重置为待执行重跑，done 保留不重跑。 */
    private static void retryFailedReset() throws Exception {
        section("resume+retryFailed：失败/跳过任务重跑、done 保留不重跑");
        Path dir = Files.createTempDirectory("dynagent-retryfailed");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        s.llmScript.add(twoTasksJson());
        s.workflowHandler = wf -> {
            Map<String, Map<String, String>> nodes = wfNodes(wf);
            String k1 = keyOf(nodes, "t1"), k2 = keyOf(nodes, "t2");
            Map<String, String> st = new LinkedHashMap<>();
            st.put(k1, "DONE");
            st.put(k2, "FAILED:fail");
            Map<String, TLMsg> outs = new LinkedHashMap<>();
            outs.put(k1, new TLMsg().setParam("aiResponse", "t1-ok"));
            outs.put(k2, new TLMsg().setParam("aiResponse", "t2-fail"));
            return new TLMsg().setParam(RESULT, false).setParam("nodeStatus", st).setParam("nodeOutputs", outs);
        };
        TLMsg r1 = call(s, "webchat_u1_retry", "webchat_u1_retry", "u1", taskInput("读 a.txt 并总结"));
        check("首轮：t1 done / t2 failed", r1.getStringParam(AI_P_SKILLOUTPUT, "").contains("完成 1")
                && "done".equals(taskStatus(readPlan(dir, "u1", "webchat_u1_retry"), "t1"))
                && "failed".equals(taskStatus(readPlan(dir, "u1", "webchat_u1_retry"), "t2")));

        // resume 不带 retryFailed：没有 pending → 不调工作流（失败任务不重试）
        Map<String, Object> plain = new LinkedHashMap<>();
        plain.put("resume", true);
        TLMsg rp = call(s, "webchat_u1_retry", "webchat_u1_retry", "u1", plain);
        check("resume 不带 retryFailed：无待执行不重跑",
                rp.getStringParam(AI_P_SKILLOUTPUT, "").contains("没有待执行的任务")
                        && s.workflowRequests.size() == 1);

        // resume+retryFailed：t2 重置 pending 重跑，t1(done) 不重跑
        s.workflowHandler = null;
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("resume", true);
        in.put("retryFailed", true);
        TLMsg r2 = call(s, "webchat_u1_retry", "webchat_u1_retry", "u1", in);
        check("retryFailed：RESULT=true", r2.parseBoolean(RESULT, false));
        check("retryFailed：第二次调工作流", s.workflowRequests.size() == 2);
        Map<String, Map<String, String>> nodes2 = wfNodes(s.workflowRequests.get(1));
        check("retryFailed：只重跑 t2（t1 已完成不再建节点）",
                nodes2.size() == 1 && keyOf(nodes2, "t2") != null && keyOf(nodes2, "t1") == null);
        JsonObject pj = readPlan(dir, "u1", "webchat_u1_retry");
        check("retryFailed：t1/t2 均 done、计划 done", "done".equals(taskStatus(pj, "t1"))
                && "done".equals(taskStatus(pj, "t2")) && "done".equals(pj.get("status").getAsString()));

        // retryFailed 不带 resume：明确失败、不执行
        TLDynamicAgentSkillSelfTest s2 = newSkill(dir);
        Map<String, Object> bad = new LinkedHashMap<>();
        bad.put("retryFailed", true);
        TLMsg rb = call(s2, "webchat_u1_retry2", "webchat_u1_retry2", "u1", bad);
        check("retryFailed 不带 resume：明确失败且不调工作流",
                !rb.parseBoolean(RESULT, true)
                        && rb.getStringParam(AI_P_SKILLOUTPUT, "").contains("resume=true")
                        && s2.workflowRequests.isEmpty());
    }

    /** 单叶规模校验：instruction 标注行数/文件数超上限 → 拒绝且不落盘不执行；行段切分/关闭校验正常。 */
    private static void leafScopeValidation() throws Exception {
        section("单叶规模校验（行数/文件数超上限 → 拒绝并要求重拆；行段切分不误伤）");
        Path dir1 = Files.createTempDirectory("dynagent-scope-1");
        TLDynamicAgentSkillSelfTest s1 = newSkill(dir1);
        Map<String, Object> in1 = new LinkedHashMap<>();
        in1.put("task", "审计");
        in1.put("tasks", Arrays.asList(
                taskMap("t1", "审计 A.java（4206 行）只读不改，报告写入 report.md", null, "worker")));
        TLMsg r1 = call(s1, "webchat_u1_scope1", "webchat_u1_scope1", "u1", in1);
        String out1 = r1.getStringParam(AI_P_SKILLOUTPUT, "");
        check("超行数上限：RESULT=false 且指明范围超限/行数",
                !r1.parseBoolean(RESULT, true) && out1.contains("范围超限")
                        && out1.contains("4206") && out1.contains("3000"));
        check("超行数上限：不调 LLM/工作流、不落盘",
                s1.llmRequests.isEmpty() && s1.workflowRequests.isEmpty()
                        && !Files.exists(dir1.resolve("u1").resolve("tasks").resolve("webchat_u1_scope1.json")));

        Path dir2 = Files.createTempDirectory("dynagent-scope-2");
        TLDynamicAgentSkillSelfTest s2 = newSkill(dir2);
        StringBuilder many = new StringBuilder("审计以下文件：");
        for (int i = 1; i <= 17; i++) many.append("TLFile").append(i).append(" 50、");
        Map<String, Object> in2 = new LinkedHashMap<>();
        in2.put("task", "审计");
        in2.put("tasks", Arrays.asList(taskMap("t1", many.toString(), null, "worker")));
        TLMsg r2 = call(s2, "webchat_u1_scope2", "webchat_u1_scope2", "u1", in2);
        String out2 = r2.getStringParam(AI_P_SKILLOUTPUT, "");
        check("超文件数上限：17 个文件条目（行数未超）→ 拒绝并指明文件数",
                !r2.parseBoolean(RESULT, true) && out2.contains("范围超限")
                        && out2.contains("17 个文件") && out2.contains("16 个"));

        Path dir3 = Files.createTempDirectory("dynagent-scope-3");
        TLDynamicAgentSkillSelfTest s3 = newSkill(dir3);
        Map<String, Object> in3 = new LinkedHashMap<>();
        in3.put("task", "审计");
        in3.put("tasks", Arrays.asList(
                taskMap("t1", "审计 TLAiAgent.java（5590 行）前半：第 1-2800 行。只读不改。报告写入 D:/tmp/a.md", null, "worker")));
        TLMsg r3 = call(s3, "webchat_u1_scope3", "webchat_u1_scope3", "u1", in3);
        check("行段切分不误伤：前半第 1-2800 行（2800≤3000）通过并执行",
                r3.parseBoolean(RESULT, false) && s3.workflowRequests.size() == 1
                        && s3.llmRequests.isEmpty());

        Path dir4 = Files.createTempDirectory("dynagent-scope-4");
        TLDynamicAgentSkillSelfTest s4 = newSkillWith(dir4, "maxLeafLines", "0", "maxLeafFiles", "0");
        Map<String, Object> in4 = new LinkedHashMap<>();
        in4.put("task", "审计");
        in4.put("tasks", Arrays.asList(
                taskMap("t1", "审计 A.java（4206 行）只读不改", null, "worker")));
        TLMsg r4 = call(s4, "webchat_u1_scope4", "webchat_u1_scope4", "u1", in4);
        check("maxLeafLines=0/maxLeafFiles=0 关闭校验：4206 行通过", r4.parseBoolean(RESULT, false));

        Path dir5 = Files.createTempDirectory("dynagent-scope-5");
        TLDynamicAgentSkillSelfTest s5 = newSkillWith(dir5, "maxLeafLines", "500");
        Map<String, Object> in5 = new LinkedHashMap<>();
        in5.put("task", "审计");
        in5.put("tasks", Arrays.asList(taskMap("t1", "审计 B.java（600 行）", null, "worker")));
        TLMsg r5 = call(s5, "webchat_u1_scope5", "webchat_u1_scope5", "u1", in5);
        check("maxLeafLines 参数可调：500 时 600 行被拒",
                !r5.parseBoolean(RESULT, true)
                        && r5.getStringParam(AI_P_SKILLOUTPUT, "").contains("范围超限"));
    }

    /** 同会话新建计划覆盖旧计划前归档（{sid}.{oldPlanId}.json/.md）。 */
    private static void planArchiveOnOverwrite() throws Exception {
        section("计划覆盖保护：新 task 覆盖旧计划前归档旧计划文件");
        Path dir = Files.createTempDirectory("dynagent-archive");
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        Map<String, Object> in1 = new LinkedHashMap<>();
        in1.put("task", "第一次");
        in1.put("tasks", Arrays.asList(taskMap("t1", "做一", null, "worker")));
        TLMsg r1 = call(s, "webchat_u1_arch", "webchat_u1_arch", "u1", in1);
        check("第一次计划执行成功", r1.parseBoolean(RESULT, false));
        String planId1 = readPlan(dir, "u1", "webchat_u1_arch").get("planId").getAsString();
        Map<String, Object> in2 = new LinkedHashMap<>();
        in2.put("task", "第二次");
        in2.put("tasks", Arrays.asList(taskMap("t1", "做二", null, "worker")));
        TLMsg r2 = call(s, "webchat_u1_arch", "webchat_u1_arch", "u1", in2);
        check("第二次计划执行成功", r2.parseBoolean(RESULT, false));
        JsonObject cur = readPlan(dir, "u1", "webchat_u1_arch");
        String planId2 = cur.get("planId").getAsString();
        Path aj = dir.resolve("u1").resolve("tasks").resolve("webchat_u1_arch." + planId1 + ".json");
        Path am = dir.resolve("u1").resolve("tasks").resolve("webchat_u1_arch." + planId1 + ".md");
        check("新计划覆盖后旧计划已归档（新 planId 不同 + 旧 json/md 存在）",
                !planId1.equals(planId2) && Files.exists(aj) && Files.exists(am));
        JsonObject old = JsonParser.parseString(
                new String(Files.readAllBytes(aj), StandardCharsets.UTF_8)).getAsJsonObject();
        check("归档内容是旧计划（goal=第一次、planId 一致）",
                "第一次".equals(old.get("goal").getAsString())
                        && planId1.equals(old.get("planId").getAsString()));
    }

    /** 失败但已有部分报告 → 回写路径/大小；retryFailed 重跑时自动附加续写提示。 */
    private static void partialOutputAndRetryHint() throws Exception {
        section("部分产出回写 + retryFailed 自动续写提示");
        Path dir = Files.createTempDirectory("dynagent-partial");
        Path report = dir.resolve("partial_report.md");
        Files.write(report, "# 部分报告\n已确认发现\n".getBytes(StandardCharsets.UTF_8));
        String reportPath = report.toAbsolutePath().toString().replace('\\', '/');
        TLDynamicAgentSkillSelfTest s = newSkill(dir);
        s.workflowHandler = wf -> {
            Map<String, Map<String, String>> nodes = wfNodes(wf);
            String k1 = keyOf(nodes, "t1");
            Map<String, String> st = new LinkedHashMap<>();
            st.put(k1, "DONE");
            Map<String, TLMsg> outs = new LinkedHashMap<>();
            TLMsg out = new TLMsg().setParam("aiResponse", "（已达最大迭代次数 80，可能未完成）");
            Map<String, Object> env = new LinkedHashMap<>();
            env.put("status", "partial");
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("code", "max_iterations");
            err.put("message", "（已达最大迭代次数 80，可能未完成）");
            env.put("error", err);
            out.setParam("agentResult", env);
            outs.put(k1, out);
            return new TLMsg().setParam(RESULT, false).setParam("nodeStatus", st).setParam("nodeOutputs", outs);
        };
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("task", "审计并写报告");
        in.put("tasks", Arrays.asList(
                taskMap("t1", "审计 A.java（100 行），报告写入 " + reportPath, null, "worker")));
        TLMsg r1 = call(s, "webchat_u1_partial", "webchat_u1_partial", "u1", in);
        JsonObject pj = readPlan(dir, "u1", "webchat_u1_partial");
        String err1 = taskString(pj, "t1", "error");
        String res1 = taskString(pj, "t1", "result");
        check("失败任务仍有部分报告：error 标注部分报告路径/大小",
                "failed".equals(taskStatus(pj, "t1")) && err1.contains("已有部分报告文件")
                        && err1.contains("partial_report.md") && err1.contains("字节"));
        check("部分产出写入 result（[部分产出] + 路径）",
                res1.contains("[部分产出]") && res1.contains("partial_report.md"));
        check("输出文本含 retryFailed 重试提示",
                r1.getStringParam(AI_P_SKILLOUTPUT, "").contains("retryFailed=true"));

        s.workflowHandler = null;
        Map<String, Object> in2 = new LinkedHashMap<>();
        in2.put("resume", true);
        in2.put("retryFailed", true);
        TLMsg r2 = call(s, "webchat_u1_partial", "webchat_u1_partial", "u1", in2);
        check("retryFailed：RESULT=true", r2.parseBoolean(RESULT, false));
        Map<String, Map<String, String>> nodes2 = wfNodes(s.workflowRequests.get(1));
        String task2 = nodes2.get(keyOf(nodes2, "t1")).get("task");
        check("retryFailed：重试任务 task 自动附加【续写提示】与已有报告路径",
                task2.contains("【续写提示】") && task2.contains("partial_report.md")
                        && task2.contains("file_operation read"));
    }

    private static TLDynamicAgentSkillSelfTest newSkill(Path dir) {
        return newSkillWith(dir);
    }

    private static TLDynamicAgentSkillSelfTest newSkillWith(Path dir, String... kv) {
        TLDynamicAgentSkillSelfTest s = new TLDynamicAgentSkillSelfTest();
        s.params = new HashMap<>();
        s.params.put("dataDir", dir.toString());
        s.params.put("providerAgent", "aiagent_master");
        s.params.put("workflowModule", "fakeWorkflow");
        s.params.put("maxTasks", "8");
        s.params.put("nodeTimeoutMs", "600000");
        s.params.put("agentCatalog", "worker|aiagent|dynamicWorker_config.xml|通用执行助手;"
                + "file|aiagent|fileAgent_config.xml|文件操作专家;"
                + "code|aiagent|codeAgent_config.xml|代码执行");
        for (int i = 0; i + 1 < kv.length; i += 2) s.params.put(kv[i], kv[i + 1]);
        s.setModuleParams();
        return s;
    }

    private static Map<String, Object> taskInput(String task) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("task", task);
        return input;
    }

    private static TLMsg call(TLDynamicAgentSkillSelfTest s, String sid, String root, String uid,
                              Map<String, Object> input) {
        TLMsg msg = new TLMsg().setParam(AI_P_SKILLINPUT, input)
                .setSystemParam("sessionId", sid)
                .setSystemParam("rootSessionId", root)
                .setSystemParam("userId", uid)
                .setSystemParam("roundId", "r1")
                .setSystemParam("agentName", "aiagent_master");
        return s.execute(null, msg);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, String>> wfNodes(TLMsg wf) {
        Object n = wf.getParam("nodes");
        return n instanceof Map ? (Map<String, Map<String, String>>) n : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, String>> wfEdges(TLMsg wf) {
        Object e = wf.getParam("edges");
        return e instanceof List ? (List<Map<String, String>>) e : new ArrayList<>();
    }

    private static String keyOf(Map<String, Map<String, String>> nodes, String taskId) {
        for (String k : nodes.keySet()) if (k.endsWith("_" + taskId)) return k;
        return null;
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
                    out.setParam("files", new ArrayList<>(Arrays.asList("workspace/u1/t1.txt")));
                if ("t2".equals(tid))
                    out.setParam("deletedFiles", new ArrayList<>(Arrays.asList("workspace/u1/old.txt")));
                outputs.put(nid, out);
            }
        }
        return new TLMsg().setParam(RESULT, true)
                .setParam("nodeStatus", status).setParam("nodeOutputs", outputs);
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

    private static String twoTasksJson() {
        return "{\"tasks\":["
                + "{\"id\":\"t1\",\"title\":\"读文件\",\"instruction\":\"读取 a.txt\",\"deps\":[],\"agent\":\"worker\"},"
                + "{\"id\":\"t2\",\"title\":\"总结\",\"instruction\":\"总结上游内容\",\"deps\":[\"t1\"],\"agent\":\"worker\"}"
                + "]}";
    }

    private static String threeTasksJson() {
        return "{\"tasks\":["
                + "{\"id\":\"t1\",\"title\":\"读取代码\",\"instruction\":\"读取 workspace/foo.java 的前 200 行并概述结构\",\"deps\":[],\"agent\":\"file\"},"
                + "{\"id\":\"t2\",\"title\":\"安全检查\",\"instruction\":\"检查 foo.java 是否存在 SQL 注入与路径穿越风险，列出问题清单\",\"deps\":[],\"agent\":\"worker\"},"
                + "{\"id\":\"t3\",\"title\":\"汇总报告\",\"instruction\":\"基于上游两个结果写一份中文审查报告\",\"deps\":[\"t1\",\"t2\"],\"agent\":\"worker\"}"
                + "]}";
    }

    private static void section(String title) {
        System.out.println("\n== " + title);
    }

    private static void check(String name, boolean cond) {
        if (cond) {
            passed++;
            System.out.println("  [PASS] " + name);
        } else {
            failed++;
            System.out.println("  [FAIL] " + name);
        }
    }
}
