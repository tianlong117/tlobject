package cn.tianlong.tlobject.aiagent;

import cn.tianlong.tlobject.base.TLMsg;
import cn.tianlong.tlobject.modules.LogLevel;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 删除会话后的运行态清理自测（runnable main，无 JUnit）。
 *
 * <p>背景：cancelFlags/sessionTokenUsage/sessionRoundLocks 等 map 只在“彻底删用户”时清，
 * 普通 deleteSession 不清理；子 agent 与父共享 sid，各实例都留一份 → 会话数 × agent 数增长。
 * 修复：新增 clearSessionRuntime，agentService.deleteSession 成功后广播给所有已注册 Agent。
 *
 * <p>契约：只清空闲会话；在跑（runCount>0）返回 busy 且不动任何状态。
 */
public class TLAiAgentClearSessionRuntimeSelfTest implements TLAiAgentParamString {

    private static int passed = 0, failed = 0;

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        TLAiAgent agent = new TLAiAgent("clearRuntimeSelftest") {
            @Override public void putLog(String content, LogLevel logLevel) { }
            @Override public void putLog(String content, LogLevel logLevel, String tag) { }
        };
        Map<String, AtomicBoolean> cancelFlags = (Map<String, AtomicBoolean>) field(agent, "cancelFlags");
        Map<String, long[]> tokenUsage = (Map<String, long[]>) field(agent, "sessionTokenUsage");
        Map<String, Object> locks = (Map<String, Object>) field(agent, "sessionRoundLocks");

        // 1) 空闲会话：清掉三张表
        cancelFlags.put("s1", new AtomicBoolean(true));
        tokenUsage.put("s1", new long[]{1, 2, 3});
        locks.put("s1", new Object());
        TLMsg pre = agent.getSessionRunState(agent, sidMsg("s1"));
        check("诊断：清理前 hasCancelFlag", pre.parseBoolean("hasCancelFlag", false));
        check("诊断：清理前 hasTokenUsage", pre.parseBoolean("hasTokenUsage", false));
        check("诊断：清理前 hasRoundLock", pre.parseBoolean("hasRoundLock", false));
        TLMsg r1 = agent.clearSessionRuntime(agent, sidMsg("s1"));
        check("空闲会话返回 RESULT", r1.parseBoolean(RESULT, false));
        check("cleared=true", r1.parseBoolean("cleared", false));
        check("cancelFlags 已清", !cancelFlags.containsKey("s1"));
        check("sessionTokenUsage 已清", !tokenUsage.containsKey("s1"));
        // 2026-12-12：判空闲+清 map 在会话锁内一次完成（与 sessionRoundBegin 同锁），
        // 锁对象随空闲清理——不再有"两步之间起新轮→两把锁"的竞态。
        check("sessionRoundLocks 已清", !locks.containsKey("s1"));
        TLMsg post = agent.getSessionRunState(agent, sidMsg("s1"));
        check("诊断：清理后无残留",
                !post.parseBoolean("hasCancelFlag", true)
                        && !post.parseBoolean("hasTokenUsage", true)
                        && !post.parseBoolean("hasRoundLock", true));

        // 2) 无状态会话：也要成功（cleared=false），不能因为没条目报错
        TLMsg r2 = agent.clearSessionRuntime(agent, sidMsg("empty"));
        check("空闲无状态会话 RESULT", r2.parseBoolean(RESULT, false));
        check("无状态 cleared=false", !r2.parseBoolean("cleared", true));

        // 2026-12-31 审计1231-3 N6：普通轮次结束（计数归零且无其他使用者）即摘除会话锁条目
        Method beginProbe = TLAiAgent.class.getDeclaredMethod("sessionRoundBegin", String.class);
        beginProbe.setAccessible(true);
        Method endProbe = TLAiAgent.class.getDeclaredMethod("sessionRoundEnd", String.class);
        endProbe.setAccessible(true);
        beginProbe.invoke(agent, "s3");
        check("轮次进行中锁条目存在", locks.containsKey("s3"));
        endProbe.invoke(agent, "s3");
        check("N6 轮末归零后会话锁条目被摘除（旧实现每会话常驻直至删会话）", !locks.containsKey("s3"));

        // 3) 在跑会话：返回 busy，且不删任何状态
        Method begin = TLAiAgent.class.getDeclaredMethod("sessionRoundBegin", String.class);
        begin.setAccessible(true);
        begin.invoke(agent, "s2");
        cancelFlags.put("s2", new AtomicBoolean(true));
        TLMsg r3 = agent.clearSessionRuntime(agent, sidMsg("s2"));
        check("运行中返回 busy", !r3.parseBoolean(RESULT, true)
                && "busy".equals(r3.getStringParam("error", "")));
        check("运行中 cancelFlags 保留", cancelFlags.containsKey("s2"));

        // 4) 缺 sessionId：失败并给 error
        TLMsg r4 = agent.clearSessionRuntime(agent, new TLMsg());
        check("缺 sessionId 失败", !r4.parseBoolean(RESULT, true)
                && "missing sessionId".equals(r4.getStringParam("error", "")));

        System.out.println("\n结果: " + passed + " 通过, " + failed + " 失败");
        if (failed > 0) System.exit(1);
    }

    private static TLMsg sidMsg(String sid) {
        return new TLMsg().setParam(AI_P_SESSIONID, sid);
    }

    private static Object field(Object target, String name) throws Exception {
        // 匿名子类的 getDeclaredField 看不到父类字段，直接取 TLAiAgent
        Field f = TLAiAgent.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("[PASS] " + name);
        } else {
            failed++;
            System.out.println("[FAIL] " + name);
        }
    }
}
