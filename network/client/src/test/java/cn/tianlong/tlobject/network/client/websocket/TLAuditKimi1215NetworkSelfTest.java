package cn.tianlong.tlobject.network.client.websocket;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;

import java.util.ArrayList;

/**
 * kimi消息对象分析1215 核实修复自测（network/client 部分，runnable main，无 JUnit）。
 * 覆盖：TLSocketClientAgentPool.runStartMsg 补调 super，基类 startMsgTable 配置能执行。
 * 失败退出码 1。
 */
public class TLAuditKimi1215NetworkSelfTest {
    static final TLObjectFactory FACTORY = new TLObjectFactory("testFactory", (String) null);
    static int pass = 0, fail = 0;

    static class ProbePool extends TLSocketClientAgentPool {
        boolean startMsgsRan;
        ProbePool(String name) { super(name, FACTORY); }
        void quiet() { ifLog = false; ifAutoConnect = false; }
        void setStartMsgs(ArrayList<TLMsg> list) { this.startMsgTable = list; }
        @Override
        protected TLMsg doMsgList(ArrayList<TLMsg> msgList, TLMsg msg, TLMsg actionReturnMsg) {
            startMsgsRan = true;
            return null;
        }
    }

    public static void main(String[] args) {
        ProbePool pool = new ProbePool("poolStartMsgProbe");
        pool.quiet();
        ArrayList<TLMsg> list = new ArrayList<>();
        list.add(pool.createMsg().setAction("noop"));
        pool.setStartMsgs(list);
        pool.runStartMsg();
        check("1 TLSocketClientAgentPool.runStartMsg 执行基类 startMsgTable", pool.startMsgsRan);
        System.out.println("[TLAuditKimi1215NetworkSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
