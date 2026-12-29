package cn.tianlong.tlobject.aiagent.workflow;

import cn.tianlong.tlobject.aiagent.TLAgentInput;
import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLParamString;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 工作流节点输入不受调用方 agentInput 信封污染自测（runnable main，无 JUnit）。
 *
 * <p>2026-12-29 真机回归：poemWorkflow 的 judgeA/judgeB/poetc 全部返回「没有收到待评审的诗稿原文」，
 * 第一轮爱情诗没有终评。根因：主控把工作流当 agent 工具调用时，TLToolExecutor 在消息 args 里放了
 * {@code agentInput} 信封（task=原始任务）；它随 {@code buildWorkflowInput → buildNodeInput → runAgentNode}
 * 被透传给每个节点。节点 Agent 的 {@code TLAiAgent.prepareChat} 见到 args 里有 {@code agentInput}
 * 就渲染它当 userMessage（覆盖工作流算好的「上游正文」userMessage）——下游节点只看到原始任务，
 * 看不到上游诗稿/评审。</p>
 *
 * <p>契约：{@code runAgentNode} 下发给节点 Agent 的消息必须剥掉调用方信封 {@code agentInput}，
 * 让节点 Agent 按工作流算好的 {@code userMessage}（有上游正文则用上游，否则原始任务）走 legacy 路径。</p>
 */
