package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工作流配置块自测（runnable main，无 JUnit）：
 * &lt;workflow&gt; 图定义 + &lt;modules&gt; 中 mergeNode/approvalNode 控制模块。
 */
public class WorkflowConfigSelfTest implements TLParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        workflowBlockParsesExpressionAndControlModules();
        unknownWorkflowChildDoesNotLeakToFramework();
        legacyTopLevelAndParamsIgnored();
        missingExpressionFallsBackToStaticGraph();
        controlModulesAreNotInstantiated();
        controlModulesImplementBehavior();
        approvalContextHookReceivesExtractedInput();
        controlNodeClassesRejectAgentCalls();

        System.out.println("\n结果: 通过=" + passed + ", 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    private static void workflowBlockParsesExpressionAndControlModules() throws Exception {
        WorkflowCheckpointHostSelfTest.TestWorkflow wf = newWf("wf-cfg-parse");
        Path tmp = writeXml("<moduleConfig>"
                + "<modules>"
                + "<module name=\"mergedPoems\" sameClassAs=\"mergeNode\""
                + " mergeFields=\"issues:append, score:min\"/>"
                + "<module name=\"confirmSummary\" sameClassAs=\"approvalNode\""
                + " message=\"确认生成总结？\"/>"
                + "</modules>"
                + "<workflow>"
                + "<expression value=\"(poetA &amp;&amp; poetB) as mergedPoems"
                + " -> confirmSummary -> poetc\"/>"
                + "</workflow></moduleConfig>");
        TLAgentWorkflow.myConfig cfg = cfgOf(wf, tmp);
        check("workflow 块解析 expression", cfg.getExpression() != null
                && cfg.getExpression().contains("mergedPoems")
                && cfg.getExpression().contains("confirmSummary"));
        check("modules 控制模块属性可读",
                "mergeNode".equals(moduleAttr(cfg, "mergedPoems", "sameClassAs"))
                        && "issues:append, score:min".equals(
                                moduleAttr(cfg, "mergedPoems", "mergeFields"))
                        && "确认生成总结？".equals(
                                moduleAttr(cfg, "confirmSummary", "message")));

        wf.installConfig(cfg);
        wf.applyModuleParams();
        Map<String, TLWorkflowNode> nodes = wf.exprNodesView();
        TLWorkflowNode merged = nodes.get("mergedPoems");
        TLWorkflowNode gate = nodes.get("confirmSummary");
        check("mergeNode 模块把节点标为 JOIN 并挂字段策略", merged != null
                && merged.getType() == TLWorkflowNodeType.JOIN
                && merged.getFieldReducers().get("issues") == TLReducers.APPEND
                && merged.getFieldReducers().get("score") == TLReducers.MIN);
        check("approvalNode 模块把节点标为 APPROVAL 并带 message", gate != null
                && gate.getType() == TLWorkflowNodeType.APPROVAL
                && "确认生成总结？".equals(gate.getParams().get("message")));
        check("控制模块登记到宿主配置视图",
                wf.moduleMergeReducersView().containsKey("mergedPoems")
                        && wf.moduleApprovalParamsView().containsKey("confirmSummary"));
        Files.deleteIfExists(tmp);
    }

    private static void unknownWorkflowChildDoesNotLeakToFramework() throws Exception {
        WorkflowCheckpointHostSelfTest.TestWorkflow wf = newWf("wf-cfg-skip");
        Path tmp = writeXml("<moduleConfig>"
                + "<params><maxParallel value=\"3\"/></params>"
                + "<modules><module name=\"gate\" sameClassAs=\"approvalNode\""
                + " message=\"确认\"/></modules>"
                + "<workflow>"
                + "<bogus><params><maxParallel value=\"9\"/></params>"
                + "<modules><module name=\"evil\" sameClassAs=\"aiagent\"/></modules></bogus>"
                + "<expression value=\"gate\"/>"
                + "</workflow></moduleConfig>");
        TLAgentWorkflow.myConfig cfg = cfgOf(wf, tmp);
        check("workflow 内未知子段不污染顶层 params",
                "3".equals(cfg.getParams().get("maxParallel")));
        check("workflow 内未知子段不污染顶层 modules",
                !cfg.getModulesClass().containsKey("evil")
                        && cfg.getModulesClass().containsKey("gate"));
        wf.installConfig(cfg);
        wf.applyModuleParams();
        TLMsg r = wf.doWorkflow(wf.createMsg().setParam("userMessage", "hi")
                .setSystemParam("userId", "u1"));
        check("跳过未知子段后 expression 仍生效（审批暂停）",
                "gate".equals(r.getStringParam("pausedNode", ""))
                        && "APPROVAL_REQUIRED".equals(r.getStringParam("pauseReason", "")));
        Files.deleteIfExists(tmp);
    }

    private static void legacyTopLevelAndParamsIgnored() throws Exception {
        WorkflowCheckpointHostSelfTest.TestWorkflow wf = newWf("wf-cfg-legacy");
        Path tmp = writeXml("<moduleConfig>"
                + "<params><expression value=\"gate\"/>"
                + "<merge.m1 value=\"issues:append\"/></params>"
                + "<nodes><node id=\"x\" type=\"join\"/></nodes>"
                + "<edges><edge from=\"x\" to=\"x\"/></edges>"
                + "<approvals><approval id=\"gate\" message=\"m\"/></approvals>"
                + "</moduleConfig>");
        TLAgentWorkflow.myConfig cfg = cfgOf(wf, tmp);
        wf.installConfig(cfg);
        wf.applyModuleParams();
        check("旧写法定性为 legacy 且未装入图",
                wf.legacyConfigDetectedView() && wf.exprNodesView() == null);
        TLMsg r = wf.doWorkflow(wf.createMsg().setParam("userMessage", "hi")
                .setSystemParam("userId", "u1"));
        check("旧配置执行期 fail-fast（workflow_config_legacy）",
                !r.parseBoolean(RESULT, true)
                        && "workflow_config_legacy".equals(r.getStringParam("errorCode", "")));
        Files.deleteIfExists(tmp);
    }

    private static void missingExpressionFallsBackToStaticGraph() throws Exception {
        WorkflowCheckpointHostSelfTest.TestWorkflow wf = newWf("wf-cfg-fallback");
        Path tmp = writeXml("<moduleConfig>"
                + "<modules><module name=\"mergedPoems\" sameClassAs=\"mergeNode\"/></modules>"
                + "<workflow>"
                + "<expression/>"
                + "<nodes><node id=\"mergedPoems\" type=\"join\"/></nodes>"
                + "</workflow></moduleConfig>");
        TLAgentWorkflow.myConfig cfg = cfgOf(wf, tmp);
        wf.installConfig(cfg);
        wf.applyModuleParams();
        TLMsg r = wf.doWorkflow(wf.createMsg().setParam("userMessage", "hi")
                .setSystemParam("userId", "u1"));
        check("<expression/> 缺 value 时回退 workflow 静态图", r.parseBoolean(RESULT, false));
        Files.deleteIfExists(tmp);
    }

    private static void controlModulesAreNotInstantiated() throws Exception {
        WorkflowCheckpointHostSelfTest.TestWorkflow wf = newWf("wf-cfg-noinit");
        Path tmp = writeXml("<moduleConfig>"
                + "<modules>"
                + "<module name=\"mergedPoems\" sameClassAs=\"mergeNode\""
                + " mergeFields=\"issues:append\"/>"
                + "<module name=\"confirmSummary\" sameClassAs=\"approvalNode\""
                + " message=\"确认\"/>"
                + "</modules>"
                + "<workflow><nodes>"
                + "<node id=\"mergedPoems\" type=\"join\"/>"
                + "<node id=\"confirmSummary\" type=\"approval\"/>"
                + "</nodes></workflow></moduleConfig>");
        TLAgentWorkflow.myConfig cfg = cfgOf(wf, tmp);
        wf.installConfig(cfg);
        wf.applyModuleParams();
        wf.initNodesForTest();
        check("控制节点模块不会被 initNodes 实例化",
                !wf.requestedModules.contains("mergedPoems")
                        && !wf.requestedModules.contains("confirmSummary"));
        Files.deleteIfExists(tmp);
    }

    private static void controlModulesImplementBehavior() throws Exception {
        TestMergeNode merge = new TestMergeNode("merged");
        merge.configure("issues:append, score:min");
        TLMsg input = new TLMsg().setParam("upstream", List.of(
                upstream("left", "A", List.of("a"), 5),
                upstream("right", "B", List.of("b"), 3)));
        TLMsg merged = merge.merge(input);
        check("mergeNode 模块真正执行合并", merged.parseBoolean(RESULT, false)
                && merged.getParam("issues") instanceof List
                && ((List<?>) merged.getParam("issues")).size() == 2
                && Double.parseDouble(String.valueOf(merged.getParam("score"))) == 3.0
                && merged.getParam("upstreamResponses") instanceof List
                && ((List<?>) merged.getParam("upstreamResponses")).size() == 2);

        TestApprovalNode gate = new TestApprovalNode("gate");
        gate.configure("确认生成总结？");
        TLMsg approvalInput = new TLMsg()
                .setParam("approvalApproved", false)
                .setParam("upstreamInput", new TLMsg()
                        .setParam("upstreamResponses",
                                List.of("【poetA】\n诗A", "【poetB】\n诗B"))
                        .setParam("score", 5))
                .setParam("mergeFieldNames", List.of("score"));
        TLMsg pending = gate.evaluate(approvalInput);
        TLMsg approved = gate.evaluate(new TLMsg().setParam("approvalApproved", true));
        check("approvalNode 模块真正执行审批判定",
                pending.parseBoolean("pause", false)
                        && "APPROVAL_REQUIRED".equals(pending.getStringParam("pauseReason", ""))
                        && "确认生成总结？".equals(
                                pending.getStringParam("approvalMessage", ""))
                        && "approved".equals(
                                approved.getStringParam("approvalDecision", "")));
        Object ctx = pending.getParam("approvalContext");
        check("审批模块生成审批依据（正文+合并字段）",
                ctx instanceof List
                        && String.valueOf(ctx).contains("诗A")
                        && String.valueOf(ctx).contains("诗B")
                        && String.valueOf(ctx).contains("score=5"));

        CustomApprovalNode custom = new CustomApprovalNode("customGate");
        custom.configure("自定义");
        TLMsg customPending = custom.evaluate(approvalInput);
        check("自定义审批子类可覆盖审批依据",
                customPending.getParam("approvalContext") instanceof List
                        && String.valueOf(customPending.getParam("approvalContext"))
                                .contains("CUSTOM-VIEW"));

        WorkflowCheckpointHostSelfTest.TestWorkflow wf = newWf("wf-cfg-exec");
        String customClass = CustomApprovalNode.class.getName();
        Path tmp = writeXml("<moduleConfig><modules>"
                + "<module name=\"merged\" sameClassAs=\"mergeNode\""
                + " mergeFields=\"issues:append\"/>"
                + "<module name=\"gate\" sameClassAs=\"approvalNode\" message=\"确认\"/>"
                + "<module name=\"customGate\" classfile=\"" + customClass
                + "\" message=\"自定义\"/>"
                + "</modules><workflow><nodes>"
                + "<node id=\"merged\" type=\"join\"/>"
                + "<node id=\"gate\" type=\"approval\"/>"
                + "<node id=\"customGate\" type=\"approval\"/>"
                + "</nodes></workflow></moduleConfig>");
        TLAgentWorkflow.myConfig cfg = cfgOf(wf, tmp);
        wf.installConfig(cfg);
        wf.applyModuleParams();
        wf.fakeModules.put("merged", merge);
        wf.fakeModules.put("gate", gate);
        wf.fakeModules.put("customGate", custom);
        check("宿主通过 classfile 继承关系识别自定义审批子类",
                wf.moduleApprovalParamsView().containsKey("customGate"));
        TLMsg hostMerge = wf.runControlNode(
                new TLWorkflowNode("merged", TLWorkflowNodeType.JOIN), input);
        TLMsg hostGate = wf.runControlNode(
                new TLWorkflowNode("gate", TLWorkflowNodeType.APPROVAL),
                approvalInput);
        TLMsg hostCustom = wf.runControlNode(
                new TLWorkflowNode("customGate", TLWorkflowNodeType.APPROVAL),
                approvalInput);
        check("宿主 runControlNode 调用 mergeNode/approvalNode 模块",
                hostMerge != null && hostMerge.getParam("issues") instanceof List
                        && hostGate != null && hostGate.parseBoolean("pause", false));
        check("宿主透传上游给自定义审批子类（自定义依据生效）",
                hostCustom != null
                        && String.valueOf(hostCustom.getParam("approvalContext"))
                                .contains("CUSTOM-VIEW"));
        Files.deleteIfExists(tmp);
    }

    /**
     * 2026-12-12：审批依据改为模板方法——基类标准提取（upstreamResponses/合并字段/原始上游），
     * 子类只覆盖 renderApprovalContext 做展示；总量裁剪统一由基类兜底（旧子类覆盖
     * buildApprovalContext 仍兼容，见 CustomApprovalNode 用例）。
     */
    private static void approvalContextHookReceivesExtractedInput() {
        HookApprovalNode hook = new HookApprovalNode("hookGate");
        hook.configure("确认");
        TLMsg input = new TLMsg()
                .setParam("approvalApproved", false)
                .setParam("upstreamInput", new TLMsg()
                        .setParam("upstreamResponses",
                                List.of("【poetA】\n诗A", "【poetB】\n诗B"))
                        .setParam("score", 5))
                .setParam("mergeFieldNames", List.of("score"));
        TLMsg pending = hook.evaluate(input);
        check("钩子收到标准提取的上游正文", hook.lastCtx != null
                && hook.lastCtx.upstreamResponses().size() == 2
                && hook.lastCtx.upstreamResponses().get(0).contains("诗A")
                && hook.lastCtx.upstreamResponses().get(1).contains("诗B"));
        check("钩子收到白名单合并字段", hook.lastCtx != null
                && hook.lastCtx.mergeFields().get("score") instanceof Number
                && ((Number) hook.lastCtx.mergeFields().get("score")).intValue() == 5);
        check("自定义渲染结果进入审批依据（调用方不用自己提取）",
                String.valueOf(pending.getParam("approvalContext")).contains("HOOK"));

        // 无 upstreamInput 时回退直接上游 aiResponse，并补【节点名】前缀
        HookApprovalNode fallback = new HookApprovalNode("hookGate2");
        fallback.configure("确认");
        fallback.evaluate(new TLMsg()
                .setParam("approvalApproved", false)
                .setParam("upstream", List.of(upstream("left", "out-a", List.of(), 1))));
        check("无合并产物时回退直接上游 aiResponse 并补【节点名】",
                fallback.lastCtx != null
                        && fallback.lastCtx.upstreamResponses().size() == 1
                        && fallback.lastCtx.upstreamResponses().get(0).startsWith("【left】")
                        && fallback.lastCtx.upstreamResponses().get(0).contains("out-a"));

        // 自定义渲染返回超长/超多段落：基类统一裁剪（单条 2000 / 最多 10 节 / 总预算 8000）
        HookApprovalNode cap = new HookApprovalNode("hookGate3");
        cap.configure("确认");
        cap.huge = true;
        TLMsg capped = cap.evaluate(input);
        Object ctx = capped.getParam("approvalContext");
        List<?> sections = ctx instanceof List ? (List<?>) ctx : List.of();
        int total = 0;
        for (Object o : sections) total += String.valueOf(o).length();
        check("自定义渲染也受总量裁剪（最多 10 节、总预算 8000 字）",
                sections.size() <= 10 && total <= 8100);
    }

    private static Map<String, Object> upstream(String nodeId, String response,
                                                List<String> issues, int score) {
        TLMsg output = new TLMsg().setParam("aiResponse", response)
                .setParam("issues", issues).setParam("score", score);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("nodeId", nodeId);
        item.put("output", output);
        return item;
    }

    static final class TestMergeNode extends TLWorkflowMergeNode {
        TestMergeNode(String name) { super(name); }

        void configure(String mergeFields) {
            params = new LinkedHashMap<>();
            params.put("mergeFields", mergeFields);
            setModuleParams();
        }

        TLMsg merge(TLMsg input) {
            return checkMsgAction(null, input.setAction("merge"));
        }
    }

    /** 新扩展点：只覆盖 renderApprovalContext，验证基类提取结果直接可用。 */
    static final class HookApprovalNode extends TLWorkflowApprovalNode {
        ApprovalContext lastCtx;
        boolean huge;

        HookApprovalNode(String name) { super(name); }

        void configure(String message) {
            params = new LinkedHashMap<>();
            params.put("message", message);
            setModuleParams();
        }

        TLMsg evaluate(TLMsg input) {
            return checkMsgAction(null, input.setAction("evaluate"));
        }

        @Override
        protected List<String> renderApprovalContext(ApprovalContext ctx) {
            lastCtx = ctx;
            if (huge) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < 3000; i++) sb.append('x');
                List<String> out = new ArrayList<>();
                for (int i = 0; i < 20; i++) out.add("HOOK-" + i + "-" + sb);
                return out;
            }
            return List.of("HOOK: " + ctx.upstreamResponses().size()
                    + " 段, fields=" + ctx.mergeFields());
        }
    }

    static final class CustomApprovalNode extends TLWorkflowApprovalNode {
        CustomApprovalNode(String name) { super(name); }

        void configure(String message) {
            params = new LinkedHashMap<>();
            params.put("message", message);
            setModuleParams();
        }

        TLMsg evaluate(TLMsg input) {
            return checkMsgAction(null, input.setAction("evaluate"));
        }

        @Override
        protected List<String> buildApprovalContext(TLMsg input) {
            return List.of("CUSTOM-VIEW");
        }
    }

    static final class TestApprovalNode extends TLWorkflowApprovalNode {
        TestApprovalNode(String name) { super(name); }

        void configure(String message) {
            params = new LinkedHashMap<>();
            params.put("message", message);
            setModuleParams();
        }

        TLMsg evaluate(TLMsg input) {
            return checkMsgAction(null, input.setAction("evaluate"));
        }
    }

    private static void controlNodeClassesRejectAgentCalls() {
        TLMsg r1 = new TLWorkflowMergeNode("m").checkMsgAction(null, new TLMsg());
        TLMsg r2 = new TLWorkflowApprovalNode("a").checkMsgAction(null, new TLMsg());
        check("mergeNode 类拒绝 Agent 调用", r1 != null
                && !r1.parseBoolean(RESULT, true)
                && r1.getStringParam("error", "").contains("control node"));
        check("approvalNode 类拒绝 Agent 调用", r2 != null
                && !r2.parseBoolean(RESULT, true)
                && r2.getStringParam("error", "").contains("control node"));
    }

    // ======================== helpers ========================

    private static WorkflowCheckpointHostSelfTest.TestWorkflow newWf(String name) {
        return new WorkflowCheckpointHostSelfTest.TestWorkflow(
                name, new WorkflowCheckpointHostSelfTest.InMemoryStore());
    }

    private static TLAgentWorkflow.myConfig cfgOf(WorkflowCheckpointHostSelfTest.TestWorkflow wf,
                                                  Path path) {
        TLAgentWorkflow.myConfig cfg = wf.new myConfig(path.toString(), "");
        cfg.parse(path.toString());
        return cfg;
    }

    private static Path writeXml(String xml) throws Exception {
        Path tmp = Files.createTempFile("wf-cfg-", ".xml");
        Files.write(tmp, xml.getBytes(StandardCharsets.UTF_8));
        return tmp;
    }

    @SuppressWarnings("unchecked")
    private static String moduleAttr(TLAgentWorkflow.myConfig cfg, String id, String key) {
        Object v = cfg.getModulesClass().get(id);
        return v instanceof Map ? ((Map<String, String>) v).get(key) : null;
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
