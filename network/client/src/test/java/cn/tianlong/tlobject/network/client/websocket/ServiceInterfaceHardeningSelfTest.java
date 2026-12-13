package cn.tianlong.tlobject.network.client.websocket;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static cn.tianlong.tlobject.base.TLParamString.SOCKETCLIENTAGENTPOOL_GETSERVER;
import static cn.tianlong.tlobject.base.TLParamString.WEBSOCKET_P_BINARYSESSION;
import static cn.tianlong.tlobject.base.TLParamString.WEBSOCKET_P_STATUS;
import static cn.tianlong.tlobject.base.TLParamString.WEBSOCKET_R_CLIENTAGENT;
import static cn.tianlong.tlobject.base.TLParamString.WEBSOCKET_R_CLOSED;

/**
 * network/client/websocket 分析1213 修复自测（runnable main，无 JUnit——仓库惯例）。
 * 覆盖：服务接口 default 分支接住父类返回值、setServersParam 不再空睡 10 秒、
 * 连接关闭回落在线状态、文件结束回包类型守卫。
 * 失败退出码 1。
 */
public class ServiceInterfaceHardeningSelfTest {
    /** 无配置的裸工厂：只为满足模块构造器要求，测试不经过工厂派发 */
    static final TLObjectFactory FACTORY = new TLObjectFactory("testFactory", (String) null);

    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testSuperReturnForwarded();
        testServersParamNoSleep();
        testAgentClosedState();
        testPoolClosedRemovesServer();
        testReceiveFileOverTypeGuard();
        System.out.println("[ServiceInterfaceHardeningSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    // ---------- #4 default 分支必须接住父类返回值 ----------
    static void testSuperReturnForwarded() {
        TLServiceClientInterface sci = new TLServiceClientInterface("serviceClientTest", FACTORY);
        TLMsg r1 = sci.checkMsgAction(null, sci.createMsg().setAction(SOCKETCLIENTAGENTPOOL_GETSERVER));
        check("1 TLServiceClientInterface default 返回父类结果（非 null）", r1 != null);

        TLServiceRegistInterfaceModule sri = new TLServiceRegistInterfaceModule("serviceRegistTest", FACTORY);
        TLMsg r2 = sri.checkMsgAction(null, sri.createMsg().setAction(SOCKETCLIENTAGENTPOOL_GETSERVER));
        check("2 TLServiceRegistInterfaceModule default 返回父类结果（非 null）", r2 != null);
    }

    // ---------- #22 setServersParam 不再阻塞 10 秒 ----------
    static void testServersParamNoSleep() {
        TLServiceRegistInterfaceModule sri = new TLServiceRegistInterfaceModule("serviceParamTest", FACTORY);
        long t0 = System.currentTimeMillis();
        sri.checkMsgAction(null, sri.createMsg().setAction("setServersParam"));   // 无 servers 参数
        long d1 = System.currentTimeMillis() - t0;
        check("3 setServersParam 缺参数不 NPE 且不阻塞", d1 < 2000);

        List<Map<String, Object>> servers = new ArrayList<>();
        servers.add(new HashMap<>());
        long t1 = System.currentTimeMillis();
        sri.checkMsgAction(null, sri.createMsg().setAction("setServersParam").setParam("servers", servers));
        long d2 = System.currentTimeMillis() - t1;
        check("4 setServersParam 有参数也不再空睡 10 秒", d2 < 2000);
    }

    // ---------- #17 closing/closed 回落登录态 ----------
    static void testAgentClosedState() {
        TLWebSocketClientAgent agent = new TLWebSocketClientAgent("agentClosedTest", FACTORY);
        agent.connected = true;
        agent.loginResult(null, agent.createMsg().setParam(WEBSOCKET_P_STATUS, WEBSOCKET_R_CLOSED));
        check("5 服务端 closed 后 agent connected=false", !agent.connected);

        agent.connected = true;
        agent.loginResult(null, agent.createMsg().setParam(WEBSOCKET_P_STATUS, WEBSOCKET_R_CLOSED));
        check("6 重复 closed 保持 false", !agent.connected);
    }

    // ---------- 连接池：closed 也要移除在线表 ----------
    static void testPoolClosedRemovesServer() {
        TLSocketClientAgentPool pool = new TLSocketClientAgentPool("poolClosedTest", FACTORY);
        pool.sucessServers.put("srv1", pool);
        pool.fromAgent(null, pool.createMsg()
                .setParam(WEBSOCKET_P_STATUS, WEBSOCKET_R_CLOSED)
                .setParam(WEBSOCKET_R_CLIENTAGENT, "srv1"));
        check("7 closed 状态从 sucessServers 移除", !pool.sucessServers.containsKey("srv1"));
    }

    // ---------- 低优先：isNull && !(instanceof Integer) 写反 ----------
    static void testReceiveFileOverTypeGuard() {
        TLSocketClientAgentPool pool = new TLSocketClientAgentPool("poolGuardTest", FACTORY);
        boolean ok;
        try {
            pool.receiveFileOver(pool.createMsg().setParam(WEBSOCKET_P_BINARYSESSION, "abc"));
            ok = true;
        } catch (ClassCastException e) {
            ok = false;
        }
        check("8 String 会话号不抛 ClassCastException", ok);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
