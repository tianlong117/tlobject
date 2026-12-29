package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 工作流审批恢复后进度事件 runId 稳定性自测（runnable main，无 JUnit）。
 *
 * <p>2026-12-29 真机：审批节点「确认评审」批准后继续运行到完成，但 WebUI 进度面板里该行一直停在
 * 「· 确认评审 READY」没变绿。根因：进度面板按 runId 分组（app.js applyWorkflowProgress），
 * 首次运行 publisher 的 runId = {@code name_nanoTime}，resumeInternal 又新建 publisher 用了一个
 * 新的 {@code name_nanoTime} → 恢复后的 DONE 事件落到另一个面板，原面板的审批节点行永远 READY。</p>
 *
 * <p>契约：checkpoint 可用的 run 以 threadId 作为 progress runId（首次运行与审批/断点恢复共用），
 * 恢复后 confirmSummary DONE 等事件落回同一面板；无 checkpoint 的运行保持 name_nanoTime 不变。</p>
 */
public class WorkflowResumeProgressRunIdSelfTest implements TLAiAgentParamString {
    private static int passed = 0, failed = 0;

    public static void main(String[] args) {
        approveResumeKeepsSameProgressRunId();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        System.exit(failed > 0 ? 1 : 0);
    }

    private static void approveResumeKeepsSameProgressRunId() {
        WorkflowCheckpointHostSelfTest.InMemoryStore store =
                new WorkflowCheckpointHostSelfTest.InMemoryStore();
        TestWorkflow wf = new TestWorkflow("poemWorkflow", store);

        Map<String, Map<String, String>> nodes = new LinkedHashMap<>();
        Map<String, String> gate = new LinkedHashMap<>();
        gate.put("type", "APPROVAL");
        nodes.put("gate", gate);
        Map<String, String> after = new LinkedHashMap<>();
        after.put("type", "JOIN");
        nodes.put("after", after);
        List<Map<String, String>> edges = new ArrayList<>();
        Map<String, String> e = new LinkedHashMap<>();
        e.put("from", "gate");
        e.put("to", "after");
        edges.add(e);

        TLMsg msg = wf.createMsg().setParam("userMessage", "hi")
                .setParam("nodes", nodes).setParam("edges", edges);
        msg.setSystemParam("userId", "u1");
        msg.setSystemParam(AI_P_SESSIONID, "sess-1");
        msg.setSystemParam("rootSessionId", "sess-1");

        TLMsg first = wf.doWorkflow(msg);
        String tid = first.getStringParam("threadId", "");
        check("首次运行在审批节点暂停", "gate".equals(first.getStringParam("pausedNode", "")));

        List<TLMsg> firstEvents = wf.bus.progressEvents();
        check("首轮发出进度事件", !firstEvents.isEmpty());
        String firstRunId = firstEvents.isEmpty() ? "" : firstEvents.get(0).getStringParam("runId", "");
        boolean firstSame = !firstRunId.isEmpty() && firstEvents.stream()
                .allMatch(m -> firstRunId.equals(m.getStringParam("runId", "")));
        check("首轮进度事件 runId 一致: " + firstRunId, firstSame);
        check("checkpoint run 的进度 runId 即 threadId（面板键与 run 一致）: runId=" + firstRunId
                + " tid=" + tid, !tid.isEmpty() && tid.equals(firstRunId));

        int before = wf.bus.progressEvents().size();
        TLMsg approve = wf.doWorkflowApprove(wf.createMsg()
                .setSystemParam("userId", "u1").setSystemParam("workflowThreadId", tid));
        check("approve 后工作流完成", approve != null && approve.parseBoolean(RESULT, false));

        List<TLMsg> all = wf.bus.progressEvents();
        List<TLMsg> resumeEvents = new ArrayList<>(all.subList(Math.min(before, all.size()), all.size()));
        check("恢复后发出进度事件", !resumeEvents.isEmpty());
        boolean resumeSame = !resumeEvents.isEmpty() && resumeEvents.stream()
                .allMatch(m -> firstRunId.equals(m.getStringParam("runId", "")));
        check("恢复后进度事件沿用首轮 runId（同一面板才能收到 DONE）: " + runIds(resumeEvents),
                resumeSame);

        boolean gateDone = false, workflowDone = false;
        for (TLMsg ev : resumeEvents) {
            if ("gate".equals(ev.getStringParam("nodeId", ""))
                    && "DONE".equals(ev.getStringParam("status", ""))) gateDone = true;
            if ("_workflow".equals(ev.getStringParam("nodeId", ""))
                    && "DONE".equals(ev.getStringParam("status", ""))) workflowDone = true;
        }
        check("恢复事件包含审批节点 DONE（面板行变绿）", gateDone);
        check("恢复事件包含工作流 DONE", workflowDone);
    }

    private static String runIds(List<TLMsg> events) {
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        for (TLMsg m : events) ids.add(m.getStringParam("runId", ""));
        return ids.toString();
    }

    // ======================== 夹具 ========================

    static final class FakeBus implements IObject {
        final List<TLMsg> events = new CopyOnWriteArrayList<>();

        @Override public String getName() { return "msgBus"; }

        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) {
            events.add(msg);
            return new TLMsg().setParam(RESULT, true);
        }

        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            events.add(msg);
            return new TLMsg().setParam(RESULT, true);
        }

        List<TLMsg> progressEvents() {
            List<TLMsg> out = new ArrayList<>();
            for (TLMsg m : events)
                if (WORKFLOW_PROGRESS_TOPIC.equals(m.getAction())) out.add(m);
            return out;
        }
    }

    static final class TestWorkflow extends TLAgentWorkflow {
        final WorkflowCheckpointStore store;
        final FakeBus bus = new FakeBus();

        TestWorkflow(String name, WorkflowCheckpointStore store) {
            super(name);
            this.store = store;
            this.checkpointEnabled = true;
        }

        @Override protected WorkflowCheckpointStore createCheckpointStore() { return store; }

        @Override protected Object getModuleInFactory(String moduleName) {
            return "msgBus".equals(moduleName) ? bus : super.getModuleInFactory(moduleName);
        }

        /** 无工厂测试：拦截默认 threadPool 投递，同步执行 task（不经真实线程池）。 */
        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            if (TLParamString.DEFAULTTHREADPOOL.equals(moduleName) && msg != null
                    && TLParamString.THREADPOOL_EXECUTE.equals(msg.getAction())) {
                Object taskMsg = msg.getParam(TLParamString.THREADPOOL_P_TASKMSG);
                Object toWho = msg.getParam(TLParamString.THREADPOOL_P_TASKMODULE);
                if (toWho instanceof IObject && taskMsg instanceof TLMsg)
                    ((IObject) toWho).getMsg(this, (TLMsg) taskMsg);
                return createMsg();
            }
            return super.putMsg(moduleName, msg);
        }
    }

    private static void check(String desc, boolean ok) {
        if (ok) { passed++; System.out.println("[PASS] " + desc); }
        else { failed++; System.out.println("[FAIL] " + desc); }
    }
}
