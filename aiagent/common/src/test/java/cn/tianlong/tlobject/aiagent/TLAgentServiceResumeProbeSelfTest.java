package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * agentService：会话断点探测/丢弃联动自测（runnable main，无 JUnit）。
 *
 * <p>守：doResume 把本轮"作为工具调用"的未完成工作流带进 data.workflowRuns；
 * 丢弃断点时把 roundId 作为 expectedRoundId 传给 SessionManager（目标轮漂移保护），
 * 成功后 abort 本轮可恢复 run；abort 失败只附带 warning，不影响丢弃成功语义。
 */
public class TLAgentServiceResumeProbeSelfTest implements TLParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        resumeExposesWorkflowRuns();
        resumeOmitsNonToolRuns();
        discardPassesExpectedRoundAndAborts();
        discardAbortFailureIsWarningOnly();

        System.out.println("\n结果: 通过=" + passed + ", 失败=" + failed);
        if (failed > 0) System.exit(1);
    }

    private static void resumeExposesWorkflowRuns() {
        TestService svc = new TestService();
        svc.responses.put("findIncomplete", incomplete("r1"));
        svc.probeRuns = List.of(probeRun("t1", "poemWorkflow", "INTERRUPTED", true));

        TLMsg r = svc.call("resume", new TLMsg().setParam("userId", "u1"));
        check("doResume 成功", r.parseBoolean("success", false));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) r.getParam("data");
        check("data 带 roundId", data != null && "r1".equals(data.get("roundId")));
        @SuppressWarnings("unchecked")
        List<Object> runs = data == null ? null : (List<Object>) data.get("workflowRuns");
        check("data 带 workflowRuns（含名称/状态/可恢复）", runs != null && runs.size() == 1
                && "poemWorkflow".equals(((Map<?, ?>) runs.get(0)).get("name"))
                && "INTERRUPTED".equals(((Map<?, ?>) runs.get(0)).get("status"))
                && Boolean.TRUE.equals(((Map<?, ?>) runs.get(0)).get("resumable")));
    }

    private static void resumeOmitsNonToolRuns() {
        TestService svc = new TestService();
        svc.responses.put("findIncomplete", incomplete("r2"));
        svc.probeRuns = new ArrayList<>();   // 非工具调用的 run 由 probe 实现过滤后为空
        TLMsg r = svc.call("resume", new TLMsg().setParam("userId", "u1"));
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) r.getParam("data");
        check("没有工具调用 run 时 data 不带 workflowRuns", data != null
                && !data.containsKey("workflowRuns"));
    }

    private static void discardPassesExpectedRoundAndAborts() {
        TestService svc = new TestService();
        svc.responses.put("findIncomplete", incomplete("r3"));
        svc.responses.put("discardOpenRound", new TLMsg().setParam(RESULT, true));
        svc.probeRuns = List.of(probeRun("t3", "poemWorkflow", "INTERRUPTED", true));

        TLMsg r = svc.call("discardCheckpoint", new TLMsg()
                .setParam("sessionId", "s1").setParam("userId", "u1"));
        check("丢弃成功", r.parseBoolean("success", false) && r.parseBoolean("checkpointDiscarded", false));
        TLMsg discard = svc.lastSessionMsg("discardOpenRound");
        check("discardOpenRound 带 expectedRoundId", discard != null
                && "r3".equals(discard.getStringParam("expectedRoundId", "")));
        check("丢弃成功后 abort 本轮 run", svc.aborted.contains("t3"));
        check("无 abort 失败字段", !r.containsParam("workflowAbortError"));
    }

    private static void discardAbortFailureIsWarningOnly() {
        TestService svc = new TestService();
        svc.responses.put("findIncomplete", incomplete("r4"));
        svc.responses.put("discardOpenRound", new TLMsg().setParam(RESULT, true));
        svc.probeRuns = List.of(probeRun("t4", "poemWorkflow", "INTERRUPTED", true));
        svc.abortOk = false;

        TLMsg r = svc.call("discardCheckpoint", new TLMsg()
                .setParam("sessionId", "s1").setParam("userId", "u1"));
        check("abort 失败不影响丢弃成功", r.parseBoolean("success", false)
                && r.parseBoolean("checkpointDiscarded", false));
        check("abort 失败写 workflowAbortError", r.containsParam("workflowAbortError")
                && r.getStringParam("workflowAbortError", "").contains("t4"));
    }

    // ======================== 测试替身 ========================

    static class TestService extends TLAgentService {
        final Map<String, TLMsg> responses = new LinkedHashMap<>();
        final List<TLMsg> sessionMsgs = new ArrayList<>();
        final List<String> aborted = new ArrayList<>();
        List<Map<String, Object>> probeRuns;
        boolean abortOk = true;

        TestService() { super("resumeProbeSelfTest"); }

        TLMsg call(String action, TLMsg msg) {
            msg.setAction(action);
            return checkMsgAction(null, msg);
        }

        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            if ("sessionManager".equals(moduleName)) {
                sessionMsgs.add(msg);
                TLMsg r = responses.get(msg.getAction());
                return r == null ? new TLMsg().setParam(RESULT, true) : r;
            }
            return super.putMsg(moduleName, msg);
        }

        TLMsg lastSessionMsg(String action) {
            TLMsg last = null;
            for (TLMsg m : sessionMsgs) if (action.equals(m.getAction())) last = m;
            return last;
        }

        @Override
        protected List<Map<String, Object>> probeWorkflowRuns(String userId, String roundId) {
            return probeRuns;
        }

        /** 本测试不模拟运行中会话（运行中跳过断点的用例见 RunningSessionNotCheckpointSelfTest）。 */
        @Override
        protected boolean isSessionRunning(TLMsg msg, String sessionId) {
            return false;
        }

        @Override
        protected boolean abortWorkflowRun(String userId, String workflowName, String threadId) {
            aborted.add(threadId);
            return abortOk;
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    private static TLMsg incomplete(String roundId) {
        return new TLMsg().setParam(RESULT, true)
                .setParam("sessionId", "s1")
                .setParam("roundId", roundId)
                .setParam("state", "checkpoint")
                .setParam("agentName", "aiagent_master")
                .setParam("userMessage", "hi")
                .setParam("savedAt", 1L)
                .setParam("iteration", 1);
    }

    private static Map<String, Object> probeRun(String threadId, String name,
                                                String status, boolean resumable) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("threadId", threadId);
        m.put("name", name);
        m.put("status", status);
        m.put("resumable", resumable);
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
