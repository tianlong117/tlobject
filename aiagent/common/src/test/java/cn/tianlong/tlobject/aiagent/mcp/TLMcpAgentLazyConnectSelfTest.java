package cn.tianlong.tlobject.aiagent.mcp;

import cn.tianlong.tlobject.aiagent.TLAiAgent;
import cn.tianlong.tlobject.aiagent.TLAiAgentParamString;
import cn.tianlong.tlobject.aiagent.TLFunctionDefinition;
import cn.tianlong.tlobject.aiagent.TLToolManager;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import com.google.gson.Gson;

import java.io.File;
import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 惰性连接自测（runnable main，无 JUnit——仓库惯例）。
 *
 * <p>覆盖 2026-12-15 启动卡顿修复：
 * <ul>
 *   <li>lazyConnect 默认 true：init 不 spawn 子进程/不握手，首次 AGENT_GETTOOLDEFS 才连接并发现工具</li>
 *   <li>lazyConnect="false" 保持启动即连接</li>
 *   <li>惰性模式首次连接失败：AGENT_GETTOOLDEFS 返回 RESULT=false（不伪装空工具成功）</li>
 *   <li>TLToolManager 在 MCP 探活失败时保持 toolDefsDirty，下次 getFunctionDefinitions 自动重试</li>
 * </ul>
 * 失败退出码 1。
 */
public class TLMcpAgentLazyConnectSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testLazyDefaultConnectsOnFirstUse();
        testEagerOptOut();
        testLazyConnectFailureReturnsFalse();
        testToolManagerRetriesAfterMcpProbeFailure();
        System.out.println("[TLMcpAgentLazyConnectSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static class ProbeMcpAgent extends TLMcpAgent {
        ProbeMcpAgent(String name) {
            super(name, new TLObjectFactory("testFactory", (String) null));
        }

        void configure(HashMap<String, String> p) {
            this.params = new HashMap<>(p);
            setModuleParams();
        }

        void doInit() {
            init();
        }
    }

    static HashMap<String, String> fakeServerParams(String lazyConnect) {
        String javaExe = System.getProperty("java.home") + File.separator + "bin"
                + File.separator + "java";
        String cp = System.getProperty("java.class.path");
        String[] cmdArgs = {"-cp", cp, TLMcpSelfTest.class.getName(), "--fake-mcp-server"};
        HashMap<String, String> p = new HashMap<>();
        p.put("transport", "stdio");
        p.put("command", javaExe);
        p.put("args", new Gson().toJson(cmdArgs));
        if (lazyConnect != null)
            p.put("lazyConnect", lazyConnect);
        return p;
    }

    static void testLazyDefaultConnectsOnFirstUse() throws Exception {
        ProbeMcpAgent agent = new ProbeMcpAgent("lazyAgent");
        agent.configure(fakeServerParams(null));   // 不配 lazyConnect：默认惰性
        agent.doInit();
        check("1 默认惰性：init 后未连接", !agent.isInitialized());

        TLMsg r = agent.checkMsgAction(null, agent.createMsg().setAction(AGENT_GETTOOLDEFS));
        boolean ok = r != null && r.parseBoolean(RESULT, false);
        @SuppressWarnings("unchecked")
        List<TLFunctionDefinition> defs = r == null ? null
                : (List<TLFunctionDefinition>) r.getListParam(AI_P_FUNCTIONDEFS, null);
        check("2 首次 AGENT_GETTOOLDEFS 触发连接并成功", ok && agent.isInitialized());
        check("3 发现并暴露 echo 工具",
                defs != null && defs.size() == 1 && "lazyAgent_echo".equals(defs.get(0).getName()));
        @SuppressWarnings("unchecked")
        Map<String, String> routes = r == null ? null : (Map<String, String>) r.getMapParam(AI_P_TOOLROUTES, null);
        check("4 路由映射包含 lazyAgent_echo → echo",
                routes != null && "echo".equals(routes.get("lazyAgent_echo")));
        disconnect(agent);
    }

    static void testEagerOptOut() throws Exception {
        ProbeMcpAgent agent = new ProbeMcpAgent("eagerAgent");
        agent.configure(fakeServerParams("false"));
        agent.doInit();
        check("5 lazyConnect=false：init 即连接并发现工具", agent.isInitialized());
        disconnect(agent);
    }

    static void testLazyConnectFailureReturnsFalse() {
        ProbeMcpAgent agent = new ProbeMcpAgent("badAgent");
        HashMap<String, String> p = new HashMap<>();
        p.put("transport", "stdio");
        p.put("command", "C:/nonexistent-mcp-cmd-1215.exe");
        agent.configure(p);
        boolean initOk;
        try {
            agent.doInit();
            initOk = true;
        } catch (Throwable t) {
            initOk = false;
        }
        check("6 惰性 init 不启动子进程/不抛异常", initOk && !agent.isInitialized());

        TLMsg r = agent.checkMsgAction(null, agent.createMsg().setAction(AGENT_GETTOOLDEFS));
        check("7 首次连接失败返回 RESULT=false（不伪装成功）",
                r != null && !r.parseBoolean(RESULT, true)
                        && r.getStringParam("error", "").contains("not initialized"));
    }

    // ==================== TLToolManager 探活失败保持 dirty ====================

    static class FlakyMcp extends TLMcpAgent {
        boolean fail = true;

        FlakyMcp() {
            super("flakyMcp");
        }

        @Override
        protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) {
            if (AGENT_GETTOOLDEFS.equals(msg.getAction())) {
                if (fail)
                    return createMsg().setParam(RESULT, false).setParam("error", "down");
                TLMsg r = createMsg().setParam(RESULT, true)
                        .setParam(AI_P_FUNCTIONDEFS,
                                List.of(TLFunctionDefinition.fromSkill("flaky_echo", "echo", null)));
                Map<String, String> routes = new LinkedHashMap<>();
                routes.put("flaky_echo", "echo");
                r.setParam(AI_P_TOOLROUTES, routes);
                return r;
            }
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    static void testToolManagerRetriesAfterMcpProbeFailure() throws Exception {
        TLToolManager tm = new TLToolManager("lazyRetrySelfTest");
        Field ownerF = TLToolManager.class.getDeclaredField("owner");
        ownerF.setAccessible(true);
        ownerF.set(tm, new TLAiAgent("lazyRetryOwner"));

        Map<String, Object> functions = (Map<String, Object>) field(tm, "functions");
        FlakyMcp mcp = new FlakyMcp();
        functions.put("flakyMcp", newEntry("flakyMcp", "execute", "agent", mcp, "d"));

        tm.getFunctionDefinitions();
        Field dirtyF = TLToolManager.class.getDeclaredField("toolDefsDirty");
        dirtyF.setAccessible(true);
        check("8 探活失败保持 toolDefsDirty=true（下次自动重试）",
                dirtyF.getBoolean(tm) && !functions.containsKey("flaky_echo"));

        mcp.fail = false;
        List<TLFunctionDefinition> defs = tm.getFunctionDefinitions();   // 不手工置 dirty
        boolean contains = defs.stream().anyMatch(d -> "flaky_echo".equals(d.getName()));
        check("9 下次 getFunctionDefinitions 自动重试并出现 MCP 工具",
                contains && functions.containsKey("flaky_echo") && !dirtyF.getBoolean(tm));
    }

    static void disconnect(TLMcpAgent agent) throws Exception {
        Field f = TLMcpAgent.class.getDeclaredField("transport");
        f.setAccessible(true);
        McpTransport t = (McpTransport) f.get(agent);
        if (t != null) {
            try { t.disconnect(); } catch (Exception ignored) {}
        }
    }

    static Object newEntry(String name, String action, String type,
                           TLBaseModule module, String desc) throws Exception {
        Class<?> fc = Class.forName("cn.tianlong.tlobject.aiagent.TLToolManager$FunctionEntry");
        return fc.getDeclaredConstructor(String.class, String.class, String.class,
                        TLBaseModule.class, String.class, Map.class)
                .newInstance(name, action, type, module, desc, null);
    }

    static Object field(Object o, String name) throws Exception {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }

    static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("[PASS] " + name);
        } else {
            fail++;
            System.out.println("[FAIL] " + name);
        }
    }
}
