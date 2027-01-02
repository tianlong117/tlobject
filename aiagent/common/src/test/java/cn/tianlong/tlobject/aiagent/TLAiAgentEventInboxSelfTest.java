package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * TLAiAgent 异步事件队列（agentEvent 收件箱）自测（runnable main，无 JUnit）。
 *
 * <p>守：agentEvent 经 checkMsgAction 入队（解析 + 会话归属 + N-06 仅运行中轮次接收）、
 * drain 取空、awaitAgentEvent 唤醒、discard 按 handle 清理、非法/缺 sessionId 拒绝、
 * 队列上限淘汰优先丢进展保留终态（N-05）、getSessionRunState 可见 hasPendingAgentEvents、
 * clearSessionRuntime 清空。</p>
 */
public class TLAiAgentEventInboxSelfTest implements TLAiAgentParamString {

    static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        TLAiAgent agent = new TLAiAgent("eventInboxSelftest") {
            @Override public void putLog(String content, LogLevel logLevel) { }
            @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        };

        // 1. 正常入队 + drain（会话有运行中轮次才接收）
        begin(agent, "s1");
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
        end(agent, "s1");

        // 2. 非法消息拒绝（解析/sessionId 校验先于活动校验）
        TLMsg badNoHandle = TLAgentEvent.build("", TLAgentEvent.KIND_PROGRESS, "x", false, null,
                "s1", "s1", "r1", "u1");
        TLMsg rb = agent.checkMsgAction(agent, badNoHandle);
        check("缺 handle 拒绝", rb != null && !rb.parseBoolean(RESULT, true));
        TLMsg badNoSid = TLAgentEvent.build("h1", TLAgentEvent.KIND_PROGRESS, "x", false, null,
                "", "", "", "");
        TLMsg rs = agent.checkMsgAction(agent, badNoSid);
        check("缺 sessionId 拒绝", rs != null && !rs.parseBoolean(RESULT, true));

        // 2b. N-06：空闲会话/无运行中轮次拒收；运行中接收；结束后拒收
        TLMsg idle = agent.checkMsgAction(agent, TLAgentEvent.build("h-idle", TLAgentEvent.KIND_DONE,
                "x", true, null, "sIdle", "sIdle", "r1", "u1"));
        check("N-06 空闲会话事件拒收（RESULT=false / session_not_running）",
                idle != null && !idle.parseBoolean(RESULT, true)
                        && "session_not_running".equals(idle.getStringParam("error", "")));
        begin(agent, "sIdle");
        TLMsg active = agent.checkMsgAction(agent, TLAgentEvent.build("h-idle", TLAgentEvent.KIND_DONE,
                "x", true, null, "sIdle", "sIdle", "r1", "u1"));
        check("N-06 运行中会话事件接收", active != null && active.parseBoolean(RESULT, false));
        end(agent, "sIdle");
        agent.drainAgentEvents("sIdle");
        TLMsg afterEnd = agent.checkMsgAction(agent, TLAgentEvent.build("h-after", TLAgentEvent.KIND_DONE,
                "x", true, null, "sIdle", "sIdle", "r1", "u1"));
        check("N-06 轮次结束后事件拒收", afterEnd != null && !afterEnd.parseBoolean(RESULT, true));

        // 3. await 唤醒：先超时返回 false，再入队被唤醒 true
        boolean timedOut = agent.awaitAgentEvent("s2", 40);
        check("无事件 await 超时返回 false", !timedOut);
        begin(agent, "s2");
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
        agent.drainAgentEvents("s2");
        end(agent, "s2");

        // 4. discard 按 handle 清理
        begin(agent, "s3");
        agent.checkMsgAction(agent, TLAgentEvent.build("h1", TLAgentEvent.KIND_PROGRESS, "a",
                false, null, "s3", "s3", "r1", "u1"));
        agent.checkMsgAction(agent, TLAgentEvent.build("h2", TLAgentEvent.KIND_DONE, "b",
                true, null, "s3", "s3", "r1", "u1"));
        Set<String> drop = new HashSet<>();
        drop.add("h1");
        agent.discardAgentEvents("s3", drop);
        List<TLAgentEvent.Event> left = agent.drainAgentEvents("s3");
        check("discard 只删指定 handle", left.size() == 1 && "h2".equals(left.get(0).handle));
        end(agent, "s3");

