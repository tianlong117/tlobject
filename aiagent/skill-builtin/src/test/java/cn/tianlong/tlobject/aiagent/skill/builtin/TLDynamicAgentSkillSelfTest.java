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

    // ======================== 工具 ========================

    private static TLDynamicAgentSkillSelfTest newSkill(Path dir) {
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
