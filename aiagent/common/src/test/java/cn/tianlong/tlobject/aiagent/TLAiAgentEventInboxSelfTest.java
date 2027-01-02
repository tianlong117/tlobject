package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * TLAiAgent 异步事件队列（agentEvent 收件箱）自测（runnable main，无 JUnit）。
 *
 * <p>守：agentEvent 消息经 checkMsgAction 入队（解析 handle/kind/text/terminal/data + 会话归属）、
 * drain 取空、awaitAgentEvent 唤醒、discard 按 handle 清理、非法/缺 sessionId 拒绝、队列上限丢最旧、
 * getSessionRunState 可见 hasPendingAgentEvents、clearSessionRuntime 清空。</p>
 */
public class TLAiAgentEventInboxSelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        TLAiAgent agent = new TLAiAgent("eventInboxSelftest") {
            @Override public void putLog(String content, LogLevel logLevel) { }
            @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        };

        // 1. 正常入队 + drain
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("planId", "plan1");
        TLMsg m1 = TLAgentEvent.build("plan1", TLAgentEvent.KIND_DONE, "动态计划完成：结果 X",
                true, data, "s1", "s1", "r1", "u1");
        TLMsg r1 = agent.checkMsgAction(agent, m1);
        check("入队成功 RESULT=true/accepted", r1 != null && r1.parseBoolean(RESULT, false)
                && r1.parseBoolean("accepted", false));
        List<TLAgentEvent.Event> drained = agent.drainAgentEvents("s1");
        check("drain 取到 1 条且字段正确", drained.size() == 1
                && "plan1".equals(drained.get(0).handle)
                && TLAgentEvent.KIND_DONE.equals(drained.get(0).kind)
                && drained.get(0).terminal
                && drained.get(0).text.contains("结果 X")
                && drained.get(0).data != null
                && "plan1".equals(drained.get(0).data.get("planId")));
        check("drain 后清空", agent.drainAgentEvents("s1").isEmpty());
        check("未知会话 drain 返回空", agent.drainAgentEvents("nope").isEmpty());

        // 2. 非法消息拒绝
        TLMsg badNoHandle = TLAgentEvent.build("", TLAgentEvent.KIND_PROGRESS, "x", false, null,
                "s1", "s1", "r1", "u1");
        TLMsg rb = agent.checkMsgAction(agent, badNoHandle);
        check("缺 handle 拒绝", rb != null && !rb.parseBoolean(RESULT, true));
        TLMsg badNoSid = TLAgentEvent.build("h1", TLAgentEvent.KIND_PROGRESS, "x", false, null,
                "", "", "", "");
        TLMsg rs = agent.checkMsgAction(agent, badNoSid);
        check("缺 sessionId 拒绝", rs != null && !rs.parseBoolean(RESULT, true));

        // 3. await 唤醒：先超时返回 false，再入队被唤醒 true
        boolean timedOut = agent.awaitAgentEvent("s2", 40);
        check("无事件 await 超时返回 false", !timedOut);
        AtomicBoolean woke = new AtomicBoolean(false);
        Thread waiter = new Thread(() -> {
            try {
                if (agent.awaitAgentEvent("s2", 2000)) woke.set(true);
            } catch (InterruptedException ignored) { }
        });
        waiter.start();
        Thread.sleep(60);
        agent.checkMsgAction(agent, TLAgentEvent.build("p2", TLAgentEvent.KIND_PROGRESS, "1/3",
                false, null, "s2", "s2", "r1", "u1"));
        waiter.join(2000);
        check("入队唤醒 await", woke.get());

        // 4. discard 按 handle 清理
        agent.checkMsgAction(agent, TLAgentEvent.build("h1", TLAgentEvent.KIND_PROGRESS, "a",
                false, null, "s3", "s3", "r1", "u1"));
        agent.checkMsgAction(agent, TLAgentEvent.build("h2", TLAgentEvent.KIND_DONE, "b",
                true, null, "s3", "s3", "r1", "u1"));
        Set<String> drop = new HashSet<>();
        drop.add("h1");
        agent.discardAgentEvents("s3", drop);
        List<TLAgentEvent.Event> left = agent.drainAgentEvents("s3");
        check("discard 只删指定 handle", left.size() == 1 && "h2".equals(left.get(0).handle));

        // 5. 队列上限（200）丢最旧
        for (int i = 0; i < 205; i++) {
            agent.checkMsgAction(agent, TLAgentEvent.build("cap" + i, TLAgentEvent.KIND_PROGRESS,
                    "t" + i, false, null, "s4", "s4", "r1", "u1"));
        }
        List<TLAgentEvent.Event> capped = agent.drainAgentEvents("s4");
        check("队列上限 200", capped.size() == 200);
        check("超限丢最旧（保留 cap5..cap204）", "cap5".equals(capped.get(0).handle)
                && "cap204".equals(capped.get(199).handle));

        // 6. getSessionRunState 可见 + clearSessionRuntime 清空
        agent.checkMsgAction(agent, TLAgentEvent.build("hx", TLAgentEvent.KIND_DONE, "x",
                true, null, "s5", "s5", "r1", "u1"));
        TLMsg state = agent.getSessionRunState(agent, new TLMsg().setParam(AI_P_SESSIONID, "s5"));
        check("runState 带 hasPendingAgentEvents=true",
                state != null && state.parseBoolean("hasPendingAgentEvents", false));
        TLMsg cleared = agent.clearSessionRuntime(agent,
                new TLMsg().setParam(AI_P_SESSIONID, "s5"));
        check("clearSessionRuntime 清空事件队列", cleared != null
                && cleared.parseBoolean(RESULT, false) && cleared.parseBoolean("cleared", false));
        TLMsg state2 = agent.getSessionRunState(agent, new TLMsg().setParam(AI_P_SESSIONID, "s5"));
        check("清理后 hasPendingAgentEvents=false",
                state2 != null && !state2.parseBoolean("hasPendingAgentEvents", true));

        // 7. 默认 cancel 等终态 kind 自动标 terminal（terminal 参数未显式传）
        TLMsg mDone = TLAgentEvent.build("h9", TLAgentEvent.KIND_FAILED, "失败原因",
                false, null, "s6", "s6", "r1", "u1");
        agent.checkMsgAction(agent, mDone);
        List<TLAgentEvent.Event> evs = agent.drainAgentEvents("s6");
        check("failed kind 自动视为 terminal", evs.size() == 1 && evs.get(0).terminal);

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  ✓ " + name); }
        else { failed++; System.out.println("  ✗ " + name); }
    }
}
