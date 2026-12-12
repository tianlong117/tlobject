package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.aiagent.TLToolManager;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 「继续」按 stopped 轮续跑工作流的自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-12）：用户主动停止后，下一轮模型判断"继续"时重新调用工作流并带
 * {@code resumeStoppedRound=<停止轮 roundId>}；宿主按（owner, 会话, 工作流名）找回该轮
 * 被中断的 run，用同一 run 从快照续跑（已完成节点不重跑），绝不静默新建 run。
 * 本测覆盖：
 * <ul>
 *   <li>命中 INTERRUPTED run → resumeInternal 续跑，run 数不变、终态 COMPLETED；</li>
 *   <li>找不到可续 run / owner 不符 / 会话不符 → 明确报错（不新建 run）；</li>
 *   <li>停在审批节点 → 返回 APPROVAL_REQUIRED 的 paused 结果，不自动批准、run 保持 INTERRUPTED；</li>
 *   <li>工作流 agent 的工具 schema 暴露 resumeStoppedRound，普通 agent 不暴露。</li>
 * </ul>
 *
 * <p>失败退出码 1。
 */
public class WorkflowStoppedResumeSelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;
    static final String WF = "wf-stopped-selftest";

    public static void main(String[] args) throws Exception {
        resumeByStoppedRound();
        resumeNotFoundCases();
        approvalPausedStaysForManualApprove();
        toolSchemaExposesResumeParam();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    // ==================== 1. 正常续跑 ====================

    static void resumeByStoppedRound() {
        WorkflowCheckpointHostSelfTest.InMemoryStore store =
                new WorkflowCheckpointHostSelfTest.InMemoryStore();
        WorkflowCheckpointHostSelfTest.TestWorkflow wf =
                new WorkflowCheckpointHostSelfTest.TestWorkflow(WF, store);
        String tid = "wf_stopped_1";
        prepareRun(store, wf, tid, "stoppedRound1", "u1", "s1", "NODE_FAILED", "j");
        int runsBefore = store.runCount();

        TLMsg ret = wf.doWorkflow(resumeMsg(wf, "u1", "s1", "stoppedRound1"));
        check("按 stopped 轮续跑成功", ret != null && ret.parseBoolean(RESULT, false));
        check("返回同一 run 的 threadId", tid.equals(ret.getStringParam("threadId", "")));
        check("不新建 run", store.runCount() == runsBefore);
        check("续跑后 run 终态 COMPLETED", "COMPLETED".equals(store.statusOf(tid)));
    }

    // ==================== 2. 找不到可续 run ====================

    static void resumeNotFoundCases() {
        WorkflowCheckpointHostSelfTest.InMemoryStore store =
                new WorkflowCheckpointHostSelfTest.InMemoryStore();
        WorkflowCheckpointHostSelfTest.TestWorkflow wf =
                new WorkflowCheckpointHostSelfTest.TestWorkflow(WF, store);
        prepareRun(store, wf, "wf_stopped_2", "roundA", "u1", "s1", "NODE_FAILED", "j");

        TLMsg miss = wf.doWorkflow(resumeMsg(wf, "u1", "s1", "no-such-round"));
        check("无匹配 stopped 轮 → 明确报错",
                !miss.parseBoolean(RESULT, true)
                        && "workflow_resume_not_found".equals(
                                miss.getStringParam("errorCode", "")));

        TLMsg wrongOwner = wf.doWorkflow(resumeMsg(wf, "u2", "s1", "roundA"));
        check("owner 不符 → 找不到（不越权续跑）",
                !wrongOwner.parseBoolean(RESULT, true)
                        && "workflow_resume_not_found".equals(
                                wrongOwner.getStringParam("errorCode", "")));

        TLMsg wrongSession = wf.doWorkflow(resumeMsg(wf, "u1", "s2", "roundA"));
        check("会话不符 → 找不到",
                !wrongSession.parseBoolean(RESULT, true)
                        && "workflow_resume_not_found".equals(
                                wrongSession.getStringParam("errorCode", "")));
        check("错误路径不新建 run", store.runCount() == 1);
        check("错误路径不动原 run 状态", "INTERRUPTED".equals(store.statusOf("wf_stopped_2")));
    }

    // ==================== 3. 审批暂停 ====================

    static void approvalPausedStaysForManualApprove() {
        WorkflowCheckpointHostSelfTest.InMemoryStore store =
                new WorkflowCheckpointHostSelfTest.InMemoryStore();
        WorkflowCheckpointHostSelfTest.TestWorkflow wf =
                new WorkflowCheckpointHostSelfTest.TestWorkflow(WF, store);
        String tid = "wf_stopped_3";
        prepareRun(store, wf, tid, "roundB", "u1", "s1",
                TLAgentWorkflow.PAUSE_APPROVAL_REQUIRED, "j");

        TLMsg ret = wf.doWorkflow(resumeMsg(wf, "u1", "s1", "roundB"), false);
        check("审批暂停 → 返回 APPROVAL_REQUIRED",
                ret != null && TLAgentWorkflow.PAUSE_APPROVAL_REQUIRED.equals(
                        ret.getStringParam("pauseReason", "")));
        check("审批暂停 → 带 pausedNode", "j".equals(ret.getStringParam("pausedNode", "")));
        check("审批暂停不自动批准（run 仍 INTERRUPTED）",
                "INTERRUPTED".equals(store.statusOf(tid)));
    }

    // ==================== 4. 工具 schema ====================

    static void toolSchemaExposesResumeParam() throws Exception {
        Method m = TLToolManager.class.getDeclaredMethod(
                "buildAgentParamSchema", TLBaseModule.class);
        m.setAccessible(true);
        TLToolManager tm = new TLToolManager("tm-probe");
        @SuppressWarnings("unchecked")
        Map<String, Object> wfSchema = (Map<String, Object>) m.invoke(
                tm, new TLAgentWorkflow("wf-probe"));
        check("工作流 agent 工具 schema 暴露 resumeStoppedRound",
                wfSchema != null && wfSchema.containsKey("resumeStoppedRound"));
        @SuppressWarnings("unchecked")
        Map<String, Object> plainSchema = (Map<String, Object>) m.invoke(tm, new PlainAgent());
        check("普通 agent 工具 schema 不暴露该参数",
                plainSchema != null && !plainSchema.containsKey("resumeStoppedRound"));
    }

    // ==================== 夹具 ====================

    /** 建一条 INTERRUPTED 的 run（图=单 JOIN 节点，内置执行，无需 fake 模块）。 */
    static void prepareRun(WorkflowCheckpointHostSelfTest.InMemoryStore store,
                           TLAgentWorkflow wf, String tid, String roundId,
                           String owner, String session, String snapshotReason,
                           String snapshotNode) {
        Map<String, TLWorkflowNode> graph = new LinkedHashMap<>();
        graph.put("j", new TLWorkflowNode("j", TLWorkflowNodeType.JOIN));
        String graphJson = TLWorkflowGraphCodec.encode(graph, new ArrayList<>());
        store.beginRun(tid, WF, owner, session, session, roundId,
                graphJson, TLWorkflowGraphCodec.hashJson(graphJson), "{}", 5, 0);
        TLWorkflowSnapshot snap = new TLWorkflowSnapshot();
        snap.reason = snapshotReason;
        snap.nodeId = snapshotNode;
        store.appendSnapshot(tid, snap);
        store.finishRun(tid, "INTERRUPTED", snapshotReason);
    }

    static TLMsg resumeMsg(TLAgentWorkflow wf, String userId, String sessionId, String roundId) {
        return wf.createMsg()
                .setSystemParam("userId", userId)
                .setSystemParam(AI_P_SESSIONID, sessionId)
                .setParam("resumeStoppedRound", roundId);
    }

    static final class PlainAgent extends TLBaseModule {
        PlainAgent() { super("plain-probe"); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
    }

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  ✓ " + name); }
        else { failed++; System.out.println("  ✗ " + name); }
    }
}
