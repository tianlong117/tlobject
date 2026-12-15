package cn.tianlong.tlobject.network.client.websocket;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import okhttp3.WebSocket;

import java.lang.reflect.Proxy;

/**
 * kimi消息对象分析1215-1 核实修复自测（network/client 部分，runnable main）。
 * 覆盖：旧连接 onOpen 迟到回调不覆盖新连接状态、client destroy 释放资源并失效旧代际、
 * client agent 关闭/失败时同时清 authState。
 */
public class TLAuditKimi1215_1NetworkClientSelfTest {
    static int pass = 0, fail = 0;
    static final TLObjectFactory FACTORY = new TLObjectFactory("kimi1215_1NetClientFactory", (String) null);

    static class ProbeClient extends TLWebSocketClient {
        ProbeClient() { super("wsProbe"); ifLog = false; }
        MyWebSocketListener newListener() { return new MyWebSocketListener(null, "loginResult", false); }
        private java.util.concurrent.atomic.AtomicLong genField() {
            try {
                java.lang.reflect.Field f = TLWebSocketClient.class.getDeclaredField("connectGeneration");
                f.setAccessible(true);
                return (java.util.concurrent.atomic.AtomicLong) f.get(this);
            } catch (Exception e) { throw new RuntimeException(e); }
        }
        void bumpGeneration() { genField().incrementAndGet(); }
        long generation() { return genField().get(); }
        boolean connectedFlag() { return connected; }
        WebSocket socket() { return mWebSocket; }
    }

    static class ProbeAgent extends TLWebSocketClientAgent {
        ProbeAgent() { super("agentProbe", FACTORY); ifLog = false; }
        void markOnline() { connected = true; authState = true; }
        boolean connectedFlag() { return connected; }
        boolean authFlag() { return authState; }
        @Override public TLMsg putMsg(String moduleName, TLMsg msg) {
            if ("msgBroadCast".equals(moduleName)) return createMsg();
            return super.putMsg(moduleName, msg);
        }
    }

    static WebSocket fakeSocket() {
        return (WebSocket) Proxy.newProxyInstance(
                TLAuditKimi1215_1NetworkClientSelfTest.class.getClassLoader(),
                new Class<?>[]{WebSocket.class},
                (p, m, a) -> {
                    if (m.getReturnType() == boolean.class) return false;
                    if (m.getReturnType() == long.class) return 0L;
                    return null;
                });
    }

    public static void main(String[] args) {
        testStaleOnOpenGuarded();
        testDestroyReleasesAndBumpsGeneration();
        testAgentAuthStateCleared();
        System.out.println("[TLAuditKimi1215_1NetworkClientSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testStaleOnOpenGuarded() {
        ProbeClient client = new ProbeClient();
        var listener = client.newListener();
        client.bumpGeneration();   // 模拟 release/connect 换代：旧 listener 已过期
        boolean threw = false;
        try {
            listener.onOpen(fakeSocket(), null);
        } catch (Throwable t) {
            threw = true;
        }
        check("1 旧连接迟到 onOpen 被忽略（不设置 connected/mWebSocket）",
                !threw && !client.connectedFlag() && client.socket() == null);
    }

    static void testDestroyReleasesAndBumpsGeneration() {
        ProbeClient client = new ProbeClient();
        long before = client.generation();
        TLMsg r = client.destroy(client, client.createMsg());
        check("2 destroy 调用 release（代际递增、状态复位、不抛异常）",
                client.generation() > before && !client.connectedFlag() && r != null);
    }

    static void testAgentAuthStateCleared() {
        ProbeAgent agent = new ProbeAgent();
        agent.markOnline();
        agent.loginResult(agent, agent.createMsg().setParam("status", "closed"));
        check("3 连接关闭后 connected/authState 均回落 false",
                !agent.connectedFlag() && !agent.authFlag());

        agent.markOnline();
        agent.loginResult(agent, agent.createMsg().setParam("status", "failure"));
        check("4 连接普通失败后 connected/authState 均回落 false",
                !agent.connectedFlag() && !agent.authFlag());
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
