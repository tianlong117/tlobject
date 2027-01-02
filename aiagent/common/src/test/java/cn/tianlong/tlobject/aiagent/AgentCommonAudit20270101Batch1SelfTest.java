package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.aiagent.evals.TLEvalsModule;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * aiagent/common 代码审计 20270101 第 1 批（越权/属主族）核实修复自测（runnable main，无 JUnit）。
 *
 * <p>覆盖：H-01~H-14、H-21、H-22、H-23、H-24、M-01~M-03、M-31、M-41、M-46 及 M3-01/02：</p>
 * <ul>
 *   <li>resolveUid/resolveSid 改 systemArgs 优先（args 伪造不可覆盖登录身份）；</li>
 *   <li>denyForeignSession 空 userId / sessionManager 无响应改 fail-closed；</li>
 *   <li>continue/resume/stop/clear/rename/pin/switch/trace/statsAgent/运行态查询补属主校验；</li>
 *   <li>doAudit 非管理员只看到自己的记录；setParam/param/review/import/enable 管理员门 +
 *       参数脱敏（apiKey/token 等打码）；</li>
 *   <li>TLEvalsModule runEval/runEvalSuite 路径限制在用例目录内；</li>
 *   <li>TLUserToolService.handleReviewAsset 需启用 + operatorId（审核失败删除不谎报）。</li>
 * </ul>
 */
