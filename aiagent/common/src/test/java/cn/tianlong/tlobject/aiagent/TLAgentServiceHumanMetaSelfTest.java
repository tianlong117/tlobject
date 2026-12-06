package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.mcp.TLMcpAgent;
import cn.tianlong.tlobject.aiagent.workflow.TLAgentWorkflow;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent/Skill 人读元数据自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：displayName/summary 在 /agents、/skills 的带回、LLM 描述首行回退、
 * markdown 前缀清理、码点截断、/params /config 头部与 /reloadconfig 文案。
 */
public class TLAgentServiceHumanMetaSelfTest {
    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        // ---------- 1. listSummary 基础语义 ----------
        FakeAgent plain = new FakeAgent("plainAgent");
        check("未配置 displayName 回退 name", "plainAgent".equals(plain.getDisplayName()));
        check("未配置 summary 为空", "".equals(plain.getSummary()));
        check("无描述时列表摘要为空", "".equals(TLAgentService.listSummary(plain)));

        FakeAgent explicit = new FakeAgent("explicitAgent");
        explicit.setParams(Map.of(
                "displayName", "  文件助手  ", "summary", "  人读说明  "));
        explicit.agentDescription = "LLM 用的长描述";
        check("displayName trim", "文件助手".equals(explicit.getDisplayName()));
        check("显式 summary 优先于 LLM 描述",
                "人读说明".equals(TLAgentService.listSummary(explicit)));

        FakeAgent markdown = new FakeAgent("markdownAgent");
        markdown.agentDescription = "\n## 文件操作专家\n第二行说明";
        check("回退 LLM 描述首行并去 markdown 前缀",
                "文件操作专家".equals(TLAgentService.listSummary(markdown)));

        FakeAgent multiline = new FakeAgent("multiAgent");
        multiline.setParams(Map.of("summary", "  多 行\n说明  "));
        check("显式 summary 压成单行",
                "多 行 说明".equals(TLAgentService.listSummary(multiline)));

        FakeAgent longAgent = new FakeAgent("longAgent");
        longAgent.agentDescription = "x".repeat(150);
        String truncated = TLAgentService.listSummary(longAgent);
        check("回退描述截断到 100 码点加省略号",
                truncated.length() == 101 && truncated.endsWith("…")
                        && truncated.startsWith("x".repeat(100)));

        FakeGroup group = new FakeGroup("priceTeam");
        group.agentDescription = "- 食品询价组\n说明";
        check("Agent 组回退描述首行",
                "食品询价组".equals(TLAgentService.listSummary(group)));

        TLAgentWorkflow workflow = new TLAgentWorkflow("poemWorkflow");
        check("工作流描述 getter 可用",
                workflow.getAgentDescription() != null
                        && workflow.getAgentDescription().startsWith("Workflow: poemWorkflow"));

        FakeMcpAgent mcp = new FakeMcpAgent("mcpAgent");
        mcp.fakeInit();
        check("MCP Agent 回退描述",
                "MCP Agent: mcpAgent".equals(TLAgentService.listSummary(mcp)));

        FakeSkill skill = new FakeSkill("skillA");
        skill.setSkillDescription("读取与写入文件\n更多细节");
        check("Skill 回退 skillDescription 首行",
                "读取与写入文件".equals(TLAgentService.listSummary(skill)));

        FakeSkill explicitSkill = new FakeSkill("skillB");
        explicitSkill.setSkillDescription("LLM 技能描述");
        explicitSkill.setParams(Map.of("summary", "人读技能说明"));
        check("Skill 显式 summary 优先",
                "人读技能说明".equals(TLAgentService.listSummary(explicitSkill)));

        // ---------- 2. /agents、/skills 带回元数据 ----------
        TestService service = new TestService();
        FakeAgent agentRow = new FakeAgent("fileAgent");
        agentRow.setParams(Map.of(
                "displayName", "文件操作专家", "summary", "读写文件与 Word"));
        FakeSkill skillRow = new FakeSkill("fileOperationSkill");
        skillRow.setSkillDescription("读取文件");
        service.registry = new ArrayList<>();
        service.registry.add(registryEntry("factory:aiagent:fileAgent", "fileAgent", agentRow));
        service.registry.add(registryEntry("factory:aiagent:fileOperationSkill", "fileOperationSkill", skillRow));

        TLMsg agentsMsg = service.checkMsgAction(null, new TLMsg().setAction("agents"));
        List<?> agentData = (List<?>) agentsMsg.getParam("data");
        check("/agents 返回一项", agentData != null && agentData.size() == 1);
        Map<?, ?> agentItem = (Map<?, ?>) agentData.get(0);
        check("/agents 带 displayName", "文件操作专家".equals(agentItem.get("displayName")));
        check("/agents 带 summary", "读写文件与 Word".equals(agentItem.get("summary")));

        TLMsg skillsMsg = service.checkMsgAction(null, new TLMsg().setAction("skills"));
        List<?> skillData = (List<?>) skillsMsg.getParam("data");
        check("/skills 返回一项", skillData != null && skillData.size() == 1);
        Map<?, ?> skillItem = (Map<?, ?>) skillData.get(0);
        check("/skills 带 displayName 回退 name",
                "fileOperationSkill".equals(skillItem.get("displayName")));
        check("/skills 带 summary 回退描述首行",
                "读取文件".equals(skillItem.get("summary")));

