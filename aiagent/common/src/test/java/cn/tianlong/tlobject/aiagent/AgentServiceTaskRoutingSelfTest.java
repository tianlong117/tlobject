package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.HashMap;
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

    static class TestService extends TLAgentService {
        final Map<String, Object> registry = new HashMap<>();
        final List<String[]> forwarded = new ArrayList<>();
        final List<TLMsg> forwardedMsgs = new ArrayList<>();

        TestService() { super("taskRoutingSelfTest"); }

        void setup(String agentModule, String taskAgent) {
            params = new HashMap<>();
            params.put("controlCenterName", "cc");
            params.put("agentModule", agentModule);
            if (taskAgent != null) params.put("taskAgent", taskAgent);
            setModuleParams();
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }

        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            if ("cc".equals(moduleName)) {
                if (REGISTRY_GET.equals(msg.getAction())) {
                    String key = msg.getStringParam(REGISTRY_P_KEY, "");
                    Object skill = registry.get(key);
                    TLMsg r = createMsg().setParam(RESULT, skill != null);
                    if (skill != null) r.setParam(INSTANCE, skill);
                    return r;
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
    }

    public static void main(String[] args) {
        testTasksRouteToTaskAgent();
        testCreateBackgroundRoutesAndWrapsSession();
        testLegacyNoTaskAgentUnwrapped();
        testFallbackToAgentModule();
        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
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

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  ✓ " + name); }
        else { failed++; System.out.println("  ✗ " + name); }
    }
}
