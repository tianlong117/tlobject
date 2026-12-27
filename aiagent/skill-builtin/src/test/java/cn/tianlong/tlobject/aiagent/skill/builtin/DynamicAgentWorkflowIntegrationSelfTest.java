package cn.tianlong.tlobject.aiagent.skill.builtin;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.aiagent.TLConversationHistory;
import cn.tianlong.tlobject.aiagent.TLMockProvider;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

        fullSkillFlow(factory, dir);

        System.out.println("\n[DynamicAgentWorkflowIntegrationSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
        factory.shutdown(0);   // 工厂 shutdown 自带 System.exit(0)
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
        boolean upOk = false, downOk = false;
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
                if (s.contains("子任务一：读取文件并概述") && s.contains("检查 foo.java 并写总结")) upOk = true;
                if (s.contains("子任务二：基于上游写总结") && s.contains("节点1结果")) downOk = true;
            }
        }
        check("源节点 prompt = task 前缀 + 原始任务", upOk);
        check("下游节点 prompt = task 前缀 + 上游输出", downOk);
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
                + "  <commonParams><ifLog value=\"false\"/></commonParams>\n"
                + "  <modules>\n"
                + "    <module name=\"threadPool\" classfile=\"cn.tianlong.tlobject.modules.TLThreadPool\" singleton=\"true\" poolSize=\"4\"/>\n"
                + "    <module name=\"toolExecutor\" classfile=\"cn.tianlong.tlobject.aiagent.TLToolExecutor\" singleton=\"true\"/>\n"
                + "    <module name=\"toolManager\" classfile=\"cn.tianlong.tlobject.aiagent.TLToolManager\" singleton=\"false\"/>\n"
                + "    <module name=\"aiContext\" classfile=\"cn.tianlong.tlobject.aiagent.TLAiContext\" singleton=\"false\"/>\n"
                + "    <module name=\"aiagent\" classfile=\"cn.tianlong.tlobject.aiagent.TLAiAgent\" singleton=\"false\"/>\n"
                + "    <module name=\"mockProvider\" classfile=\"cn.tianlong.tlobject.aiagent.TLMockProvider\" singleton=\"true\" defaultModel=\"mock-model\"/>\n"
                + "    <module name=\"workflow\" classfile=\"cn.tianlong.tlobject.aiagent.workflow.TLAgentWorkflow\" singleton=\"false\" configfile=\"wf_config.xml\"/>\n"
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

        String wf = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<moduleConfig>\n"
                + "  <params>\n"
                + "    <ifLog value=\"false\"/>\n"
                + "    <displayName value=\"测试动态工作流\"/>\n"
                + "    <maxParallel value=\"2\"/>\n"
                + "    <progressToBus value=\"false\"/>\n"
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
