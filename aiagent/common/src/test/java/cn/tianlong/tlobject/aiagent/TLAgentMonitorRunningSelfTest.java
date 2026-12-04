package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.IObject;
import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.List;

/**
 * AgentMonitor 共享 sessionId 的运行条目自测（runnable main，无 JUnit）。
 *
 * <p>背景（2026-12-03 审查 P1-2）：父子 agent executeAsTool 共享 sessionId，
 * 旧实现 runningAgents 是单值 Map，子注册覆盖父、unregister 又无条件 remove(sid)，
 * stopByRoot 快照只能看到最后注册者。
 *
 * <p>失败退出码 1。
 */
public class TLAgentMonitorRunningSelfTest implements TLAiAgentParamString {
    static int pass = 0, fail = 0;

    public static void main(String[] args) {
        TLAgentMonitor mon = new TLAgentMonitor("monitorRunningTest") {
            @Override public void putLog(String content, LogLevel logLevel) { }
            @Override public void putLog(String content, LogLevel logLevel, String tag) { }
            @Override public void putLog(Exception e, LogLevel logLevel, String tag) { }
        };
        FakeAgent parent = new FakeAgent("parent");
        FakeAgent child = new FakeAgent("child");

        mon.checkMsgAction(parent, register("s1", "r1", "parent"));
        mon.checkMsgAction(child, register("s1", "r1", "child"));

        TLMsg stop1 = mon.checkMsgAction(null, new TLMsg().setAction("stopByRoot")
                .setParam("rootSessionId", "r1"));
        check("stopByRoot 匹配父子两条", stop1 != null && stop1.getIntParam("count", 0) == 2);
        check("父 agent 收到停止", parent.stopped.size() == 1);
        check("子 agent 收到停止", child.stopped.size() == 1);

        // 父注销只摘自身：子仍在册
        mon.checkMsgAction(parent, new TLMsg().setAction("unregister")
                .setParam(AI_P_SESSIONID, "s1"));
        TLMsg stop2 = mon.checkMsgAction(null, new TLMsg().setAction("stopByRoot")
                .setParam("rootSessionId", "r1"));
        check("unregister 后只匹配子一条", stop2 != null && stop2.getIntParam("count", 0) == 1);
        check("父不再收到停止", parent.stopped.size() == 1);
        check("子再次收到停止", child.stopped.size() == 2);

        Thread.interrupted();   // stopByRoot 会 interrupt 注册线程（本测试线程），清掉标志
        System.out.println("[TLAgentMonitorRunningSelfTest] pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static TLMsg register(String sid, String root, String agent) {
        return new TLMsg().setAction("register")
                .setParam(AI_P_SESSIONID, sid)
                .setParam("rootSessionId", root)
                .setParam("agentName", agent);
    }

    static class FakeAgent implements IObject {
        final String name;
        final List<TLMsg> stopped = new ArrayList<>();
        FakeAgent(String name) { this.name = name; }
        @Override public String getName() { return name; }
        @Override public TLMsg putMsg(IObject toWho, TLMsg msg) { return msg; }
        @Override public TLMsg getMsg(Object fromWho, TLMsg msg) {
            if (msg != null && AI_P_AGENTSTOPCHAT_ACTION.equals(msg.getAction()))
                stopped.add(msg);
            return msg;
        }
    }

    /** AGENT_STOPCHAT 的动作名（避免测试依赖常量可见性） */
    static final String AI_P_AGENTSTOPCHAT_ACTION = "stopChat";

    static void check(String name, boolean ok) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + name);
        if (ok) pass++; else fail++;
    }
}
