package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.aiagent.TLConversationHistory;
import cn.tianlong.tlobject.aiagent.TLFunctionDefinition;
import cn.tianlong.tlobject.aiagent.TLMockProvider;
import cn.tianlong.tlobject.aiagent.TLPersonalAsset;
import cn.tianlong.tlobject.aiagent.TLUserToolService;
import cn.tianlong.tlobject.aiagent.workflow.TLAgentWorkflow;
import cn.tianlong.tlobject.aiagent.workflow.TLWorkflowEngine;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 集成自测（runnable main）：真实 TLAgentWorkflow 动态图 + 动态节点 sameClassAs/configfile/task
 * 参数 + 真实 TLAiAgent 节点（TLMockProvider 驱动）——验证 dynamic_agent 工具所依赖的接缝：
 * doWorkflow 消息传 nodes/edges、sameClassAs="aiagent" + configfile 建节点模块、节点 task 前缀
 * 生效（TLAiAgent 前置到 userMessage）、源节点收到工作流初始输入、节点独立派生会话 id、
 * 节点结果按 aiResponse 回传。
 */
public class DynamicAgentWorkflowIntegrationSelfTest implements TLAiAgentParamString {

    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("dyn-wf-it-");
        writeConfigs(dir);
        String configDir = dir.toAbsolutePath().toString() + File.separator;
        TLObjectFactory factory = new TLObjectFactory("dynWfItFactory",
                configDir + "moduleFactory_config.xml", configDir);
        factory.startFactory(null, null);
        TLMockProvider mock = (TLMockProvider) factory.getModule("mockProvider");
        check("mockProvider 可用", mock != null);
        if (mock != null) {
            mock.enqueueResponse(new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "结果A"));
            mock.enqueueResponse(new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "结果B"));
        }

        TLBaseModule wf = (TLBaseModule) factory.getModule("workflow");
        check("workflow 模块创建", wf != null);

        Map<String, Map<String, String>> nodes = new LinkedHashMap<>();
        nodes.put("n1", workerNode("子任务甲：只回复结果A", "甲"));
        nodes.put("n2", workerNode("子任务乙：只回复结果B", "乙"));
        List<Map<String, String>> edges = new ArrayList<>();

        TLMsg msg = wf.createMsg().setAction(WORKFLOW_EXECUTE)
                .setParam("userMessage", "原始任务：测试动态节点")
                .setParam("nodes", nodes).setParam("edges", edges)
                .setSystemParam(AI_P_SESSIONID, "it_sid")
                .setSystemParam("rootSessionId", "it_sid")
                .setSystemParam("userId", "it_u")
                .setSystemParam(AI_P_ROUNDID, "r_it");
        TLMsg ret = factory.putMsg(wf, msg);
        check("doWorkflow 返回非空", ret != null);
        boolean ok = ret != null && ret.parseBoolean(RESULT, false);
        Map<?, ?> nodeStatus = ret != null && ret.getParam("nodeStatus") instanceof Map
                ? (Map<?, ?>) ret.getParam("nodeStatus") : null;
        Map<?, ?> nodeOutputs = ret != null && ret.getParam("nodeOutputs") instanceof Map
                ? (Map<?, ?>) ret.getParam("nodeOutputs") : null;
        check("两个动态 agent 节点均 DONE", ok && nodeStatus != null
                && "DONE".equals(nodeStatus.get("n1")) && "DONE".equals(nodeStatus.get("n2")));
        Object o1 = nodeOutputs != null ? nodeOutputs.get("n1") : null;
        Object o2 = nodeOutputs != null ? nodeOutputs.get("n2") : null;
        check("节点输出非空 aiResponse", o1 instanceof TLMsg && o2 instanceof TLMsg
                && !((TLMsg) o1).getStringParam(AI_P_RESPONSE, "").isEmpty()
                && !((TLMsg) o2).getStringParam(AI_P_RESPONSE, "").isEmpty());

        List<TLMsg> reqs = mock != null ? mock.getCompletionRequests() : null;
        check("mockProvider 收到 2 次 LLM 请求", reqs != null && reqs.size() >= 2);
        boolean sawA = false, sawB = false, sidOk = false;
        if (reqs != null) {
            for (TLMsg req : reqs) {
                Object histObj = req.getParam(AI_P_MESSAGEHISTORY);
                StringBuilder all = new StringBuilder();
                if (histObj instanceof List) {
                    for (Object o : (List<?>) histObj) {
                        if (o instanceof TLConversationHistory)
                            all.append(((TLConversationHistory) o).getContent()).append('\n');
                    }
                }
                String s = all.toString();
                if (s.contains("子任务甲") && s.contains("原始任务：测试动态节点")) sawA = true;
                if (s.contains("子任务乙") && s.contains("原始任务：测试动态节点")) sawB = true;
                String sid = req.getStringParam(AI_P_SESSIONID, "");
                if (sid.startsWith("workflow_n1:it_sid") || sid.startsWith("workflow_n2:it_sid")) sidOk = true;
            }
        }
        check("节点 prompt 含 task 前缀 + 工作流初始输入（源节点）", sawA && sawB);
        check("节点使用独立派生会话 id（workflow_<nid>:<sid>）", sidOk);

        // 个人 skill 资产目录（场景 2/3 的 userToolManager 编译 profile 需要 scripts 目录存在）
        Path personalSkillDir = Files.createTempDirectory("dyn-personal-skill-");
        Files.createDirectories(personalSkillDir.resolve("scripts"));
        Files.write(personalSkillDir.resolve("scripts/echo.py"),
                "print('ok')\n".getBytes(StandardCharsets.UTF_8));
        FakeUserToolService.skillDirPath = personalSkillDir;

        fullSkillFlow(factory, dir);
        providedTasksFlow(factory, dir);
        personalToolInDynamicNode(factory, dir);
        planProgressWiring(factory);

        System.out.println("\n[DynamicAgentWorkflowIntegrationSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
        factory.shutdown(0);   // 工厂 shutdown 自带 System.exit(0)
    }

    /** 主控直传 tasks：无分解 LLM 请求，只有节点执行请求（1 次分解 + 2 节点 → 本次 2 次节点请求）。 */
    private static void providedTasksFlow(TLObjectFactory factory, Path dir) throws Exception {
        System.out.println("\n== 2b. 主控直传 tasks 全链路（无分解 LLM，仅节点 LLM）");
        TLMockProvider mock = (TLMockProvider) factory.getModule("mockProvider");
        mock.clearAllResponses();
        mock.getCompletionRequests().clear();
        mock.enqueueResponse(new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "节点A结果"));
        mock.enqueueResponse(new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "节点B结果"));

        TLBaseModule skill = (TLBaseModule) factory.getModule("dynamicSkill");
        List<Map<String, Object>> tasks = new ArrayList<>();
        Map<String, Object> t1 = new LinkedHashMap<>();
        t1.put("id", "t1");
        t1.put("title", "任务一");
        t1.put("instruction", "子任务一：直接回答");
        t1.put("agent", "worker");
        Map<String, Object> t2 = new LinkedHashMap<>();
        t2.put("id", "t2");
        t2.put("title", "任务二");
        t2.put("instruction", "子任务二：基于上游回答");
        t2.put("deps", new ArrayList<>(Arrays.asList("t1")));
        t2.put("agent", "worker");
        tasks.add(t1);
        tasks.add(t2);
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("task", "主控自己拆好任务的目标");
        input.put("tasks", tasks);
        TLMsg req = skill.createMsg().setAction(SKILL_EXECUTE).setParam(AI_P_SKILLINPUT, input)
                .setSystemParam(AI_P_SESSIONID, "biz:it_sess_2")
                .setSystemParam("rootSessionId", "it_sess_2")
                .setSystemParam("userId", "it_u")
                .setSystemParam(AI_P_ROUNDID, "r_it3")
                .setSystemParam(AI_P_AGENTNAME, "aiagent_master");
        TLMsg out = factory.putMsg(skill, req);
        check("tasks 直传：RESULT=true 且完成 2", out != null && out.parseBoolean(RESULT, false)
                && out.getStringParam(AI_P_SKILLOUTPUT, "").contains("完成 2"));
        List<TLMsg> reqs = mock.getCompletionRequests();
        check("tasks 直传：mockProvider 仅 2 次节点请求（无分解 LLM 请求）", reqs != null && reqs.size() == 2);
        check("tasks 直传：计划落盘", Files.exists(dir.resolve("it_u").resolve("tasks").resolve("it_sess_2.json")));
        boolean nodeRegistered = false;
        for (String k : FakeControlCenter.registeredKeys) {
            if (k.startsWith("workflow:dp") && k.endsWith("_t1")) {
                nodeRegistered = true;
                break;
            }
        }
        boolean nodeLeft = false;
        for (String k : FakeControlCenter.registry.keySet()) {
            if (k.startsWith("workflow:dp")) {
                nodeLeft = true;
                break;
            }
        }
        check("动态节点注册进控制中心注册表且任务结束后注销清理（无残留实例）",
                nodeRegistered && !nodeLeft);
    }

    /** 假控制中心注册表：验证动态节点注册 + 任务结束后注销（按 node familyName 级联删子模块）。 */
    public static class FakeControlCenter extends TLBaseModule {
        static final Map<String, Object> registry = new ConcurrentHashMap<>();
        static final List<String> registeredKeys = new CopyOnWriteArrayList<>();
        static final List<String> unregisteredKeys = new CopyOnWriteArrayList<>();

        public FakeControlCenter() { super(); }
        public FakeControlCenter(String name) { super(name); }
        public FakeControlCenter(String name, TLObjectFactory factory) { super(name, factory); }

        @Override protected TLBaseModule init() { return this; }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            String action = msg == null ? null : msg.getAction();
            if (REGISTRY_REGISTER.equals(action)) {
                String key = msg.getStringParam(REGISTRY_P_KEY, null);
                Object inst = msg.getParam(INSTANCE);
                if (key != null && !key.isEmpty() && inst != null) {
                    registry.put(key, inst);
                    registeredKeys.add(key);
                }
                return createMsg().setParam(RESULT, true);
            }
            if (REGISTRY_UNREGISTER.equals(action)) {
                String key = msg.getStringParam(REGISTRY_P_KEY, null);
                if (key != null && !key.isEmpty()) {
                    unregisteredKeys.add(key);
                    registry.remove(key);
                    registry.keySet().removeIf(k -> k.startsWith(key + ":"));
                }
                return createMsg().setParam(RESULT, true);
            }
            return createMsg().setParam(RESULT, true);
        }
    }

    /** 动态节点配 toolManagerClass=userToolManager：userId 透传到节点工具管理器 → 个人工具定义可见。 */
    private static void personalToolInDynamicNode(TLObjectFactory factory, Path dir) throws Exception {
        System.out.println("\n== 3. 动态节点 userToolManager 获取个人工具（身份透传）");
        TLMockProvider mock = (TLMockProvider) factory.getModule("mockProvider");
        mock.clearAllResponses();
        mock.getCompletionRequests().clear();
        Path skillDir = Files.createTempDirectory("dyn-personal-skill-");
        Files.createDirectories(skillDir.resolve("scripts"));
        Files.write(skillDir.resolve("scripts/echo.py"),
                "print('ok')\n".getBytes(StandardCharsets.UTF_8));
        FakeUserToolService.skillDirPath = skillDir;
        mock.enqueueResponse(new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "个人工具节点完成"));

        TLBaseModule wf = (TLBaseModule) factory.getModule("workflow");
        Map<String, Map<String, String>> nodes = new LinkedHashMap<>();
        Map<String, String> n = new LinkedHashMap<>();
        n.put("sameClassAs", "aiagent");
        n.put("configfile", "worker_personal_config.xml");
        n.put("task", "子任务：使用个人工具 personal_echo");
        n.put("displayName", "个人工具节点");
        n.put("noHistory", "true");
        n.put("timeout", "60000");
        nodes.put("p1", n);
        TLMsg msg = wf.createMsg().setAction(WORKFLOW_EXECUTE)
                .setParam("userMessage", "原始任务：个人工具测试")
                .setParam("nodes", nodes).setParam("edges", new ArrayList<>())
                .setSystemParam(AI_P_SESSIONID, "biz:it_sess_p")
                .setSystemParam("rootSessionId", "it_sess_p")
                .setSystemParam("userId", "it_u")
                .setSystemParam(AI_P_ROUNDID, "r_it_p");
        TLMsg ret = factory.putMsg(wf, msg);
        Map<?, ?> ns = ret != null && ret.getParam("nodeStatus") instanceof Map
                ? (Map<?, ?>) ret.getParam("nodeStatus") : null;
        check("个人工具节点 DONE", ret != null && ret.parseBoolean(RESULT, false)
                && ns != null && "DONE".equals(ns.get("p1")));
        List<TLMsg> reqs = mock.getCompletionRequests();
        boolean defsOk = false;
        if (reqs != null) {
            for (TLMsg req : reqs) {
                Object defsObj = req.getParam(AI_P_FUNCTIONDEFS);
                if (!(defsObj instanceof List)) continue;
                for (Object o : (List<?>) defsObj) {
                    if (o instanceof TLFunctionDefinition
                            && "personal_echo".equals(((TLFunctionDefinition) o).getName())) defsOk = true;
                }
            }
        }
        check("节点 LLM 请求工具定义含个人工具 personal_echo（userToolManager+userId 透传生效）", defsOk);
    }

    /** 假个性化服务：开关开、给用户 it_u 提供一个个人 skill 资产（不触 DB/进程）。 */
    public static class FakeUserToolService extends TLUserToolService {
        static volatile Path skillDirPath;

        public FakeUserToolService() { super(); }
        public FakeUserToolService(String name) { super(name); }
        public FakeUserToolService(String name, TLObjectFactory factory) { super(name, factory); }

        @Override protected Boolean readConfigSwitch() { return Boolean.TRUE; }
        @Override protected Boolean readDbSwitch() { return null; }

        private static TLPersonalAsset asset() {
            TLPersonalAsset a = new TLPersonalAsset();
            a.assetId = "personal:skill:it_u:personal_echo";
            a.userId = "it_u";
            a.kind = TLUserToolService.KIND_SKILL;
            a.name = "个人回声";
            a.functionName = "personal_echo";
            a.description = "个人回声技能";
            a.status = "active";
            a.version = 1L;
            return a;
        }

        @Override protected TLPersonalAsset storageGetAsset(String assetId) {
            TLPersonalAsset a = asset();
            return assetId != null && assetId.equals(a.assetId) ? a : null;
        }

        @Override protected List<TLPersonalAsset> storageLoadAssets(String userId) {
            List<TLPersonalAsset> out = new ArrayList<>();
            TLPersonalAsset a = asset();
            if (a.userId.equals(userId)) out.add(a);
            return out;
        }

        @Override protected List<Map<String, Object>> storageLoadPrefs(String userId) {
            return new ArrayList<>();
        }

        @Override protected boolean storageSavePref(String userId, String assetId, boolean enabled) { return true; }
        @Override protected boolean storageDeletePrefs(String userId) { return true; }
        @Override protected String storageGetSetting(String key) { return null; }
        @Override protected boolean storageSaveSetting(String key, String value, String operator) { return true; }
        @Override protected boolean storageDeleteSetting(String key) { return true; }

        @Override public Path personalSkillDir(String userId, String functionName) {
            return skillDirPath;
        }
    }

    /** 全链路：dynamic_agent 技能（真实模块）→ 动态计划 → 真实工作流节点 Agent（MockProvider 驱动）。 */
    private static void fullSkillFlow(TLObjectFactory factory, Path dir) throws Exception {
        System.out.println("\n== 2. dynamic_agent 全链路（真实工作流 + 真实节点 Agent + MockProvider）");
        TLMockProvider mock = (TLMockProvider) factory.getModule("mockProvider");
        mock.clearAllResponses();
        mock.getCompletionRequests().clear();
        String decompose = "{\"tasks\":["
                + "{\"id\":\"t1\",\"title\":\"第一步\",\"instruction\":\"子任务一：读取文件并概述\",\"deps\":[],\"agent\":\"worker\"},"
                + "{\"id\":\"t2\",\"title\":\"第二步\",\"instruction\":\"子任务二：基于上游写总结\",\"deps\":[\"t1\"],\"agent\":\"worker\"}"
                + "]}";
        mock.enqueueResponse(new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, decompose));
        mock.enqueueResponse(new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "节点1结果"));
        mock.enqueueResponse(new TLMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "节点2结果"));

        TLBaseModule skill = (TLBaseModule) factory.getModule("dynamicSkill");
        check("dynamicSkill 模块创建", skill != null);
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("task", "检查 foo.java 并写总结");
        TLMsg req = skill.createMsg().setAction(SKILL_EXECUTE).setParam(AI_P_SKILLINPUT, input)
                .setSystemParam(AI_P_SESSIONID, "biz:it_sess_1")
                .setSystemParam("rootSessionId", "it_sess_1")
                .setSystemParam("userId", "it_u")
                .setSystemParam(AI_P_ROUNDID, "r_it2")
                .setSystemParam(AI_P_AGENTNAME, "aiagent_master");
        TLMsg out = factory.putMsg(skill, req);
        check("技能返回非空且 RESULT=true", out != null && out.parseBoolean(RESULT, false));
        String text = out != null ? out.getStringParam(AI_P_SKILLOUTPUT, "") : "";
        check("输出含完成 2 + 节点结果", text.contains("完成 2")
                && text.contains("节点1结果") && text.contains("节点2结果"));
        check("计划 JSON 落盘", Files.exists(dir.resolve("it_u").resolve("tasks").resolve("it_sess_1.json")));
        check("清单 md 落盘", Files.exists(dir.resolve("it_u").resolve("tasks").resolve("it_sess_1.md")));

        List<TLMsg> reqs = mock.getCompletionRequests();
        check("mockProvider 共 3 次请求（1 次分解 + 2 次节点）", reqs != null && reqs.size() == 3);
        boolean upOk = false, downOk = false, personalOk = false;
        if (reqs != null) {
            for (TLMsg r : reqs) {
                Object histObj = r.getParam(AI_P_MESSAGEHISTORY);
                StringBuilder all = new StringBuilder();
                if (histObj instanceof List) {
                    for (Object o : (List<?>) histObj) {
                        if (o instanceof TLConversationHistory)
                            all.append(((TLConversationHistory) o).getContent()).append('\n');
                    }
                }
                String s = all.toString();
                // 新契约：叶子只看到自己的 instruction（不再注入原始任务全文，避免每个源叶子重复执行全局任务）
                if (s.contains("子任务一：读取文件并概述") && !s.contains("检查 foo.java 并写总结")) upOk = true;
                if (s.contains("子任务二：基于上游写总结") && s.contains("节点1结果")) downOk = true;
                Object defsObj = r.getParam(AI_P_FUNCTIONDEFS);
                if (defsObj instanceof List) {
                    for (Object o : (List<?>) defsObj) {
                        if (o instanceof TLFunctionDefinition
                                && "personal_echo".equals(((TLFunctionDefinition) o).getName()))
                            personalOk = true;
                    }
                }
            }
        }
        check("源节点 prompt = 自己的 instruction（不含原始任务全文，避免重复执行全局任务）", upOk);
        check("下游节点 prompt = task 前缀 + 上游输出", downOk);
        check("节点注入 toolManagerClass=userToolManager 生效：节点工具定义含个人工具（userId it_u 透传）", personalOk);
    }

    /** 4. 动态计划进度接线：_ui.* 过滤 / depth 与父计划透传 / publisher 字段 / nodeSessionId。 */
    private static void planProgressWiring(TLObjectFactory factory) throws Exception {
        System.out.println("\n== 4. 动态计划进度接线：_ui.* 过滤 / depth 与父计划透传 / publisher 字段");
        factory.getModule("msgBus");   // 确保 FakeBus 已创建（getModuleInFactory 只取现成实例）
        FakeBus.events.clear();
        ProbeNode.reset();
        TLBaseModule wf = (TLBaseModule) factory.getModule("workflow");
        Map<String, Map<String, String>> nodes = new LinkedHashMap<>();
        Map<String, String> n = new LinkedHashMap<>();
        n.put("module", "probeNode");
        n.put("task", "探查节点任务");
        n.put("displayName", "探查");
        n.put("_ui.taskId", "pt1");
        n.put("_ui.groupId", "g1");
        n.put("_ui.groupTitle", "检查组");
        n.put("_ui.groupPath", "检查组");
        n.put("_ui.groupTotal", "2");
        n.put("_ui.parentId", "g1");
        n.put("_ui.depth", "2");
        n.put("_ui.agentLabel", "探查助手");
        nodes.put("p1", n);
        TLMsg msg = wf.createMsg().setAction(WORKFLOW_EXECUTE)
                .setParam("userMessage", "原始任务")
                .setParam("nodes", nodes).setParam("edges", new ArrayList<>())
                .setSystemParam(AI_P_SESSIONID, "it_plan_sid")
                .setSystemParam("rootSessionId", "it_plan_sid")
                .setSystemParam("userId", "it_u")
                .setSystemParam(AI_P_ROUNDID, "r_plan")
                .setSystemParam(AI_P_PLAN_ID, "dpplan1")
                .setSystemParam(AI_P_PLAN_REVISION, "3")
                .setSystemParam(AI_P_PLAN_DEPTH, "0")
                .setSystemParam(AI_P_DYNAMIC_DEPTH, "1");
        TLMsg ret = factory.putMsg(wf, msg);
        Map<?, ?> ns = ret != null && ret.getParam("nodeStatus") instanceof Map
                ? (Map<?, ?>) ret.getParam("nodeStatus") : null;
        check("probe 节点 DONE", ret != null && ret.parseBoolean(RESULT, false)
                && ns != null && "DONE".equals(ns.get("p1")));
        TLMsg pm = ProbeNode.lastMsg;
        check("节点消息不含 _ui.* 参数（不传给 worker）", pm != null
                && !pm.containsParam("_ui.taskId") && !pm.containsParam("_ui.groupTitle")
                && "探查节点任务".equals(pm.getStringParam("task", "")));
        check("节点 systemArgs：depth/父计划/父任务 透传",
                pm != null
                        && "1".equals(String.valueOf(pm.getSystemParam(AI_P_DYNAMIC_DEPTH, "")))
                        && "dpplan1".equals(String.valueOf(pm.getSystemParam(AI_P_PARENT_PLAN_ID, "")))
                        && "pt1".equals(String.valueOf(pm.getSystemParam(AI_P_PARENT_TASK_ID, ""))));
        TLMsg ev = null;
        for (TLMsg e : FakeBus.events)
            if ("p1".equals(e.getStringParam("nodeId", ""))) { ev = e; break; }
        check("workflowProgress 事件带 planId/planRevision/planDepth",
                ev != null && "dpplan1".equals(ev.getStringParam("planId", ""))
                        && ev.getIntParam("planRevision", -1) == 3
                        && ev.getIntParam("planDepth", -1) == 0);
        check("workflowProgress 节点事件带 taskId/groupId/groupTitle/groupPath/groupTotal/parentId/depth/agentLabel",
                ev != null && "pt1".equals(ev.getStringParam("taskId", ""))
                        && "g1".equals(ev.getStringParam("groupId", ""))
                        && "检查组".equals(ev.getStringParam("groupTitle", ""))
                        && "检查组".equals(ev.getStringParam("groupPath", ""))
                        && ev.getIntParam("groupTotal", -1) == 2
                        && "g1".equals(ev.getStringParam("parentId", ""))
                        && ev.getIntParam("depth", -1) == 2
                        && "探查助手".equals(ev.getStringParam("agentLabel", "")));
        check("workflowProgress 节点事件带 nodeSessionId（workflow_p1:it_plan_sid）",
                ev != null && "workflow_p1:it_plan_sid".equals(ev.getStringParam("nodeSessionId", "")));
        TLMsg wfEv = null;
        for (TLMsg e : FakeBus.events)
            if ("_workflow".equals(e.getStringParam("nodeId", ""))) wfEv = e;
        check("_workflow 事件带 planId 但不带 nodeSessionId",
                wfEv != null && "dpplan1".equals(wfEv.getStringParam("planId", ""))
                        && !wfEv.containsParam("nodeSessionId"));

        // 非 dynamic 计划工作流事件不带 planId/nodeSessionId（兼容不变）
        FakeBus.events.clear();
        Map<String, Map<String, String>> plain = new LinkedHashMap<>();
        Map<String, String> p = new LinkedHashMap<>();
        p.put("module", "probeNode");
        p.put("task", "普通节点");
        plain.put("q1", p);
        TLMsg msg2 = wf.createMsg().setAction(WORKFLOW_EXECUTE).setParam("userMessage", "x")
                .setParam("nodes", plain).setParam("edges", new ArrayList<>())
                .setSystemParam(AI_P_SESSIONID, "it_plan_sid2")
                .setSystemParam("rootSessionId", "it_plan_sid2")
                .setSystemParam("userId", "it_u");
        factory.putMsg(wf, msg2);
        boolean hasPlan = false, hasNodeSess = false;
        for (TLMsg e : FakeBus.events) {
            if (e.containsParam("planId")) hasPlan = true;
            if (e.containsParam("nodeSessionId")) hasNodeSess = true;
        }
        check("非计划工作流事件不带 planId/nodeSessionId（兼容）", !hasPlan && !hasNodeSess);

        // 节点状态回调钩子（_nodeStatusHook）：异步 asyncHandle 之外的编程式旁路
        ProbeNode.reset();
        List<String> hookEvents = new CopyOnWriteArrayList<>();
        TLWorkflowEngine.NodeProgressListener hook = (nodeId, status, dur, detail) ->
                hookEvents.add(nodeId + ":" + status);
        Map<String, Map<String, String>> hooked = new LinkedHashMap<>();
        Map<String, String> hn = new LinkedHashMap<>();
        hn.put("module", "probeNode");
        hn.put("task", "钩子节点任务");
        hooked.put("hk1", hn);
        TLMsg msg3 = wf.createMsg().setAction(WORKFLOW_EXECUTE).setParam("userMessage", "x")
                .setParam("nodes", hooked).setParam("edges", new ArrayList<>())
                .setParam(TLAgentWorkflow.P_NODE_STATUS_HOOK, hook)
                .setSystemParam(AI_P_SESSIONID, "it_plan_sid3")
                .setSystemParam("rootSessionId", "it_plan_sid3")
                .setSystemParam("userId", "it_u");
        TLMsg ret3 = factory.putMsg(wf, msg3);
        TLMsg pm3 = ProbeNode.lastMsg;
        check("节点状态钩子收到节点/工作流状态",
                ret3 != null && ret3.parseBoolean(RESULT, false)
                        && hookEvents.contains("hk1:DONE")
                        && hookEvents.contains("_workflow:DONE"));
        check("节点状态钩子参数不传给节点（不透传 _nodeStatusHook）",
                pm3 != null && !pm3.containsParam(TLAgentWorkflow.P_NODE_STATUS_HOOK));
    }

    /** 记录收到的消息（验证 _ui.* 不传给 worker、depth/父链接 systemArgs 透传）。 */
    public static class ProbeNode extends TLBaseModule {
        static volatile TLMsg lastMsg;
        public ProbeNode() { super(); }
        public ProbeNode(String name) { super(name); }
        public ProbeNode(String name, TLObjectFactory factory) { super(name, factory); }
        static void reset() { lastMsg = null; }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            lastMsg = msg;
            return createMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "probe-ok");
        }
    }

    /** 假 msgBus：记录 workflowProgress 等事件。 */
    public static class FakeBus implements cn.tianlong.tlobject.base.IObject {
        static final List<TLMsg> events = new CopyOnWriteArrayList<>();
        @Override public String getName() { return "msgBus"; }
        @Override public TLMsg putMsg(cn.tianlong.tlobject.base.IObject toWho, TLMsg msg) {
            events.add(msg);
            return new TLMsg().setParam(RESULT, true);
        }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            events.add(msg);
            return new TLMsg().setParam(RESULT, true);
        }
    }

    private static Map<String, String> workerNode(String task, String displayName) {
        Map<String, String> n = new LinkedHashMap<>();
        n.put("sameClassAs", "aiagent");
        n.put("configfile", "worker_config.xml");
        n.put("task", task);
        n.put("displayName", displayName);
        n.put("noHistory", "true");
        n.put("timeout", "60000");
        return n;
    }

    private static void writeConfigs(Path dir) throws Exception {
        String factoryXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig>\n"
                + "  <params><ifLog value=\"false\"/><defaultLogModule value=\"noSuchLogModule\"/></params>\n"
                + "  <commonParams><ifLog value=\"false\"/><controlCenterName value=\"controlCenter\"/></commonParams>\n"
                + "  <modules>\n"
                + "    <module name=\"controlCenter\" classfile=\"cn.tianlong.tlobject.aiagent.skill.builtin.DynamicAgentWorkflowIntegrationSelfTest$FakeControlCenter\" singleton=\"true\"/>\n"
                + "    <module name=\"threadPool\" classfile=\"cn.tianlong.tlobject.modules.TLThreadPool\" singleton=\"true\" poolSize=\"4\"/>\n"
                + "    <module name=\"toolExecutor\" classfile=\"cn.tianlong.tlobject.aiagent.TLToolExecutor\" singleton=\"true\"/>\n"
                + "    <module name=\"toolManager\" classfile=\"cn.tianlong.tlobject.aiagent.TLToolManager\" singleton=\"false\"/>\n"
                + "    <module name=\"userToolManager\" classfile=\"cn.tianlong.tlobject.aiagent.TLUserToolManager\" singleton=\"false\"/>\n"
                + "    <module name=\"userToolService\" classfile=\"cn.tianlong.tlobject.aiagent.skill.builtin.DynamicAgentWorkflowIntegrationSelfTest$FakeUserToolService\" singleton=\"true\"/>\n"
                + "    <module name=\"aiContext\" classfile=\"cn.tianlong.tlobject.aiagent.TLAiContext\" singleton=\"false\"/>\n"
                + "    <module name=\"aiagent\" classfile=\"cn.tianlong.tlobject.aiagent.TLAiAgent\" singleton=\"false\"/>\n"
                + "    <module name=\"mockProvider\" classfile=\"cn.tianlong.tlobject.aiagent.TLMockProvider\" singleton=\"true\" defaultModel=\"mock-model\"/>\n"
                + "    <module name=\"workflow\" classfile=\"cn.tianlong.tlobject.aiagent.workflow.TLAgentWorkflow\" singleton=\"false\" configfile=\"wf_config.xml\"/>\n"
                + "    <module name=\"msgBus\" classfile=\"cn.tianlong.tlobject.aiagent.skill.builtin.DynamicAgentWorkflowIntegrationSelfTest$FakeBus\" singleton=\"true\"/>\n"
                + "    <module name=\"probeNode\" classfile=\"cn.tianlong.tlobject.aiagent.skill.builtin.DynamicAgentWorkflowIntegrationSelfTest$ProbeNode\" singleton=\"true\"/>\n"
                + "    <module name=\"dynamicSkill\" classfile=\"cn.tianlong.tlobject.aiagent.skill.builtin.TLDynamicAgentSkill\" singleton=\"false\""
                + " dataDir=\"" + xmlEscape(dir.toAbsolutePath().toString()) + "\""
                + " providerModule=\"mockProvider\" workflowModule=\"workflow\""
                + " agentCatalog=\"worker|aiagent|worker_config.xml|通用执行助手\"/>\n"
                + "  </modules>\n"
                + "</moduleConfig>\n";
        Files.write(dir.resolve("moduleFactory_config.xml"), factoryXml.getBytes(StandardCharsets.UTF_8));

        String worker = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig>\n"
                + "  <params>\n"
                + "    <ifLog value=\"false\"/>\n"
                + "    <defaultLlmProvider value=\"mockProvider\"/>\n"
                + "    <borrowPublicTools value=\"false\"/>\n"
                + "    <noHistory value=\"true\"/>\n"
                + "    <reasoningMode value=\"disabled\"/>\n"
                + "    <maxToolCallIterations value=\"4\"/>\n"
                + "    <defaultMaxTokens value=\"512\"/>\n"
                + "    <autoSessionTitle value=\"false\"/>\n"
                + "    <autoRecallMemory value=\"false\"/>\n"
                + "    <enableCheckpoint value=\"false\"/>\n"
                + "    <systemMessage value=\"你是测试执行者。\"/>\n"
                + "  </params>\n"
                + "</moduleConfig>\n";
        Files.write(dir.resolve("worker_config.xml"), worker.getBytes(StandardCharsets.UTF_8));

        String workerPersonal = worker.replace(
                "<params>\n",
                "<params>\n    <toolManagerClass value=\"userToolManager\"/>\n");
        Files.write(dir.resolve("worker_personal_config.xml"), workerPersonal.getBytes(StandardCharsets.UTF_8));

        String wf = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig>\n"
                + "  <params>\n"
                + "    <ifLog value=\"false\"/>\n"
                + "    <displayName value=\"测试动态工作流\"/>\n"
                + "    <maxParallel value=\"2\"/>\n"
                + "    <progressToBus value=\"true\"/>\n"
                + "    <checkpointEnabled value=\"false\"/>\n"
                + "    <workflowTimeout value=\"0\"/>\n"
                + "  </params>\n"
                + "</moduleConfig>\n";
        Files.write(dir.resolve("wf_config.xml"), wf.getBytes(StandardCharsets.UTF_8));
    }

    private static void check(String name, boolean cond) {
        if (cond) {
            pass++;
            System.out.println("  [PASS] " + name);
        } else {
            fail++;
            System.out.println("  [FAIL] " + name);
        }
    }

    private static String xmlEscape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