        // ---------- 3. /params、/config 头部 ----------
        Map<String, Object> viewData = new LinkedHashMap<>();
        viewData.put("module", "fileAgent");
        viewData.put("familyName", "factory:aiagent:fileAgent");
        viewData.put("displayName", "文件操作专家");
        viewData.put("summary", "读写文件");
        viewData.put("params", new LinkedHashMap<>(Map.of("temperature", "0.3")));
        service.viewResponse = new TLMsg().setParam("result", true)
                .setParam("data", viewData);
        TLMsg paramsView = service.checkMsgAction(null, new TLMsg()
                .setAction("paramsView").setParam("name", "fileAgent"));
        String pvText = paramsView.getStringParam("message", "");
        check("/params 头部显示名称", pvText.contains("名称: 文件操作专家"));
        check("/params 头部显示说明", pvText.contains("说明: 读写文件"));

        TLMsg configView = service.checkMsgAction(null, new TLMsg()
                .setAction("configView").setParam("name", "fileAgent"));
        String cvText = configView.getStringParam("message", "");
        check("/config 头部显示名称", cvText.contains("名称: 文件操作专家"));
        check("/config 头部显示说明", cvText.contains("说明: 读写文件"));

        // ---------- 4. /reloadconfig 文案 ----------
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", "outputValidator");
        row.put("familyName", "factory:aiagent:outputValidator");
        row.put("displayName", "输出校验器");
        row.put("summary", "校验工具输出");
        row.put("reloadable", true);
        row.put("configFile", "outputValidator_config.xml");
        service.controlCenterResponse = new TLMsg().setParam("result", true)
                .setParam("mode", "list")
                .setParam("whitelist", List.of("outputValidator"))
                .setParam("data", List.of(row));
        TLMsg reloadableMsg = service.checkMsgAction(null,
                new TLMsg().setAction("reloadableModules"));
        String rlText = reloadableMsg.getStringParam("message", "");
        check("/reloadconfig 显示人读名称", rlText.contains("输出校验器（outputValidator"));
        check("/reloadconfig 显示说明", rlText.contains("— 校验工具输出"));

        // ---------- 5. LLM 描述不被 summary 污染 ----------
        FakeAgent untouched = new FakeAgent("untouched");
        untouched.agentDescription = "LLM 描述原文";
        untouched.setParams(Map.of("summary", "人读说明"));
        check("summary 不改写 agentDescription",
                "LLM 描述原文".equals(untouched.getAgentDescription()));
        check("summary 正常可读",
                "人读说明".equals(TLAgentService.listSummary(untouched)));

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    private static Map<String, Object> registryEntry(
            String key, String name, TLBaseModule instance) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("moduleName", name);
        m.put("instance", instance);
        return m;
    }

    /** 覆盖工厂/控制中心消息，隔离真实运行环境。 */
    static class TestService extends TLAgentService {
        List<Map<String, Object>> registry = new ArrayList<>();
        TLMsg viewResponse;
        TLMsg controlCenterResponse;

        TestService() {
            super("agentServiceHumanMetaSelfTest");
            params = new HashMap<>(Map.of("controlCenterName", "controlCenter"));
            setModuleParams();
        }

        @Override
        public TLMsg putMsg(String moduleName, TLMsg msg) {
            if (msg != null && REGISTRY_LIST.equals(msg.getAction()))
                return createMsg().setParam(RESULT, registry);
            return null;
        }

        @Override
        protected TLMsg putToControlCenter(String controlCenter, TLMsg msg) {
            if (msg != null && "reloadableList".equals(msg.getAction()))
                return controlCenterResponse;
            return viewResponse;
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override protected TLBaseModule init() { return this; }
    }

    static class FakeAgent extends TLAiAgent {
        FakeAgent(String name) { super(name); }
        void setParams(Map<String, String> p) {
            this.params = new HashMap<>(p);
            setHumanMetaParams();
        }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    static class FakeGroup extends TLAgentGroup {
        FakeGroup(String name) { super(name); }
        void setParams(Map<String, String> p) {
            this.params = new HashMap<>(p);
            setHumanMetaParams();
        }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    static class FakeMcpAgent extends TLMcpAgent {
        FakeMcpAgent(String name) { super(name); }
        void fakeInit() { init(); }
        void setParams(Map<String, String> p) {
            this.params = new HashMap<>(p);
            setHumanMetaParams();
        }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    static class FakeSkill extends TLBaseSkill {
        FakeSkill(String name) { super(name); }
        void setParams(Map<String, String> p) {
            this.params = new HashMap<>(p);
            setHumanMetaParams();
        }
        @Override protected TLMsg execute(Object fromWho, TLMsg msg) { return null; }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    private static void check(String desc, boolean ok) {
        if (ok) { passed++; System.out.println("[PASS] " + desc); }
        else { failed++; System.out.println("[FAIL] " + desc); }
    }
}
