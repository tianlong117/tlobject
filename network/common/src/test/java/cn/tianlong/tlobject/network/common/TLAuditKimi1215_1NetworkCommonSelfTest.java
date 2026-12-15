package cn.tianlong.tlobject.network.common;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLBaseModule;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.base.TLObjectFactory;
import cn.tianlong.tlobject.base.TLParamString;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * kimi消息对象分析1215-1 核实修复自测（network/common 部分，runnable main）。
 * 覆盖：sendFiles 每文件独立二进制 session、sendFile 先登记等待者不丢早到回包。
 */
public class TLAuditKimi1215_1NetworkCommonSelfTest implements TLParamString {
    static int pass = 0, fail = 0;
    static final TLObjectFactory FACTORY = new TLObjectFactory("kimi1215_1NetCommonFactory", (String) null);

    static class FakeNetSession extends TLNetSession {
        int next = 1000;
        FakeNetSession() { super("fakeSess"); init(); }
        @Override public synchronized int makeBinSessionId() { return ++next; }
        @Override public synchronized void removeBinSessionId(int id) { }
        void setDefaultWait(int ms) { waitTime = ms; }
    }

    static class GroupProbe extends TLBaseModule {
        List<TLMsg> captured;
        GroupProbe() { super("groupProbe"); ifLog = false; }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override public TLMsg putMsgGroupByThread(List<TLMsg> msgList, int waitTime) {
            captured = new ArrayList<>(msgList);
            ArrayList<TLMsg> results = new ArrayList<>();
            for (TLMsg m : msgList) {
                TLMsg r = createMsg().setParam(RESULT, true)
                        .setParam(WEBSOCKET_P_SENDFILENAME, m.getParam(WEBSOCKET_P_SENDFILENAME));
                results.add(r);
            }
            return createMsg().setParam(RESULT, results);
        }
    }

    static class SendProbe extends TLBaseModule {
        TLNetSession netSession;
        volatile boolean putCalled;
        SendProbe() { super("sendProbe"); ifLog = false; }
        @Override protected TLBaseModule init() { return this; }
        @Override protected TLMsg checkMsgAction(Object fromWho, TLMsg msg) { return null; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) {
            putCalled = true;
            int sid = msg.getIntParam(WEBSOCKET_P_BINARYSESSION, 0);
            TLMsg ack = createMsg().setParam(WEBSOCKET_P_BINARYCMDCODE, WEBSOCKET_V_BINARYMFILRECEIVEOVERCODE);
            // 模拟对端在 putMsg 返回前（等待线程进入 wait 之前）就送回接收完成
            netSession.saveSesstiondata(String.valueOf(sid), ack);
            return createMsg().setParam(RESULT, true).setParam(WEBSOCKET_P_SENDFILENAME, "f.txt");
        }
    }

    public static void main(String[] args) {
        testSendFilesUniqueSession();
        testSendFileEarlyReply();
        System.out.println("[TLAuditKimi1215_1NetworkCommonSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static void testSendFilesUniqueSession() {
        FakeNetSession ns = new FakeNetSession();
        GroupProbe exec = new GroupProbe();
        TLMsg msg = exec.createMsg().setParam(WEBSOCKET_P_BINARYSESSION, 777)
                .setParam(WEBSOCKET_P_SENDFILEGROUP, new ArrayList<String>() {{ add("a.txt"); add("b.txt"); add("c.txt"); }});
        TLMsg r = TLBaseWebSocketSendFile.sendFiles(exec, ns, msg);
        Set<Object> sids = new HashSet<>();
        boolean groupKept = true;
        if (exec.captured != null) {
            for (TLMsg fm : exec.captured) {
                sids.add(fm.getParam(WEBSOCKET_P_BINARYSESSION));
                if (!Integer.valueOf(777).equals(fm.getParam("fileGroupId")))
                    groupKept = false;
            }
        }
        check("1 文件组每个文件分配独立二进制 session（不再共用父 sessionId）",
                exec.captured != null && exec.captured.size() == 3 && sids.size() == 3 && !sids.contains("777"));
        check("2 文件组 ID 仍保留为 fileGroupId", groupKept);
        check("3 sendFiles 结果成功", r != null && r.parseBoolean(RESULT, false));
    }

    static void testSendFileEarlyReply() {
        FakeNetSession ns = new FakeNetSession();
        ns.setDefaultWait(50);
        SendProbe exec = new SendProbe();
        exec.netSession = ns;
        TLMsg msg = (TLMsg) new TLMsg()
                .setAction(USERMANAGER_SENDFILE)
                .setParam(WEBSOCKET_P_SENDFILENAME, "f.txt")
                .setParam(WEBSOCKET_P_SENDFILEAPPWAITTIMEONSEND, 10);
        long t0 = System.currentTimeMillis();
        TLMsg r = TLBaseWebSocketSendFile.sendFile(exec, msg, ns, exec);
        long elapsed = System.currentTimeMillis() - t0;
        check("4 putMsg 期间早到的文件完成回包不丢（无需等 20s 超时）",
                exec.putCalled && r != null && elapsed < 2000);
        check("5 早到回包被正确判定为传输成功", r != null && r.parseBoolean(RESULT, false));
    }

    static void check(String name, boolean ok) {
        if (ok) { pass++; System.out.println("[PASS] " + name); }
        else { fail++; System.out.println("[FAIL] " + name); }
    }
}
