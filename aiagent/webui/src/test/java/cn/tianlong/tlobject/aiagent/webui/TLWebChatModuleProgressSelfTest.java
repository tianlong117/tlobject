package cn.tianlong.tlobject.aiagent.webui;

import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.servletutils.clientinterface.TLWebChannel;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

/**
 * WebUI 工具进度消费者自测（runnable main，无 JUnit——仓库惯例）。
 * 判定：工具 worker 调用 onToolProgress 必须立即返回，慢 channel 的 write 在 writer 线程完成。
 * 失败退出码 1。
 */
public class TLWebChatModuleProgressSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        TLWebChatModule module = new TLWebChatModule("progressSelfTest");
        BlockingChannel ch = new BlockingChannel(800);
        module.registerEventsChannel("u1", ch);

        TLMsg evt = new TLMsg()
                .setAction(TOOL_PROGRESS_TOPIC)
                .setParam("userId", "u1")
                .setParam("sessionId", "s1")
                .setParam("executionId", "e1")
                .setParam("toolCallId", "c1")
                .setParam("toolName", "browser")
                .setParam("toolDisplayName", "浏览器")
                .setParam("index", 0)
                .setParam("total", 1)
                .setParam("status", TOOL_STATUS_STARTING);

        Method m = TLWebChatModule.class.getDeclaredMethod(
                "checkMsgAction", Object.class, TLMsg.class);
        m.setAccessible(true);

        long t0 = System.currentTimeMillis();
        m.invoke(module, null, evt);
        long elapsed = System.currentTimeMillis() - t0;
        check("onToolProgress 不等待慢 channel（elapsed=" + elapsed + "ms）", elapsed < 300);

        long deadline = System.currentTimeMillis() + 3000;
        while (ch.json == null && System.currentTimeMillis() < deadline) Thread.sleep(20);
        check("writer 最终写出事件", ch.json != null);
        check("事件类型正确", ch.json != null && ch.json.contains("\"type\":\"toolProgress\""));
        check("事件不含工具 output", ch.json != null && !ch.json.contains("\"output\""));
        check("工具名正确", ch.json != null && ch.json.contains("\"toolName\":\"browser\""));
        check("工具进度透传 toolDisplayName",
                ch.json != null && ch.json.contains("\"toolDisplayName\":\"浏览器\""));

        streamToolEvent();
        historyToolDisplayName();
        workflowProgress();
        workflowApproval();
        broadcast();
        dynamicPlanForwarding();

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    /** 流式工具完成事件（toolEvent）必须把 toolDisplayName 透传到 SSE（前端卡片标题用）。 */
    @SuppressWarnings("unchecked")
    private static void streamToolEvent() throws Exception {
        TLWebChatModule module = new TLWebChatModule("streamToolEventSelfTest");
        BlockingChannel ch = new BlockingChannel(0);
        TLWebStreamHub hub = new TLWebStreamHub("u6", "s6", "", false, "hi", null,
                4096, 2, h -> { });
        hub.setPrimary(ch);
        Field hf = TLWebChatModule.class.getDeclaredField("streamHubs");
        hf.setAccessible(true);
        Map<String, TLWebStreamHub> hubs = (Map<String, TLWebStreamHub>) hf.get(module);
        hubs.put("u6:s6", hub);

        TLMsg msg = new TLMsg()
                .setParam(AI_P_SESSIONID, "s6")
                .setParam(AI_P_USERID, "u6")
                .setParam("toolEvent", true)
                .setParam("toolName", "poemWorkflow")
                .setParam("toolDisplayName", "诗歌创作评审工作流")
                .setParam("toolOutput", "out");
        Method m = TLWebChatModule.class.getDeclaredMethod("onStreamChunk", TLMsg.class);
        m.setAccessible(true);
        m.invoke(module, msg);
        hub.awaitIdle(2000);   // hub 异步写通道（2026-12-29 起）

        check("SSE toolEvent 透传 toolName/toolDisplayName",
                ch.json != null && ch.json.contains("\"toolEvent\":true")
                        && ch.json.contains("\"toolName\":\"poemWorkflow\"")
                        && ch.json.contains("\"toolDisplayName\":\"诗歌创作评审工作流\""));
    }

    /** 历史回放：工具消息 metadata 的 toolDisplayName 映射成 JSON displayName。 */
    private static void historyToolDisplayName() throws Exception {
        TLWebChatModule module = new TLWebChatModule("historyToolDisplaySelfTest");
        cn.tianlong.tlobject.aiagent.TLConversationHistory h =
                new cn.tianlong.tlobject.aiagent.TLConversationHistory(
                        "tc1", "poemWorkflow", "out");
        Map<String, Object> meta = new java.util.HashMap<>();
        meta.put("toolDisplayName", "诗歌创作评审工作流");
        h.setMetadata(meta);
        Method m = TLWebChatModule.class.getDeclaredMethod("toJsonable", Object.class);
        m.setAccessible(true);
        Object out = m.invoke(module, h);
        check("历史工具消息 JSON 带 displayName",
                out instanceof Map
                        && "poemWorkflow".equals(((Map<?, ?>) out).get("name"))
                        && "诗歌创作评审工作流".equals(((Map<?, ?>) out).get("displayName")));
    }

    /** 工作流节点进度：独立 writer、字段完整、不拖住引擎线程。 */
    private static void workflowProgress() throws Exception {
        TLWebChatModule module = new TLWebChatModule("workflowProgressSelfTest");
        BlockingChannel ch = new BlockingChannel(800);
        module.registerEventsChannel("u2", ch);

        TLMsg evt = new TLMsg()
                .setAction(WORKFLOW_PROGRESS_TOPIC)
                .setParam("workflowName", "poemWorkflow")
                .setParam("workflowDisplayName", "诗歌创作评审工作流")
                .setParam("workflowFamilyName", "poemWorkflow")
                .setParam("runId", "wf_1")
                .setParam("nodeId", "poetA")
                .setParam("nodeDisplayName", "浪漫诗人")
                .setParam("nodeType", "AGENT")
                .setParam("status", "RUNNING")
                .setParam("durationMs", 0L)
                .setParam("detail", "type=AGENT")
                .setParam("totalNodes", 3)
                .setParam("sessionId", "webchat_u2_1")
                .setParam("rootSessionId", "webchat_u2_1")
                .setParam("userId", "u2")
                .setParam("roundId", "r1");

        Method m = TLWebChatModule.class.getDeclaredMethod(
                "checkMsgAction", Object.class, TLMsg.class);
        m.setAccessible(true);

        long t0 = System.currentTimeMillis();
        m.invoke(module, null, evt);
        long elapsed = System.currentTimeMillis() - t0;
        check("onWorkflowProgress 不等待慢 channel（elapsed=" + elapsed + "ms）", elapsed < 300);

        long deadline = System.currentTimeMillis() + 3000;
        while (ch.json == null && System.currentTimeMillis() < deadline) Thread.sleep(20);
        check("工作流进度最终写出", ch.json != null);
        check("事件类型是 workflowProgress",
                ch.json != null && ch.json.contains("\"type\":\"workflowProgress\""));
        check("节点字段完整", ch.json != null && ch.json.contains("\"nodeId\":\"poetA\"")
                && ch.json.contains("\"status\":\"RUNNING\"")
                && ch.json.contains("\"runId\":\"wf_1\"")
                && ch.json.contains("\"totalNodes\":3"));
        check("工作流/节点人读名称透传到 SSE JSON", ch.json != null
                && ch.json.contains("\"workflowDisplayName\":\"诗歌创作评审工作流\"")
                && ch.json.contains("\"nodeDisplayName\":\"浪漫诗人\""));
        // 工作流缺省值不能因组字段接入而漂移（前端按 source 分流）
        check("工作流默认 source/attempt", ch.json != null
                && ch.json.contains("\"source\":\"workflow\"")
                && ch.json.contains("\"attempt\":1")
                && ch.json.contains("\"groupName\":\"\""));
        check("事件不含节点产出", ch.json != null && !ch.json.contains("\"output\""));

        // Agent 组事件：source/groupName/attempt 必须透传到 SSE JSON
        BlockingChannel gch = new BlockingChannel(800);
        module.registerEventsChannel("u4", gch);
        TLMsg groupEvt = new TLMsg()
                .setAction(WORKFLOW_PROGRESS_TOPIC)
                .setParam("source", "group")
                .setParam("groupName", "priceTeam")
                .setParam("groupDisplayName", "食品询价组")
                .setParam("groupFamilyName", "app:priceTeam")
                .setParam("workflowName", "priceTeam")
                .setParam("workflowDisplayName", "食品询价组")
                .setParam("runId", "g_1")
                .setParam("nodeId", "hamburgerAgent")
                .setParam("nodeDisplayName", "汉堡询价员")
                .setParam("nodeType", "MEMBER")
                .setParam("status", "DONE")
                .setParam("durationMs", 1200L)
                .setParam("attempt", 2)
                .setParam("totalNodes", 2)
                .setParam("sessionId", "webchat_u4_1")
                .setParam("rootSessionId", "webchat_u4_1")
                .setParam("userId", "u4")
                .setParam("roundId", "r1");
        m.invoke(module, null, groupEvt);
        long gDeadline = System.currentTimeMillis() + 3000;
        while (gch.json == null && System.currentTimeMillis() < gDeadline) Thread.sleep(20);
        check("组事件透传 source/groupName/attempt",
                gch.json != null
                        && gch.json.contains("\"source\":\"group\"")
                        && gch.json.contains("\"groupName\":\"priceTeam\"")
                        && gch.json.contains("\"groupFamilyName\":\"app:priceTeam\"")
                        && gch.json.contains("\"attempt\":2"));
        check("组事件透传人读名称", gch.json != null
                && gch.json.contains("\"groupDisplayName\":\"食品询价组\"")
                && gch.json.contains("\"workflowDisplayName\":\"食品询价组\"")
                && gch.json.contains("\"nodeDisplayName\":\"汉堡询价员\""));
        check("组事件不含产出",
                gch.json != null && !gch.json.contains("\"output\""));
    }

    /** 图级 HITL 审批事件：字段完整透传到 SSE，发布者不被慢通道拖住。 */
    private static void workflowApproval() throws Exception {
        TLWebChatModule module = new TLWebChatModule("workflowApprovalSelfTest");
        BlockingChannel ch = new BlockingChannel(800);
        module.registerEventsChannel("u5", ch);

        TLMsg evt = new TLMsg()
                .setAction(WORKFLOW_APPROVAL_TOPIC)
                .setParam("source", "workflow")
                .setParam("workflowName", "poemWorkflow")
                .setParam("workflowDisplayName", "诗歌创作评审工作流")
                .setParam("workflowFamilyName", "aiagent_master:poemWorkflow")
                .setParam("threadId", "wf_poem_1")
                .setParam("nodeId", "poetc")
                .setParam("nodeDisplayName", "终审评委")
                .setParam("pauseReason", "INTERRUPT_BEFORE")
                .setParam("approvalContext", List.of("【poetA】\n诗A"))
                .setParam("sessionId", "webchat_u5_1")
                .setParam("rootSessionId", "webchat_u5_1")
                .setParam("userId", "u5")
                .setParam("roundId", "r1");

        Method m = TLWebChatModule.class.getDeclaredMethod(
                "checkMsgAction", Object.class, TLMsg.class);
        m.setAccessible(true);
        long t0 = System.currentTimeMillis();
        TLMsg ack = (TLMsg) m.invoke(module, null, evt);
        long elapsed = System.currentTimeMillis() - t0;
        check("审批事件立即 ack（elapsed=" + elapsed + "ms）", elapsed < 300
                && ack != null && Boolean.TRUE.equals(ack.getParam(RESULT)));

        long deadline = System.currentTimeMillis() + 3000;
        while (ch.json == null && System.currentTimeMillis() < deadline) Thread.sleep(20);
        check("审批事件类型是 workflowApproval",
                ch.json != null && ch.json.contains("\"type\":\"workflowApproval\""));
        check("审批事件字段完整", ch.json != null
                && ch.json.contains("\"threadId\":\"wf_poem_1\"")
                && ch.json.contains("\"nodeId\":\"poetc\"")
                && ch.json.contains("\"pauseReason\":\"INTERRUPT_BEFORE\"")
                && ch.json.contains("\"approvalContext\"")
                && ch.json.contains("诗A")
                && ch.json.contains("\"workflowFamilyName\":\"aiagent_master:poemWorkflow\""));
        check("审批事件透传人读名称", ch.json != null
                && ch.json.contains("\"workflowDisplayName\":\"诗歌创作评审工作流\"")
                && ch.json.contains("\"nodeDisplayName\":\"终审评委\""));
    }

    /** 广播：一条通道写失败不能中断其他通道；失败/已关闭的通道要被摘除 */
    @SuppressWarnings("unchecked")
    private static void broadcast() throws Exception {
        TLWebChatModule module = new TLWebChatModule("broadcastSelfTest");
        BlockingChannel stale = new BlockingChannel(0);
        stale.close();                              // 注册时应被先清理掉
        BlockingChannel live = new BlockingChannel(0);
        ThrowingChannel bad = new ThrowingChannel();
        module.registerEventsChannel("u3", stale);
        module.registerEventsChannel("u3", bad);
        module.registerEventsChannel("u3", live);

        Method m = TLWebChatModule.class.getDeclaredMethod(
                "broadcastToUser", String.class, String.class);
        m.setAccessible(true);
        boolean sent = (Boolean) m.invoke(module, "u3", "{\"type\":\"x\"}");

        check("广播：坏通道不阻断其他通道", sent && "{\"type\":\"x\"}".equals(live.json));
        check("广播：写失败的通道被关闭", !bad.isOpen());

        Field ef = TLWebChatModule.class.getDeclaredField("eventChannels");
        ef.setAccessible(true);
        Map<String, ?> channels = (Map<String, ?>) ef.get(module);
        List<TLWebChannel> list = (List<TLWebChannel>) channels.get("u3");
        check("广播：死通道被摘除，只留活通道",
                list != null && list.size() == 1 && list.get(0) == live);
    }

    /** 动态计划进度/清单事件白名单：plan 树与分组/计划字段透传到 SSE JSON。 */
    private static void dynamicPlanForwarding() throws Exception {
        TLWebChatModule module = new TLWebChatModule("planForwardSelfTest");
        BlockingChannel ch = new BlockingChannel(0);
        module.registerEventsChannel("u9", ch);
        Method m = TLWebChatModule.class.getDeclaredMethod(
                "checkMsgAction", Object.class, TLMsg.class);
        m.setAccessible(true);

        TLMsg evt = new TLMsg()
                .setAction(WORKFLOW_PROGRESS_TOPIC)
                .setParam("source", "workflow")
                .setParam("workflowName", "dynamicWorkflow")
                .setParam("runId", "wf_plan1")
                .setParam("nodeId", "dp_x_t1")
                .setParam("status", "RUNNING")
                .setParam("totalNodes", 2)
                .setParam("sessionId", "wf_sid")
                .setParam("rootSessionId", "human_sid")
                .setParam("userId", "u9")
                .setParam("planId", "dp_x")
                .setParam("planRevision", 3)
                .setParam("planDepth", 0)
                .setParam("taskId", "t1")
                .setParam("groupId", "g1")
                .setParam("groupTitle", "检查组")
                .setParam("groupPath", "检查组")
                .setParam("groupTotal", 2)
                .setParam("parentId", "g1")
                .setParam("depth", 2)
                .setParam("agentLabel", "数据分析师")
                .setParam("nodeSessionId", "dynamicWorkflow_dp_x_t1:human_sid")
                .setParam("parentPlanId", "pp")
                .setParam("parentTaskId", "pt");
        m.invoke(module, null, evt);
        long deadline = System.currentTimeMillis() + 3000;
        while (ch.json == null && System.currentTimeMillis() < deadline) Thread.sleep(10);
        check("workflowProgress 透传 plan/分组/agentLabel/nodeSessionId",
                ch.json != null && ch.json.contains("\"planId\":\"dp_x\"")
                        && ch.json.contains("\"planRevision\":3")
                        && ch.json.contains("\"planDepth\":0")
                        && ch.json.contains("\"taskId\":\"t1\"")
                        && ch.json.contains("\"groupId\":\"g1\"")
                        && ch.json.contains("\"groupTitle\":\"检查组\"")
                        && ch.json.contains("\"groupPath\":\"检查组\"")
                        && ch.json.contains("\"groupTotal\":2")
                        && ch.json.contains("\"parentId\":\"g1\"")
                        && ch.json.contains("\"depth\":2")
                        && ch.json.contains("\"agentLabel\":\"数据分析师\"")
                        && ch.json.contains("\"nodeSessionId\":\"dynamicWorkflow_dp_x_t1:human_sid\"")
                        && ch.json.contains("\"parentPlanId\":\"pp\"")
                        && ch.json.contains("\"parentTaskId\":\"pt\""));

        BlockingChannel tch = new BlockingChannel(0);
        module.registerEventsChannel("u8", tch);
        Map<String, Object> plan = new java.util.LinkedHashMap<>();
        plan.put("planId", "dp_x");
        plan.put("revision", 4);
        plan.put("items", new java.util.ArrayList<>());
        TLMsg todo = new TLMsg().setAction("todoEvent")
                .setParam("sessionId", "human_sid")
                .setParam("rootSessionId", "human_sid")
                .setParam("userId", "u8")
                .setParam("text", "任务清单（1 项：1 完成）：\n- [x] t1")
                .setParam("pendingCount", 0).setParam("inProgressCount", 0)
                .setParam("completedCount", 1).setParam("failedCount", 0)
                .setParam("planId", "dp_x").setParam("planRevision", 4).setParam("planDepth", 0)
                .setParam("parentPlanId", "pp").setParam("parentTaskId", "pt")
                .setParam("plan", plan);
        m.invoke(module, null, todo);
        deadline = System.currentTimeMillis() + 3000;
        while (tch.json == null && System.currentTimeMillis() < deadline) Thread.sleep(10);
        check("todoEvent 透传 plan 树与 planId/planRevision/parent 链接",
                tch.json != null && tch.json.contains("\"plan\":{")
                        && tch.json.contains("\"planId\":\"dp_x\"")
                        && tch.json.contains("\"planRevision\":4")
                        && tch.json.contains("\"planDepth\":0")
                        && tch.json.contains("\"parentPlanId\":\"pp\"")
                        && tch.json.contains("\"parentTaskId\":\"pt\"")
                        && tch.json.contains("\"completedCount\":1"));
    }

    static class ThrowingChannel implements TLWebChannel {
        volatile boolean open = true;
        public void write(String data) { throw new RuntimeException("boom"); }
        public boolean isOpen() { return open; }
        public void close() { open = false; }
        public void awaitClosed() { }
    }

    static class BlockingChannel implements TLWebChannel {
        private final long sleepMs;
        volatile String json;
        volatile boolean open = true;
        BlockingChannel(long sleepMs) { this.sleepMs = sleepMs; }
        public void write(String data) {
            try { Thread.sleep(sleepMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            json = data;
        }
        public boolean isOpen() { return open; }
        public void close() { open = false; }
        public void awaitClosed() { }
    }

    private static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("[PASS] " + name); }
        else { failed++; System.out.println("[FAIL] " + name); }
    }
}
