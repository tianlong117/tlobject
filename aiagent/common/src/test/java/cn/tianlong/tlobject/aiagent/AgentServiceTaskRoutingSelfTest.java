package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TLAgentService 定时/后台任务路由自测（runnable main，无 JUnit）。
 *
 * <p>背景：对话 Agent 层把 agentService.agentModule 改为 dialogAgent（人类入口，不含
 * schedule_task 技能）；/tasks 与 webui「后台执行」仍按 agentModule 查
 * {@code <agent>:schedule_task} → 报「未找到任务技能 dialogAgent:schedule_task」。
 * 修复：agentService 新增 taskAgent 配置（demo=aiagent_master）——
 * ① 任务命令/后台创建路由到 taskAgent（未命中回退 agentModule 兼容旧部署）；
 * ② taskAgent≠agentModule（对话 Agent 架构）时后台任务 parentSessionId 用 biz:&lt;人类会话&gt;
 *    （业务总控 isolated 派生会话，承接上下文/结果注入一致），rootSessionId 保持人类根会话。</p>
 */
public class AgentServiceTaskRoutingSelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    /** 假技能实例（registry INSTANCE 占位） */
    static final class DummySkill extends TLBaseModule {
        DummySkill(String name) { super(name); }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
    }

    /** 假 Agent 实例（registry INSTANCE 占位；广播清理上下文时 instanceof TLAiAgent 命中） */
    static final class FakeAgent extends TLAiAgent {
        FakeAgent(String name) { super(name); }
        @Override protected TLBaseModule init() { return this; }
        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        @Override public void putLog(TLMsg msg, LogLevel logLevel, String tag) { }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            return createMsg().setParam(RESULT, true);
        }
    }

    static class TestService extends TLAgentService {
        final Map<String, Object> registry = new HashMap<>();
        final List<String[]> forwarded = new ArrayList<>();
        final List<TLMsg> forwardedMsgs = new ArrayList<>();

        TestService() { super("taskRoutingSelfTest"); }

        void setup(String agentModule, String taskAgent) {
            params = new HashMap<>();
            params.put("controlCenterName", "cc");
            params.put("agentModule", agentModule);
            if ("dialogAgent".equals(agentModule))
                params.put("publicToolCatalogAgent", "aiagent_master");   // 与 demo moduleFactory_chat_config 一致
            if (taskAgent != null) params.put("taskAgent", taskAgent);
            setModuleParams();
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }

        /** IObject 投递（install/卸载/广播清理上下文等 putMsg(agent, msg) 路径）：记录目标模块名不真发 */
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) {
            String name = toWho == null ? "" : String.valueOf(toWho.getName());
            forwarded.add(new String[]{name, msg.getAction(),
                    msg.getStringParam("op", ""), msg.getStringParam(AI_P_SESSIONID, "")});
            forwardedMsgs.add(msg);
            return createMsg().setParam(RESULT, true).setParam("message", "ok");
        }

        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            if ("cc".equals(moduleName)) {
                if (REGISTRY_GET.equals(msg.getAction())) {
                    String key = msg.getStringParam(REGISTRY_P_KEY, "");
                    Object skill = registry.get(key);
                    TLMsg r = createMsg().setParam(RESULT, skill != null);
                    if (skill != null) r.setParam(INSTANCE, skill);
                    return r;
                }
                if (REGISTRY_LIST.equals(msg.getAction())) {
                    List<Map<String, Object>> items = new ArrayList<>();
                    for (Map.Entry<String, Object> en : registry.entrySet()) {
                        Map<String, Object> m = new HashMap<>();
                        m.put(INSTANCE, en.getValue());
                        m.put("familyName", en.getKey());
                        items.add(m);
                    }
                    return createMsg().setParam(RESULT, items);
                }
                return createMsg().setParam(RESULT, true);
            }
            forwarded.add(new String[]{moduleName, msg.getAction(),
                    msg.getStringParam("op", ""), msg.getStringParam(AI_P_SESSIONID, "")});
            forwardedMsgs.add(msg);
            return createMsg().setParam(RESULT, true).setParam("message", "ok");
        }

        TLMsg call(String action, TLMsg msg) {
            msg.setAction(action);
            return checkMsgAction(null, msg);
        }

        int countForward(String moduleName, String action) {
            int n = 0;
            for (String[] f : forwarded)
                if (moduleName.equals(f[0]) && action.equals(f[1])) n++;
            return n;
        }
    }

    public static void main(String[] args) throws Exception {
        testTasksRouteToTaskAgent();
        testCreateBackgroundRoutesAndWrapsSession();
        testLegacyNoTaskAgentUnwrapped();
        testFallbackToAgentModule();
        testInstallDefaultTargetAndClearDerivedContext();
        testDeleteDerivedSessionAction();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    /** 对话 Agent 接入的另外两个影响面：
     *  ① install/uninstall/MCP 等"业务工具面"默认目标应回业务总控（不是 dialogAgent）；
     *  ② /clear 需同时清业务总控派生会话 biz:<sid> 的内存上下文并删其持久历史（防自动重载复活）。 */
    static void testInstallDefaultTargetAndClearDerivedContext() {
        TestService svc = new TestService();
        FakeAgent master = new FakeAgent("aiagent_master");
        FakeAgent dialog = new FakeAgent("dialogAgent");
        svc.setup("dialogAgent", "aiagent_master");
        svc.registry.put("aiagent_master", master);
        svc.registry.put("dialogAgent", dialog);
        svc.registry.put("aiagent_master:schedule_task", new DummySkill("schedule_task"));

        // ① install 未显式 targetAgent → 默认业务总控（publicToolCatalogAgent=aiagent_master），到 dialogAgent 是错的目标
        TLMsg r1 = svc.call("install", new TLMsg().setParam("type", "skill").setParam("name", "demo_skill"));
        check("install 默认目标=业务总控 aiagent_master（不是 dialogAgent）",
                r1 != null && r1.parseBoolean("success", false)
                        && svc.countForward("aiagent_master", AGENT_HOTLOADSKILL) == 1
                        && svc.countForward("dialogAgent", AGENT_HOTLOADSKILL) == 0);
        // 显式 targetAgent 仍生效
        TLMsg r2 = svc.call("install", new TLMsg().setParam("type", "skill")
                .setParam("name", "demo_skill").setParam("targetAgent", "dialogAgent"));
        check("install 显式 targetAgent=dialogAgent 仍按指定",
                r2 != null && r2.parseBoolean("success", false)
                        && svc.countForward("dialogAgent", AGENT_HOTLOADSKILL) == 1);

        // ② /clear：清人类入口上下文 + 广播清派生会话 biz:<sid> 上下文 + 删派生会话持久历史
        svc.forwarded.clear();
        svc.forwardedMsgs.clear();
        TLMsg rc = svc.call("clear", new TLMsg()
                .setParam(AI_P_SESSIONID, "webchat_u1_123").setParam(AI_P_USERID, "u1"));
        check("/clear：成功清人类入口上下文", rc != null && rc.parseBoolean("success", false)
                && svc.countForward("dialogAgent", AGENT_CLEARCONTEXT) >= 1);
        boolean clearedDerivedCtx = false;
        for (String[] f : svc.forwarded)
            if (AGENT_CLEARCONTEXT.equals(f[1]) && "biz:webchat_u1_123".equals(f[3])) clearedDerivedCtx = true;
        check("/clear：广播清派生业务会话 biz:<sid> 的内存上下文", clearedDerivedCtx);
        boolean deletedDerived = false;
        for (int i = 0; i < svc.forwarded.size(); i++) {
            String[] f = svc.forwarded.get(i);
            if ("sessionManager".equals(f[0]) && "deleteDerivedSession".equals(f[1])
                    && "webchat_u1_123".equals(f[3]))
                deletedDerived = true;
        }
        check("/clear：删除派生会话持久历史（防空上下文重载旧历史）", deletedDerived);
    }

    static void testTasksRouteToTaskAgent() {
        TestService svc = new TestService();
        DummySkill skill = new DummySkill("schedule_task");
        svc.setup("dialogAgent", "aiagent_master");
        svc.registry.put("aiagent_master:schedule_task", skill);
        TLMsg r = svc.call("tasks", new TLMsg().setParam("sub", "list")
                .setParam(AI_P_USERID, "u1").setParam(AI_P_SESSIONID, "webchat_u1_123"));
        check("tasks：路由到 taskAgent 的 schedule_task 成功",
                r != null && r.parseBoolean("success", false)
                        && !svc.forwarded.isEmpty()
                        && "aiagent_master".equals(svc.forwarded.get(0)[0])
                        && "tasksCmd".equals(svc.forwarded.get(0)[1])
                        && "list".equals(svc.forwarded.get(0)[2]));
        TLMsg fwd = svc.forwardedMsgs.isEmpty() ? null : svc.forwardedMsgs.get(0);
        check("tasks：destination/targetInstance 指向 taskAgent 技能实例",
                fwd != null && "aiagent_master".equals(fwd.getDestination())
                        && skill == fwd.getSystemParam(AI_P_TARGETINSTANCE, null));
    }

    static void testCreateBackgroundRoutesAndWrapsSession() {
        TestService svc = new TestService();
        DummySkill skill = new DummySkill("schedule_task");
        svc.setup("dialogAgent", "aiagent_master");
        svc.registry.put("aiagent_master:schedule_task", skill);
        TLMsg r = svc.call("createBackgroundTask", new TLMsg()
                .setParam("prompt", "长任务").setParam("name", "长任务")
                .setParam("sessionId", "webchat_u1_123").setParam(AI_P_USERID, "u1"));
        check("createBackgroundTask：成功且转发到 taskAgent",
                r != null && r.parseBoolean("success", false)
                        && svc.forwarded.size() == 1
                        && "aiagent_master".equals(svc.forwarded.get(0)[0])
                        && "createBackground".equals(svc.forwarded.get(0)[2]));
        TLMsg fwd = svc.forwardedMsgs.isEmpty() ? null : svc.forwardedMsgs.get(0);
        check("createBackgroundTask：parentSessionId 用 biz:<人类会话>（业务总控 isolated 会话）",
                fwd != null && "biz:webchat_u1_123".equals(fwd.getStringParam(AI_P_SESSIONID, "")));
        check("createBackgroundTask：rootSessionId 保持人类根会话 + 身份/技能直投",
                fwd != null && "webchat_u1_123".equals(String.valueOf(fwd.getSystemParam("rootSessionId", "")))
                        && "u1".equals(fwd.getStringParam(AI_P_USERID, ""))
                        && skill == fwd.getSystemParam(AI_P_TARGETINSTANCE, null)
                        && "aiagent_master".equals(fwd.getDestination()));
        // 归属校验仍在 wrap 之前按人类会话执行
        TLMsg bad = svc.call("createBackgroundTask", new TLMsg()
                .setParam("prompt", "x").setParam("sessionId", "webchat_u2_999").setParam(AI_P_USERID, "u1"));
        check("createBackgroundTask：他人的 webchat_ 会话仍拒绝",
                bad != null && !bad.parseBoolean("success", true)
                        && svc.forwarded.size() == 1);
    }

    static void testLegacyNoTaskAgentUnwrapped() {
        TestService svc = new TestService();
        DummySkill skill = new DummySkill("schedule_task");
        svc.setup("aiagent_master", null);
        svc.registry.put("aiagent_master:schedule_task", skill);
        TLMsg r = svc.call("createBackgroundTask", new TLMsg()
                .setParam("prompt", "旧部署").setParam("sessionId", "webchat_u1_123")
                .setParam(AI_P_USERID, "u1"));
        check("旧部署（taskAgent 未配=agentModule）：不追加 biz: 前缀",
                r != null && r.parseBoolean("success", false)
                        && svc.forwarded.size() == 1
                        && "webchat_u1_123".equals(svc.forwarded.get(0)[3])
                        && "webchat_u1_123".equals(String.valueOf(
                                svc.forwardedMsgs.get(0).getSystemParam("rootSessionId", ""))));
    }

    static void testFallbackToAgentModule() {
        TestService svc = new TestService();
        DummySkill skill = new DummySkill("schedule_task");
        svc.setup("dialogAgent", "bogusAgent");
        svc.registry.put("dialogAgent:schedule_task", skill);
        TLMsg r = svc.call("tasks", new TLMsg().setParam("sub", "list")
                .setParam(AI_P_USERID, "u1").setParam(AI_P_SESSIONID, "s1"));
        check("taskAgent 未命中回退 agentModule：仍可定位技能并成功",
                r != null && r.parseBoolean("success", false)
                        && svc.forwarded.size() == 1
                        && "dialogAgent".equals(svc.forwarded.get(0)[0]));
    }

    /** SessionManager deleteDerivedSession：删除 biz:&lt;sid&gt; 持久历史，拒绝内部 id 入参。 */
    static void testDeleteDerivedSessionAction() throws Exception {
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("derived-del-test");
        try {
            TLSessionManager mgr = new TLSessionManager("derivedDelTest");
            java.lang.reflect.Field sf = TLSessionManager.class.getDeclaredField("sessionStorePath");
            sf.setAccessible(true);
            sf.set(mgr, tmp.toString() + java.io.File.separator);
            java.lang.reflect.Field ef = TLBaseSessionManager.class.getDeclaredField("enableCheckpoint");
            ef.setAccessible(true);
            ef.set(mgr, true);

            Map<String, Object> r = new LinkedHashMap<>();
            r.put("sessionId", "biz:webchat_u1_1");
            r.put("userId", "u1");
            r.put("agentName", "aiagent_master");
            r.put("roundId", "r1");
            r.put("roundSeq", 1);
            r.put("state", SESSION_STATE_CHECKPOINT);
            r.put("userMessage", "hi");
            r.put("messages", new ArrayList<>());
            mgr.storeRound(r);
            long before;
            try (java.util.stream.Stream<java.nio.file.Path> w = java.nio.file.Files.walk(tmp)) {
                before = w.filter(java.nio.file.Files::isRegularFile).count();
            }
            TLMsg bad = mgr.getMsg(null, new TLMsg().setAction("deleteDerivedSession")
                    .setParam("sessionId", "biz:webchat_u1_1").setParam("userId", "u1"));
            check("deleteDerivedSession 拒绝内部 biz: 入参",
                    bad != null && !bad.parseBoolean(RESULT, true));
            TLMsg ok = mgr.getMsg(null, new TLMsg().setAction("deleteDerivedSession")
                    .setParam("sessionId", "webchat_u1_1").setParam("userId", "u1"));
            long after;
            try (java.util.stream.Stream<java.nio.file.Path> w = java.nio.file.Files.walk(tmp)) {
                after = w.filter(java.nio.file.Files::isRegularFile).count();
            }
            check("deleteDerivedSession 删除 biz:<sid> 持久历史", before > 0 && after == 0
                    && ok != null && ok.parseBoolean(RESULT, false)
                    && "biz:webchat_u1_1".equals(ok.getStringParam("derivedSessionId", "")));
        } finally {
            try {
                java.nio.file.Files.walk(tmp).sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { java.nio.file.Files.deleteIfExists(p); } catch (Exception ignored) { }
                });
            } catch (Exception ignored) { }
        }
    }

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  ✓ " + name); }
        else { failed++; System.out.println("  ✗ " + name); }
    }
}