public class WorkflowNodeInputEnvelopeSelfTest implements TLAiAgentParamString {
    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        upstreamNodeSeesPoemNotCallerEnvelope();
        nodeWithoutUpstreamFallsBackToOriginalTask();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        System.exit(failed > 0 ? 1 : 0);
    }

    /** 有上游正文（poetA -> judgeA）：节点消息不得携带调用方 agentInput，有效提示词是上游正文。 */
    private static void upstreamNodeSeesPoemNotCallerEnvelope() throws Exception {
        String originalTask = "写两首现代爱情诗：一首含蓄克制，一首直白热烈。";
        String poem = "【poetA】\n《未寄》\n我把你的名字\n写了又划掉";
        CapturingAgent judge = new CapturingAgent("judgeA");
        TestWorkflow wf = new TestWorkflow("poemWorkflow", judge);

        TLMsg nodeInput = baseNodeInput(originalTask);
        nodeInput.setParam("upstreamResponses", new ArrayList<>(List.of(poem)));

        TLMsg msg = dispatch(wf, judge, nodeInput);

        check("节点收到消息", msg != null);
        check("节点消息不携带调用方 agentInput 信封",
                msg != null && msg.getParam(AI_P_AGENTINPUT) == null);
        check("节点 userMessage 为上游正文",
                msg != null && poem.equals(msg.getStringParam(AI_P_USERMESSAGE, "")));
        // 复刻 TLAiAgent.prepareChat 的选择逻辑：见 agentInput 就渲染它，否则用 userMessage
        check("节点有效提示词包含上游诗稿（不是只看到原始任务）",
                msg != null && effectiveUserMessage(msg).contains("我把你的名字"));
    }

    /** 无上游节点（poetA/poetB）：剥掉信封后仍按原始任务执行。 */
    private static void nodeWithoutUpstreamFallsBackToOriginalTask() throws Exception {
        String originalTask = "写两首现代爱情诗：一首含蓄克制，一首直白热烈。";
        CapturingAgent poet = new CapturingAgent("poetA");
        TestWorkflow wf = new TestWorkflow("poemWorkflow", poet);

        TLMsg msg = dispatch(wf, poet, baseNodeInput(originalTask));

        check("无上游节点收到消息", msg != null);
        check("无上游节点消息也不携带调用方 agentInput 信封",
                msg != null && msg.getParam(AI_P_AGENTINPUT) == null);
        check("无上游节点仍以原始任务为 userMessage",
                msg != null && originalTask.equals(msg.getStringParam(AI_P_USERMESSAGE, "")));
        check("无上游节点有效提示词为原始任务",
                msg != null && effectiveUserMessage(msg).equals(originalTask));
    }

    // ======================== 夹具 ========================

    private static TLMsg baseNodeInput(String originalTask) {
        TLMsg in = new TLMsg();
        in.setParam("userMessage", originalTask);
        // 调用方参数（applyToolTask 后的结果 + 执行器附加的 agentInput 信封）
        in.setParam("task", originalTask);
        Map<String, Object> agentInput = new LinkedHashMap<>();
        agentInput.put("schemaVersion", "1");
        agentInput.put("task", originalTask);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("from", "agent");
        meta.put("userId", "u1");
        meta.put("sessionId", "biz:sid1");
        meta.put("roundId", "r1");
        agentInput.put("meta", meta);
        in.setParam(AI_P_AGENTINPUT, agentInput);
        in.setSystemParam(AI_P_SESSIONID, "poemWorkflow_judgeA:biz:sid1");
        in.setSystemParam("rootSessionId", "sid1");
        in.setSystemParam("userId", "u1");
        in.setSystemParam(AI_P_ROUNDID, "r1");
        return in;
    }

    private static TLMsg dispatch(TestWorkflow wf, CapturingAgent agent, TLMsg nodeInput)
            throws Exception {
        TLWorkflowNode node = new TLWorkflowNode(agent.getName(), TLWorkflowNodeType.AGENT);
        TLWorkflowEngine.NodeTask task = wf.runAgentNode(node, nodeInput);
        if (!agent.latch.await(3, TimeUnit.SECONDS)) return null;
        // 等 ThreadTask 收尾（node 侧已经记录完消息）
        if (task != null) {
            long deadline = System.currentTimeMillis() + 2000;
            while (!task.isOver() && System.currentTimeMillis() < deadline) Thread.sleep(10);
        }
        return agent.received.get();
    }

    /** 复刻 TLAiAgent.prepareChat 的用户消息来源选择（agentInput 存在则渲染它，否则 userMessage）。 */
    @SuppressWarnings("unchecked")
    private static String effectiveUserMessage(TLMsg msg) {
        Object raw = msg.getParam(AI_P_AGENTINPUT);
        if (raw instanceof Map) {
            List<String> errs = new ArrayList<>();
            Map<String, Object> norm = TLAgentInput.normalize((Map<String, Object>) raw, errs);
            if (norm != null && errs.isEmpty()) return TLAgentInput.renderForPrompt(norm);
        }
        return msg.getStringParam(AI_P_USERMESSAGE, "");
    }

    static final class CapturingAgent extends TLBaseModule {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<TLMsg> received = new AtomicReference<>();

        CapturingAgent(String name) { super(name); }

        @Override protected TLBaseModule init() { return this; }

        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }

        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            received.set(msg);
            latch.countDown();
            return createMsg().setParam(RESULT, true).setParam(AI_P_RESPONSE, "ok");
        }

        @Override public void putLog(String content, LogLevel logLevel) { }

        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    static final class TestWorkflow extends TLAgentWorkflow {
        private final CapturingAgent agent;

        TestWorkflow(String name, CapturingAgent agent) {
            super(name);
            this.agent = agent;
        }

        @Override protected Object getMyModule(String moduleName) {
            if (agent.getName().equals(moduleName)) return agent;
            return super.getMyModule(moduleName);
        }

        /** 无工厂测试：拦截默认 threadPool 投递，直接在独立线程执行节点消息（不经真实线程池）。 */
        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            if (TLParamString.DEFAULTTHREADPOOL.equals(moduleName) && msg != null
                    && TLParamString.THREADPOOL_EXECUTE.equals(msg.getAction())) {
                Object taskMsg = msg.getParam(TLParamString.THREADPOOL_P_TASKMSG);
                Object toWho = msg.getParam(TLParamString.THREADPOOL_P_TASKMODULE);
                if (toWho instanceof IObject && taskMsg instanceof TLMsg) {
                    final TLMsg tm = (TLMsg) taskMsg;
                    Thread t = new Thread(() -> ((IObject) toWho).getMsg(this, tm), "test-node-thread");
                    t.setDaemon(true);
                    t.start();
                }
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
