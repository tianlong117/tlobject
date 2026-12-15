package cn.tianlong.tlobject.network.client.websocket;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.HashMap;

import static cn.tianlong.tlobject.base.TLParamString.WEBSOCKET_R_CLIENTAGENT;

/**
 * 消息对象分析1215 network/client 修复自测（runnable main，无 JUnit——仓库惯例）。
 *
 * <p>覆盖：onMessage 缺 content / fromAgent 缺 status 不再 NPE；
 * WebSocketClientAgent.connect 无 args 不再 NPE；connected/authState 为 volatile。
 * 失败退出码 1。
 */
public class TLAudit1215NetworkSelfTest {
    static final TLObjectFactory FACTORY = new TLObjectFactory("testFactory", (String) null);
    static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        testOnMessageNullContent();
        testFromAgentNullStatus();
        testConnectNullArgs();
        testVolatileFlags();
        System.out.println("[TLAudit1215NetworkSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testOnMessageNullContent() {
        TLSocketClientAgentPool pool = new TLSocketClientAgentPool("poolAudit1215a", FACTORY);
        boolean ok;
        try {
            pool.onMessage(null, pool.createMsg().setAction("any"));
            ok = true;
        } catch (Throwable t) {
            ok = false;
        }
        check("1 onMessage 缺 SERVERMSG/WEBRESPONSE 不 NPE", ok);
    }

    static void testFromAgentNullStatus() {
        TLSocketClientAgentPool pool = new TLSocketClientAgentPool("poolAudit1215b", FACTORY);
        boolean ok;
        try {
            pool.fromAgent(null, pool.createMsg().setParam(WEBSOCKET_R_CLIENTAGENT, "srv1"));
            ok = true;
        } catch (Throwable t) {
            ok = false;
        }
        check("2 fromAgent 缺 status 不 NPE", ok);
    }

    static class NoConnectAgent extends TLWebSocketClientAgent {
        HashMap<String, String> seen;

        NoConnectAgent(String name) {
            super(name, FACTORY);
        }

        @Override
        protected void connect(HashMap<String, String> params) {
            seen = params;
        }
    }

    static void testConnectNullArgs() {
        NoConnectAgent agent = new NoConnectAgent("agentAudit1215");
        boolean ok;
        TLMsg r = null;
        try {
            r = agent.connect(null, agent.createMsg().setAction("connect"));
            ok = true;
        } catch (Throwable t) {
            ok = false;
        }
        check("3 connect 无 args 不 NPE", ok && r != null && agent.seen != null);
    }

    static void testVolatileFlags() throws Exception {
        Field connected = TLWebSocketClientAgent.class.getDeclaredField("connected");
        Field authState = TLWebSocketClientAgent.class.getDeclaredField("authState");
        check("4 connected 字段为 volatile", Modifier.isVolatile(connected.getModifiers()));
        check("5 authState 字段为 volatile", Modifier.isVolatile(authState.getModifiers()));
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