public class AgentCommonAudit20270101Batch1SelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testIdentitySystemArgsFirst();
        testDenyForeignSessionFailClosed();
        testContinueAndResumeOwnership();
        testRenamePinSwitchOwnership();
        testSessionOwnerOracle();
        testAuditFilteringAndAdminGate();
        testSetParamAndParamGates();
        testStatsAndStatusQueriesOwnership();
        testTraceOwnership();
        testTraceOwnershipProvider();
        testPersonalAdminGates();
        testReviewAssetGuard();
        testEvalPathConfinement();
        System.out.println("[AgentCommonAudit20270101Batch1SelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ======================== 测试替身 ========================

    static class FakeSM extends TLBaseModule {
        final Map<String, String> owners = new HashMap<>();
        int continueCalls = 0;
        int deleteCalls = 0;
        boolean ownerQueryNull = false;
        String lastListUid = "<unset>";

        FakeSM() { super("fakeSM"); ifLog = false; }

        @Override protected TLBaseModule init() { return this; }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            String action = msg.getAction() == null ? "" : msg.getAction();
            if ("sessionOwner".equals(action)) {
                if (ownerQueryNull) return null;
                String sid = msg.getStringParam(AI_P_SESSIONID, "");
                String owner = owners.get(sid);
                boolean found = owner != null;
                return createMsg().setParam(RESULT, true).setParam("found", found)
                        .setParam("supported", true).setParam("owner", found ? owner : "")
                        .setParam("error", false);
            }
            if ("continueSession".equals(action)) {
                continueCalls++;
                String sid = msg.getStringParam("sessionId", "");
                return createMsg().setParam(RESULT, true).setParam("sessionId", sid)
                        .setParam("history", new ArrayList<>()).setParam("count", 0);
            }
            if ("listSessions".equals(action)) {
                lastListUid = msg.getStringParam("userId", null);
                List<Map<String, Object>> out = new ArrayList<>();
                for (Map.Entry<String, String> e : owners.entrySet()) {
                    if (lastListUid != null && !lastListUid.equals(e.getValue())) continue;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sessionId", e.getKey());
                    out.add(m);
                }
                return createMsg().setParam(RESULT, true).setParam("sessions", out);
            }
            if ("deleteSession".equals(action)) {
                deleteCalls++;
                return createMsg().setParam(RESULT, true);
            }
            if ("setSessionTitle".equals(action) || "setSessionPinned".equals(action))
                return createMsg().setParam(RESULT, true).setParam("updated", true);
            if ("findIncomplete".equals(action)) return createMsg().setParam(RESULT, false);
            if ("discardOpenRound".equals(action)) return createMsg().setParam(RESULT, true);
            return createMsg();
        }
    }

    static class FakeAgent extends TLBaseModule {
        int running = 0;
        int chatCalls = 0;
        int clearCalls = 0;
        String lastSetParam = null;

        FakeAgent() { super("fakeAgent"); ifLog = false; }

        String paramOf(String key) { return params == null ? null : params.get(key); }

        @Override protected TLBaseModule init() { return this; }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            String action = msg.getAction() == null ? "" : msg.getAction();
            if ("getSessionRunState".equals(action))
                return createMsg().setParam(RESULT, true).setParam("running", running);
            if (AGENT_CLEARCONTEXT.equals(action)) { clearCalls++; return createMsg().setParam(RESULT, true); }
            if (AGENT_CHAT.equals(action) || AGENT_CHATSTREAM.equals(action)) {
                chatCalls++;
                return createMsg().setParam(RESULT, true)
                        .setParam(AI_P_RESPONSE, "ok")
                        .setParam(AI_P_SESSIONID, msg.getStringParam(AI_P_SESSIONID, ""));
            }
            if (AGENT_GETTOKENUSAGE.equals(action))
                return createMsg().setParam(RESULT, true)
                        .setParam(AI_P_PROMPTTOKENS_TOTAL, 1).setParam(AI_P_COMPLETIONTOKENS_TOTAL, 2)
                        .setParam(AI_P_TOTALTOKENS_TOTAL, 3);
            if ("getPromptCacheStats".equals(action))
                return createMsg().setParam(RESULT, true).setParam("cacheHitRate", "0%");
            if (MODULE_SETPARAM.equals(action)) {
                lastSetParam = msg.getStringParam("param", "");
                return createMsg().setParam(RESULT, true);
            }
            return createMsg();
        }
    }

    static class FakeUserModule extends TLBaseModule {
        final Set<String> admins = new HashSet<>(Set.of("admin"));
        FakeUserModule() { super("fakeUserModule"); ifLog = false; }
        @Override protected TLBaseModule init() { return this; }
        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if ("isAdmin".equals(msg.getAction())) {
                String uid = msg.getStringParam("userId", "");
                return createMsg().setParam("admin", admins.contains(uid));
            }
            return createMsg();
        }
    }

    static class FakeMonitor extends TLBaseModule {
        int traceCalls = 0;
        int usageCalls = 0;
        FakeMonitor() { super("agentMonitor"); ifLog = false; }
        @Override protected TLBaseModule init() { return this; }
        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            String action = msg.getAction() == null ? "" : msg.getAction();
            if ("getLatestTrace".equals(action)) {
                traceCalls++;
                return createMsg().setParam("stages", new ArrayList<>()).setParam(AI_P_ROUNDID, "");
            }
            if (MONITOR_GETLASTROUNDAGENTUSAGE.equals(action)) {
                usageCalls++;
                return createMsg().setParam("found", false);
            }
            if ("getSessionTokenUsage".equals(action)) return createMsg().setParam("found", false);
            if ("getProcessTokenUsage".equals(action)) return createMsg().setParam(RESULT, true);
            if ("getDbTokenUsage".equals(action)) return createMsg().setParam("notEnabled", true);
            return createMsg();
        }
    }

    static class FakeUserTool extends TLBaseModule {
        final List<TLMsg> calls = new ArrayList<>();
        FakeUserTool() { super("userToolService"); ifLog = false; }
        @Override protected TLBaseModule init() { return this; }
        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            calls.add(msg);
            return createMsg().setParam(RESULT, true);
        }
        TLMsg last() { return calls.isEmpty() ? null : calls.get(calls.size() - 1); }
    }

    static class FakeCcRegistry extends TLBaseModule {
        Object module;
        FakeCcRegistry() { super("controlCenter"); ifLog = false; }
        @Override protected TLBaseModule init() { return this; }
        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if (REGISTRY_GET.equals(msg.getAction()))
                return createMsg().setParam(RESULT, true).setParam(INSTANCE, module);
            return createMsg().setParam(RESULT, true);
        }
    }

    static class ParamModule extends TLBaseModule {
        ParamModule() {
            super("paramModule");
            ifLog = false;
            // MODULE_GETPARAM 由基类 getMsg 处理并返回 module params（addMap(params)）
            params = new HashMap<>();
            params.put("apiKey", "sk-secret-123");
            params.put("model", "m1");
            params.put("maxTokens", "100");
        }
        @Override protected TLBaseModule init() { return this; }
        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            return createMsg();
        }
    }

    static class TestService extends TLAgentService {
        TLMsg ccResponse;
        TLMsg ccRequest;

        TestService() { super("batch1AuditSvc"); ifLog = false; }

        void register(String name, Object module) { modules.put(name, module); }

        @SuppressWarnings("unchecked")
        <T> T module(String name) { return (T) modules.get(name); }

        void configure(String agent, String sm, String userModule) {
            params = new HashMap<>();
            params.put("agentModule", agent);
            params.put("sessionManager", sm);
            if (userModule != null) params.put("userModule", userModule);
            setModuleParams();
        }

        void setControlCenter(String name) {
            if (params == null) params = new HashMap<>();
            params.put("controlCenterName", name);
            setModuleParams();
        }

        @Override protected TLMsg putToControlCenter(String controlCenter, TLMsg msg) {
            ccRequest = msg;
            return ccResponse;
        }

        @Override public void putLog(String content, LogLevel logLevel) { }
        @Override public void putLog(String content, LogLevel logLevel, String tag) { }
    }

    static TestService newService() {
        TestService svc = new TestService();
        svc.register("fakeSM", new FakeSM());
        svc.register("fakeAgent", new FakeAgent());
        svc.register("fakeUserModule", new FakeUserModule());
        svc.register("agentMonitor", new FakeMonitor());
        svc.register("userToolService", new FakeUserTool());
        svc.configure("fakeAgent", "fakeSM", "fakeUserModule");
        return svc;
    }

    static TLMsg call(TestService svc, String action, TLMsg msg) {
        msg.setAction(action);
        return svc.checkMsgAction(null, msg);
    }

    static TLMsg withUser(String action, String systemUid, String argUid, String sid) {
        TLMsg m = new TLMsg().setAction(action);
        if (systemUid != null) m.setSystemParam(AI_P_USERID, systemUid);
        if (argUid != null) m.setParam(AI_P_USERID, argUid);
        if (sid != null) m.setParam(AI_P_SESSIONID, sid);
        return m;
    }

    // ======================== 用例 ========================

    static void testIdentitySystemArgsFirst() {
        TestService svc = newService();
        FakeSM sm = svc.<FakeSM>module("fakeSM");
        sm.owners.put("s-bob", "bob");
        // 客户端 args 伪造 victim；systemArgs 登录身份 bob 优先 → listSessions/属主校验按 bob
        TLMsg r = call(svc, "session", withUser("session", "bob", "victim", "s-bob"));
        check("H-07 身份取 systemArgs 优先（args 伪造 userId 不生效）",
                r.parseBoolean("success", false) && "bob".equals(sm.lastListUid));
        // 反向：没有 systemArgs 时回落 args（控制台通道兼容）
        TLMsg r2 = call(svc, "session", withUser("session", null, "bob", "s-bob"));
        check("H-07 systemArgs 缺失时回落 args（控制台通道兼容）",
                r2.parseBoolean("success", false) && "bob".equals(sm.lastListUid));
    }

    static void testDenyForeignSessionFailClosed() {
        TestService svc = newService();
        FakeSM sm = svc.<FakeSM>module("fakeSM");
        FakeAgent fa = svc.<FakeAgent>module("fakeAgent");
        sm.owners.put("s-bob", "bob");

        // H-02：userId 为空不再放行（旧实现直接 return null 通过）
        TLMsg r1 = call(svc, "stopChat", new TLMsg().setParam(AI_P_SESSIONID, "s-bob"));
        check("H-02 stopChat 空身份 fail-closed",
                !r1.parseBoolean("success", true)
                        && String.valueOf(r1.getParam("error")).contains("缺少用户身份"));

        // 他人会话拒绝
        TLMsg r2 = call(svc, "stopChat", withUser("stopChat", null, "alice", "s-bob"));
        check("H-02 stopChat 他人会话被拒",
                !r2.parseBoolean("success", true)
                        && String.valueOf(r2.getParam("error")).contains("无权访问"));

        // 本人放行
        TLMsg r3 = call(svc, "stopChat", withUser("stopChat", null, "bob", "s-bob"));
        check("H-02 stopChat 本人放行", r3.parseBoolean("success", false));

        // H-03：sessionManager 无响应（putSafe 返回 null）→ fail-closed
        sm.ownerQueryNull = true;
        TLMsg r4 = call(svc, "stopChat", withUser("stopChat", null, "bob", "s-bob"));
        sm.ownerQueryNull = false;
        check("H-03 sessionManager 无响应 fail-closed",
                !r4.parseBoolean("success", true)
                        && String.valueOf(r4.getParam("error")).contains("归属校验失败"));

        // chat 入口同样生效
        TLMsg r5 = call(svc, "chat", withUser("chat", "alice", "alice", "s-bob")
                .setParam(AI_P_USERMESSAGE, "hi"));
        check("chat 他人会话仍被拒（回归）", !r5.parseBoolean("success", true) && fa.chatCalls == 0);
    }

    static void testContinueAndResumeOwnership() {
        TestService svc = newService();
        FakeSM sm = svc.<FakeSM>module("fakeSM");
        sm.owners.put("s-bob", "bob");

        // H-04 continue：他人会话被拒（不调用 sessionManager continueSession）
        TLMsg r1 = call(svc, "continue", withUser("continue", null, "alice", "s-bob"));
        check("H-04 continue 他人会话被拒且不泄露 history",
                !r1.parseBoolean("success", true)
                        && String.valueOf(r1.getParam("error")).contains("无权访问")
                        && sm.continueCalls == 0);
        // 本人放行
        TLMsg r2 = call(svc, "continue", withUser("continue", null, "bob", "s-bob"));
        check("H-04 continue 本人会话放行",
                r2.parseBoolean("success", false) && sm.continueCalls == 1);
        // 空身份被拒
        TLMsg r3 = call(svc, "continue", new TLMsg().setParam(AI_P_SESSIONID, "s-bob"));
        check("H-04 continue 空身份被拒",
                !r3.parseBoolean("success", true)
                        && String.valueOf(r3.getParam("error")).contains("缺少用户身份")
                        && sm.continueCalls == 1);

        // H-05 resume：显式 sessionId 他人被拒
        TLMsg r4 = call(svc, "resume", withUser("resume", null, "alice", "s-bob"));
        check("H-05 resume 显式他人会话被拒",
                !r4.parseBoolean("success", true)
                        && String.valueOf(r4.getParam("error")).contains("无权访问"));
        // 全局探测空 userId 被拒（旧实现 findIncomplete 两参为空不过滤）
        TLMsg r5 = call(svc, "resume", new TLMsg().setParam("userId", ""));
        check("H-05 resume 全局探测空身份被拒",
                !r5.parseBoolean("success", true)
                        && String.valueOf(r5.getParam("error")).contains("缺少用户身份"));
        // 带身份全局探测进入正常路径（无断点 → 原失败文案）
        TLMsg r6 = call(svc, "resume", withUser("resume", null, "bob", null));
        check("H-05 resume 带身份全局探测正常执行",
                !r6.parseBoolean("success", true)
                        && String.valueOf(r6.getParam("error")).contains("没有可恢复的断点会话"));
        // 显式本人会话进入正常路径（未被属主拦截）
        TLMsg r7 = call(svc, "resume", withUser("resume", null, "bob", "s-bob"));
        check("H-05 resume 显式本人会话不再被属主拦截",
                !r7.parseBoolean("success", true)
                        && String.valueOf(r7.getParam("error")).contains("没有可恢复的断点会话"));
    }

    static void testRenamePinSwitchOwnership() {
        TestService svc = newService();
        FakeSM sm = svc.<FakeSM>module("fakeSM");
        sm.owners.put("s-bob", "bob");

        TLMsg r1 = call(svc, "renameSession", withUser("renameSession", null, "alice", "s-bob")
                .setParam("title", "x"));
        check("M-02 renameSession 他人会话被拒",
                !r1.parseBoolean("success", true)
                        && String.valueOf(r1.getParam("error")).contains("无权访问"));
        TLMsg r2 = call(svc, "pinSession", withUser("pinSession", null, "alice", "s-bob"));
        check("M-02 pinSession 他人会话被拒",
                !r2.parseBoolean("success", true)
                        && String.valueOf(r2.getParam("error")).contains("无权访问"));
        TLMsg r3 = call(svc, "session", withUser("session", null, "alice", "s-bob"));
        check("M-03 switchSession 他人会话被拒",
                !r3.parseBoolean("success", true)
                        && String.valueOf(r3.getParam("error")).contains("无权访问"));
        TLMsg r4 = call(svc, "renameSession", withUser("renameSession", null, "bob", "s-bob")
                .setParam("title", "标题"));
        check("M-02 renameSession 本人放行", r4.parseBoolean("success", false));
        TLMsg r5 = call(svc, "pinSession", withUser("pinSession", null, "bob", "s-bob")
                .setParam("pinned", true));
        check("M-02 pinSession 本人放行", r5.parseBoolean("success", false));
        // M-41：标题按码点截断（不腰斩 emoji 代理对）
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 60; i++) sb.append("\uD83D\uDE00");   // 60 个 emoji
        TLMsg r6 = call(svc, "renameSession", withUser("renameSession", null, "bob", "s-bob")
                .setParam("title", sb.toString()));
        String msgText = r6.getStringParam("message", "");
        boolean noLoneSurrogate = true;
        for (int i = 0; i < msgText.length(); i++) {
            char c = msgText.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= msgText.length() || !Character.isLowSurrogate(msgText.charAt(i + 1)))
                    noLoneSurrogate = false;
            } else if (Character.isLowSurrogate(c)) {
                if (i == 0 || !Character.isHighSurrogate(msgText.charAt(i - 1)))
                    noLoneSurrogate = false;
            }
        }
        check("M-41 标题按码点截断（无孤立代理对）", r6.parseBoolean("success", false) && noLoneSurrogate);
    }

    static void testSessionOwnerOracle() {
        TestService svc = newService();
        FakeSM sm = svc.<FakeSM>module("fakeSM");
        sm.owners.put("s-bob", "bob");

        TLMsg r1 = call(svc, "sessionOwner", withUser("sessionOwner", "alice", null, "s-bob"));
        check("M-45 sessionOwner 外部命令通道查他人会话被拒",
                !r1.parseBoolean("success", true)
                        && String.valueOf(r1.getParam("error")).contains("无权查看"));
        TLMsg r2 = call(svc, "sessionOwner", withUser("sessionOwner", "bob", null, "s-bob"));
        check("M-45 sessionOwner 查自己会话放行且返回 owner",
                r2.parseBoolean("found", false) && "bob".equals(r2.getStringParam("owner", "")));
        // webui claimSession 内部查询不带 systemArgs 身份 → 保持原样返回 owner
        TLMsg r3 = call(svc, "sessionOwner", new TLMsg().setParam(AI_P_SESSIONID, "s-bob"));
        check("M-45 sessionOwner 内部无身份查询保持原样（claimSession 依赖）",
                r3.parseBoolean("found", false) && "bob".equals(r3.getStringParam("owner", "")));
    }

    @SuppressWarnings("unchecked")
    static void testAuditFilteringAndAdminGate() {
        TestService svc = newService();
        svc.setControlCenter("controlCenter");
        List<Map<String, Object>> records = new ArrayList<>();
        records.add(auditRec("bob", "reloadModuleConfig", "m1"));
        records.add(auditRec("alice", "reloadModuleConfig", "m2"));
        svc.ccResponse = new TLMsg().setParam(RESULT, records);

        // H-12：非管理员（带身份）只看到自己的审计记录
        TLMsg r1 = call(svc, "audit", withUser("audit", "bob", "bob", null));
        Object d1 = r1.getParam("data");
        check("H-12 audit 非管理员只返回自己的记录",
                r1.parseBoolean("success", false)
                        && d1 instanceof List && ((List<?>) d1).size() == 1
                        && "bob".equals(String.valueOf(((Map<?, ?>) ((List<?>) d1).get(0)).get("userId"))));
        // 管理员看到全部
        TLMsg r2 = call(svc, "audit", withUser("audit", "admin", null, null));
        Object d2 = r2.getParam("data");
        check("H-12 audit 管理员看到全部记录",
                r2.parseBoolean("success", false) && d2 instanceof List && ((List<?>) d2).size() == 2);
        // 无身份的本地/控制台调用保持全量（兼容旧行为）
        TLMsg r3 = call(svc, "audit", new TLMsg().setParam("limit", 10));
        Object d3 = r3.getParam("data");
        check("H-12 audit 无身份本地调用保持全量",
                r3.parseBoolean("success", false) && d3 instanceof List && ((List<?>) d3).size() == 2);
    }

    static Map<String, Object> auditRec(String user, String action, String target) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("time", 1L);
        m.put("userId", user);
        m.put("action", action);
        m.put("target", target);
        m.put("allowed", true);
        m.put("success", true);
        m.put("result", "ok");
        return m;
    }

    @SuppressWarnings("unchecked")
    static void testSetParamAndParamGates() {
        TestService svc = newService();
        FakeAgent fa = svc.<FakeAgent>module("fakeAgent");
        // H-10：非管理员拒绝
        TLMsg r1 = call(svc, "setParam", withUser("setParam", "bob", null, null)
                .setParam("param", AI_P_REASONING_MODE).setParam("value", "disabled"));
        check("H-10 setParam 非管理员被拒",
                !r1.parseBoolean("success", true)
                        && String.valueOf(r1.getParam("error")).contains("管理员")
                        && fa.paramOf(AI_P_REASONING_MODE) == null);
        // 管理员放行（MODULE_SETPARAM 由基类 setParam 处理，写入 fakeAgent.params）
        TLMsg r2 = call(svc, "setParam", withUser("setParam", "admin", null, null)
                .setParam("param", AI_P_REASONING_MODE).setParam("value", "disabled"));
        check("H-10 setParam 管理员放行",
                r2.parseBoolean("success", false)
                        && "disabled".equals(fa.paramOf(AI_P_REASONING_MODE)));
        // 无身份（控制台）放行
        TLMsg r3 = call(svc, "setParam", new TLMsg().setParam("param", "maxTokens").setParam("value", "100"));
        check("H-10 setParam 无身份本地调用放行", r3.parseBoolean("success", false));

        // H-11：doParam 管理员门 + 敏感键脱敏
        TestService svc2 = newService();
        FakeCcRegistry cc = new FakeCcRegistry();
        cc.module = new ParamModule();
        svc2.register("controlCenter", cc);
        svc2.setControlCenter("controlCenter");
        TLMsg r4 = call(svc2, "param", withUser("param", "bob", null, null)
                .setParam("toolName", "m:paramModule"));
        check("H-11 param 非管理员被拒",
                !r4.parseBoolean("success", true)
                        && String.valueOf(r4.getParam("error")).contains("管理员"));
        TLMsg r5 = call(svc2, "param", withUser("param", "admin", null, null)
                .setParam("toolName", "m:paramModule"));
        Map<String, Object> d5 = (Map<String, Object>) r5.getParam("data");
        check("H-11 param 管理员可查且敏感键脱敏（apiKey=***）",
                r5.parseBoolean("success", false) && d5 != null
                        && "***".equals(d5.get("apiKey")) && "m1".equals(d5.get("model")));
        TLMsg r6 = call(svc2, "param", new TLMsg().setParam("toolName", "m:paramModule"));
        Map<String, Object> d6 = (Map<String, Object>) r6.getParam("data");
        check("H-11 param 无身份本地调用可查且同样脱敏",
                r6.parseBoolean("success", false) && d6 != null && "***".equals(d6.get("apiKey")));

        // 未配置 userModule 时带身份的非管理员请求 fail-closed
        TestService svc3 = newService();
        svc3.configure("fakeAgent", "fakeSM", null);
        TLMsg r7 = call(svc3, "setParam", withUser("setParam", "bob", null, null)
                .setParam("param", "x").setParam("value", "y"));
        check("H-10 userModule 未配置时带身份请求 fail-closed",
                !r7.parseBoolean("success", true)
                        && String.valueOf(r7.getParam("error")).contains("管理员"));
    }

    static void testStatsAndStatusQueriesOwnership() {
        TestService svc = newService();
        FakeSM sm = svc.<FakeSM>module("fakeSM");
        FakeMonitor fm = svc.<FakeMonitor>module("agentMonitor");
        sm.owners.put("s-bob", "bob");
        sm.owners.put("s-alice", "alice");

        // H-09 statsAgent：他人会话被拒（monitor 不被调用）
        TLMsg r1 = call(svc, "statsAgent", withUser("statsAgent", "bob", null, "s-alice"));
        check("H-09 statsAgent 他人会话被拒且不查 monitor",
                !r1.parseBoolean("success", true)
                        && String.valueOf(r1.getParam("error")).contains("无权访问")
                        && fm.usageCalls == 0);
        TLMsg r2 = call(svc, "statsAgent", withUser("statsAgent", "bob", null, "s-bob"));
        check("H-09 statsAgent 本人会话放行", r2.parseBoolean("success", false) && fm.usageCalls == 1);

        // H-09 伪造 args userId 不能绕过（systemArgs 优先）
        sm.owners.put("s-carol", "carol");
        TLMsg r3 = call(svc, "statsAgent", withUser("statsAgent", "bob", "carol", "s-carol"));
        check("H-09 statsAgent args 伪造 userId 不生效",
                !r3.parseBoolean("success", true));

        // M-31 会话级查询补属主校验
        TLMsg r4 = call(svc, "getTokenUsage", withUser("getTokenUsage", "bob", null, "s-alice"));
        check("M-31 getTokenUsage 他人会话被拒",
                !r4.parseBoolean("success", true)
                        && String.valueOf(r4.getParam("error")).contains("无权访问"));
        TLMsg r5 = call(svc, "getTokenUsage", withUser("getTokenUsage", "bob", null, "s-bob"));
        check("M-31 getTokenUsage 本人会话放行", r5.parseBoolean("success", false));

        TLMsg r6 = call(svc, "sessionRuntime", withUser("sessionRuntime", "bob", null, "s-alice"));
        check("M-31 sessionRuntime 他人会话被拒",
                !r6.parseBoolean("success", true)
                        && String.valueOf(r6.getParam("error")).contains("无权访问"));
        TLMsg r7 = call(svc, "sessionRuntime", withUser("sessionRuntime", "bob", null, "s-bob"));
        check("M-31 sessionRuntime 本人会话放行", r7.parseBoolean("success", false));

        TLMsg r8 = call(svc, "getCacheStats", withUser("getCacheStats", "bob", null, "s-alice"));
        check("M-31 getCacheStats 他人会话被拒",
                !r8.parseBoolean("success", true)
                        && String.valueOf(r8.getParam("error")).contains("无权访问"));
        TLMsg r9 = call(svc, "getCacheStats", withUser("getCacheStats", "bob", null, "s-bob"));
        check("M-31 getCacheStats 本人会话放行", r9.parseBoolean("success", false));
    }

    static void testTraceOwnership() {
        TestService svc = newService();
        FakeSM sm = svc.<FakeSM>module("fakeSM");
        FakeMonitor fm = svc.<FakeMonitor>module("agentMonitor");
        sm.owners.put("s-bob", "bob");
        sm.owners.put("s-alice", "alice");

        TLMsg r1 = call(svc, "trace", withUser("trace", "bob", null, "s-alice"));
        check("H-13 trace 他人会话被拒且不查 monitor",
                !r1.parseBoolean("success", true)
                        && String.valueOf(r1.getParam("error")).contains("无权访问")
                        && fm.traceCalls == 0);
        TLMsg r2 = call(svc, "trace", withUser("trace", "bob", null, "s-bob"));
        check("H-13 trace 本人会话放行", r2.parseBoolean("success", false) && fm.traceCalls == 1);

        TLMsg r3 = call(svc, "traceLlm", withUser("traceLlm", "bob", null, "s-alice"));
        check("H-13 traceLlm 他人会话被拒", !r3.parseBoolean("success", true));
        TLMsg r4 = call(svc, "traceReplay", withUser("traceReplay", "bob", null, "s-alice")
                .setParam("index", 1));
        check("H-13 traceReplay 他人会话被拒",
                !r4.parseBoolean("success", true)
                        && String.valueOf(r4.getParam("error")).contains("无权访问")
                        && fm.traceCalls == 1);
    }

    static void testPersonalAdminGates() {
        TestService svc = newService();
        FakeUserTool ut = svc.<FakeUserTool>module("userToolService");

        // H-22 配套：review 管理员门（客户端伪造 operatorId 被覆盖）
        TLMsg r1 = call(svc, "personalToolReview", withUser("personalToolReview", "bob", null, null)
                .setParam("assetId", "a1").setParam("status", "active").setParam("operatorId", "admin"));
        check("H-22 personalToolReview 非管理员被拒",
                !r1.parseBoolean("success", true)
                        && String.valueOf(r1.getParam("error")).contains("管理员")
                        && ut.calls.isEmpty());
        TLMsg r2 = call(svc, "personalToolReview", withUser("personalToolReview", "admin", null, null)
                .setParam("assetId", "a1").setParam("status", "active").setParam("operatorId", "hacker"));
        TLMsg last2 = ut.last();
        check("H-22 personalToolReview 管理员放行且 operatorId 用可信身份覆盖",
                r2.parseBoolean("success", false) && last2 != null
                        && "reviewAsset".equals(last2.getAction())
                        && "admin".equals(last2.getStringParam("operatorId", ""))
                        && "a1".equals(last2.getStringParam("assetId", "")));

        // H-08：个人 Skill 管理导入管理员门
        int before = ut.calls.size();
        TLMsg r3 = call(svc, "personalToolImportSkill", withUser("personalToolImportSkill", "bob", null, null)
                .setParam("targetUserId", "someone").setParam("functionName", "x"));
        check("H-08 personalToolImportSkill 非管理员被拒",
                !r3.parseBoolean("success", true)
                        && String.valueOf(r3.getParam("error")).contains("管理员")
                        && ut.calls.size() == before);
        TLMsg r4 = call(svc, "personalToolImportSkill", withUser("personalToolImportSkill", "admin", null, null)
                .setParam("targetUserId", "someone").setParam("functionName", "x"));
        TLMsg last4 = ut.last();
        check("H-08 personalToolImportSkill 管理员放行（userId=目标用户/operatorId=管理员）",
                r4.parseBoolean("success", false) && last4 != null
                        && "saveSkillZip".equals(last4.getAction())
                        && "someone".equals(last4.getStringParam("userId", ""))
                        && "admin".equals(last4.getStringParam("operatorId", "")));

        // 个性化总开关：管理员门
        TLMsg r5 = call(svc, "personalizationSetEnabled", withUser("personalizationSetEnabled", "bob", null, null)
                .setParam("enabled", true));
        check("personalizationSetEnabled 非管理员被拒", !r5.parseBoolean("success", true));
        TLMsg r6 = call(svc, "personalizationSetEnabled", withUser("personalizationSetEnabled", "admin", null, null)
                .setParam("enabled", true));
        check("personalizationSetEnabled 管理员放行", r6.parseBoolean("success", false));
    }

    // ======================== handleReviewAsset 守卫 ========================

    static class ReviewService extends TLUserToolService {
        final Map<String, TLPersonalAsset> assets = new LinkedHashMap<>();
        Boolean configSwitch = null;
        boolean deleteOk = true;
        boolean saveOk = true;

        ReviewService() { super("reviewTestSvc"); setDataRoot("target/reviewTestData"); }
        @Override protected Boolean readConfigSwitch() { return configSwitch; }
        @Override protected Boolean readDbSwitch() { return null; }
        @Override protected TLPersonalAsset storageGetAsset(String assetId) {
            TLPersonalAsset a = assets.get(assetId);
            return a == null ? null : a.copy();
        }
        @Override protected List<TLPersonalAsset> storageLoadAssets(String userId) {
            return new ArrayList<>();
        }
        @Override protected boolean storageSaveAsset(TLPersonalAsset asset) {
            if (!saveOk) return false;
            assets.put(asset.assetId, asset.copy());
            return true;
        }
        @Override protected boolean storageDeleteAsset(String assetId) {
            if (!deleteOk) return false;
            assets.remove(assetId);
            return true;
        }
    }

    static void testReviewAssetGuard() {
        ReviewService svc = new ReviewService();
        TLPersonalAsset a = new TLPersonalAsset();
        a.assetId = "a1";
        a.userId = "bob";
        a.kind = TLUserToolService.KIND_AGENT;
        a.functionName = "myAgent";
        a.status = "pending";
        a.version = 1;
        svc.assets.put("a1", a);

        // 未启用：拒绝
        svc.configSwitch = false;
        TLMsg r1 = svc.checkMsgAction(null, new TLMsg().setAction("reviewAsset")
                .setParam("assetId", "a1").setParam("status", "active").setParam("operatorId", "admin"));
        check("H-22 reviewAsset 未启用时拒绝", !r1.parseBoolean(RESULT, true));

        // 启用但无 operatorId：拒绝
        svc.configSwitch = true;
        TLMsg r2 = svc.checkMsgAction(null, new TLMsg().setAction("reviewAsset")
                .setParam("assetId", "a1").setParam("status", "active"));
        check("H-22 reviewAsset 缺 operatorId 拒绝",
                !r2.parseBoolean(RESULT, true)
                        && String.valueOf(r2.getParam("error")).contains("operatorId"));

        // 通过：status active + version+1
        TLMsg r3 = svc.checkMsgAction(null, new TLMsg().setAction("reviewAsset")
                .setParam("assetId", "a1").setParam("status", "active").setParam("operatorId", "admin"));
        check("H-22 reviewAsset 通过置 active 且 version+1",
                r3.parseBoolean(RESULT, false) && "active".equals(svc.assets.get("a1").status)
                        && svc.assets.get("a1").version == 2);

        // 拒绝 + 删除失败：不谎报 deleted（M3-01）
        TLPersonalAsset b = a.copy();
        b.assetId = "a2";
        b.userId = "bob";
        b.functionName = "myAgent2";
        b.status = "pending";
        svc.assets.put("a2", b);
        svc.deleteOk = false;
        TLMsg r4 = svc.checkMsgAction(null, new TLMsg().setAction("reviewAsset")
                .setParam("assetId", "a2").setParam("status", "rejected").setParam("operatorId", "admin"));
        check("M3-01 reviewAsset 拒绝但删除失败 → fail 不谎报 deleted",
                !r4.parseBoolean(RESULT, true) && svc.assets.containsKey("a2"));
        svc.deleteOk = true;
        TLMsg r5 = svc.checkMsgAction(null, new TLMsg().setAction("reviewAsset")
                .setParam("assetId", "a2").setParam("status", "rejected").setParam("operatorId", "admin"));
        check("reviewAsset 拒绝成功删除", r5.parseBoolean(RESULT, false)
                && r5.parseBoolean("deleted", false) && !svc.assets.containsKey("a2"));
    }

    // ======================== TLEvalsModule 路径限制 ========================

    /** 暴露 protected runEval/runEvalSuite 供跨包测试调用。 */
    static class TestEvals extends TLEvalsModule {
        TestEvals(String name) { super(name); }
        TLMsg runEvalForTest(TLMsg msg) { return runEval(null, msg); }
        TLMsg runEvalForTest(Object fromWho, TLMsg msg) { return runEval(fromWho, msg); }
        TLMsg runEvalSuiteForTest(TLMsg msg) { return runEvalSuite(null, msg); }
    }

    static void testEvalPathConfinement() throws Exception {
        Path tmp = Files.createTempDirectory("tl-eval-path-test");
        try {
            TestEvals evals = new TestEvals("evalsPathTest");
            Field f = TLEvalsModule.class.getDeclaredField("evalCaseDir");
            f.setAccessible(true);
            f.set(evals, tmp.toString() + java.io.File.separator);

            // H-23：绝对路径拒绝
            TLMsg r1 = evals.runEvalForTest(new TLMsg().setAction("runEval")
                    .setParam("caseFile", "C:/Windows/win.ini"));
            check("H-23 runEval 绝对路径被拒",
                    !r1.parseBoolean(RESULT, true)
                            && String.valueOf(r1.getParam("error")).contains("非法"));
            // H-23：../ 越界拒绝
            TLMsg r2 = evals.runEvalForTest(new TLMsg().setAction("runEval")
                    .setParam("caseFile", "../secret.json"));
            check("H-23 runEval ../ 越界被拒",
                    !r2.parseBoolean(RESULT, true)
                            && String.valueOf(r2.getParam("error")).contains("非法"));
            // 相对路径但文件不存在 → 落到"未能加载用例"（说明通过了路径校验、走了正常加载流程）
            TLMsg r3 = evals.runEvalForTest(new TLMsg().setAction("runEval")
                    .setParam("caseFile", "no_such_case.json"));
            check("H-23 runEval 目录内相对路径走正常加载（未误拒）",
                    !r3.parseBoolean(RESULT, true)
                            && String.valueOf(r3.getParam("error")).contains("未能加载用例"));
            // trustedInternal（生成器内部调用）允许绝对路径
            TLMsg tm = new TLMsg().setAction("runEval")
                    .setParam("caseFile", tmp.resolve("absent.json").toString());
            tm.setSystemParam("trustedInternal", true);
            // M-A4：trustedInternal 只认内部生成器发送方；外部（null/其他模块）伪造标记不再放行
            TLMsg r4 = evals.runEvalForTest(tm);
            check("M-A4 伪造 trustedInternal（非生成器发送方）被拒",
                    !r4.parseBoolean(RESULT, true)
                            && String.valueOf(r4.getParam("error")).contains("非法"));
            TLMsg r4b = evals.runEvalForTest(new cn.tianlong.tlobject.aiagent.evals.TLEvalCaseGenerator("evalsGenTest"), tm);
            check("H-23 trustedInternal 绝对路径不被路径校验拦截",
                    !r4b.parseBoolean(RESULT, true)
                            && String.valueOf(r4b.getParam("error")).contains("未能加载用例"));

            // H-24：suiteDir 绝对路径/越界拒绝
            TLMsg r5 = evals.runEvalSuiteForTest(new TLMsg().setAction("runEvalSuite")
                    .setParam("suiteDir", "C:/Windows"));
            check("H-24 runEvalSuite 绝对路径被拒",
                    !r5.parseBoolean(RESULT, true)
                            && String.valueOf(r5.getParam("error")).contains("非法"));
            TLMsg r6 = evals.runEvalSuiteForTest(new TLMsg().setAction("runEvalSuite")
                    .setParam("suiteDir", "../"));
            check("H-24 runEvalSuite ../ 越界被拒",
                    !r6.parseBoolean(RESULT, true)
                            && String.valueOf(r6.getParam("error")).contains("非法"));
            // 合法相对子目录（不存在）→ 通过路径校验，报"目录中没有用例"
            TLMsg r7 = evals.runEvalSuiteForTest(new TLMsg().setAction("runEvalSuite")
                    .setParam("suiteDir", "sub"));
            check("H-24 runEvalSuite 目录内相对子目录走正常扫描",
                    !r7.parseBoolean(RESULT, true)
                            && String.valueOf(r7.getParam("error")).contains("目录中没有用例"));
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (Exception ignored) { }
        }
    }

    // ======================== TLLlmProvider getTraces/clearTraces 归属（M3-57） ========================

    static class TestProvider extends TLLlmProvider {
        TestProvider(String name) { super(name); ifLog = false; }
        @Override protected TLMsg completion(Object fromWho, TLMsg msg) { return null; }
        @Override protected TLMsg completionStream(Object fromWho, TLMsg msg) { return null; }
        @Override protected TLMsg listModels(Object fromWho, TLMsg msg) { return null; }
        @Override protected okhttp3.Callback createStreamCallback(String resultFor, String resultAction,
                                                                  String sessionId, TLMsg msg) { return null; }
        @Override public String buildRequestBody(TLMsg msg, List<TLConversationHistory> messages,
                                                 List<TLFunctionDefinition> tools, boolean stream) { return "{}"; }
        @Override public TLMsg parseResponse(String responseBody, TLMsg originalMsg) { return createMsg(); }
        @Override protected String getCompletionsPath() { return "/v1/chat/completions"; }
    }

    static void testTraceOwnershipProvider() throws Exception {
        Path dir = Files.createTempDirectory("tl-provider-trace-test");
        try {
            TestProvider p = new TestProvider("traceTestProvider");
            p.debugMode = true;
            p.traceDir = dir.toString();
            p.traceLlmCall("s-1", "sender", "req", "resp", 200, "m", 1L, "r1", "bob");

            TLMsg d1 = p.checkMsgAction(null, new TLMsg().setAction(LLM_GETTRACES)
                    .setParam(AI_P_SESSIONID, "s-1").setParam("userId", "alice"));
            check("M3-57 getTraces 他人会话 trace 被拒",
                    !d1.parseBoolean(RESULT, true)
                            && String.valueOf(d1.getParam("error")).contains("无权访问"));
            TLMsg d2 = p.checkMsgAction(null, new TLMsg().setAction(LLM_GETTRACES)
                    .setParam(AI_P_SESSIONID, "s-1").setParam("userId", "bob"));
            check("M3-57 getTraces 本人会话放行且含内容",
                    d2.parseBoolean(RESULT, false)
                            && String.valueOf(d2.getParam("traceContent")).contains("req"));
            TLMsg d3 = p.checkMsgAction(null, new TLMsg().setAction(LLM_GETTRACES)
                    .setParam("userId", "bob"));
            check("M3-57 getTraces 带身份批量读取被拒",
                    !d3.parseBoolean(RESULT, true)
                            && String.valueOf(d3.getParam("error")).contains("sessionId"));
            TLMsg d4 = p.checkMsgAction(null, new TLMsg().setAction(LLM_CLEARTRACES)
                    .setParam(AI_P_SESSIONID, "s-1").setParam("userId", "alice"));
            check("M3-57 clearTraces 他人会话 trace 被拒", !d4.parseBoolean(RESULT, true));
            TLMsg d5 = p.checkMsgAction(null, new TLMsg().setAction(LLM_CLEARTRACES)
                    .setParam(AI_P_SESSIONID, "s-1").setParam("userId", "bob"));
            check("M3-57 clearTraces 本人会话放行", d5.parseBoolean(RESULT, false));
            // 无身份内部调用保持兼容
            TLMsg d6 = p.checkMsgAction(null, new TLMsg().setAction(LLM_GETTRACES)
                    .setParam(AI_P_SESSIONID, "s-1"));
            check("M3-57 getTraces 无身份内部调用保持兼容（文件已删返回 no trace）",
                    d6.parseBoolean(RESULT, false)
                            && String.valueOf(d6.getParam("traceContent")).contains("no trace file"));
        } finally {
            try { Files.deleteIfExists(dir); } catch (Exception ignored) { }
        }
    }

    // ======================== 工具 ========================

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