        // 5. 队列上限（200）丢最旧进展
        begin(agent, "s4");
        for (int i = 0; i < 205; i++) {
            agent.checkMsgAction(agent, TLAgentEvent.build("cap" + i, TLAgentEvent.KIND_PROGRESS,
                    "t" + i, false, null, "s4", "s4", "r1", "u1"));
        }
        List<TLAgentEvent.Event> capped = agent.drainAgentEvents("s4");
        check("队列上限 200", capped.size() == 200);
        check("超限丢最旧进展（保留 cap5..cap204）", "cap5".equals(capped.get(0).handle)
                && "cap204".equals(capped.get(199).handle));
        end(agent, "s4");

        // 5b. N-05：队列满时终态事件保留（优先淘汰进展）
        begin(agent, "s4b");
        agent.checkMsgAction(agent, TLAgentEvent.build("tkeep", TLAgentEvent.KIND_DONE,
                "final", true, null, "s4b", "s4b", "r1", "u1"));
        for (int i = 0; i < 205; i++) {
            agent.checkMsgAction(agent, TLAgentEvent.build("pr" + i, TLAgentEvent.KIND_PROGRESS,
                    "p" + i, false, null, "s4b", "s4b", "r1", "u1"));
        }
        List<TLAgentEvent.Event> kept = agent.drainAgentEvents("s4b");
        boolean hasTerminal = false, hasOldestProgress = false;
        for (TLAgentEvent.Event e : kept) {
            if ("tkeep".equals(e.handle) && e.terminal) hasTerminal = true;
            if ("pr0".equals(e.handle)) hasOldestProgress = true;
        }
        check("N-05 队列超限保留终态事件、淘汰最早的进展事件",
                kept.size() == 200 && hasTerminal && !hasOldestProgress);
        end(agent, "s4b");

        // 6. getSessionRunState 可见 + 轮末后可 clearSessionRuntime 清空
        begin(agent, "s5");
        agent.checkMsgAction(agent, TLAgentEvent.build("hx", TLAgentEvent.KIND_DONE, "x",
                true, null, "s5", "s5", "r1", "u1"));
        TLMsg state = agent.getSessionRunState(agent, new TLMsg().setParam(AI_P_SESSIONID, "s5"));
        check("runState 带 hasPendingAgentEvents=true",
                state != null && state.parseBoolean("hasPendingAgentEvents", false));
        end(agent, "s5");
        TLMsg cleared = agent.clearSessionRuntime(agent,
                new TLMsg().setParam(AI_P_SESSIONID, "s5"));
        check("clearSessionRuntime 清空事件队列", cleared != null
                && cleared.parseBoolean(RESULT, false) && cleared.parseBoolean("cleared", false));
        TLMsg state2 = agent.getSessionRunState(agent, new TLMsg().setParam(AI_P_SESSIONID, "s5"));
        check("清理后 hasPendingAgentEvents=false",
                state2 != null && !state2.parseBoolean("hasPendingAgentEvents", true));

        // 7. 默认 cancel 等终态 kind 自动标 terminal（terminal 参数未显式传）
        begin(agent, "s6");
        agent.checkMsgAction(agent, TLAgentEvent.build("h9", TLAgentEvent.KIND_FAILED, "失败原因",
                false, null, "s6", "s6", "r1", "u1"));
        List<TLAgentEvent.Event> evs = agent.drainAgentEvents("s6");
        check("failed kind 自动视为 terminal", evs.size() == 1 && evs.get(0).terminal);
        end(agent, "s6");

        // 8. N-07：clip 不切断 UTF-16 代理对
        StringBuilder emoji = new StringBuilder();
        for (int i = 0; i < TLAgentEvent.MAX_TEXT; i++) emoji.append("😀");
        String clipped = TLAgentEvent.clip(emoji.toString());
        char lastBeforeEllipsis = clipped.charAt(clipped.length() - 2);
        check("N-07 clip 截断不留下孤立高代理项",
                clipped.endsWith("…") && !Character.isHighSurrogate(lastBeforeEllipsis)
                        && clipped.length() <= TLAgentEvent.MAX_TEXT);

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    static void begin(TLAiAgent agent, String sid) throws Exception {
        Method m = TLAiAgent.class.getDeclaredMethod("sessionRoundBegin", String.class);
        m.setAccessible(true);
        m.invoke(agent, sid);
    }

    static void end(TLAiAgent agent, String sid) throws Exception {
        Method m = TLAiAgent.class.getDeclaredMethod("sessionRoundEnd", String.class);
        m.setAccessible(true);
        m.invoke(agent, sid);
    }

    static void check(String name, boolean ok) {
        if (ok) { passed++; System.out.println("  ✓ " + name); }
        else { failed++; System.out.println("  ✗ " + name); }
    }
}
